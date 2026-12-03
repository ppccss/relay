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
 *                   text 뿐 아니라 contentDescription(아이콘 버튼) 도 찾아 클릭한다.
 *                   {"desc":"좋아요"} 처럼 desc 만 줄 수도 있다.
 *   input_text      {"text":"안녕","hint":"검색","timeout_s":10,"paste":false}
 *                   (set_text 도 같은 동작) — SET_TEXT 가 안 먹는 웹폼은 자동으로 붙여넣기로 재시도,
 *                   "paste":true 면 처음부터 클립보드 붙여넣기
 *   paste_text      {"text":"안녕","hint":"댓글"}  클립보드 + ACTION_PASTE 로만 입력
 *   focus_text      {"hint":"댓글"}  입력창에 포커스만
 *   tap             {"x":540,"y":960}   픽셀 좌표 누르기 ("normalized":true 면 0~1000 좌표)
 *                   "duration_ms" 를 주면 길게 누르기
 *   swipe           {"x1":540,"y1":1500,"x2":540,"y2":500,"duration":350}  좌표 스와이프
 *   scroll          {"direction":"down","times":3}
 *   wait            {"min_ms":800,"max_ms":1600}
 *   back / home
 *   screenshot      현재 화면 캡처 1장 ("save_gallery":true 면 폰 갤러리에도 저장)
 *   save_screenshot screenshot + 갤러리 저장을 한 번에
 *   clear_gallery   Pictures/NaverAuto 안의 이전 캡처 삭제
 *   dump            화면에 보이는 글자·contentDescription 목록(JSON) — 캡처 대신 가볍게 확인할 때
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
            int[] size = service.screenSize();
            result.put("screen", size[0] + "x" + size[1]);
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
                String desc = step.optString("desc", "");
                boolean exact = step.optBoolean("exact", false);
                int index = step.optInt("index", 0);
                int timeoutMs = step.optInt("timeout_s", 20) * 1000;
                if (!desc.isEmpty() && text.isEmpty()) {
                    // 아이콘 버튼 — contentDescription 만 있는 경우
                    ok = service.relayClickDesc(desc, exact, index, timeoutMs);
                    if (!ok) {
                        message = "화면에서 설명(desc) '" + desc + "' 을 찾지 못했습니다.";
                    }
                } else if (text.isEmpty()) {
                    ok = false;
                    message = "text 또는 desc 가 필요합니다.";
                } else {
                    // relayClickText 는 text 와 contentDescription 을 모두 검색한다.
                    ok = service.relayClickText(text, exact, index, timeoutMs);
                    if (!ok) {
                        message = "화면에서 '" + text + "' (글자 또는 설명) 를 찾지 못했습니다.";
                    }
                }
                if (ok) {
                    pause(step, 800, 1800);
                }
            } else if ("tap".equals(action) || "click_xy".equals(action)) {
                ok = runTap(service, step, r);
                if (!ok) {
                    message = r.optString("message", "터치하지 못했습니다.");
                } else {
                    pause(step, 500, 1200);
                }
            } else if ("swipe".equals(action) || "drag".equals(action)) {
                ok = runSwipe(service, step, r);
                if (!ok) {
                    message = r.optString("message", "스와이프하지 못했습니다.");
                } else {
                    pause(step, 600, 1300);
                }
            } else if ("input_text".equals(action) || "set_text".equals(action)) {
                String text = step.optString("text", "");
                String hint = step.optString("hint", null);
                int timeoutMs = step.optInt("timeout_s", 10) * 1000;
                String mode = step.optString("input_mode", "");
                if (mode.isEmpty()) {
                    mode = step.optBoolean("paste", false) ? "paste" : "auto";
                }
                ok = service.relayInputText(text, hint, mode, timeoutMs);
                if (!ok) {
                    message = "입력창을 찾지 못했거나 글자를 넣지 못했습니다.";
                } else {
                    r.put("input_mode", mode);
                    pause(step, 400, 900);
                }
            } else if ("paste_text".equals(action)) {
                String text = step.optString("text", "");
                String hint = step.optString("hint", null);
                int timeoutMs = step.optInt("timeout_s", 10) * 1000;
                // 힌트가 맞는 칸이 없으면 포커스된 칸에 붙여넣기(paste_only)
                ok = service.relayPasteText(text, hint, timeoutMs);
                if (!ok) {
                    message = "붙여넣기할 입력창을 찾지 못했습니다.";
                } else {
                    pause(step, 400, 900);
                }
            } else if ("focus_text".equals(action) || "focus".equals(action)) {
                String hint = step.optString("hint", null);
                int timeoutMs = step.optInt("timeout_s", 8) * 1000;
                ok = service.relayFocusEditable(hint, timeoutMs);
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
            } else if ("screenshot".equals(action) || "save_screenshot".equals(action)) {
                File file = service.relayCaptureBlocking(20000);
                if (file == null) {
                    ok = false;
                    message = android.os.Build.VERSION.SDK_INT >= 30
                            ? "캡처에 실패했습니다(접근성의 '화면 캡처' 허용 여부 확인)."
                            : "캡처에 실패했습니다. 앱에서 「화면 캡처 권한 허용」을 눌러 주세요.";
                } else {
                    screenshots.add(file);
                    r.put("screenshot_file", file.getName());
                    boolean toGallery = "save_screenshot".equals(action)
                            || step.optBoolean("save_gallery", false)
                            || step.optBoolean("save_to_gallery", false)
                            || step.optBoolean("gallery", false);
                    if (toGallery) {
                        RelayGallery.Result saved = RelayGallery.save(service, file);
                        r.put("saved_gallery", saved.error == null);
                        if (saved.error == null) {
                            r.put("saved_gallery_path", saved.path);
                            r.put("saved_gallery_uri", saved.uri);
                        } else {
                            r.put("saved_gallery_error", saved.error);
                            ok = false;
                            message = "갤러리 저장 실패: " + saved.error;
                        }
                    }
                }
            } else if ("clear_gallery".equals(action)) {
                RelayGallery.ClearResult cleared = RelayGallery.clear(service);
                r.put("removed", cleared.removed);
                if (cleared.error != null) {
                    ok = false;
                    message = cleared.error;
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

    // ------------------------------------------------------------------ tap / swipe
    /** 텍스트가 없는 아이콘(좋아요·구독·댓글·첨부 등)을 좌표로 누른다. */
    private boolean runTap(AutoService service, JSONObject step, JSONObject r) {
        try {
            int[] size = service.screenSize();
            int width = Math.max(1, size[0]);
            int height = Math.max(1, size[1]);

            double rawX = step.optDouble("x", Double.NaN);
            double rawY = step.optDouble("y", Double.NaN);
            if (Double.isNaN(rawX) || Double.isNaN(rawY)) {
                r.put("message", "x, y 좌표가 필요합니다.");
                return false;
            }

            String unit = step.optString("unit", "");
            boolean normalized = step.optBoolean("normalized", false)
                    || step.optBoolean("ratio", false)
                    || step.optBoolean("percent", false)
                    || "normalized".equalsIgnoreCase(unit)
                    || "0-1000".equalsIgnoreCase(unit)
                    || "0~1000".equalsIgnoreCase(unit)
                    || "permille".equalsIgnoreCase(unit);

            float x = (float) rawX;
            float y = (float) rawY;
            if (normalized) {
                x = (float) (rawX / 1000.0 * width);
                y = (float) (rawY / 1000.0 * height);
            }
            if (x < 0 || y < 0 || x > width || y > height) {
                r.put("message", "좌표가 화면 밖입니다: " + Math.round(x) + "," + Math.round(y)
                        + " (화면 " + width + "x" + height + ")");
                return false;
            }

            long duration = step.optLong("duration_ms",
                    step.optLong("press_ms", step.optLong("duration", 60)));
            duration = Math.max(30, Math.min(duration, 5000));

            boolean ok = service.relayTap(x, y, duration);
            r.put("tapped", Math.round(x) + "," + Math.round(y));
            r.put("normalized", normalized);
            r.put("duration_ms", duration);
            r.put("screen", width + "x" + height);
            if (!ok) {
                r.put("message", "터치를 보내지 못했습니다(접근성 서비스가 켜져 있는지 확인).");
            }
            return ok;
        } catch (Exception e) {
            try {
                r.put("message", "터치 오류: " + e.getMessage());
            } catch (Exception ignored) {
            }
            return false;
        }
    }

    /** 좌표 스와이프(드래그·풀다운 새로고침·카루셀 넘기기 등). */
    private boolean runSwipe(AutoService service, JSONObject step, JSONObject r) {
        try {
            int[] size = service.screenSize();
            int width = Math.max(1, size[0]);
            int height = Math.max(1, size[1]);

            String unit = step.optString("unit", "");
            boolean normalized = step.optBoolean("normalized", false)
                    || step.optBoolean("ratio", false)
                    || step.optBoolean("percent", false)
                    || "normalized".equalsIgnoreCase(unit)
                    || "0-1000".equalsIgnoreCase(unit)
                    || "0~1000".equalsIgnoreCase(unit);

            float x1 = (float) step.optDouble("x1", Double.NaN);
            float y1 = (float) step.optDouble("y1", Double.NaN);
            float x2 = (float) step.optDouble("x2", Double.NaN);
            float y2 = (float) step.optDouble("y2", Double.NaN);
            if (Float.isNaN(x1) || Float.isNaN(y1) || Float.isNaN(x2) || Float.isNaN(y2)) {
                r.put("message", "x1, y1, x2, y2 좌표가 필요합니다.");
                return false;
            }
            if (normalized) {
                x1 = (float) (x1 / 1000.0 * width);
                x2 = (float) (x2 / 1000.0 * width);
                y1 = (float) (y1 / 1000.0 * height);
                y2 = (float) (y2 / 1000.0 * height);
            }
            long duration = step.optLong("duration_ms", step.optLong("duration", 350));
            duration = Math.max(80, Math.min(duration, 8000));

            boolean ok = service.relaySwipe(x1, y1, x2, y2, duration);
            r.put("swiped", Math.round(x1) + "," + Math.round(y1) + " -> "
                    + Math.round(x2) + "," + Math.round(y2));
            r.put("duration_ms", duration);
            if (!ok) {
                r.put("message", "스와이프를 보내지 못했습니다(접근성 서비스가 켜져 있는지 확인).");
            }
            return ok;
        } catch (Exception e) {
            try {
                r.put("message", "스와이프 오류: " + e.getMessage());
            } catch (Exception ignored) {
            }
            return false;
        }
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
