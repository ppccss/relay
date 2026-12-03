package com.example.naverauto;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 서버에서 받은 작업(JSON)을 앱의 AutoService(접근성)로 실행한다.
 *
 * 지원 action (서버 type 과 같은 이름)
 *   open_url        {"action":"open_url","url":"https://m.naver.com"}
 *   open_naver      네이버 모바일 홈 열기
 *   launch_package  {"package":"com.nhn.android.search"}
 *   click_text      {"text":"구독","exact":false,"index":0,"timeout_s":20}
 *   input_text      {"text":"안녕","hint":"검색","timeout_s":10}   (set_text 도 같은 동작)
 *   scroll          {"direction":"down","times":3}
 *   wait            {"min_ms":800,"max_ms":1600}
 *   back / home
 *   screenshot      현재 화면 캡처 1장
 *   dump            화면에 보이는 글자 목록(JSON) — 캡처 대신 가볍게 확인할 때
 *   payload         아무 것도 하지 않음(응답 확인용)
 *
 * batch 작업은 payload.steps 배열을 순서대로 실행한다.
 */
public class RelayTaskRunner {

    private static final String ACCESSIBILITY_OFF =
            "접근성 서비스가 꺼져 있어요. 설정 > 접근성 > 설치된 앱 > 네이버자동 에서 켜 주세요.";

    private final Random random = new Random();
    private final List<File> screenshots = new ArrayList<File>();

    /** 이번 작업에서 찍은 캡처 파일들. */
    public List<File> getScreenshots() {
        return screenshots;
    }

    /** 작업 1건 수행. 결과 JSON 반환(ok, message, steps, duration_ms ...). */
    public JSONObject run(JSONObject task) {
        long started = System.currentTimeMillis();
        JSONObject result = new JSONObject();
        JSONArray stepResults = new JSONArray();
        boolean ok = true;
        String message = "";

        AutoService service = AutoService.instance;
        if (service == null) {
            try {
                result.put("ok", false);
                result.put("message", ACCESSIBILITY_OFF);
                result.put("duration_ms", 0);
            } catch (Exception ignored) {
            }
            return result;
        }

        JSONArray steps = buildSteps(task);
        boolean continueOnError = task.optJSONObject("payload") != null
                && task.optJSONObject("payload").optBoolean("continue_on_error", false);

        for (int i = 0; i < steps.length(); i++) {
            JSONObject step = steps.optJSONObject(i);
            if (step == null) {
                continue;
            }
            JSONObject r = runStep(service, step);
            try {
                r.put("i", i);
            } catch (Exception ignored) {
            }
            stepResults.put(r);
            if (!r.optBoolean("ok", false)) {
                ok = false;
                message = r.optString("message", "");
                if (!continueOnError) {
                    break;
                }
            }
        }

        try {
            result.put("ok", ok);
            result.put("message", message);
            result.put("steps", stepResults);
            result.put("duration_ms", System.currentTimeMillis() - started);
            result.put("screenshot_count", screenshots.size());
            result.put("note", task.optString("note", ""));
            result.put("sdk", android.os.Build.VERSION.SDK_INT);
            result.put("device", android.os.Build.MODEL == null ? "android" : android.os.Build.MODEL);
        } catch (Exception ignored) {
        }
        return result;
    }

