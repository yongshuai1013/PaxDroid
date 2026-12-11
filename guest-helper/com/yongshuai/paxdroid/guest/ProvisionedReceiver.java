package com.yongshuai.paxdroid.guest;

import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.util.Log;

// 0.7.10 field: app_process helper died SecurityException
// "Unable to find app for caller ... when getting content
// provider settings" -- AMS only serves providers to
// processes it started/registered. As a system/app package
// this receiver runs in a registered process, so the
// provider write lands and observers fire (wizard shape).
public class ProvisionedReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context ctx, Intent i) {
        try {
            ContentResolver cr = ctx.getContentResolver();
            boolean ok = Settings.Secure.putInt(cr,
                Settings.Secure.DEVICE_PROVISIONED, 1);
            Settings.Secure.putInt(cr, "lock_screen_disabled", 0);
            int now = Settings.Secure.getInt(cr,
                Settings.Secure.DEVICE_PROVISIONED, -1);
            Log.i("PaxProvisioned", "provisioned: put=" + ok
                + " readback=" + now);
        } catch (Exception e) {
            Log.e("PaxProvisioned", "provisioned: failed " + e);
        }
    }
}
