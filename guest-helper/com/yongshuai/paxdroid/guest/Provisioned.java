package com.yongshuai.paxdroid.guest;

import android.content.ContentResolver;
import android.content.Context;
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
    }
}
