package com.soo.kakaorelay;

import android.app.Notification;
import android.app.RemoteInput;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 카카오톡 알림을 감지하여 agent-soo API 서버로 전달하고,
 * 응답을 Notification의 RemoteInput(답장 기능)으로 전송하는 서비스.
 *
 * 동작 흐름:
 * 1. 카카오톡 메시지 수신 → Android 알림 발생
 * 2. onNotificationPosted()에서 알림 감지
 * 3. 발신자, 메시지, 채팅방, (있으면) BigPicture 비트맵 추출
 * 4. 같은 (room, sender) 의 알림은 짧게 debounce 버퍼링하여 묶음 사진을 합침
 * 5. flush 시점에 HTTP POST로 agent-soo API 서버에 전달
 *    payload: {sender, room, message, is_group, images: [{base64, mime}, ...]}
 * 6. 응답 수신 → Notification의 Reply Action으로 답장
 *
 * 묶음 사진 처리 (multi-photo)
 * ===================================
 * 카카오톡에서 사진 N장을 한 번에 보내면 안드로이드 알림이 N번 발생할 수 있는데,
 * EXTRA_TEXT는 매번 같은 placeholder("사진을 보냈습니다") 가 와서 그냥 dedup 하면
 * 첫 1장 외에는 모두 잃는다. 이를 막기 위해:
 *   - dedup 키에 이미지 시그니처(byte 길이 + 일부 byte) 포함
 *   - (room, sender) 키로 묶음 버킷에 누적 + BUNDLE_DEBOUNCE_MS 후 한 번에 flush
 */
public class KakaoNotificationListener extends NotificationListenerService {

    private static final String TAG = "KakaoRelay";
    private static final String KAKAO_PACKAGE = "com.kakao.talk";
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    // 같은 (room|message|imageSig) 가 이 시간 내에 다시 들어오면 중복으로 본다.
    // KakaoTalk이 동일 알림을 갱신·재게시하는 패턴을 흡수하기 위함.
    private static final long DEDUP_WINDOW_MS = 60_000L;
    private static final int DEDUP_CACHE_MAX = 200;

    // 묶음 사진/연속 메시지를 합치기 위한 debounce.
    // 마지막 알림 후 이 시간이 지나면 버킷을 flush 하여 한 번에 API로 전송.
    // 새 알림이 들어올 때마다 타이머가 갱신되므로 묶음이 빠르게 들어와도 합쳐진다.
    private static final long BUNDLE_DEBOUNCE_MS = 2_500L;
    private static final int MAX_IMAGES_PER_BUNDLE = 20;
    private static final int IMAGE_JPEG_QUALITY = 85;

    private OkHttpClient httpClient;
    private String apiUrl;

    // 리스너가 연결된 시점 — 이 시점 '이전'에 이미 떠있던 알림은 무시한다.
    private long listenerConnectedAtMs = 0L;

