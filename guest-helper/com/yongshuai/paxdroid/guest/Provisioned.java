package com.yongshuai.paxdroid.guest;

import android.content.ContentResolver;
import android.content.Context;
import android.os.Looper;
import android.provider.Settings;
import java.lang.reflect.Method;

// Runs inside the guest via app_process. Writes
// device_provisioned through the Settings content provider
// (not direct db file) so the provider fires
// ContentObserver notifications and KeyguardViewMediator
// updates its cached mDeviceProvisioned. Direct db writes
// from the host never notified anyone (0.7.2-0.7.7 field:
// five rounds, "Device not provisioned" every boot; PMS
// also erases seeded data dirs whose owner uid reads 0).
public class Provisioned {
    public static void main(String[] args) throws Exception {
        // 0.7.9 field: systemMain died "Can't create handler
        // inside thread that has not called Looper.prepare()"
        // at Provisioned.java:20, provider write never ran.
        // app_process main has no looper; prepare main looper
        // first (GB Looper has prepareMainLooper, same call
        // ActivityThread.main makes).
        Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Method systemMain = at.getMethod("systemMain");
        Object thread = systemMain.invoke(null);
        Method getSystemContext =
            at.getMethod("getSystemContext");
        Context ctx = (Context) getSystemContext.invoke(thread);
        ContentResolver cr = ctx.getContentResolver();
        boolean ok = Settings.Secure.putInt(cr,
            Settings.Secure.DEVICE_PROVISIONED, 1);
        Settings.Secure.putInt(cr, "lock_screen_disabled", 0);
        int now = Settings.Secure.getInt(cr,
            Settings.Secure.DEVICE_PROVISIONED, -1);
        System.out.println("provisioned: put=" + ok
            + " readback=" + now);
        System.out.flush();
        // Looper/systemMain threads are non-daemon; exit
        // explicitly so the helper does not linger (rc=137
        // kills in earlier rounds muddied the lamp logic).
        System.exit(ok && now == 1 ? 0 : 1);
    }
}
