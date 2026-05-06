package com.soo.kakaorelay;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * KakaoRelay 설정 관리.
 * API 서버 주소를 SharedPreferences에 저장/관리.
 */
public class RelayConfig {

    private static final String PREFS_NAME = "kakao_relay_prefs";
    private static final String KEY_API_URL = "api_url";

    // 에뮬레이터에서 호스트 머신 접근 주소
    // 10.0.2.2는 Android 에뮬레이터에서 호스트를 가리키는 특수 IP
    private static final String DEFAULT_API_URL = "http://10.0.2.2:8080";

    public static String getApiUrl(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return prefs.getString(KEY_API_URL, DEFAULT_API_URL);
    }

    public static void setApiUrl(Context context, String url) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().putString(KEY_API_URL, url).apply();
    }
}