    // 최근 처리한 메시지 키 → 처리 시각 (LRU)
    private final Map<String, Long> recentlyHandled = new LinkedHashMap<String, Long>(
            DEDUP_CACHE_MAX, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > DEDUP_CACHE_MAX;
        }
    };

    // 묶음 메시지 버킷 — 같은 (room, sender) 의 알림을 짧게 모은다.
    private final Map<String, PendingBundle> pendingBundles = new HashMap<>();
    private final Handler flushHandler = new Handler(Looper.getMainLooper());

    /** debounce 윈도우 동안 (room, sender) 별 누적 상태. */
    private static class PendingBundle {
        final String sender;
        final String room;
        final boolean isGroup;
        // 가장 의미 있는 텍스트 (비-placeholder 우선; 들어오는 대로 갱신).
        String message = "";
        final List<String> imagesB64 = new ArrayList<>();
        // 답장에 쓸 RemoteInput Action — 가장 최근 알림의 것을 사용.
        Notification.Action replyAction;
        Runnable flushTask;

        PendingBundle(String sender, String room, boolean isGroup) {
            this.sender = sender;
            this.room = room;
            this.isGroup = isGroup;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        httpClient = new OkHttpClient.Builder()
                .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
                // 묶음 사진 base64 업로드 — 사이즈가 크면 시간이 더 필요하다.
                .writeTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
                .build();

        apiUrl = RelayConfig.getApiUrl(this);
        Log.i(TAG, "KakaoNotificationListener 시작, API: " + apiUrl);
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        Log.i(TAG, "Listener connected (about to scan active notifications)");

        listenerConnectedAtMs = 0L;
        try {
            StatusBarNotification[] active = getActiveNotifications();
            int count = (active == null ? 0 : active.length);
            Log.i(TAG, "Active notifications on connect: " + count);
            if (active != null) {
                for (StatusBarNotification sbn : active) {
                    if (sbn == null) continue;
                    Log.i(TAG, "  active: pkg=" + sbn.getPackageName()
                            + " id=" + sbn.getId() + " key=" + sbn.getKey()
                            + " post=" + sbn.getPostTime());
                    if (KAKAO_PACKAGE.equals(sbn.getPackageName())) {
                        Log.i(TAG, "  -> dispatching kakao active notif manually");
                        onNotificationPosted(sbn);
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "getActiveNotifications failed: " + e.getMessage());
        }

        listenerConnectedAtMs = System.currentTimeMillis();
        Log.i(TAG, "Listener connected timestamp set: " + listenerConnectedAtMs);
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        listenerConnectedAtMs = 0L;
        synchronized (recentlyHandled) { recentlyHandled.clear(); }
        synchronized (pendingBundles) {
            for (PendingBundle b : pendingBundles.values()) {
                if (b.flushTask != null) flushHandler.removeCallbacks(b.flushTask);
            }
            pendingBundles.clear();
        }
        Log.i(TAG, "Listener disconnected");
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || !KAKAO_PACKAGE.equals(sbn.getPackageName())) {
            return;
        }

        // === 진단 로깅: 카카오에서 온 모든 알림 한 줄 요약 ===
        Notification notif0 = sbn.getNotification();
        int actCount = (notif0 != null && notif0.actions != null) ? notif0.actions.length : -1;
        boolean isSummary = notif0 != null && (notif0.flags & Notification.FLAG_GROUP_SUMMARY) != 0;
        Log.i(TAG, String.format(
                "RAW notif: id=%d tag=%s key=%s flags=0x%x summary=%s actions=%d post=%d",
                sbn.getId(), sbn.getTag(), sbn.getKey(),
                notif0 != null ? notif0.flags : 0, isSummary, actCount, sbn.getPostTime()));

        // 리스너 연결 직전에 이미 떠있던 알림은 처리하지 않는다.
        if (listenerConnectedAtMs > 0
                && sbn.getPostTime() < listenerConnectedAtMs - 5_000L) {
            Log.i(TAG, "오래된 알림 스킵: postTime=" + sbn.getPostTime()
                    + " listenerConnectedAt=" + listenerConnectedAtMs);
            return;
        }

        // GROUP_SUMMARY는 자식 알림과 별도로 게시되는 요약본 — 실제 메시지가 아님. 스킵.
        if (isSummary) {
            Log.i(TAG, "GROUP_SUMMARY 스킵 (자식 알림으로 처리)");
            return;
        }

        Notification notification = sbn.getNotification();
        if (notification == null || notification.extras == null) {
            Log.w(TAG, "notification or extras null");
            return;
        }

        // 메시지 정보 추출
        String sender = extractSender(notification);
        String message = extractMessage(notification);
        String room = extractRoom(notification);

        // 이미지 추출 — BigPictureStyle 알림이면 EXTRA_PICTURE에 비트맵이 들어 있다.
        // 콜백 안에서 즉시 JPEG로 인코딩해 둬서 다음 알림이 EXTRA_PICTURE를 덮어써도
        // 우리 손에 든 base64는 안전하게 살아남는다.
        String imageB64 = extractImageBase64(notification);
        String imageSig = imageB64 == null ? "" : imageSignature(imageB64);

        // 진단 모드: EXTRA_PICTURE가 없을 때 알림 extras에 다른 비트맵 후보가
        // 있는지 한 번에 dump. 첫 번째 사진 테스트에서 카톡이 어떤 키로
        // 비트맵을 싣는지(또는 안 싣는지) 확인하기 위함.
        if (imageB64 == null && message != null
                && (message.equalsIgnoreCase("Photo")
                    || message.contains("사진"))) {
            dumpNotificationExtras(notification);
        }

        Log.i(TAG, "EXTRACTED sender=" + sender + " room=" + room
                + " msg=" + message
                + " hasImage=" + (imageB64 != null)
                + " imgB64Len=" + (imageB64 == null ? 0 : imageB64.length()));

        if (sender == null) {
            Log.w(TAG, "sender empty 스킵");
            return;
        }

        // 텍스트도 사진도 없는 알림은 스킵 (단순 시스템 알림 등)
        if ((message == null || message.isEmpty()) && imageB64 == null) {
            Log.w(TAG, "message and image both empty 스킵");
            return;
        }

        // 답장 Action 찾기 (RemoteInput을 가진 Action)
        Notification.Action replyAction = findReplyAction(notification);
        if (replyAction == null) {
            Log.w(TAG, "답장 Action을 찾을 수 없음: room=" + room
                    + " (action count=" + actCount + ")");
            return;
        }

        // 중복 제거: 같은 (room|message|imageSig) 가 짧은 시간 내에 또 오면 무시.
        // imageSig를 키에 포함시키므로 텍스트가 placeholder("사진을 보냈습니다")라도
        // 다른 사진이면 다른 키가 되어 통과한다.
        String safeMsg = message == null ? "" : message;
        String dedupKey = room + "|" + safeMsg + "|" + imageSig;
        long now = System.currentTimeMillis();
        synchronized (recentlyHandled) {
            Long last = recentlyHandled.get(dedupKey);
            if (last != null && now - last < DEDUP_WINDOW_MS) {
                Log.d(TAG, "중복 메시지 스킵: " + dedupKey);
                return;
            }
            recentlyHandled.put(dedupKey, now);
        }

        boolean isGroup = !sender.equals(room);

        Log.i(TAG, String.format("메시지 감지: sender=%s, room=%s, group=%s, msg=%s, hasImage=%s",
                sender, room, isGroup,
                safeMsg.substring(0, Math.min(50, safeMsg.length())),
                imageB64 != null));

        // 묶음 버킷에 누적 + flush 타이머 갱신
        addToBundle(sender, room, isGroup, message, imageB64, replyAction);
    }

    /**
     * (room, sender) 키로 묶음 버킷에 알림을 누적한다.
     * 마지막 알림 후 BUNDLE_DEBOUNCE_MS 가 지나면 flush 되어 한 번에 API로 전송된다.
     *
     * 묶음 사진(여러 장)을 한 번의 사용자 액션으로 합치기 위함.
     * 텍스트 캡션과 사진이 별도 알림으로 와도 이 윈도우 안이면 같은 버킷으로 묶인다.
     */
    private void addToBundle(String sender, String room, boolean isGroup,
                              String message, String imageB64,
                              Notification.Action replyAction) {
        String bundleKey = room + "|" + sender;

        synchronized (pendingBundles) {
            PendingBundle bundle = pendingBundles.get(bundleKey);
            if (bundle == null) {
                bundle = new PendingBundle(sender, room, isGroup);
                pendingBundles.put(bundleKey, bundle);
            }

            // 텍스트: 의미 있는 텍스트(비-placeholder)를 우선 채택.
            // placeholder끼리 들어올 땐 일단 첫 번째 것만 살려두고 덮어쓰지 않는다.
            if (message != null && !message.isEmpty()) {
                if (!isImagePlaceholder(message)) {
                    bundle.message = message;  // 진짜 캡션 — 항상 최신 것으로 갱신
                } else if (bundle.message.isEmpty()) {
                    bundle.message = message;  // 아직 아무 텍스트도 없으면 placeholder도 일단
                }
            }

            // 이미지 추가 (한도 체크)
            if (imageB64 != null && bundle.imagesB64.size() < MAX_IMAGES_PER_BUNDLE) {
                bundle.imagesB64.add(imageB64);
            } else if (imageB64 != null) {
                Log.w(TAG, "Bundle " + bundleKey + " 이미지 한도 초과 — drop");
            }

            // 답장 Action은 가장 최근 알림의 것을 사용 (오래된 PendingIntent 가 폐기될 수 있음)
            bundle.replyAction = replyAction;

            // 기존 flush 타이머 취소 + 새 타이머 등록 (debounce)
            if (bundle.flushTask != null) {
                flushHandler.removeCallbacks(bundle.flushTask);
            }
            final String capturedKey = bundleKey;
            bundle.flushTask = () -> flushBundle(capturedKey);
            flushHandler.postDelayed(bundle.flushTask, BUNDLE_DEBOUNCE_MS);

            Log.d(TAG, String.format("Bundle %s: msgLen=%d images=%d (next flush in %dms)",
                    bundleKey, bundle.message.length(), bundle.imagesB64.size(),
                    BUNDLE_DEBOUNCE_MS));
        }
    }

    private void flushBundle(String bundleKey) {
        PendingBundle bundle;
        synchronized (pendingBundles) {
            bundle = pendingBundles.remove(bundleKey);
        }
        if (bundle == null) return;

        Log.i(TAG, String.format("FLUSH bundle %s: msgLen=%d images=%d",
                bundleKey, bundle.message.length(), bundle.imagesB64.size()));

        sendToAgent(bundle.sender, bundle.room, bundle.message, bundle.isGroup,
                    bundle.imagesB64, bundle.replyAction);
    }

    /**
     * agent-soo API 서버에 메시지 + (선택) 묶음 이미지를 전달하고 응답을 받아 카카오톡에 답장.
     */
    private void sendToAgent(String sender, String room, String message,
                              boolean isGroup, List<String> imagesB64,
                              Notification.Action replyAction) {
        try {
            JSONObject json = new JSONObject();
            json.put("sender", sender);
            json.put("room", room);
            json.put("message", message);
            json.put("is_group", isGroup);

            if (imagesB64 != null && !imagesB64.isEmpty()) {
                JSONArray arr = new JSONArray();
                for (String b64 : imagesB64) {
                    JSONObject img = new JSONObject();
                    img.put("base64", b64);
                    img.put("mime", "image/jpeg");
                    arr.put(img);
                }
                json.put("images", arr);
            }

            RequestBody body = RequestBody.create(json.toString(), JSON);
            Request request = new Request.Builder()
                    .url(apiUrl + "/api/kakao/message")
                    .post(body)
                    .build();

            httpClient.newCall(request).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    Log.e(TAG, "API 요청 실패: " + e.getMessage());
                }

                @Override
                public void onResponse(Call call, Response response) throws IOException {
                    try {
                        if (!response.isSuccessful()) {
                            Log.e(TAG, "API 응답 오류: " + response.code());
                            return;
                        }

                        String responseBody = response.body().string();
                        JSONObject result = new JSONObject(responseBody);
                        String reply = result.getString("reply");
                        boolean success = result.optBoolean("success", true);

                        if (success && reply != null && !reply.isEmpty()) {
                            sendReply(replyAction, reply);
                            Log.i(TAG, "답장 전송 완료: room=" + room);
                        } else {
                            Log.i(TAG, "응답 비어있음 — 답장 스킵 (그룹 끼어들기 정책)");
                        }
                    } catch (Exception e) {
                        Log.e(TAG, "응답 처리 오류: " + e.getMessage());
                    } finally {
                        response.close();
                    }
                }
            });

        } catch (Exception e) {
            Log.e(TAG, "API 요청 생성 오류: " + e.getMessage());
        }
    }

    /**
     * Notification의 RemoteInput(답장 기능)을 사용하여 카카오톡에 답장.
     * 채팅방을 열지 않고도 알림에서 바로 답장 가능.
     */
    private void sendReply(Notification.Action replyAction, String replyText) {
        try {
            RemoteInput[] remoteInputs = replyAction.getRemoteInputs();
            if (remoteInputs == null || remoteInputs.length == 0) {
                Log.e(TAG, "RemoteInput이 없음");
                return;
            }

            Intent intent = new Intent();
            Bundle bundle = new Bundle();
            bundle.putCharSequence(remoteInputs[0].getResultKey(), replyText);
            RemoteInput.addResultsToIntent(remoteInputs, intent, bundle);

            replyAction.actionIntent.send(this, 0, intent);
        } catch (Exception e) {
            Log.e(TAG, "답장 전송 오류: " + e.getMessage());
        }
    }

    // ── 알림 정보 추출 헬퍼 ─────────────────────

    private String extractSender(Notification notification) {
        // android.title = 1:1이면 발신자 이름, 그룹이면 발신자 이름
        CharSequence title = notification.extras.getCharSequence(Notification.EXTRA_TITLE);
        return title != null ? title.toString() : null;
    }

    private String extractMessage(Notification notification) {
        CharSequence text = notification.extras.getCharSequence(Notification.EXTRA_TEXT);
        return text != null ? text.toString() : null;
    }

    private String extractRoom(Notification notification) {
        // android.subText = 그룹 채팅방 이름 (1:1이면 null)
        CharSequence subText = notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT);
        if (subText != null && !subText.toString().isEmpty()) {
            return subText.toString();
        }
        // 1:1 채팅이면 발신자 이름이 곧 채팅방 이름
        return extractSender(notification);
    }

    /**
     * 알림에서 첨부 이미지를 꺼내 JPEG base64 문자열로 반환. 없으면 null.
     *
     * 카카오톡 알림은 환경에 따라 두 가지 형태로 이미지를 싣는다:
     *   1) BigPictureStyle  → EXTRA_PICTURE 에 Bitmap (오래된 카톡 / 일부 환경)
     *   2) MessagingStyle  → android.messages 의 Message.dataUri 에 URI 참조
     *      (현재 카톡 메이저 버전 + Android 14 환경의 기본 형태)
     *
     * 두 경로를 차례로 시도한다.
     */
    private String extractImageBase64(Notification notification) {
        // 경로 1 — BigPictureStyle
        String fromBig = extractFromBigPicture(notification);
        if (fromBig != null) return fromBig;

        // 경로 2 — MessagingStyle.Message.dataUri (카톡이 실제로 쓰는 경로)
        String fromMsg = extractFromMessagingStyle(notification);
        if (fromMsg != null) return fromMsg;

        return null;
    }

    /**
     * BigPictureStyle 알림에서 EXTRA_PICTURE 비트맵을 꺼낸다.
     * 콜백 동기 처리 안에서 즉시 인코딩하므로 다음 알림이 EXTRA_PICTURE를 덮어써도
     * 우리 손에 든 base64는 안전하게 살아남는다.
     */
    private String extractFromBigPicture(Notification notification) {
        try {
            Object obj = notification.extras.getParcelable(Notification.EXTRA_PICTURE);
            if (!(obj instanceof Bitmap)) {
                return null;
            }
            Bitmap bmp = (Bitmap) obj;
            return bitmapToJpegBase64(bmp);
        } catch (Throwable t) {
            Log.e(TAG, "EXTRA_PICTURE 추출 실패: " + t.getMessage());
            return null;
        }
    }

    /**
     * MessagingStyle 알림의 Message 안에 첨부된 이미지 URI를 ContentResolver로
     * 열어 실제 바이트를 읽고 JPEG base64로 반환.
     *
     * 카카오톡(현재 버전)이 사진을 보낼 때 사용하는 패턴:
     *   - notification.template = MessagingStyle
     *   - notification.extras["android.messages"] = Parcelable[]
     *   - 각 Parcelable → Notification.MessagingStyle.Message
     *   - Message.getDataUri() = content://com.kakao.talk.notificationProvider/...
     *   - Message.getDataMimeType() = image/jpeg 등
     *
     * NotificationListenerService 컨텍스트에서는 알림에 임시로 grantUriPermission
     * 된 URI를 ContentResolver.openInputStream(uri)로 직접 열 수 있다.
     */
    private String extractFromMessagingStyle(Notification notification) {
        try {
            // Notification.MessagingStyle.extractMessagingStyleFromNotification 은 @hide.
            // 대신 public API: extras["android.messages"] 의 Parcelable[] 을
            // Message.getMessagesFromBundleArray() 로 List<Message> 로 변환.
            Parcelable[] msgsArr = notification.extras.getParcelableArray(
                    Notification.EXTRA_MESSAGES);
            if (msgsArr == null || msgsArr.length == 0) {
                return null;
            }
            List<Notification.MessagingStyle.Message> msgs =
                    Notification.MessagingStyle.Message.getMessagesFromBundleArray(msgsArr);
            if (msgs == null || msgs.isEmpty()) {
                return null;
            }
            // 가장 최근 Message 부터 역순 탐색 — 이번 알림이 가리키는 사진이 보통 마지막 것.
            for (int i = msgs.size() - 1; i >= 0; i--) {
                Notification.MessagingStyle.Message m = msgs.get(i);
                Uri dataUri = m.getDataUri();
                String mime = m.getDataMimeType();
                if (dataUri == null) continue;
                if (mime == null || !mime.startsWith("image/")) continue;

                Log.i(TAG, "MessagingStyle dataUri 발견: uri=" + dataUri + " mime=" + mime);
                byte[] bytes = readUriBytes(dataUri);
                if (bytes == null || bytes.length == 0) {
                    Log.w(TAG, "URI 읽기 결과 empty: " + dataUri);
                    continue;
                }
                Log.i(TAG, "URI 바이트 읽기 성공: " + bytes.length + " bytes (mime=" + mime + ")");

                // === 항상 JPEG로 강제 ===
                // 카톡이 알려준 mime이 "image/" (subtype 없음)이거나 PNG/WebP 등으로 와서
                // mime과 실제 데이터가 어긋나 Claude가 거부한 사례가 확인됨.
                // 그래서 무조건 디코드 후 JPEG 재인코딩 → 데이터 형식과 mime("image/jpeg")이
                // 항상 일치하게 만든다. 디코드 실패하면 이미지 drop (raw 안 보냄).
                Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                if (bmp == null) {
                    Log.w(TAG, "BitmapFactory.decodeByteArray null — 이미지 drop (mime="
                            + mime + ", first bytes=" + magicHex(bytes) + ")");
                    continue;
                }
                String b64 = bitmapToJpegBase64(bmp);
                int w = bmp.getWidth(), h = bmp.getHeight();
                bmp.recycle();
                if (b64 == null || b64.isEmpty()) {
                    Log.w(TAG, "JPEG 재인코딩 실패 — 이미지 drop");
                    continue;
                }
                // 산출 base64 의 첫/끝 마법수 확인 (FF D8 FF == JPEG, 89 50 4E 47 == PNG)
                Log.i(TAG, String.format(
                        "JPEG OK: %dx%d, in=%d bytes (mime=%s magic=%s) → out b64=%d chars (b64 head=%s)",
                        w, h, bytes.length, mime, magicHex(bytes), b64.length(),
                        b64.substring(0, Math.min(8, b64.length()))));
                return b64;
            }
        } catch (Throwable t) {
            Log.e(TAG, "MessagingStyle 추출 실패: " + t.getMessage());
        }
        return null;
    }

    /**
     * 알림에 첨부된 content:// URI 의 바이트를 읽는다.
     * NotificationListenerService 가 받는 알림의 URI는 임시 grantUriPermission
     * 이 부여돼 있어 ContentResolver 로 직접 열 수 있다.
     */
    private byte[] readUriBytes(Uri uri) {
        InputStream is = null;
        try {
            is = getContentResolver().openInputStream(uri);
            if (is == null) {
                Log.w(TAG, "openInputStream null: " + uri);
                return null;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            int hardCap = 15 * 1024 * 1024;  // 15MB 안전상한 (Python측 10MB보다 약간 여유)
            while ((n = is.read(buf)) != -1) {
                baos.write(buf, 0, n);
                total += n;
                if (total > hardCap) {
                    Log.w(TAG, "URI 이미지 크기 초과(>15MB), 중단: " + uri);
                    return null;
                }
            }
            return baos.toByteArray();
        } catch (SecurityException e) {
            Log.e(TAG, "URI 권한 없음 (grantUriPermission 미적용?): "
                    + uri + " — " + e.getMessage());
            return null;
        } catch (Throwable t) {
            Log.e(TAG, "URI 읽기 실패 " + uri + ": " + t.getMessage());
            return null;
        } finally {
            if (is != null) {
                try { is.close(); } catch (IOException ignored) {}
            }
        }
    }

    /** 첫 4바이트를 hex 문자열로 — 이미지 magic number 진단용. */
    private String magicHex(byte[] bytes) {
        if (bytes == null || bytes.length < 4) return "(short)";
        return String.format("%02x %02x %02x %02x",
                bytes[0] & 0xFF, bytes[1] & 0xFF,
                bytes[2] & 0xFF, bytes[3] & 0xFF);
    }

    /** Bitmap → JPEG → base64 (NO_WRAP) */
    private String bitmapToJpegBase64(Bitmap bmp) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        if (!bmp.compress(Bitmap.CompressFormat.JPEG, IMAGE_JPEG_QUALITY, baos)) {
            Log.w(TAG, "JPEG 압축 실패");
            return null;
        }
        byte[] bytes = baos.toByteArray();
        if (bytes.length == 0) return null;
        return Base64.encodeToString(bytes, Base64.NO_WRAP);
    }

    /**
     * 진단용 — 알림 extras에 들어있는 모든 키와 값을 logcat에 dump.
     * EXTRA_PICTURE가 비어있을 때 카톡이 어떤 키로 사진 데이터를 싣는지 확인하기 위함.
     */
    private void dumpNotificationExtras(Notification notification) {
        try {
            Bundle extras = notification.extras;
            Log.w(TAG, "=== EXTRAS DUMP (사진 알림에 EXTRA_PICTURE 없음) ===");
            for (String key : extras.keySet()) {
                Object value = extras.get(key);
                String valueDesc;
                if (value == null) {
                    valueDesc = "null";
                } else if (value instanceof Bitmap) {
                    Bitmap b = (Bitmap) value;
                    valueDesc = "Bitmap(" + b.getWidth() + "x" + b.getHeight() + ")";
                } else if (value instanceof CharSequence) {
                    String s = value.toString();
                    valueDesc = "CharSequence[" + s.length() + "]: "
                            + s.substring(0, Math.min(80, s.length()));
                } else if (value instanceof android.graphics.drawable.Icon) {
                    valueDesc = "Icon(" + value + ")";
                } else if (value.getClass().isArray()) {
                    valueDesc = value.getClass().getSimpleName()
                            + "[len=" + java.lang.reflect.Array.getLength(value) + "]";
                } else {
                    String s = value.toString();
                    valueDesc = value.getClass().getSimpleName() + ": "
                            + s.substring(0, Math.min(80, s.length()));
                }
                Log.w(TAG, "  " + key + " = " + valueDesc);
            }
            // bigContentView / contentView 도 확인 — RemoteViews 안에 비트맵이 박혀 있을 수 있음
            Log.w(TAG, "  notification.bigContentView=" + notification.bigContentView);
            Log.w(TAG, "  notification.contentView=" + notification.contentView);
            Log.w(TAG, "  notification.actions count=" +
                    (notification.actions == null ? 0 : notification.actions.length));
            Log.w(TAG, "=== EXTRAS DUMP END ===");
        } catch (Throwable t) {
            Log.e(TAG, "dumpNotificationExtras 실패: " + t.getMessage());
        }
    }

    /**
     * dedup용 가벼운 시그니처 — 길이 + 머리/꼬리 일부만으로 식별.
     * 카카오톡이 같은 알림을 재게시할 때 base64 문자열은 거의 동일하므로,
     * 전체 해시 없이도 충분히 구분 가능.
     */
    private String imageSignature(String b64) {
        int n = b64.length();
        if (n == 0) return "0";
        return n + ":" + b64.charAt(0)
                + b64.charAt(Math.min(8, n - 1))
                + ":" + b64.charAt(n - 1);
    }

    /**
     * "사진을 보냈습니다" / "이모티콘" 류 placeholder 텍스트인지.
     * 같은 버킷에 의미 있는 텍스트가 들어오면 placeholder는 덮어써진다.
     */
    private boolean isImagePlaceholder(String message) {
        if (message == null) return false;
        String trimmed = message.trim();
        return trimmed.equals("사진을 보냈습니다")
                || trimmed.equals("이모티콘")
                || trimmed.equals("(이모티콘)")
                || trimmed.startsWith("사진 ")          // "사진 5장을 보냈습니다"
                || trimmed.startsWith("이미지를 ")
                // 영어 placeholder (시스템 언어가 영어이거나 카톡이 영어로 채우는 경우)
                || trimmed.equalsIgnoreCase("Photo")
                || trimmed.equalsIgnoreCase("Photos")
                || trimmed.equalsIgnoreCase("Image")
                || trimmed.equalsIgnoreCase("Sticker")
                || trimmed.matches("(?i)\\d+ photos?")  // "3 photos"
                ;
    }

    /**
     * 알림에서 답장 가능한 Action을 찾는다.
     * 카카오톡 알림에는 "답장" Action이 RemoteInput과 함께 포함되어 있다.
     */
    private Notification.Action findReplyAction(Notification notification) {
        if (notification.actions == null) {
            return null;
        }
        for (Notification.Action action : notification.actions) {
            if (action.getRemoteInputs() != null && action.getRemoteInputs().length > 0) {
                return action;
            }
        }
        return null;
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        // 필요 시 구현
    }
}
