package com.example.naverauto;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * 중계 서버를 계속 물어보면서 작업을 받아 실행하는 포그라운드 서비스.
 *
 * 흐름: GET /tasks/next → RelayTaskRunner 실행 → POST /tasks/{id}/result (캡처 포함)
 * 앱 화면을 닫아도 계속 돌려면 이 서비스가 살아 있어야 하고,
 * 배터리 최적화 예외(삼성: '절전 예외 앱')로 지정해 두면 더 안정적입니다.
 *
 * Android 8.0~10 화면 캡처용 MediaProjection 도 이 서비스가 붙잡고 있습니다.
 */
public class RelayPollerService extends Service {

    private static final String TAG = "RelayPoller";

    public static final String ACTION_START = "com.example.naverauto.START";
    public static final String ACTION_STOP = "com.example.naverauto.STOP";
    public static final String EXTRA_RESULT_CODE = "projection_result_code";
    public static final String EXTRA_RESULT_DATA = "projection_result_data";

    private static volatile boolean running;

    private RelayPrefs prefs;
    private Thread worker;
    private volatile boolean stopRequested;

    public static boolean isRunning() {
        return running;
    }

    /** 중계 시작(캡처 권한 없이). */
    public static void start(Context context) {
        startInternal(context, null, Activity.RESULT_CANCELED, null);
    }

    /** 화면 캡처 권한 허용 결과를 들고 중계 시작 — 8.0~10 의 MediaProjection 용. */
    public static void startWithProjection(Context context, int resultCode, Intent data) {
        startInternal(context, ACTION_START, resultCode, data);
    }

