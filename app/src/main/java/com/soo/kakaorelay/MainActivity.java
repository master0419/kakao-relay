package com.soo.kakaorelay;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * KakaoRelay 메인 화면.
 * - 알림 접근 권한 활성화 안내
 * - API 서버 연결 상태 확인
 * - API URL 설정
 */
public class MainActivity extends Activity {

    private TextView statusText;
    private EditText apiUrlInput;
    private Button permissionBtn;
    private Button testBtn;
    private Button saveBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        statusText = findViewById(R.id.status_text);
        apiUrlInput = findViewById(R.id.api_url_input);
        permissionBtn = findViewById(R.id.permission_btn);
        testBtn = findViewById(R.id.test_btn);
        saveBtn = findViewById(R.id.save_btn);

        // 현재 API URL 표시
        apiUrlInput.setText(RelayConfig.getApiUrl(this));

        // 알림 접근 권한 설정 버튼
        permissionBtn.setOnClickListener(v -> {
            Intent intent = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
            startActivity(intent);
        });

        // API 연결 테스트 버튼
        testBtn.setOnClickListener(v -> testApiConnection());

        // API URL 저장 버튼
        saveBtn.setOnClickListener(v -> {
            String url = apiUrlInput.getText().toString().trim();
            if (!url.isEmpty()) {
                RelayConfig.setApiUrl(this, url);
                Toast.makeText(this, "저장 완료", Toast.LENGTH_SHORT).show();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePermissionStatus();
    }

    private void updatePermissionStatus() {
        boolean enabled = isNotificationListenerEnabled();
        if (enabled) {
            statusText.setText("상태: 알림 권한 활성화됨 ✓");
            permissionBtn.setText("알림 권한 설정 (활성화됨)");
        } else {
            statusText.setText("상태: 알림 권한 필요");
            permissionBtn.setText("알림 접근 권한 활성화");
        }
    }

    private boolean isNotificationListenerEnabled() {
        ComponentName cn = new ComponentName(this, KakaoNotificationListener.class);
        String flat = Settings.Secure.getString(getContentResolver(),
                "enabled_notification_listeners");
        return flat != null && flat.contains(cn.flattenToString());
    }

    private void testApiConnection() {
        String url = apiUrlInput.getText().toString().trim();
        statusText.setText("API 연결 테스트 중...");

        OkHttpClient client = new OkHttpClient();
        Request request = new Request.Builder()
                .url(url + "/health")
                .get()
                .build();

        client.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                runOnUiThread(() ->
                        statusText.setText("API 연결 실패: " + e.getMessage()));
            }

            @Override
            public void onResponse(Call call, Response response) {
                final String msg = response.isSuccessful()
                        ? "API 연결 성공 ✓"
                        : "API 응답 오류: " + response.code();
                response.close();
                runOnUiThread(() -> statusText.setText(msg));
            }
        });
    }
}
