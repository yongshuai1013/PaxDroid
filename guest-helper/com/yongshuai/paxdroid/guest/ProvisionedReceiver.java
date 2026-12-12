package com.yongshuai.paxdroid.guest;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.WifiManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

// 0.7.10 field: app_process helper died SecurityException
// "Unable to find app for caller ... when getting content
// provider settings" -- AMS only serves providers to
// processes it started/registered. As a system/app package
// this receiver runs in a registered process, so the
// provider write lands and observers fire (wizard shape).
// 0.7.11 field: write denied, provider requires
// WRITE_SETTINGS -- declared in manifest (normal in GB).
//
// Connectivity seed: guest traffic really flows via the
// host proxy (qemu guest_net redirect), but no guest
// network type ever reports connected (wifi disabled, no
// RIL), so ConnectivityManager active network is null and
// Browser pops "No network connection" over loaded pages.
// Broadcast a connected wifi NetworkInfo into
// ConnectivityService's WifiStateTracker, and re-send on
// an alarm in case the tracker resets. Logged as fake.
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
        } catch (Throwable e) {
            Log.e("PaxProvisioned", "provisioned: failed " + e);
        }
        sendFakeWifiConnected(ctx);
        scheduleRepeat(ctx);
    }

    private void sendFakeWifiConnected(Context ctx) {
        try {
            // 0.7.12 field: NetworkInfo ctor + setDetailedState
            // are package-private in GB; direct call died
            // IllegalAccessError (an Error, escaped catch
            // Exception) -> FC dialog, broadcast never sent,
            // browser No-network stayed. Reflect both.
            java.lang.reflect.Constructor<NetworkInfo> ctor =
                NetworkInfo.class.getDeclaredConstructor(
                    int.class, int.class, String.class, String.class);
            ctor.setAccessible(true);
            NetworkInfo ni = ctor.newInstance(
                ConnectivityManager.TYPE_WIFI, 0, "WIFI", "");
            java.lang.reflect.Method sds = NetworkInfo.class
                .getDeclaredMethod("setDetailedState",
                    NetworkInfo.DetailedState.class,
                    String.class, String.class);
            sds.setAccessible(true);
            sds.invoke(ni, NetworkInfo.DetailedState.CONNECTED,
                null, null);
            // setIsAvailable is hidden API, absent from the
            // compile android.jar (CI 48900460130): reflect.
            try {
                ni.getClass().getMethod("setIsAvailable",
                    boolean.class).invoke(ni, Boolean.TRUE);
            } catch (Exception ignored) {}
            Intent w = new Intent(
                WifiManager.NETWORK_STATE_CHANGED_ACTION);
            w.putExtra(WifiManager.EXTRA_NETWORK_INFO, ni);
            ctx.sendBroadcast(w);
            Intent c = new Intent(
                ConnectivityManager.CONNECTIVITY_ACTION);
            c.putExtra(ConnectivityManager.EXTRA_NETWORK_INFO, ni);
            c.putExtra(ConnectivityManager.EXTRA_NETWORK_TYPE,
                ConnectivityManager.TYPE_WIFI);
            ctx.sendBroadcast(c);
            Log.i("PaxProvisioned",
                "connectivity: fake wifi connected broadcast sent");
        } catch (Throwable e) {
            Log.e("PaxProvisioned", "connectivity: failed " + e);
        }
    }

    private void scheduleRepeat(Context ctx) {
        try {
            AlarmManager am = (AlarmManager)
                ctx.getSystemService(Context.ALARM_SERVICE);
            Intent i = new Intent(
                "com.yongshuai.paxdroid.CONNECTIVITY");
            PendingIntent pi = PendingIntent.getBroadcast(
                ctx, 0, i, PendingIntent.FLAG_UPDATE_CURRENT);
            am.setRepeating(AlarmManager.ELAPSED_REALTIME,
                SystemClock.elapsedRealtime() + 60000, 60000, pi);
        } catch (Throwable e) {
            Log.e("PaxProvisioned", "connectivity alarm: " + e);
        }
    }
}
