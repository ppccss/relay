package com.example.naverauto;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

/** 서버 주소·API 키·기기 이름을 앱 안에 저장한다. */
public class RelayPrefs {

    private static final String FILE = "relay_prefs";
    private static final String K_BASE_URL = "base_url";
    private static final String K_API_KEY = "api_key";
    private static final String K_DEVICE = "device";
    private static final String K_AUTO_START = "auto_start";

    private final SharedPreferences sp;

    public RelayPrefs(Context context) {
        this.sp = context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public String getBaseUrl() {
        return sp.getString(K_BASE_URL, RelayConfig.DEFAULT_BASE_URL);
    }

    public void setBaseUrl(String value) {
        sp.edit().putString(K_BASE_URL, value == null ? "" : value.trim()).apply();
    }

    /** 저장된 주소가 없으면 권장 주소를 돌려준다(설정 화면에서 비워 두었을 때). */
    public String getEffectiveBaseUrl() {
        String saved = getBaseUrl();
        return saved == null || saved.trim().isEmpty() ? RelayConfig.SUGGESTED_BASE_URL : saved.trim();
    }

    public String getApiKey() {
        return sp.getString(K_API_KEY, RelayConfig.DEFAULT_API_KEY);
    }

    public void setApiKey(String value) {
        sp.edit().putString(K_API_KEY, value == null ? "" : value.trim()).apply();
    }

    public String getDeviceName() {
        return sp.getString(K_DEVICE, Build.MODEL == null ? "android" : Build.MODEL);
    }

    public void setDeviceName(String value) {
        sp.edit().putString(K_DEVICE, value == null ? "" : value.trim()).apply();
    }

    public boolean isAutoStart() {
        return sp.getBoolean(K_AUTO_START, false);
    }

    public void setAutoStart(boolean value) {
        sp.edit().putBoolean(K_AUTO_START, value).apply();
    }

    public boolean isConfigured() {
        return !getApiKey().isEmpty() && getEffectiveBaseUrl().startsWith("http");
    }
}
