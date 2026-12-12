package com.yongshuai.paxdroid.guest;

import android.app.AlarmManager;
import android.app.KeyguardManager;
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
        // 0.7.13 field: put=true readback=1 yet no lockscreen
        // and UsbService still "Device not provisioned" at boot:
        // PM erases every package data each boot (uid 0 -> assigned,
        // packages.xml never persists), so provisioned never
        // survives to keyguard construction, and host-panel Power
        // gives no guest wake event to show it. Force show in
        // session: disable+reenable keyguard (reenable transition
        // calls doKeyguardLocked when provisioned).
        if ("com.yongshuai.paxdroid.PROVISION".equals(i.getAction())) {
            try {
                KeyguardManager km = (KeyguardManager)
                    ctx.getSystemService(Context.KEYGUARD_SERVICE);
                KeyguardManager.KeyguardLock lock =
                    km.newKeyguardLock("paxdroid");
                lock.disableKeyguard();
                lock.reenableKeyguard();
                Log.i("PaxProvisioned",
                    "keyguard: disable+reenable sent");
                // 0.7.14 field: disable+reenable sent, still no
                // lockscreen. GB KeyguardViewMediator shows via
                // DELAYED_KEYGUARD_ACTION broadcast carrying a
                // sequence number; send seq 0..8 to cover the
                // mediator's current sequence, then read back
                // restricted-input mode after 1.5s as proof.
                for (int seq = 0; seq <= 8; seq++) {
                    Intent dk = new Intent(
                        "com.android.internal.policy.impl."
                        + "PhoneWindowManager.DELAYED_KEYGUARD");
                    dk.putExtra("seq", seq);
                    ctx.sendBroadcast(dk);
                }
                Log.i("PaxProvisioned",
                    "keyguard: DELAYED_KEYGUARD seq 0..8 sent");
                final KeyguardManager fkm = km;
                new Thread(new Runnable() {
                    @Override public void run() {
                        try { Thread.sleep(1500); }
                        catch (Exception e) {}
                        try {
                            Log.i("PaxProvisioned",
                                "keyguard: restrictedInput="
                                + fkm.inKeyguardRestrictedInputMode());
                        } catch (Throwable e) {
                            Log.e("PaxProvisioned",
                                "keyguard readback: " + e);
                        }
                    }
                }).start();
            } catch (Throwable e) {
                Log.e("PaxProvisioned", "keyguard: failed " + e);
            }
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
            // 0.7.13 field: fake wifi sent, icon showed, GTalk
            // saw CONNECTED, Browser still No network: tracker
            // isAvailable gates on wifi enabled (WifiService
            // started disabled), so CS active network stayed
            // null. Send WIFI_STATE enabled first (no WIFI_ON
            // setting: WifiService would try supplicant and
            // broadcast disabled back).
            Intent we = new Intent(
                WifiManager.WIFI_STATE_CHANGED_ACTION);
            we.putExtra(WifiManager.EXTRA_WIFI_STATE,
                WifiManager.WIFI_STATE_ENABLED);
            we.putExtra(WifiManager.EXTRA_PREVIOUS_WIFI_STATE,
                WifiManager.WIFI_STATE_DISABLED);
            ctx.sendBroadcast(we);
            Intent w = new Intent(
                WifiManager.NETWORK_STATE_CHANGED_ACTION);
            w.putExtra(WifiManager.EXTRA_BSSID, "00:00:00:00:00:00");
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
            // 0.7.14 field: wifi enabled+connected sent, icon
            // up, active still null (wifi tracker gate). Go
            // mobile instead: GB MobileDataStateTracker listens
            // for ANY_DATA_STATE (TelephonyIntents
            // ACTION_ANY_DATA_CONNECTION_STATE_CHANGED) with
            // state/apnType/iface extras; traffic really flows
            // via host proxy on eth0 shape.
            try {
                Intent md = new Intent(
                    "android.intent.action.ANY_DATA_STATE");
                md.putExtra("state", "CONNECTED");
                md.putExtra("apnType", "default");
                md.putExtra("iface", "eth0");
                ctx.sendBroadcast(md);
                Log.i("PaxProvisioned",
                    "connectivity: ANY_DATA_STATE CONNECTED "
                    + "apnType=default iface=eth0 sent");
            } catch (Throwable e) {
                Log.e("PaxProvisioned",
                    "connectivity mobile: " + e);
            }
            final Context fctx = ctx;
            new Thread(new Runnable() {
                @Override public void run() {
                    try { Thread.sleep(1000); } catch (Exception e) {}
                    try {
                        ConnectivityManager cm = (ConnectivityManager)
                            fctx.getSystemService(
                                Context.CONNECTIVITY_SERVICE);
                        NetworkInfo a = cm.getActiveNetworkInfo();
                        Log.i("PaxProvisioned",
                            "connectivity: active=" + a);
                    } catch (Throwable e) {
                        Log.e("PaxProvisioned",
                            "connectivity active readback: " + e);
                    }
                }
            }).start();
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