    // ------------------------------------------------------------------ 단계 구성
    private JSONArray buildSteps(JSONObject task) {
        JSONArray out = new JSONArray();
        String type = task.optString("type", "");
        Object rawPayload = task.opt("payload");
        JSONObject payload = rawPayload instanceof JSONObject ? (JSONObject) rawPayload : null;

        if ("batch".equals(type)) {
            JSONArray given = null;
            if (rawPayload instanceof JSONArray) {
                given = (JSONArray) rawPayload;
            } else if (payload != null) {
                given = payload.optJSONArray("steps");
            }
            if (given != null) {
                for (int i = 0; i < given.length(); i++) {
                    JSONObject s = given.optJSONObject(i);
                    if (s != null) {
                        out.put(s);
                    }
                }
            }
            return out;
        }

        JSONObject single = new JSONObject();
        try {
            single.put("action", type);
            if (payload != null) {
                java.util.Iterator<String> it = payload.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    single.put(k, payload.opt(k));
                }
            }
        } catch (Exception ignored) {
        }
        out.put(single);
        return out;
    }

    // ------------------------------------------------------------------ 단계 실행
    private JSONObject runStep(AutoService service, JSONObject step) {
        long started = System.currentTimeMillis();
        String action = step.optString("action", "");
        JSONObject r = new JSONObject();
        boolean ok = true;
        String message = "";

        try {
            if ("open_url".equals(action)) {
                String url = step.optString("url", "");
                if (url.isEmpty()) {
                    ok = false;
                    message = "url 이 비어 있습니다.";
                } else {
                    service.relayOpenUrl(url);
                    pause(step, 1500, 2800);
                }
            } else if ("open_naver".equals(action)) {
                service.relayOpenUrl("https://m.naver.com");
                pause(step, 1500, 2800);
            } else if ("launch_package".equals(action)) {
                String pkg = step.optString("package", "");
                ok = service.relayLaunchPackage(pkg);
                if (!ok) {
                    message = "앱을 찾을 수 없습니다: " + pkg;
                } else {
                    pause(step, 1500, 2800);
                }
            } else if ("click_text".equals(action)) {
                String text = step.optString("text", "");
                boolean exact = step.optBoolean("exact", false);
                int index = step.optInt("index", 0);
                int timeoutMs = step.optInt("timeout_s", 20) * 1000;
                ok = service.relayClickText(text, exact, index, timeoutMs);
                if (!ok) {
                    message = "화면에서 '" + text + "' 를 찾지 못했습니다.";
                } else {
                    pause(step, 800, 1800);
                }
            } else if ("input_text".equals(action) || "set_text".equals(action)) {
                String text = step.optString("text", "");
                String hint = step.optString("hint", null);
                int timeoutMs = step.optInt("timeout_s", 10) * 1000;
                ok = service.relaySetText(text, hint, timeoutMs);
                if (!ok) {
                    message = "입력창을 찾지 못했습니다.";
                } else {
                    pause(step, 400, 900);
                }
            } else if ("scroll".equals(action)) {
                String direction = step.optString("direction", "down");
                int times = Math.max(1, Math.min(step.optInt("times", 1), 20));
                for (int i = 0; i < times; i++) {
                    service.relayScroll(direction);
                    pause(step, 600, 1400);
                }
            } else if ("wait".equals(action) || "sleep".equals(action)) {
                pause(step, 800, 1600);
            } else if ("back".equals(action)) {
                service.relayBack();
                pause(step, 600, 1200);
            } else if ("home".equals(action)) {
                service.relayHome();
                pause(step, 600, 1200);
            } else if ("screenshot".equals(action)) {
                File file = service.relayCaptureBlocking(20000);
                if (file == null) {
                    ok = false;
                    message = android.os.Build.VERSION.SDK_INT >= 30
                            ? "캡처에 실패했습니다(접근성의 '화면 캡처' 허용 여부 확인)."
                            : "캡처에 실패했습니다. 앱에서 「화면 캡처 권한 허용」을 눌러 주세요.";
                } else {
                    screenshots.add(file);
                }
            } else if ("dump".equals(action)) {
                JSONArray texts = service.relayDumpTexts();
                r.put("texts", texts);
            } else {
                // payload / noop / 모르는 action — 아무 것도 하지 않음
                message = "";
            }
        } catch (Exception e) {
            ok = false;
            message = e.getClass().getSimpleName() + ": " + e.getMessage();
        }

        try {
            r.put("action", action);
            r.put("ok", ok);
            r.put("message", message);
            r.put("ms", System.currentTimeMillis() - started);
        } catch (Exception ignored) {
        }
        return r;
    }

    /** min_ms ~ max_ms 사이에서 랜덤 대기. 사람이 누르는 것처럼 보이게. */
    private void pause(JSONObject step, int defMin, int defMax) {
        int min = step.optInt("min_ms", defMin);
        int max = step.optInt("max_ms", defMax);
        if (max < min) {
            max = min;
        }
        int ms = min + (max > min ? random.nextInt(max - min + 1) : 0);
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
