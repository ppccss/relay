package com.example.naverauto;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 접근성 서비스 — 중계 서버가 시키는 동작(열기·누르기·입력·스크롤·캡처)을 실제로 수행한다.
 *
 * 화면 캡처
 *   Android 11(API 30)+ : takeScreenshot()  (설정에서 「화면 캡처 권한 허용」을 누를 필요 없음)
 *   Android 8.0~10 (26~29): MediaProjection + VirtualDisplay + ImageReader (권한 허용 1회 필요)
 */
public class AutoService extends AccessibilityService {

    /** RelayTaskRunner 가 접근하는 인스턴스. */
    public static volatile AutoService instance;

    // ============================ 기본 수명주기 ============================
    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 중계는 스스로 화면을 읽어서 동작하므로 이벤트는 따로 쓰지 않는다.
    }

    @Override
    public void onInterrupt() {
        // 사용자가 접근성을 끄면 여기로 온다.
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    // ============================ 중계 기능 시작 ============================
    private final java.util.Random relayRandom = new java.util.Random();

    /** 캡처 결과를 돌려받기 위한 콜백. */
    public interface RelayCaptureCallback {
        void onCaptured(File file, String error);
    }

    private void relaySleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean relayMatch(CharSequence cs, String query, boolean exact) {
        if (cs == null || query == null || query.trim().isEmpty()) {
            return false;
        }
        String s = cs.toString().trim();
        String q = query.trim();
        return exact ? s.equalsIgnoreCase(q) : s.toLowerCase().contains(q.toLowerCase());
    }

    /** URL 을 기본 브라우저로 연다. */
    public void relayOpenUrl(String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "링크를 열 수 없습니다: " + url, Toast.LENGTH_SHORT).show();
        }
    }

    /** 설치된 앱을 패키지 이름으로 실행. */
    public boolean relayLaunchPackage(String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) {
            return false;
        }
        try {
            Intent intent = getPackageManager().getLaunchIntentForPackage(pkg.trim());
            if (intent == null) {
                return false;
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 화면에서 글자로 노드를 찾는다(정확/부분 일치). */
    public java.util.List<AccessibilityNodeInfo> relayFindNodes(String text, boolean exact) {
        java.util.List<AccessibilityNodeInfo> out = new java.util.ArrayList<AccessibilityNodeInfo>();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return out;
        }
        java.util.ArrayDeque<AccessibilityNodeInfo> queue = new java.util.ArrayDeque<AccessibilityNodeInfo>();
        queue.add(root);
        int guard = 0;
        while (!queue.isEmpty() && guard++ < 3000) {
            AccessibilityNodeInfo node = queue.poll();
            if (node == null) {
                continue;
            }
            if (node.isVisibleToUser()
                    && (relayMatch(node.getText(), text, exact)
                    || relayMatch(node.getContentDescription(), text, exact))) {
                out.add(node);
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    queue.add(child);
                }
            }
        }
        return out;
    }

    private boolean relayTryClickNode(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo cur = node;
        for (int depth = 0; cur != null && depth < 6; depth++) {
            if (cur.isClickable()) {
                try {
                    if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true;
                    }
                } catch (Exception ignored) {
                }
            }
            cur = cur.getParent();
        }
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (bounds.width() <= 0 || bounds.height() <= 0) {
            return false;
        }
        return relayTap(bounds.centerX(), bounds.centerY());
    }

    /**
     * 글자로 찾아서 누른다. timeoutMs 동안 0.4초 간격으로 재시도.
     * index: 같은 글자가 여러 개일 때 몇 번째(0부터).
     */
    public boolean relayClickText(String text, boolean exact, int index, int timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(1000, timeoutMs);
        do {
            java.util.List<AccessibilityNodeInfo> found = relayFindNodes(text, exact);
            if (found.size() > Math.max(0, index)) {
                if (relayTryClickNode(found.get(Math.max(0, index)))) {
                    return true;
                }
            }
            relaySleep(400);
        } while (System.currentTimeMillis() < deadline);
        return false;
    }

    /** 입력창을 찾는다(힌트 글자가 있으면 그 창을 우선). */
    public AccessibilityNodeInfo relayFindEditable(String hint) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return null;
        }
        AccessibilityNodeInfo fallback = null;
        java.util.ArrayDeque<AccessibilityNodeInfo> queue = new java.util.ArrayDeque<AccessibilityNodeInfo>();
        queue.add(root);
        int guard = 0;
        while (!queue.isEmpty() && guard++ < 3000) {
            AccessibilityNodeInfo node = queue.poll();
            if (node == null) {
                continue;
            }
            boolean editable = node.isEditable()
                    || (node.getClassName() != null && node.getClassName().toString().contains("EditText"));
            if (editable && node.isVisibleToUser()) {
                if (hint == null || hint.trim().isEmpty()) {
                    return node;
                }
                CharSequence hintChars = node.getHintText();
                String hintText = hintChars == null ? null : hintChars.toString();
                if (fallback == null) {
                    fallback = node;
                }
                if (relayMatch(hintText, hint, false)
                        || relayMatch(node.getText(), hint, false)
                        || relayMatch(node.getContentDescription(), hint, false)) {
                    return node;
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    queue.add(child);
                }
            }
        }
        return fallback;
    }

    /** 입력창에 글자를 넣는다(ACTION_SET_TEXT — 사람이 타이핑한 것과 같게 처리됨). */
    public boolean relaySetText(String text, String hint, int timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(1000, timeoutMs);
        do {
            AccessibilityNodeInfo node = relayFindEditable(hint);
            if (node != null) {
                try {
                    node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                    Bundle args = new Bundle();
                    args.putCharSequence(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                            text == null ? "" : text);
                    if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                        return true;
                    }
                } catch (Exception ignored) {
                }
            }
            relaySleep(400);
        } while (System.currentTimeMillis() < deadline);
        return false;
    }

    private AccessibilityNodeInfo relayFindScrollable(AccessibilityNodeInfo root) {
        if (root == null) {
            return null;
        }
        java.util.ArrayDeque<AccessibilityNodeInfo> queue = new java.util.ArrayDeque<AccessibilityNodeInfo>();
        queue.add(root);
        int guard = 0;
        while (!queue.isEmpty() && guard++ < 3000) {
            AccessibilityNodeInfo node = queue.poll();
            if (node == null) {
                continue;
            }
            if (node.isScrollable() && node.isVisibleToUser()) {
                return node;
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    queue.add(child);
                }
            }
        }
        return null;
    }

    /** 스크롤. direction: "down" 또는 "up". */
    public boolean relayScroll(String direction) {
        boolean forward = !"up".equalsIgnoreCase(direction);
        AccessibilityNodeInfo target = relayFindScrollable(getRootInActiveWindow());
        if (target != null) {
            try {
                int action = forward
                        ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
                if (target.performAction(action)) {
                    return true;
                }
            } catch (Exception ignored) {
            }
        }
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        float x = dm.widthPixels / 2f;
        float fromY = forward ? dm.heightPixels * 0.75f : dm.heightPixels * 0.30f;
        float toY = forward ? dm.heightPixels * 0.30f : dm.heightPixels * 0.75f;
        return relaySwipe(x, fromY, x, toY, 380);
    }

    /** 한 점 누르기. */
    public boolean relayTap(float x, float y) {
        try {
            Path path = new Path();
            path.moveTo(x, y);
            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(path, 0, 60);
            GestureDescription.Builder builder = new GestureDescription.Builder();
            builder.addStroke(stroke);
            return dispatchGesture(builder.build(), null, null);
        } catch (Exception e) {
            return false;
        }
    }

    /** 밀기(스와이프). */
    public boolean relaySwipe(float x1, float y1, float x2, float y2, long durationMs) {
        try {
            Path path = new Path();
            path.moveTo(x1, y1);
            path.lineTo(x2, y2);
            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(path, 0, Math.max(80, durationMs));
            GestureDescription.Builder builder = new GestureDescription.Builder();
            builder.addStroke(stroke);
            return dispatchGesture(builder.build(), null, null);
        } catch (Exception e) {
            return false;
        }
    }

    public boolean relayBack() {
        return performGlobalAction(GLOBAL_ACTION_BACK);
    }

    public boolean relayHome() {
        return performGlobalAction(GLOBAL_ACTION_HOME);
    }

    /**
     * 화면 캡처(비동기). 기기에 맞는 방법을 알아서 고른다.
     *   Android 11+  → takeScreenshot
     *   Android 8~10 → MediaProjection (「화면 캡처 권한 허용」을 한 번 눌러 두어야 함)
     */
    public void relayCapture(final RelayCaptureCallback callback) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            relayCaptureWithScreenshotApi(callback);
        } else {
            relayCaptureWithMediaProjection(callback);
        }
    }

    /** Android 11(API 30) 이상 — 접근성 takeScreenshot. */
    private void relayCaptureWithScreenshotApi(final RelayCaptureCallback callback) {
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult screenshotResult) {
                    HardwareBuffer buffer = screenshotResult.getHardwareBuffer();
                    try {
                        Bitmap wrapped = Bitmap.wrapHardwareBuffer(buffer, screenshotResult.getColorSpace());
                        Bitmap copy = wrapped == null
                                ? null
                                : wrapped.copy(Bitmap.Config.ARGB_8888, false);
                        if (copy == null) {
                            callback.onCaptured(null, "캡처 이미지를 만들 수 없습니다.");
                            return;
                        }
                        File dir = RelayProjection.captureDir(AutoService.this);
                        if (dir == null) {
                            callback.onCaptured(null, "캡처 저장 폴더를 만들 수 없습니다.");
                            return;
                        }
                        File file = new File(dir, "relay_" + System.currentTimeMillis() + ".png");
                        FileOutputStream out = new FileOutputStream(file);
                        try {
                            copy.compress(Bitmap.CompressFormat.PNG, 100, out);
                        } finally {
                            out.close();
                            copy.recycle();
                        }
                        callback.onCaptured(file, null);
                    } catch (Exception e) {
                        callback.onCaptured(null, "캡처 저장 실패: " + e.getMessage());
                    } finally {
                        try {
                            buffer.close();
                        } catch (Exception ignored) {
                        }
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    callback.onCaptured(null, "takeScreenshot 실패 코드=" + errorCode
                            + " (접근성 설정에서 '화면 캡처'가 켜져 있는지 확인)");
                }
            });
        } catch (Exception e) {
            callback.onCaptured(null, "캡처 요청 실패: " + e.getMessage());
        }
    }

    /** Android 8.0~10 (API 26~29) — MediaProjection. 저장은 백그라운드 스레드에서 한다. */
    private void relayCaptureWithMediaProjection(final RelayCaptureCallback callback) {
        if (!RelayProjection.isReady()) {
            callback.onCaptured(null, "화면 캡처 권한이 없습니다. 앱에서 「화면 캡처 권한 허용」을 눌러 주세요.");
            return;
        }
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                File file = RelayProjection.capture(AutoService.this, 12000);
                if (file == null) {
                    callback.onCaptured(null, "화면을 캡처하지 못했습니다(MediaProjection). 권한을 다시 허용해 보세요.");
                } else {
                    callback.onCaptured(file, null);
                }
            }
        }, "relay-capture");
        worker.setDaemon(true);
        worker.start();
    }

    /** 캡처를 동기적으로 기다린다(최대 timeoutMs). 실패하면 null. */
    public File relayCaptureBlocking(long timeoutMs) {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final File[] result = new File[1];
        relayCapture(new RelayCaptureCallback() {
            @Override
            public void onCaptured(File file, String error) {
                result[0] = file;
                latch.countDown();
            }
        });
        try {
            latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return result[0];
    }

    /**
     * 화면에 보이는 글자 목록(최대 200개). 캡처 이미지보다 가볍게 화면 상태를 확인할 때.
     * [{"text":"구독","clickable":true,"bounds":"0,120,1080,220"}, ...]
     */
    public JSONArray relayDumpTexts() {
        JSONArray arr = new JSONArray();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return arr;
        }
        java.util.ArrayDeque<AccessibilityNodeInfo> queue = new java.util.ArrayDeque<AccessibilityNodeInfo>();
        queue.add(root);
        int guard = 0;
        while (!queue.isEmpty() && guard++ < 3000 && arr.length() < 200) {
            AccessibilityNodeInfo node = queue.poll();
            if (node == null) {
                continue;
            }
            if (node.isVisibleToUser()) {
                CharSequence text = node.getText();
                if (text == null || text.toString().trim().isEmpty()) {
                    text = node.getContentDescription();
                }
                if (text != null && !text.toString().trim().isEmpty()) {
                    Rect bounds = new Rect();
                    node.getBoundsInScreen(bounds);
                    try {
                        JSONObject item = new JSONObject();
                        item.put("text", text.toString().trim());
                        item.put("clickable", node.isClickable());
                        item.put("bounds", bounds.left + "," + bounds.top + ","
                                + bounds.right + "," + bounds.bottom);
                        arr.put(item);
                    } catch (Exception ignored) {
                    }
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    queue.add(child);
                }
            }
        }
        return arr;
    }
    // ============================ 중계 기능 끝 ============================

    /** 지금 화면 크기(픽셀). 서버 응답에 참고로 넣을 때 쓴다. */
    public int[] screenSize() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return new int[]{dm.widthPixels, dm.heightPixels};
    }
}
