package com.example.naverauto;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

/**
 * 중계 설정 화면 — 서버 주소·API 키를 넣고 연결을 확인한다.
 * 메인 화면의 「③ 중계 설정」 버튼에서 열립니다.
 */
public class RelaySettingsActivity extends Activity {

    private EditText urlInput;
    private EditText keyInput;
    private EditText deviceInput;
    private TextView statusView;
    private TextView captureView;
    private RelayPrefs prefs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new RelayPrefs(this);

        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (18 * density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("중계 서버 연결 설정");
        title.setTextSize(20);
        root.addView(title);

        TextView help = new TextView(this);
        help.setText("서버 주소는 https:// 로 시작해야 합니다.\n"
                + "주소를 비워 두면 " + RelayConfig.SUGGESTED_BASE_URL + " 를 씁니다.\n"
                + "API 키는 서버를 배포할 때 정한 RELAY_API_KEY 값입니다. (앱에 미리 넣지 않습니다)");
        help.setTextSize(13);
        help.setPadding(0, (int) (8 * density), 0, (int) (12 * density));
        root.addView(help);

        urlInput = addField(root, "서버 주소 (비워 두면 " + RelayConfig.SUGGESTED_BASE_URL + ")",
                prefs.getBaseUrl(), InputType.TYPE_TEXT_VARIATION_URI);
        keyInput = addField(root, "API 키", prefs.getApiKey(), InputType.TYPE_CLASS_TEXT);
        deviceInput = addField(root, "기기 이름 (선택, 예: 내폰)",
                prefs.getDeviceName(), InputType.TYPE_CLASS_TEXT);

        statusView = new TextView(this);
        statusView.setText("상태: " + (prefs.isConfigured() ? "설정됨" : "아직 설정 안 됨"));
        statusView.setTextSize(14);
        statusView.setPadding(0, (int) (16 * density), 0, (int) (8 * density));
        root.addView(statusView);

        captureView = new TextView(this);
        captureView.setTextSize(13);
        captureView.setPadding(0, 0, 0, (int) (8 * density));
        root.addView(captureView);

        root.addView(button("저장", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                save();
                toast("저장했습니다.");
                refreshCaptureInfo();
            }
        }));

        root.addView(button("연결 테스트 (/health)", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                save();
                testConnection();
            }
        }));

        root.addView(button("중계 시작", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                save();
                RelayPollerService.start(RelaySettingsActivity.this);
                toast("중계를 시작했습니다. 알림에 '중계 대기 중'이 보이면 정상입니다.");
            }
        }));

        root.addView(button("중계 중지", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                RelayPollerService.stop(RelaySettingsActivity.this);
                toast("중계를 멈췄습니다.");
            }
        }));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);

        refreshCaptureInfo();
        requestNotificationPermission();
    }

    private void refreshCaptureInfo() {
        if (Build.VERSION.SDK_INT >= 30) {
            captureView.setText("화면 캡처: Android 11+ 는 접근성만 켜면 됩니다.");
        } else {
            captureView.setText("화면 캡처: " + RelayProjection.describe()
                    + " — 8.0~10 은 메인 화면의 「화면 캡처 권한 허용」이 필요합니다.");
        }
    }

    private EditText addField(LinearLayout parent, String hint, String value, int inputType) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setText(value == null ? "" : value);
        input.setInputType(inputType);
        input.setSingleLine(true);
        parent.addView(input);
        return input;
    }

    private Button button(String label, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(listener);
        return b;
    }

    private void save() {
        String url = urlInput.getText().toString().trim();
        if (url.isEmpty() || !url.startsWith("http")) {
            url = RelayConfig.SUGGESTED_BASE_URL;
            urlInput.setText(url);
        }
        prefs.setBaseUrl(url);
        prefs.setApiKey(keyInput.getText().toString());
        prefs.setDeviceName(deviceInput.getText().toString());
        statusView.setText("상태: " + (prefs.isConfigured() ? "저장됨" : "API 키가 비어 있습니다"));
    }

    private void testConnection() {
        statusView.setText("상태: 확인 중...");
        final String base = prefs.getEffectiveBaseUrl();
        final String key = prefs.getApiKey();
        new Thread(new Runnable() {
            @Override
            public void run() {
                String temp;
                try {
                    JSONObject health = new RelayClient(base, key).health();
                    temp = health != null && health.optBoolean("ok", false)
                            ? "연결 성공 (v" + health.optString("version", "?") + ")"
                            : "서버 응답이 이상합니다.";
                } catch (Exception e) {
                    temp = "연결 실패: " + e.getMessage();
                }
                final String message = temp;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        statusView.setText("상태: " + message);
                    }
                });
            }
        }, "relay-health").start();
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
