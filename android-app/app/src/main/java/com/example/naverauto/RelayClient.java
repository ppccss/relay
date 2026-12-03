package com.example.naverauto;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.util.List;
import java.util.UUID;

/**
 * 중계 서버 HTTP 클라이언트 — 외부 라이브러리 없이 HttpURLConnection 만 사용.
 *
 * 반드시 백그라운드 스레드에서 호출하세요(안드로이드 메인 스레드에서 네트워크 금지).
 *
 * 사용:
 *   RelayClient c = new RelayClient(baseUrl, apiKey);
 *   JSONObject task = c.nextTask(20, "SM-G991N");   // 없으면 null
 *   c.postResult(task.getString("id"), resultBody, screenshotFiles);
 */
public class RelayClient {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 45000;

    private final String baseUrl;
    private final String apiKey;

    public RelayClient(String baseUrl, String apiKey) {
        String b = baseUrl == null ? "" : baseUrl.trim();
        while (b.endsWith("/")) {
            b = b.substring(0, b.length() - 1);
        }
        this.baseUrl = b;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
    }

    public boolean isConfigured() {
        return baseUrl.startsWith("http") && !apiKey.isEmpty();
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    /** 서버 상태. 실패하면 IOException. */
    public JSONObject health() throws IOException {
        return request("GET", "/health", null, null);
    }

    /**
     * 대기 중인 작업 1건을 가져온다. 없으면 null(서버가 204).
     * waitSeconds 만큼 서버가 기다렸다가 응답하므로 그 시간만큼 스레드가 멈춘다.
     */
    public JSONObject nextTask(int waitSeconds, String device) throws IOException {
        StringBuilder path = new StringBuilder("/tasks/next?wait=").append(Math.max(0, waitSeconds));
        if (device != null && !device.isEmpty()) {
            path.append("&device=").append(URLEncoder.encode(device, "UTF-8"));
        }
        return request("GET", path.toString(), null, null);
    }

    /** 결과만 올리기(캡처 없음). */
    public JSONObject postResult(String taskId, JSONObject payload) throws IOException {
        return postResult(taskId, payload, null);
    }

    /**
     * 결과 + 캡처 업로드.
     * payload 예: {"status":"ok", "result":{...}} 또는 {"status":"error", "error":"..."}
     */
    public JSONObject postResult(String taskId, JSONObject payload, List<File> screenshots) throws IOException {
        String path = "/tasks/" + taskId + "/result";
        if (screenshots == null || screenshots.isEmpty()) {
            return request("POST", path, payload, "application/json; charset=utf-8");
        }

        String boundary = "----relay" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream buf = new ByteArrayOutputStream(256 * 1024);
        writeField(buf, boundary, "status", payload.optString("status", "ok"));
        writeField(buf, boundary, "result", payload.optJSONObject("result") != null
                ? payload.optJSONObject("result").toString()
                : new JSONObject().toString());
        if (payload.has("error")) {
            writeField(buf, boundary, "error", payload.optString("error", ""));
        }
        for (int i = 0; i < screenshots.size(); i++) {
            writeFilePart(buf, boundary, i == 0 ? "screenshot" : "screenshots", screenshots.get(i));
        }
        buf.write(("--" + boundary + "--\r\n").getBytes(UTF8));

        HttpResult r = raw("POST", path, buf.toByteArray(),
                "multipart/form-data; boundary=" + boundary);
        return parse(r);
    }

    /** 작업 취소 요청. */
    public JSONObject cancel(String taskId) throws IOException {
        return request("POST", "/tasks/" + taskId + "/cancel", new JSONObject(), "application/json; charset=utf-8");
    }

    /** 캡처 바이트 받기(테스트용). */
    public byte[] screenshotBytes(String taskId, int index) throws IOException {
        HttpResult r = raw("GET", "/tasks/" + taskId + "/screenshot?index=" + index, null, null);
        if (r.status >= 400) {
            throw new IOException("HTTP " + r.status + ": " + detail(r));
        }
        return r.body;
    }

    // ------------------------------------------------------------------ 내부
    private JSONObject request(String method, String path, JSONObject body, String contentType)
            throws IOException {
        byte[] data = body == null ? null : body.toString().getBytes(UTF8);
        HttpResult r = raw(method, path, data, contentType);
        return parse(r);
    }

    private JSONObject parse(HttpResult r) throws IOException {
        if (r.status == 204 || r.body.length == 0) {
            return null;
        }
        if (r.status >= 400) {
            throw new IOException("HTTP " + r.status + ": " + detail(r));
        }
        try {
            return new JSONObject(new String(r.body, UTF8));
        } catch (Exception e) {
            throw new IOException("응답을 JSON 으로 읽을 수 없습니다: " + e.getMessage());
        }
    }

    private String detail(HttpResult r) {
        String text = new String(r.body, UTF8);
        try {
            JSONObject o = new JSONObject(text);
            return o.optString("detail", text);
        } catch (Exception e) {
            return text;
        }
    }

    private HttpResult raw(String method, String path, byte[] body, String contentType) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(baseUrl + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("X-API-Key", apiKey);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "naverauto-relay/1.0 (Android)");
            if (body != null) {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(body.length);
                conn.setRequestProperty("Content-Type", contentType);
                OutputStream os = conn.getOutputStream();
                try {
                    os.write(body);
                    os.flush();
                } finally {
                    os.close();
                }
            }
            int status = conn.getResponseCode();
            InputStream is = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] data = readAll(is);
            return new HttpResult(status, data);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static byte[] readAll(InputStream is) throws IOException {
        if (is == null) {
            return new byte[0];
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] tmp = new byte[8192];
            int n;
            while ((n = is.read(tmp)) > 0) {
                out.write(tmp, 0, n);
            }
            return out.toByteArray();
        } finally {
            is.close();
        }
    }

    private static void writeField(ByteArrayOutputStream out, String boundary, String name, String value)
            throws IOException {
        out.write(("--" + boundary + "\r\n").getBytes(UTF8));
        out.write(("Content-Disposition: form-data; name=\"" + name + "\"\r\n").getBytes(UTF8));
        out.write("Content-Type: text/plain; charset=utf-8\r\n\r\n".getBytes(UTF8));
        out.write((value == null ? "" : value).getBytes(UTF8));
        out.write("\r\n".getBytes(UTF8));
    }

    private static void writeFilePart(ByteArrayOutputStream out, String boundary, String name, File file)
            throws IOException {
        String filename = file.getName();
        String lower = filename.toLowerCase();
        String mime = (lower.endsWith(".jpg") || lower.endsWith(".jpeg"))
                ? "image/jpeg" : "image/png";
        out.write(("--" + boundary + "\r\n").getBytes(UTF8));
        out.write(("Content-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename + "\"\r\n")
                .getBytes(UTF8));
        out.write(("Content-Type: " + mime + "\r\n\r\n").getBytes(UTF8));
        FileInputStream in = new FileInputStream(file);
        try {
            byte[] tmp = new byte[8192];
            int n;
            while ((n = in.read(tmp)) > 0) {
                out.write(tmp, 0, n);
            }
        } finally {
            in.close();
        }
        out.write("\r\n".getBytes(UTF8));
    }

    private static final class HttpResult {
        final int status;
        final byte[] body;

        HttpResult(int status, byte[] body) {
            this.status = status;
            this.body = body;
        }
    }
}
