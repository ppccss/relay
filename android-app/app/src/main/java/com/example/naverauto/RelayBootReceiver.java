package com.example.naverauto;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 폰을 껐다 켜도 중계가 다시 돌게 한다(사용자가 캡처 권한을 한 번 허용했을 때).
 * MediaProjection 은 재부팅하면 사라지므로, 8.0~10 에서는 앱을 열어 한 번 더 허용해야 합니다.
 */
public class RelayBootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        RelayPrefs prefs = new RelayPrefs(context);
        if (prefs.isAutoStart() && prefs.isConfigured()) {
            RelayPollerService.start(context);
        }
    }
}
