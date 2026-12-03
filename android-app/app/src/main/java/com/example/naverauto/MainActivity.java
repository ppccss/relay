package com.example.naverauto;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import java.util.StringTokenizer;

/**
 * 앱 첫 화면 — 중계에 필요한 것들을 한 화면에서 켜고 상태를 확인한다.
 *
 *   ① 접근성 설정 열기        (누르기·입력·11+ 캡처에 필요)
 *   ② 화면 캡처 권한 허용     (Android 8.0~10 캡처에 필요, 11+ 는 선택)
 *   ②-1 저장소 권한 허용     (Android 8.0~9 에서 갤러리 저장에 필요, 10+ 는 불필요)
 *   ③ 중계 설정               (서버 주소·API 키)
 *   ④ 중계 시작 / 중지
 */
public class MainActivity extends Activity {

    private static final int REQ_CAPTURE = 1001;
    private static final int REQ_NOTIFICATION = 1002;
    private static final int REQ_STORAGE = 1003;

    private TextView statusAccessibility;
    private TextView statusCapture;
    private TextView statusStorage;
    private TextView statusService;
    private TextView statusConfig;
    private Button serviceButton;
    private Button storageButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        statusAccessibility = findViewById(R.id.status_accessibility);
        statusCapture = findViewById(R.id.status_capture);
        statusStorage = findViewById(R.id.status_storage);
        statusService = findViewById(R.id.status_service);
        statusConfig = findViewById(R.id.status_config);
        serviceButton = findViewById(R.id.btn_service);
        storageButton = findViewById(R.id.btn_storage);