    private static void startInternal(Context context, String action, int resultCode, Intent data) {
        Intent intent = new Intent(context, RelayPollerService.class);
        if (action != null) {
            intent.setAction(action);
        }
        if (data != null) {
            intent.putExtra(EXTRA_RESULT_CODE, resultCode);
            intent.putExtra(EXTRA_RESULT_DATA, data);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static void stop(Context context) {
        Intent intent = new Intent(context, RelayPollerService.class);
        intent.setAction(ACTION_STOP);
        try {
            context.startService(intent);
        } catch (Exception ignored) {
        }
        context.stopService(new Intent(context, RelayPollerService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = new RelayPrefs(this);
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopRequested = true;
            running = false;
            RelayProjection.release();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        boolean hasProjection = intent != null && intent.hasExtra(EXTRA_RESULT_DATA);

        // 1) 먼저 포그라운드로 올린다(5초 제한). 캡처 권한이 있으면 mediaProjection 타입도 함께.
        startForegroundCompat(hasProjection,
                buildNotification("중계 대기 중", "서버에 작업이 있는지 확인합니다"));

        // 2) 캡처 권한 결과가 왔으면 MediaProjection 을 붙잡는다(8.0~10).
        if (hasProjection) {
            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
            Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            boolean attached = RelayProjection.attach(this, resultCode, data);
            if (attached) {
                updateNotification("중계 대기 중", "화면 캡처 권한을 받았습니다");
                prefs.setAutoStart(true);
            } else {
                updateNotification("캡처 권한 실패", "화면 캡처 권한을 다시 허용해 주세요");
            }
        }

        running = true;
        if (worker == null || !worker.isAlive()) {
            stopRequested = false;
            worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            }, "relay-poller");
            worker.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopRequested = true;
        running = false;
        worker = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------------ 본체
    private void loop() {
        while (!stopRequested) {
            String baseUrl = prefs.getEffectiveBaseUrl();
            String apiKey = prefs.getApiKey();
            RelayClient client = new RelayClient(baseUrl, apiKey);
            if (!client.isConfigured()) {
                updateNotification("설정 필요", "중계 설정에서 서버 주소와 API 키를 넣어 주세요");
                sleep(10000);
                continue;
            }

            JSONObject task = null;
            try {
                task = client.nextTask(RelayConfig.LONG_POLL_SECONDS, prefs.getDeviceName());
            } catch (IOException e) {
                updateNotification("서버 연결 실패", shortMessage(e));
                sleep(5000);
                continue;
            } catch (Exception e) {
                updateNotification("오류", shortMessage(e));
                sleep(5000);
                continue;
            }
            if (stopRequested) {
                break;
            }
            if (task == null) {
                continue;   // 20초 기다렸는데 작업 없음 → 바로 다시
            }

            String taskId = task.optString("id", "");
            String type = task.optString("type", "");
            updateNotification("작업 실행 중", type + " " + taskId);

            RelayTaskRunner runner = new RelayTaskRunner();
            JSONObject result;
            try {
                result = runner.run(task);
            } catch (Throwable t) {
                result = new JSONObject();
                try {
                    result.put("ok", false);
                    result.put("message", "실행 중 오류: " + t.getClass().getSimpleName()
                            + " " + t.getMessage());
                } catch (JSONException ignored) {
                }
            }

            JSONObject body = new JSONObject();
            try {
                body.put("status", result.optBoolean("ok", false) ? "ok" : "error");
                body.put("result", result);
                if (!result.optBoolean("ok", false)) {
                    body.put("error", result.optString("message", "알 수 없는 오류"));
                }
            } catch (JSONException ignored) {
            }

            if (uploadWithRetry(client, taskId, body, runner.getScreenshots())) {
                deleteCaptures(runner.getScreenshots());
            }
            updateNotification("대기 중", "다음 작업을 기다립니다");
            sleep(1000);
        }
        running = false;
    }

    private boolean uploadWithRetry(RelayClient client, String taskId, JSONObject body, List<File> shots) {
        if (taskId == null || taskId.isEmpty()) {
            return false;
        }
        for (int attempt = 1; attempt <= 3 && !stopRequested; attempt++) {
            try {
                client.postResult(taskId, body, shots);
                return true;
            } catch (IOException e) {
                Log.w(TAG, "결과 업로드 실패 " + attempt + "/3: " + e.getMessage());
                if (attempt < 3) {
                    sleep(2000L * attempt);
                } else {
                    updateNotification("결과 전송 실패", shortMessage(e));
                }
            }
        }
        return false;
    }

    private static void deleteCaptures(List<File> shots) {
        if (shots == null) {
            return;
        }
        for (File f : shots) {
            if (f != null && f.exists()) {
                // 업로드 성공 후에도 남겨 두면 저장 공간이 계속 줄어서 지운다.
                // (서버에 이미 올라갔으므로 기기에는 남기지 않는다)
                try {
                    f.delete();
                } catch (Exception ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------ 알림
    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    RelayConfig.NOTIFICATION_CHANNEL_ID,
                    "중계 서버 연결",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("폰과 중계 서버가 작업을 주고받는 동안 표시됩니다.");
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.createNotificationChannel(channel);
            }
        }
    }

    private void startForegroundCompat(boolean withProjection, Notification notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            if (withProjection) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            }
            try {
                startForeground(RelayConfig.NOTIFICATION_ID, notification, type);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "startForeground(type) 실패, 일반 모드로 재시도: " + t.getMessage());
                try {
                    startForeground(RelayConfig.NOTIFICATION_ID, notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                    return;
                } catch (Throwable ignored) {
                }
            }
        }
        startForeground(RelayConfig.NOTIFICATION_ID, notification);
    }

    @SuppressWarnings("deprecation")
    private Notification buildNotification(String title, String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pending = PendingIntent.getActivity(
                this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, RelayConfig.NOTIFICATION_CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        return builder
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_relay)
                .setOngoing(true)
                .setContentIntent(pending)
                .build();
    }

    private void updateNotification(String title, String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(RelayConfig.NOTIFICATION_ID, buildNotification(title, text));
            }
        } catch (Exception ignored) {
        }
    }

    private static String shortMessage(Exception e) {
        String m = e.getMessage();
        if (m == null) {
            return e.getClass().getSimpleName();
        }
        return m.length() > 120 ? m.substring(0, 120) : m;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
