package com.example.naverauto;

/**
 * 중계 서버 기본 설정.
 *
 * ⚠️ API 키는 이 파일(공개 저장소에 올라가는 코드)에 절대 넣지 않습니다.
 *    앱을 설치한 뒤 「중계 설정」 화면에서 직접 입력해 주세요.
 */
public final class RelayConfig {

    /** 서버 주소 기본값 — 비워 두면 「중계 설정」 화면의 안내 문구(SUGGESTED_BASE_URL)를 씁니다. */
    public static final String DEFAULT_BASE_URL = "";

    /** 화면 힌트로만 보여 주는 권장 주소. API 키가 아니므로 공개되어도 됩니다. */
    public static final String SUGGESTED_BASE_URL = "https://naver-auto-relay.onrender.com";

    /** 앱에 미리 넣어 두고 싶을 때만. 비워 두고 설정 화면에서 입력하는 편이 안전합니다. */
    public static final String DEFAULT_API_KEY = "";

    /** 서버에 "할 일 있나요?" 물어보는 간격(작업이 없을 때). */
    public static final int POLL_INTERVAL_MS = 2000;

    /** 서버가 작업을 들고 기다려 주는 시간(롱폴링). 짧으면 배터리·트래픽이 늘어납니다. */
    public static final int LONG_POLL_SECONDS = 20;

    public static final String NOTIFICATION_CHANNEL_ID = "relay_poller";
    public static final int NOTIFICATION_ID = 7301;

    private RelayConfig() {
    }
}