        findViewById(R.id.btn_accessibility).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAccessibilitySettings();
            }
        });
        findViewById(R.id.btn_capture).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestCapturePermission();
            }
        });
        findViewById(R.id.btn_settings).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, RelaySettingsActivity.class));
            }
        });
        storageButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestStoragePermission();
            }
        });
        serviceButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleService();
            }
        });

        TextView hint = findViewById(R.id.text_hint);
        hint.setText("이 폰: Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")\n"
                + (Build.VERSION.SDK_INT >= 30
                ? "Android 11 이상은 「접근성」만 켜면 화면 캡처가 됩니다. (②번은 8.0~10 에서 필요)"
                : "Android 8.0~10 은 캡처를 위해 ②번 「화면 캡처 권한 허용」을 한 번 눌러 주세요."));

        requestNotificationPermission();
        requestStoragePermissionIfNeeded();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    // ------------------------------------------------------------ 상태 표시
    private void refreshStatus() {
        boolean accessibility = isAccessibilityEnabled();
        statusAccessibility.setText(accessibility ? "● 접근성 서비스: 켜짐" : "○ 접근성 서비스: 꺼짐 (①번을 눌러 켜 주세요)");

        boolean capture;
        String captureText;
        if (Build.VERSION.SDK_INT >= 30) {
            capture = accessibility;
            captureText = accessibility
                    ? "● 화면 캡처: 가능 (Android 11+ 는 접근성으로 캡처)"
                    : "○ 화면 캡처: 접근성이 꺼져 있음";
        } else {
            capture = RelayProjection.isReady();
            captureText = capture
                    ? "● 화면 캡처: 가능 (" + RelayProjection.describe() + ")"
                    : "○ 화면 캡처: 권한 없음 (②번을 눌러 허용)";
        }
        statusCapture.setText(captureText);

        // 갤러리 저장에 필요한 저장소 권한은 Android 8.0~9 에서만 필요하다(10+ 는 MediaStore).
        if (Build.VERSION.SDK_INT >= 29) {
            statusStorage.setVisibility(View.GONE);
            storageButton.setVisibility(View.GONE);
        } else {
            boolean storage = RelayGallery.hasLegacyWritePermission(this);
            statusStorage.setVisibility(View.VISIBLE);
            storageButton.setVisibility(View.VISIBLE);
            statusStorage.setText(storage
                    ? "● 갤러리 저장: 가능 (Pictures/" + RelayGallery.ALBUM + ")"
                    : "○ 갤러리 저장: 저장소 권한 필요 (아래 ①-1 버튼)");
            storageButton.setText(storage
                    ? "②-1 저장소 권한: 허용됨"
                    : "②-1 저장소 권한 허용 (갤러리 저장)");
            storageButton.setEnabled(!storage);
        }

        boolean service = RelayPollerService.isRunning();
        statusService.setText(service ? "● 중계 서비스: 실행 중" : "○ 중계 서비스: 멈춤");
        serviceButton.setText(service ? "④ 중계 중지" : "④ 중계 시작");

        RelayPrefs prefs = new RelayPrefs(this);
        String key = prefs.getApiKey();
        String keyText = key.isEmpty() ? "없음 (③번에서 입력)" : "설정됨 (" + mask(key) + ")";
        statusConfig.setText("서버: " + prefs.getEffectiveBaseUrl() + "\nAPI 키: " + keyText);
    }

    private static String mask(String value) {
        if (value.length() <= 6) {
            return "****";
        }
        return value.substring(0, 4) + "…" + value.substring(value.length() - 2);
    }

    private boolean isAccessibilityEnabled() {
        if (AutoService.instance != null) {
            return true;
        }
        try {
            String expected = getPackageName() + "/" + AutoService.class.getName();
            String expectedShort = getPackageName() + "/.AutoService";
            String enabled = Settings.Secure.getString(
                    getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) {
                return false;
            }
            StringTokenizer tokenizer = new StringTokenizer(enabled, ":");
            while (tokenizer.hasMoreTokens()) {
                String token = tokenizer.nextToken().trim();
                if (expected.equalsIgnoreCase(token) || expectedShort.equalsIgnoreCase(token)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    // ------------------------------------------------------------ 동작
    private void openAccessibilitySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            Toast.makeText(this, "설치된 앱 > 네이버자동 을 찾아 켜 주세요.", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "접근성 설정을 열 수 없습니다: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void requestCapturePermission() {
        try {
            MediaProjectionManager manager =
                    (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (manager == null) {
                Toast.makeText(this, "이 기기에서는 화면 캡처 권한을 쓸 수 없습니다.", Toast.LENGTH_LONG).show();
                return;
            }
            startActivityForResult(manager.createScreenCaptureIntent(), REQ_CAPTURE);
        } catch (Exception e) {
            Toast.makeText(this, "권한 요청 실패: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) {
            return;
        }
        if (resultCode == RESULT_OK && data != null) {
            RelayPollerService.startWithProjection(this, resultCode, data);
            Toast.makeText(this, "화면 캡처 권한을 받았습니다. 중계도 함께 시작합니다.", Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, "화면 캡처 권한이 거절되었습니다. 8.0~10 에서는 캡처를 쓸 수 없습니다.",
                    Toast.LENGTH_LONG).show();
        }
        refreshStatus();
    }

    private void toggleService() {
        RelayPrefs prefs = new RelayPrefs(this);
        if (RelayPollerService.isRunning()) {
            RelayPollerService.stop(this);
            Toast.makeText(this, "중계를 멈췄습니다.", Toast.LENGTH_SHORT).show();
        } else {
            RelayPollerService.start(this);
            if (!prefs.isConfigured()) {
                Toast.makeText(this, "중계를 시작했습니다. ③번에서 서버 주소와 API 키를 넣어 주세요.",
                        Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, "중계를 시작했습니다. 알림에 '중계 대기 중'이 보이면 정상입니다.",
                        Toast.LENGTH_LONG).show();
            }
        }
        refreshStatus();
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATION);
        }
    }

    // ------------------------------------------------------------ 저장소 권한 (8.0~9)
    private void requestStoragePermissionIfNeeded() {
        if (Build.VERSION.SDK_INT > 28) {
            return;   // Android 10+ 는 MediaStore 를 쓰므로 권한이 필요 없다
        }
        if (!RelayGallery.hasLegacyWritePermission(this)) {
            requestStoragePermission();
        }
    }

    private void requestStoragePermission() {
        if (Build.VERSION.SDK_INT > 28) {
            Toast.makeText(this, "Android 10 이상은 권한 없이 갤러리에 저장됩니다.", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
        } catch (Exception e) {
            Toast.makeText(this, "권한 요청 실패: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE) {
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            Toast.makeText(this, granted
                    ? "저장소 권한을 받았습니다. 캡처가 Pictures/" + RelayGallery.ALBUM + " 에 저장됩니다."
                    : "저장소 권한이 없으면 캡처를 갤러리에 저장할 수 없습니다(서버 업로드는 됩니다).",
                    Toast.LENGTH_LONG).show();
        }
        refreshStatus();
    }
}
