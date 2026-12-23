package com.yongshuai.paxdroid;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Bundle;
import android.view.View;
import android.graphics.Bitmap;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

// Stage 1 shell: import a user-supplied stock firmware package,
// then host-orchestrate the guest: property service first, then
// binderd, servicemanager, SurfaceFlinger under qemu-arm
// translation. No guest image is bundled; no boot decoration.
public class MainActivity extends Activity {
    private static final int REQ_IMPORT = 1;
    private static final int REQ_DOWNLOAD = 2;
    private TextView logView;
    private View lampView;
    private android.view.SurfaceView fbView;
    private volatile boolean fbSurfaceReady;
    private volatile boolean fbSurfaceDirty;
    private final Object fbSurfaceLock = new Object();
    private volatile long fbNonZeroPx;
    private volatile long fbFrames;
    private volatile boolean fbPreviewRunning;
    private volatile boolean fbHasGoodFrame;
    private volatile boolean screenOff;
    private java.io.FileDescriptor fbSleepFifo;
    private java.io.FileDescriptor fbWakeFifo;
    private volatile boolean provisionedInjected;
    private volatile long lastPowerMs;
    private volatile long fbFlipsSeen;
    private volatile boolean fbBlanked;
    private volatile long inputMovesTotal;
    private volatile long guestStartMs;
    private volatile String guestState = "not running";
    private volatile boolean guestRunning = false;
    private View homeView;
    private android.os.PowerManager.WakeLock wakeLock;
    private boolean retriedOnce = false;

    private volatile boolean sawBootCompleted;
    private volatile boolean tracesDumped;
    private volatile int launcherPid;
    private final java.util.Set<String> servicesSeen =
        java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private volatile boolean sawAddService;
    private volatile boolean sawReply;
    private volatile boolean guestGreen;
    private final StringBuilder log = new StringBuilder();
    private final List<Process> procs = new ArrayList<Process>();
    private PropertyStore props = new PropertyStore();
    private volatile boolean propRunning;
    private LocalServerSocket propServer;
    // Bound LocalSocket owning the property_service fd; must
    // stay referenced (same GC-finalize trap as voldBound).
    private android.net.LocalSocket propBound;
    // vold stub sockets MUST stay referenced: the bound
    // LocalSocket owns the fd LocalServerSocket wraps; if it
    // is only a local, GC finalizes it and closes the fd,
    // accept() dies with Socket closed before system_server
    // connects (0.5.11 field: vold stub closed ~10s in,
    // MountService never ready, Watchdog kill t~100s).
    private android.net.LocalSocket voldBound;
    private LocalServerSocket voldServer;

    private File guestRoot() { return new File(getFilesDir(), activeGuest); }
    private File binderSock() { return new File(getFilesDir(), "binder.sock"); }
    private File inputSock() { return new File(getFilesDir(), "input.sock"); }
    // Stage 3 input bridge: qemu guest_input.c fakes
    // /dev/input/event0 (MT protocol A, keys on same device);
    // its pump connects to $GUEST_INPUT and forwards whole
    // 16-byte guest input_event records we write. Host serves
    // that unix socket, broadcasts touch/key events to every
    // session (EventHub is the real consumer).
    private LocalServerSocket inputServer;
    private android.net.LocalSocket inputBound;
    private final List<java.io.OutputStream> inputClients =
        java.util.Collections.synchronizedList(
            new ArrayList<java.io.OutputStream>());
    private volatile int inputSessions;

    private synchronized void ensureInputServer() {
        if (inputServer != null) return;
        try {
            File f = inputSock();
            if (f.exists()) f.delete();
            android.net.LocalSocket bound =
                new android.net.LocalSocket(
                    android.net.LocalSocket.SOCKET_STREAM);
            bound.bind(new android.net.LocalSocketAddress(
                f.getAbsolutePath(),
                android.net.LocalSocketAddress.Namespace.FILESYSTEM));
            inputBound = bound;
            inputServer = new LocalServerSocket(
                bound.getFileDescriptor());
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    while (true) {
                        try {
                            final LocalSocket c = inputServer.accept();
                            final java.io.OutputStream out =
                                c.getOutputStream();
                            inputClients.add(out);
                            inputSessions++;
                            append("input: session connected (#"
                                + inputSessions + ")\n");
                            // Drain IN1 hello line so the pump
                            // never blocks on a full buffer.
                            Thread d = new Thread(new Runnable() {
                                @Override public void run() {
                                    try {
                                        InputStream in =
                                            c.getInputStream();
                                        byte[] buf = new byte[256];
                                        while (in.read(buf) > 0) {}
                                    } catch (Exception ignored) {}
                                    inputClients.remove(out);
                                }
                            });
                            d.setDaemon(true);
                            d.start();
                        } catch (Exception e) {
                            append("input: accept failed " + e + "\n");
                            return;
                        }
                    }
                }
            });
            t.setDaemon(true);
            t.start();
            append("input: bridge socket listening\n");
        } catch (Exception e) {
            append("input: server failed " + e + "\n");
        }
    }

    private void writeInput(byte[] ev) {
        synchronized (inputClients) {
            java.util.Iterator<java.io.OutputStream> it =
                inputClients.iterator();
            while (it.hasNext()) {
                try { it.next().write(ev); }
                catch (Exception e) { it.remove(); }
            }
        }
    }

    // 0.7.41 smoothness segment 2 (RetroBox shape): one
    // touch/key frame is encoded into a single byte[] and
    // written once per session, instead of 7-8 separate
    // 16B socket writes (each allocating a ByteBuffer) in
    // the touch callback. Event content and order are
    // unchanged; BTN_TOUCH still transition-only.
    private void sendEvBatch(int[][] evs) {
        long now = System.currentTimeMillis();
        byte[] ev = new byte[evs.length * 16];
        java.nio.ByteBuffer bb =
            java.nio.ByteBuffer.wrap(ev).order(
                java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < evs.length; i++) {
            bb.putInt((int) (now / 1000));
            bb.putInt((int) ((now % 1000) * 1000));
            bb.putShort((short) evs[i][0]);
            bb.putShort((short) evs[i][1]);
            bb.putInt(evs[i][2]);
        }
        writeInput(ev);
    }

    private void sendEv(int type, int code, int value) {
        sendEvBatch(new int[][]{{type, code, value}});
    }

    private int touchMoves;
    private boolean touchDown;
    private void sendTouch(int action, int x, int y) {
        // AE InputService mtMode 0 shape (protocol A): axes +
        // SYN_MT_REPORT first, BTN_TOUCH only on the down/up
        // transition after the MT packet, then SYN_REPORT.
        // 0.7.18 sent BTN_TOUCH=1 before every move packet;
        // log moves=52/28/16/17 yet slider never dragged --
        // GB routes EV_KEY on this device to the keyboard
        // mapper, BTN_TOUCH is in no .kl, so each move also
        // arrived as an unknown key. AE values: major 40,
        // pressure 64.
        if (action == android.view.MotionEvent.ACTION_UP
                || action == android.view.MotionEvent.ACTION_CANCEL) {
            boolean wasDown = touchDown;
            touchDown = false;
            if (wasDown) sendEvBatch(new int[][]{
                {1, 330, 0}, {0, 2, 0}, {0, 0, 0}});
            else sendEvBatch(new int[][]{{0, 2, 0}, {0, 0, 0}});
            append("input: touch moves=" + touchMoves + "\n");
            touchMoves = 0;
            return;
        }
        if (action == android.view.MotionEvent.ACTION_MOVE) {
            touchMoves++;
            inputMovesTotal++;
        }
        if (!touchDown) {
            touchDown = true;
            sendEvBatch(new int[][]{
                {3, 0x39, 0}, {3, 0x35, x}, {3, 0x36, y},
                {3, 0x30, 40}, {3, 0x3a, 64}, {0, 2, 0},
                {1, 330, 1}, {0, 0, 0}});
        } else {
            sendEvBatch(new int[][]{
                {3, 0x39, 0}, {3, 0x35, x}, {3, 0x36, y},
                {3, 0x30, 40}, {3, 0x3a, 64}, {0, 2, 0},
                {0, 0, 0}});
        }
    }

    private void sendKey(final int code) {
        if (!guestRunning) { append("input: key " + code + " ignored (guest not running)\n"); return; }
        new Thread(new Runnable() {
            @Override public void run() {
                sendEvBatch(new int[][]{{1, code, 1}, {0, 0, 0}});
                try { Thread.sleep(80); }
                catch (Exception ignored) {}
                sendEvBatch(new int[][]{{1, code, 0}, {0, 0, 0}});
                append("input: key " + code + " sent to "
                    + inputClients.size() + " session(s)\n");
            }
        }).start();
    }

    // 0.7.1 field: guest DID blank on POWER (flip page
    // nz0=0, txns froze) but screenOff was never toggled,
    // so preview fallback kept showing the stale desktop
    // page and the guest looked stuck. Host owns panel
    // state: toggle screenOff, blank preview immediately,
    // still send POWER so guest keyguard wakes on next.
    // 0.7.41: blank the guest surface directly (host panel
    // off / guest re-slept). Lock-screen fbwait path is
    // untouched; this only replaces setImageBitmap(null).
    private void blankFbSurface() {
        synchronized (fbSurfaceLock) {
            if (!fbSurfaceReady || fbView == null) return;
            try {
                android.graphics.Canvas c = fbView.getHolder()
                    .lockHardwareCanvas();
                if (c == null) return;
                try { c.drawColor(0xFF000000); }
                finally {
                    fbView.getHolder().unlockCanvasAndPost(c);
                }
            } catch (Exception ignored) {}
        }
    }

    private void writeScreenState(boolean off) {
        try {
            File f = new File(guestRoot(),
                "sys/power/.paxdroid-screen");
            f.getParentFile().mkdirs();
            FileOutputStream out = new FileOutputStream(f);
            out.write((off ? "off\n" : "on\n")
                .getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Exception e) {
            append("[screen state: " + e + "]\n");
        }
    }

    private java.io.FileDescriptor plantFbwaitFifo(String rel) {
        try {
            File f = new File(guestRoot(), rel);
            f.getParentFile().mkdirs();
            boolean isFifo = false;
            try {
                isFifo = android.system.OsConstants.S_ISFIFO(
                    android.system.Os.stat(f.getAbsolutePath()).st_mode);
            } catch (Exception ignored) {}
            if (!isFifo) {
                if (f.exists()) f.delete();
                android.system.Os.mkfifo(f.getAbsolutePath(), 0666);
            }
            java.io.FileDescriptor fd = android.system.Os.open(
                f.getAbsolutePath(),
                android.system.OsConstants.O_RDWR
                    | android.system.OsConstants.O_NONBLOCK, 0);
            // Drain stale transition bytes from a previous run.
            byte[] buf = new byte[64];
            try {
                while (android.system.Os.read(fd, buf, 0, buf.length) > 0) {}
            } catch (Exception ignored) {}
            append("skeleton: fbwait fifo ready " + rel + "\n");
            return fd;
        } catch (Exception e) {
            append("[fbwait fifo " + rel + ": " + e + "]\n");
            return null;
        }
    }

    private void feedFbwait(boolean off) {
        java.io.FileDescriptor fd = off ? fbSleepFifo : fbWakeFifo;
        if (fd == null) return;
        try {
            android.system.Os.write(fd,
                new byte[]{(byte) (off ? 's' : 'a')}, 0, 1);
            append("input: fbwait fifo fed "
                + (off ? "sleep" : "wake") + "\n");
        } catch (Exception e) {
            append("[fbwait feed: " + e + "]\n");
        }
    }

    private void togglePower() {
        if (!guestRunning) { append("input: power ignored (guest not running)\n"); return; }
        // 0.7.25 field: Power pressed during boot sent to
        // 0 input sessions yet toggled host screenOff, so
        // the next press (host "on") delivered the first
        // real KEY_POWER to the guest, SF blanked nz1=0
        // and flips stalled -- lockscreen frozen, moves
        // delivered, no flips. Ignore Power until boot
        // completed and an input session is connected;
        // host panel state must never desync from guest.
        if (!sawBootCompleted || inputClients.isEmpty()) {
            append("input: power ignored (boot/input not ready)\n");
            return;
        }
        // 0.7.4 field: Power off/on pressed back-to-back
        // (<1s apart in log); guest goToSleep had not
        // finished when wake arrived, SF blanked one page
        // (nz1=0) and flips never resumed (stuck at 386)
        // while guest itself kept running (Contacts
        // Displayed) -- frozen preview, guest looked stuck.
        // Enforce a minimum panel-state dwell: delay the
        // POWER key so sleep/wake complete in order.
        long now = System.currentTimeMillis();
        if (now - lastPowerMs < 1200) {
            append("input: power ignored (dwell)\n");
            return;
        }
        lastPowerMs = now;
        screenOff = !screenOff;
        final boolean off = screenOff;
        append("input: power -> screen "
            + (off ? "off" : "on") + "\n");
        if (off) {
            blankFbSurface();
        }
        // 0.7.12 field: provisioned finally put=true
        // readback=1, but POWER to guest still blanked SF
        // (nz1=0) and wake flips stalled at 1420, resend
        // POWER+HOME did not resume: guest early-suspend
        // blocks forever on qemu wait_for_fb_sleep (SENSES
        // fbwait assumes screen always on), so guest sleep
        // never completes and wake is never processed.
        // Host owns panel only: do NOT send POWER to guest.
        // Lockscreen now comes from persisted
        // device_provisioned=1 at boot (keyguard constructed
        // provisioned), swipe unlock via touch bridge.
        // 0.7.25: guest KEY_POWER blanks SF and wake
        // flips never resume (wait_for_fb open fails in
        // guest, early-suspend path dead) -- same stall
        // as 0.7.12/0.7.24. Host panel only, as 0.7.13:
        // boot lockscreen is native, unlock by touch.
        // 0.7.27: fbwait open fixed in qemu guest_fs (the
        // in-tree check fell back to the host /sys node, so
        // the intercept was skipped and SF could not open
        // wait_for_fb_*; early-suspend was dead, which is
        // why guest KEY_POWER blanked and never resumed).
        // With SF's fb-wait thread alive, send KEY_POWER to
        // the guest native PhoneWindowManager (AE shape):
        // sleep shows native lockscreen on wake. Host
        // screenOff only blanks the preview meanwhile.
        // 0.7.28: stateful fbwait -- host screen state file
        // feeds qemu wait_for_fb_sleep/wake transitions.
        writeScreenState(off);
        feedFbwait(off);
        append("input: power -> KEY_POWER to guest (native lockscreen)\n");
        sendKey(116);
        if (!off) wakeWatchdog();
        // 0.7.13 field: not stuck anymore but no lockscreen:
        // provisioned is erased by PM every boot (uid 0) and
        // host-panel wake gives guest no wake event. On wake,
        // re-send PROVISION so helper re-puts provisioned and
        // disable+reenable forces keyguard show.
        if (false) {
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        spawnGuest("am-provision-wake",
                            "/system/bin/app_process",
                            new String[]{"/system/bin",
                                "com.android.commands.am.Am",
                                "broadcast", "-a",
                                "com.yongshuai.paxdroid.PROVISION"},
                            1000, 1000, null,
                            java.util.Collections.singletonMap(
                                "CLASSPATH",
                                "/system/framework/am.jar"));
                        append("input: wake provision broadcast"
                            + " sent (keyguard show)\n");
                        sendSystemStateBroadcasts("wake");
                    } catch (Exception e) {
                        append("[input wake provision failed: "
                            + e + "]\n");
                    }
                }
            }).start();
        }
    }

    // After wake, flips must resume within a few seconds.
    // If SF stayed blanked (0.7.4 flips frozen), force a
    // redraw via the proven am HOME path and log it; the
    // keyguard window, when present, stays on top.
    private void wakeWatchdog() {
        final long flipsAtWake = fbFlipsSeen;
        new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(3500); }
                catch (Exception ignored) {}
                if (screenOff) return;
                if (fbFlipsSeen == flipsAtWake) {
                    // Log only: resending POWER would sleep
                    // the guest again in the native shape.
                    append("input: wake flips stalled at "
                        + flipsAtWake + " (no resend)\n");
                } else if (fbFlipsSeen - flipsAtWake < 10) {
                    // 0.7.29 inverted-power wakes moved flips
                    // only +4/+5 vs +44/+47 for real wakes;
                    // do not call that resumed.
                    append("input: wake flips weak ("
                        + flipsAtWake + " -> " + fbFlipsSeen
                        + ", possible inverted power)\n");
                } else {
                    append("input: wake flips resumed ("
                        + flipsAtWake + " -> " + fbFlipsSeen
                        + ")\n");
                }
                // 0.7.30 field: cycles 1-3 unlocked, cycle 4
                // wake flips weak (416->418), flip 419 nz1=0,
                // swipes delivered, no flips; next host "off"
                // woke the guest (wakeWhenReadyLocked in the
                // off segment) -- inverted from then on.
                // Cause: GB keyguard poke lock SHORT_TIMEOUT
                // re-sleeps the guest ~6s after wake if the
                // slider is not touched (mShortKeylightDelay
                // default 6000, then SCREEN_OFF delay 0),
                // while host screenOff stayed false. Seeded
                // short_keylight_delay_ms=3600000 below; as a
                // belt, if the fb is blanked ~9s after wake
                // with weak flips the guest re-slept on its
                // own: resync host to off (state file off,
                // preview blank) so the next Power press
                // wakes instead of inverting.
                try { Thread.sleep(6000); }
                catch (Exception ignored) {}
                if (!screenOff && fbBlanked
                        && fbFlipsSeen - flipsAtWake < 10) {
                    screenOff = true;
                    writeScreenState(true);
                    append("input: guest re-slept after wake"
                        + " (fb blanked, flips weak); host"
                        + " resynced off, press Power to wake\n");
                    blankFbSurface();
                }
            }
        }).start();
    }

    // 0.7.4 field: pre-seeded settings.db never survived
    // first boot -- PackageManager first scan reported
    // "System package com.android.providers.settings has
    // changed from uid: 0 to 1000; old data erased" and
    // deleted the seeded db; provider recreated it
    // without device_provisioned ("Device not
    // provisioned" in log), so keyguard stayed
    // suppressed despite the seed. Inject after
    // bootCompleted instead: provider's file observer
    // reloads caches on external modification (seen in
    // log), and KeyguardViewMediator re-reads the
    // setting on each show attempt.
    private void injectProvisionedPostBoot() {
        if (provisionedInjected) return;
        provisionedInjected = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(2000); }
                catch (Exception ignored) {}
                try {
                    File dbf = new File(guestRoot(),
                        "data/data/com.android.providers.settings"
                        + "/databases/settings.db");
                    if (!dbf.isFile()) {
                        append("[taming post-boot provisioned:"
                            + " settings.db missing]\n");
                        return;
                    }
                    android.database.sqlite.SQLiteDatabase db =
                        android.database.sqlite.SQLiteDatabase
                            .openDatabase(dbf.getAbsolutePath(),
                                null,
                                android.database.sqlite
                                    .SQLiteDatabase.OPEN_READWRITE);
                    db.execSQL("INSERT OR REPLACE INTO"
                        + " secure(name,value) VALUES"
                        + "('device_provisioned','1')");
                    db.execSQL("INSERT OR REPLACE INTO"
                        + " secure(name,value) VALUES"
                        + "('lock_screen_disabled','0')");
                    // Menu panel black-empty (0.7.4 field,
                    // before any Power press; separate from
                    // keyguard): panel background draws,
                    // contents never appear -- window open
                    // animation stalls mid-way in this SF
                    // shape. Disable window/transition
                    // animation scales so menus/dialogs
                    // appear in final state immediately.
                    db.execSQL("INSERT OR REPLACE INTO"
                        + " system(name,value) VALUES"
                        + "('window_animation_scale','0')");
                    db.execSQL("INSERT OR REPLACE INTO"
                        + " system(name,value) VALUES"
                        + "('transition_animation_scale','0')");
                    db.close();
                    append("taming: post-boot device_provisioned=1"
                        + " injected (PM erases pre-seed on"
                        + " first scan)\n");
                    // 0.7.7 field: direct db write still
                    // "Device not provisioned" -- PMS erases
                    // data dirs whose owner reads uid 0 every
                    // boot, and host db writes fire no
                    // ContentObserver, so keyguard keeps
                    // cached 0. Write through the provider
                    // from inside the guest (helper dex via
                    // app_process) so observers fire, the
                    // same shape SetupWizard completion uses
                    // in SENSES (wizard not parked there).
                    // 0.7.10 field: app_process helper died
                    // SecurityException "Unable to find app
                    // for caller when getting content
                    // provider settings" -- AMS serves
                    // providers only to registered
                    // processes. Helper is now a system/app
                    // package (seeded pre-boot); trigger its
                    // receiver via am broadcast.
                    spawnGuest("am-provision",
                        "/system/bin/app_process",
                        new String[]{"/system/bin",
                            "com.android.commands.am.Am",
                            "broadcast", "-a",
                            "com.yongshuai.paxdroid.PROVISION"},
                        1000, 1000, null,
                        java.util.Collections.singletonMap(
                            "CLASSPATH",
                            "/system/framework/am.jar"));
                    append("taming: provisioned broadcast sent"
                        + " (system/app receiver)\n");
                    sendSystemStateBroadcasts("boot");
                } catch (Exception e) {
                    append("[taming post-boot provisioned"
                        + " failed: " + e + "]\n");
                }
            }
        }).start();
    }


    // 0.7.15 field: restrictedInput=true (keyguard showing,
    // swipe unlock worked) but no lockscreen UI drawn --
    // wallpaper only, user correction. And ANY_DATA_STATE
    // from helper uid 10051 died SecurityException
    // (protected broadcast), active stayed null.
    // Host am runs at uid 1000 (system): protected
    // broadcasts accept it. Send SCREEN_ON so mediator /
    // update-monitor screen-on paths run (guest never got
    // a real screen-on: host owns panel, early-suspend
    // deadlocks), ANY_DATA_STATE CONNECTED into the
    // mobile tracker, then dumpsys window windows as the
    // keyguard-window probe (layer/frame/shown state).
    private void sendSystemStateBroadcasts(final String why) {
        new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(2500); }
                catch (Exception ignored) {}
                try {
                    spawnGuest("am-screen-on-" + why,
                        "/system/bin/app_process",
                        new String[]{"/system/bin",
                            "com.android.commands.am.Am",
                            "broadcast", "-a",
                            "android.intent.action.SCREEN_ON"},
                        1000, 1000, null,
                        java.util.Collections.singletonMap(
                            "CLASSPATH",
                            "/system/framework/am.jar"));
                    append("system-broadcast: SCREEN_ON sent ("
                        + why + ", uid1000)\n");
                    spawnGuest("am-mobile-" + why,
                        "/system/bin/app_process",
                        new String[]{"/system/bin",
                            "com.android.commands.am.Am",
                            "broadcast", "-a",
                            "android.intent.action.ANY_DATA_STATE",
                            "--es", "state", "CONNECTED",
                            "--es", "apnType", "default",
                            "--es", "iface", "eth0"},
                        1000, 1000, null,
                        java.util.Collections.singletonMap(
                            "CLASSPATH",
                            "/system/framework/am.jar"));
                    append("system-broadcast: ANY_DATA_STATE"
                        + " CONNECTED sent (" + why
                        + ", uid1000)\n");
                } catch (Exception e) {
                    append("[system-broadcast failed: " + e
                        + "]\n");
                }
                if (!"boot".equals(why)) return;
                try { Thread.sleep(800); }
                catch (Exception ignored) {}
                try {
                    spawnGuest("dumpsys-keyguard-" + why,
                        "/system/bin/dumpsys",
                        new String[]{"window", "windows"},
                        1000, 1000, null);
                    append("probe: dumpsys window windows ("
                        + why + ")\n");
                } catch (Exception e) {
                    append("[dumpsys keyguard failed: " + e
                        + "]\n");
                }
            }
        }).start();
    }

    // 0.7.1 field: HOME 172 sent repeatedly, guest-touch.kl
    // loaded by EventHub, yet guest never went home (GB
    // PhoneWindowManager HOME path inert in this shape).
    // Host sends key plus am HOME intent, the same proven
    // path desktop recovery uses.
    private void goHome() {
        if (!guestRunning) { append("input: home ignored (guest not running)\n"); return; }
        sendKey(172);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    spawnGuest("am-home", "/system/bin/app_process",
                        new String[]{"/system/bin",
                            "com.android.commands.am.Am", "start",
                            "-a", "android.intent.action.MAIN",
                            "-c", "android.intent.category.HOME"},
                        1000, 1000, null,
                        java.util.Collections.singletonMap(
                            "CLASSPATH",
                            "/system/framework/am.jar"));
                    append("input: home intent sent\n");
                } catch (Exception e) {
                    append("[input home intent failed: " + e
                        + "]\n");
                }
            }
        }).start();
    }

    private TextView statusView;
    private View logScroll;

    private void setStatus(final String state) {
        guestState = state;
        runOnUiThread(new Runnable() {
            @Override public void run() {
                android.app.ActivityManager am =
                    (android.app.ActivityManager)
                    getSystemService(Context.ACTIVITY_SERVICE);
                android.app.ActivityManager.MemoryInfo mi =
                    new android.app.ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                long freeMb = mi.availMem / (1024 * 1024);
                boolean tree = new File(guestRoot(),
                    "system/bin/servicemanager").exists();
                if (statusView != null)
                    statusView.setText("PaxDroid \u00b7 " + state
                        + (tree ? "" : " \u00b7 no tree")
                        + " \u00b7 " + freeMb + " MB free");
            }
        });
    }

    private void confirmClearData() {
        new android.app.AlertDialog.Builder(this)
            .setTitle("Clear guest data?")
            .setMessage("Guest settings and installed apps "
                + "will be erased. Stop the guest first.")
            .setPositiveButton("Clear",
                new android.content.DialogInterface
                    .OnClickListener() {
                @Override public void onClick(
                        android.content.DialogInterface d, int w) {
                    new Thread(new Runnable() {
                        @Override public void run() {
                            clearGuestData();
                        }
                    }).start();
                }
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    // Bottom-strip key glyphs, line-drawn in the AE
    // HoloNavigation shape (u-turn back, house home, menu
    // bars, power arc) with a soft halo and press glow.
    // Drawn here; no AE assets or fonts.
    private class NavGlyphView extends View {
        private final int kind;
        NavGlyphView(Context c, int kind) {
            super(c);
            this.kind = kind;
            setClickable(true);
            setFocusable(true);
        }
        @Override protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }
        @Override protected void onDraw(
                android.graphics.Canvas cv) {
            float den = getResources()
                .getDisplayMetrics().density;
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float r = 13 * den;
            android.graphics.Paint p =
                new android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG);
            if (isPressed()) {
                p.setStyle(android.graphics.Paint.Style.FILL);
                p.setColor(0x1F7BD8BE);
                cv.drawCircle(cx, cy, 24 * den, p);
            }
            p.setStyle(android.graphics.Paint.Style.STROKE);
            p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            p.setStrokeJoin(android.graphics.Paint.Join.ROUND);
            // M3: single 2dp stroke in onSurfaceVariant,
            // primary while pressed; no halo.
            for (int pass = 0; pass < 1; pass++) {
                p.setStrokeWidth(2f * den);
                p.setColor(isPressed()
                    ? 0xFF7BD8BE : 0xFFBFC9C3);
                android.graphics.Path path =
                    new android.graphics.Path();
                if (kind == 0) { // back: u-turn arrow
                    path.moveTo(cx - 2 * den, cy - r);
                    path.lineTo(cx - r, cy - 4 * den);
                    path.lineTo(cx - 2 * den, cy + 2 * den);
                    cv.drawPath(path, p);
                    path.reset();
                    path.moveTo(cx - r, cy - 4 * den);
                    path.lineTo(cx + 6 * den, cy - 4 * den);
                    path.arcTo(new android.graphics.RectF(
                        cx - 2 * den, cy - 4 * den,
                        cx + r, cy + r), -90, 180, false);
                    path.lineTo(cx - 6 * den, cy + r - 4 * den);
                    cv.drawPath(path, p);
                } else if (kind == 1) { // home: house outline
                    path.moveTo(cx - r, cy);
                    path.lineTo(cx, cy - r);
                    path.lineTo(cx + r, cy);
                    cv.drawPath(path, p);
                    path.reset();
                    path.moveTo(cx - 8 * den, cy - 3 * den);
                    path.lineTo(cx - 8 * den, cy + r);
                    path.lineTo(cx + 8 * den, cy + r);
                    path.lineTo(cx + 8 * den, cy - 3 * den);
                    cv.drawPath(path, p);
                } else if (kind == 2) { // menu: three bars
                    for (int i = -1; i <= 1; i++)
                        cv.drawLine(cx - 9 * den,
                            cy + i * 7 * den,
                            cx + 9 * den, cy + i * 7 * den, p);
                } else { // power: arc + stem
                    path.arcTo(new android.graphics.RectF(
                        cx - r, cy - r + 2 * den,
                        cx + r, cy + r + 2 * den),
                        -55, 290, true);
                    cv.drawPath(path, p);
                    cv.drawLine(cx, cy - r - 2 * den,
                        cx, cy + 2 * den, p);
                }
            }
        }
    }


    // Host screen-off field (0.7.22): phone display sleeps,
    // guest looks stuck and touch stops answering. AE shape:
    // keepScreenOn on VM window + fake guest power nodes, guest
    // never told to sleep. We also hold a partial wake lock
    // while guest runs so manual host screen-off / doze does
    // not freeze binderd/qemu/input threads; no POWER is sent
    // to guest (early-suspend deadlocks SF, 0.7.12).
    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                android.os.PowerManager pm =
                    (android.os.PowerManager) getSystemService(
                        Context.POWER_SERVICE);
                wakeLock = pm.newWakeLock(
                    android.os.PowerManager.PARTIAL_WAKE_LOCK,
                    "PaxDroid:guest");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) wakeLock.acquire();
            append("host: wake lock held (guest stays awake)\n");
        } catch (Exception e) {
            append("[host wake lock failed: " + e + "]\n");
        }
    }
    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld())
                wakeLock.release();
        } catch (Exception ignored) {}
    }
    @Override protected void onResume() {
        super.onResume();
        getWindow().addFlags(android.view.WindowManager
            .LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (guestRunning) {
            acquireWakeLock();
            // Screen-off mid-touch leaves touchDown latched and
            // guest sees a finger that never lifts: input dead.
            // Resync with an empty MT lift on return.
            if (touchDown) {
                sendEvBatch(new int[][]{
                    {1, 330, 0}, {0, 2, 0}, {0, 0, 0}});
                touchDown = false;
                append("input: touch resync lift on resume\n");
            }
            append("host: resumed, guest kept awake"
                + " (no POWER to guest)\n");
            // 0.7.29 field: resume SCREEN_ON broadcast landed
            // while guest was power-off/inverted and fed the
            // desync. Boot broadcasts only; native wake comes
            // from KEY_POWER alone (AE shape).
        }
    }
    @Override protected void onPause() {
        super.onPause();
        if (guestRunning)
            append("host: paused/screen off, wake lock keeps"
                + " guest running\n");
    }

    // --- Home guest list (0.7.33) ---
    private LinearLayout homeList;
    private View navBarView;
    private View hairlineView;
    private View homeMenuBtn;
    private android.widget.FrameLayout rootFrame;
    private View guestSheetView;
    private View guestSettingsView;
    private View globalSettingsView;
    private LinearLayout guestSettingsBody;
    private LinearLayout globalSettingsBody;
    private String settingsSlot = "guest";
    private volatile String probeState =
        "Stage 0: uname + path translation, not run yet";
    private volatile String activeGuest = "guest";
    private volatile String importGuest = "guest";

    private java.util.List<String> guestSlots() {
        java.util.List<String> out =
            new java.util.ArrayList<String>();
        String[] names = getFilesDir().list();
        java.util.List<String> found =
            new java.util.ArrayList<String>();
        if (names != null) for (String n : names) {
            if (n.equals("guest") || n.matches("guest[0-9]+"))
                if (new File(new File(getFilesDir(), n),
                        "system/bin/servicemanager").exists())
                    found.add(n);
        }
        java.util.Collections.sort(found,
            new java.util.Comparator<String>() {
            @Override public int compare(String a, String b) {
                return guestSlotNum(a) - guestSlotNum(b);
            }
        });
        out.addAll(found);
        return out;
    }
    private int guestSlotNum(String s) {
        if (s.equals("guest")) return 1;
        try { return Integer.parseInt(s.substring(5)); }
        catch (Exception e) { return 99; }
    }
    private String firstEmptyGuestSlot() {
        java.util.List<String> have = guestSlots();
        if (!have.contains("guest")) return "guest";
        for (int i = 2; ; i++)
            if (!have.contains("guest" + i)) return "guest" + i;
    }
    private String guestProp(String slot, String key) {
        File f = new File(new File(getFilesDir(), slot),
            "system/build.prop");
        if (!f.exists()) return null;
        try {
            java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.FileReader(f));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith(key + "=")) {
                    br.close();
                    return line.substring(key.length() + 1).trim();
                }
            }
            br.close();
        } catch (Exception ignored) {}
        return null;
    }
    private void enterGuestScreen() {
        if (homeView != null) homeView.setVisibility(View.GONE);
        if (navBarView != null)
            navBarView.setVisibility(View.VISIBLE);
        if (hairlineView != null)
            hairlineView.setVisibility(View.VISIBLE);
    }
    // --- Material Design 3 tokens (0.7.35) ---
    // Checked against m3.material.io: color roles,
    // typography type scale, shape corner scale, top
    // app bar, FAB, cards, lists, icon buttons, grids
    // & spacing (48dp targets). Dark scheme roles from
    // a teal seed; every fill paired with its on-role.
    private static final int M3_SURFACE = 0xFF101613;
    private static final int M3_SURFACE_CONTAINER_LOW =
        0xFF181E1B;
    private static final int M3_SURFACE_CONTAINER =
        0xFF1C2320;
    private static final int M3_SURFACE_CONTAINER_HIGH =
        0xFF262E2A;
    private static final int M3_ON_SURFACE = 0xFFDFE8E3;
    private static final int M3_ON_SURFACE_VARIANT =
        0xFFBFC9C3;
    private static final int M3_OUTLINE_VARIANT =
        0xFF3F4944;
    private static final int M3_PRIMARY = 0xFF7BD8BE;
    private static final int M3_ON_PRIMARY = 0xFF00382C;
    private static final int M3_PRIMARY_CONTAINER =
        0xFF005143;
    private static final int M3_ON_PRIMARY_CONTAINER =
        0xFF97F5DA;
    private static final int M3_SECONDARY_CONTAINER =
        0xFF3B4A44;
    private static final int M3_ON_SECONDARY_CONTAINER =
        0xFFD7E6DD;
    private static final int M3_ERROR = 0xFFFFB4AB;
    private int dp(float v) {
        return Math.round(v * getResources()
            .getDisplayMetrics().density);
    }
    // M3 type scale: size sp, medium = Roboto Medium.
    private void m3Type(TextView t, float sp, boolean medium,
            int color) {
        t.setTextSize(sp);
        t.setTypeface(medium
            ? android.graphics.Typeface.create(
                "sans-serif-medium",
                android.graphics.Typeface.NORMAL)
            : android.graphics.Typeface.DEFAULT);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
    }
    private android.graphics.drawable.Drawable m3Shape(
            int color, float radiusDp) {
        android.graphics.drawable.GradientDrawable g =
            new android.graphics.drawable.GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }
    // State layer: bounded ripple in the on-color at
    // pressed opacity over the container shape.
    private android.graphics.drawable.Drawable m3Ripple(
            int color, float radiusDp, int rippleColor) {
        android.graphics.drawable.RippleDrawable r =
            new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(
                    rippleColor),
                m3Shape(color, radiusDp),
                m3Shape(0xFFFFFFFF, radiusDp));
        return r;
    }
    private static final int ICON_SETTINGS = 0;
    private static final int ICON_PLAY = 1;
    private static final int ICON_ADD = 2;
    private static final int ICON_BACK = 3;
    private static final int ICON_STOP = 4;
    private static final int ICON_DOWNLOAD = 5;
    private static final int ICON_LIST = 6;
    private static final int ICON_COPY = 7;
    private static final int ICON_DELETE = 8;
    private static final int ICON_INFO = 9;
    private static final int ICON_PHONE = 10;
    private static final int ICON_MORE = 11;
    // Material Symbols shape language, self-drawn
    // 24dp glyphs; no asset files.
    private class M3IconView extends View {
        private final int kind;
        private final int color;
        M3IconView(int kind, int color) {
            super(MainActivity.this);
            this.kind = kind;
            this.color = color;
            setClickable(true);
            setFocusable(true);
        }
        @Override protected void onDraw(
                android.graphics.Canvas cv) {
            float den = getResources()
                .getDisplayMetrics().density;
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            android.graphics.Paint p =
                new android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG);
            p.setColor(color);
            p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            p.setStrokeJoin(android.graphics.Paint.Join.ROUND);
            if (kind == ICON_SETTINGS) {
                p.setStyle(android.graphics.Paint.Style.FILL);
                for (int i = 0; i < 8; i++) {
                    cv.save();
                    cv.rotate(i * 45f, cx, cy);
                    cv.drawRoundRect(new android.graphics
                        .RectF(cx - 2.2f * den, cy - 11 * den,
                        cx + 2.2f * den, cy - 7 * den),
                        1.2f * den, 1.2f * den, p);
                    cv.restore();
                }
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(2.6f * den);
                cv.drawCircle(cx, cy, 6.6f * den, p);
                p.setStyle(android.graphics.Paint.Style.FILL);
                cv.drawCircle(cx, cy, 2.1f * den, p);
            } else if (kind == ICON_PLAY) {
                p.setStyle(android.graphics.Paint.Style.FILL);
                android.graphics.Path path =
                    new android.graphics.Path();
                path.moveTo(cx - 5 * den, cy - 8 * den);
                path.lineTo(cx + 8 * den, cy);
                path.lineTo(cx - 5 * den, cy + 8 * den);
                path.close();
                cv.drawPath(path, p);
            } else if (kind == ICON_ADD) {
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(2.2f * den);
                cv.drawLine(cx - 8 * den, cy,
                    cx + 8 * den, cy, p);
                cv.drawLine(cx, cy - 8 * den,
                    cx, cy + 8 * den, p);
            } else if (kind == ICON_BACK) {
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(2.2f * den);
                android.graphics.Path path =
                    new android.graphics.Path();
                path.moveTo(cx + 9 * den, cy);
                path.lineTo(cx - 8 * den, cy);
                path.moveTo(cx - 2 * den, cy - 6 * den);
                path.lineTo(cx - 8 * den, cy);
                path.lineTo(cx - 2 * den, cy + 6 * den);
                cv.drawPath(path, p);
            } else if (kind == ICON_STOP) {
                p.setStyle(android.graphics.Paint.Style.FILL);
                cv.drawRoundRect(new android.graphics.RectF(
                    cx - 7 * den, cy - 7 * den,
                    cx + 7 * den, cy + 7 * den),
                    2 * den, 2 * den, p);
            } else if (kind == ICON_DOWNLOAD) {
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(2.2f * den);
                android.graphics.Path path =
                    new android.graphics.Path();
                path.moveTo(cx, cy - 9 * den);
                path.lineTo(cx, cy + 4 * den);
                path.moveTo(cx - 5 * den, cy - 1 * den);
                path.lineTo(cx, cy + 4 * den);
                path.lineTo(cx + 5 * den, cy - 1 * den);
                path.moveTo(cx - 8 * den, cy + 9 * den);
                path.lineTo(cx + 8 * den, cy + 9 * den);
                cv.drawPath(path, p);
            } else if (kind == ICON_LIST) {
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(2.2f * den);
                for (int i = -1; i <= 1; i++) {
                    float y = cy + i * 6 * den;
                    cv.drawLine(cx - 2 * den, y,
                        cx + 9 * den, y, p);
                    p.setStyle(android.graphics.Paint.Style.FILL);
                    cv.drawCircle(cx - 7 * den, y, 1.6f * den, p);
                    p.setStyle(android.graphics.Paint
                        .Style.STROKE);
                }
            } else if (kind == ICON_COPY) {
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(2f * den);
                cv.drawRoundRect(new android.graphics.RectF(
                    cx - 3 * den, cy - 3 * den,
                    cx + 9 * den, cy + 9 * den),
                    2 * den, 2 * den, p);
                android.graphics.Path path =
                    new android.graphics.Path();
                path.moveTo(cx + 3 * den, cy - 3 * den);
                path.lineTo(cx + 3 * den, cy - 7 * den);
                path.arcTo(new android.graphics.RectF(
                    cx - 1 * den, cy - 9 * den,
                    cx + 3 * den, cy - 5 * den),
                    0, -90, false);
                path.lineTo(cx - 7 * den, cy - 9 * den);
                path.arcTo(new android.graphics.RectF(
                    cx - 9 * den, cy - 9 * den,
                    cx - 5 * den, cy - 5 * den),
                    -90, -90, false);
                path.lineTo(cx - 9 * den, cy + 3 * den);
                cv.drawPath(path, p);
            } else if (kind == ICON_DELETE) {
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(2f * den);
                android.graphics.Path path =
                    new android.graphics.Path();
                path.moveTo(cx - 8 * den, cy - 6 * den);
                path.lineTo(cx + 8 * den, cy - 6 * den);
                path.moveTo(cx - 3 * den, cy - 6 * den);
                path.lineTo(cx - 3 * den, cy - 9 * den);
                path.lineTo(cx + 3 * den, cy - 9 * den);
                path.lineTo(cx + 3 * den, cy - 6 * den);
                path.moveTo(cx - 6 * den, cy - 6 * den);
                path.lineTo(cx - 5 * den, cy + 9 * den);
                path.lineTo(cx + 5 * den, cy + 9 * den);
                path.lineTo(cx + 6 * den, cy - 6 * den);
                path.moveTo(cx, cy - 2 * den);
                path.lineTo(cx, cy + 5 * den);
                cv.drawPath(path, p);
            } else if (kind == ICON_PHONE) {
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(2f * den);
                cv.drawRoundRect(new android.graphics.RectF(
                    cx - 6 * den, cy - 10 * den,
                    cx + 6 * den, cy + 10 * den),
                    2 * den, 2 * den, p);
                p.setStyle(android.graphics.Paint.Style.FILL);
                cv.drawCircle(cx, cy + 6.5f * den,
                    1.4f * den, p);
            } else if (kind == ICON_MORE) {
                p.setStyle(android.graphics.Paint.Style.FILL);
                for (int i = -1; i <= 1; i++)
                    cv.drawCircle(cx, cy + i * 7 * den,
                        2 * den, p);
            } else { // info
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(2f * den);
                cv.drawCircle(cx, cy, 9 * den, p);
                p.setStyle(android.graphics.Paint.Style.FILL);
                cv.drawCircle(cx, cy - 4.5f * den,
                    1.6f * den, p);
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(2.2f * den);
                cv.drawLine(cx, cy - 1 * den,
                    cx, cy + 5.5f * den, p);
            }
        }
    }
    // Standard icon button: 48dp target, 24dp glyph,
    // state-layer ripple clipped to a full circle.
    private M3IconView m3IconButton(int kind, int color,
            String desc) {
        M3IconView v = new M3IconView(kind, color);
        v.setContentDescription(desc);
        v.setBackground(m3Ripple(0x00000000, 24,
            (color & 0x00FFFFFF) | 0x1F000000));
        v.setLayoutParams(new LinearLayout.LayoutParams(
            dp(48), dp(48)));
        return v;
    }
    private void rebuildHomeList() {
        if (homeList == null) return;
        homeList.removeAllViews();
        java.util.List<String> slots = guestSlots();
        if (slots.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No guest yet\n"
                + "Tap + to import the stock factory zip");
            m3Type(empty, 16, false, M3_ON_SURFACE_VARIANT);
            empty.setGravity(android.view.Gravity.CENTER);
            empty.setPadding(dp(16), dp(48), dp(16), dp(48));
            homeList.addView(empty,
                new LinearLayout.LayoutParams(-1,-2));
            return;
        }
        for (final String slot : slots) {
            String rel = guestProp(slot, "ro.build.version.release");
            String sdk = guestProp(slot, "ro.build.version.sdk");
            String model = guestProp(slot, "ro.product.model");
            if (rel == null) rel = "2.3";
            if (sdk == null) sdk = "10";
            if (model == null) model = "Nexus S";
            // M3 filled card: surfaceContainerLow,
            // medium shape (12dp), 16dp padding, 8dp gap.
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(88));
            row.setPadding(dp(16), dp(12), dp(4), dp(12));
            row.setBackground(m3Ripple(
                M3_SURFACE_CONTAINER_LOW, 12,
                (M3_ON_SURFACE & 0x00FFFFFF) | 0x14000000));
            row.setClickable(true);
            row.setFocusable(true);
            // Leading avatar: 40dp, secondaryContainer.
            TextView badge = new TextView(this);
            badge.setText(rel.length() > 3 ? rel.substring(0, 3) : rel);
            m3Type(badge, 14, true, M3_ON_SECONDARY_CONTAINER);
            badge.setGravity(android.view.Gravity.CENTER);
            badge.setBackground(m3Shape(
                M3_SECONDARY_CONTAINER, 20));
            row.addView(badge, new LinearLayout.LayoutParams(
                dp(40), dp(40)));
            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView name = new TextView(this);
            name.setText(model + " \u00b7 Android " + rel
                + (slot.equals("guest") ? ""
                   : " (" + slot + ")"));
            m3Type(name, 16, true, M3_ON_SURFACE);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils
                .TruncateAt.END);
            texts.addView(name);
            boolean live = guestRunning && slot.equals(activeGuest);
            TextView spec = new TextView(this);
            spec.setText("480\u00d7800 \u00b7 API " + sdk
                + " \u00b7 " + (live
                    ? (guestGreen ? "Running" : "Starting")
                    : "Stopped"));
            m3Type(spec, 14, false, M3_ON_SURFACE_VARIANT);
            spec.setSingleLine(true);
            spec.setEllipsize(android.text.TextUtils
                .TruncateAt.END);
            LinearLayout.LayoutParams specLp =
                new LinearLayout.LayoutParams(-2,-2);
            specLp.topMargin = dp(2);
            texts.addView(spec, specLp);
            LinearLayout.LayoutParams textsLp =
                new LinearLayout.LayoutParams(0,-2,1f);
            textsLp.leftMargin = dp(16);
            row.addView(texts, textsLp);
            View lamp = new View(this);
            android.graphics.drawable.GradientDrawable lampBg =
                new android.graphics.drawable.GradientDrawable();
            lampBg.setShape(android.graphics.drawable
                .GradientDrawable.OVAL);
            lampBg.setColor(live
                ? (guestGreen ? 0xFF2E7D32 : 0xFFF9A825)
                : 0xFFD32F2F);
            lamp.setBackground(lampBg);
            LinearLayout.LayoutParams lampLp =
                new LinearLayout.LayoutParams(dp(8), dp(8));
            lampLp.leftMargin = dp(8);
            lampLp.rightMargin = dp(4);
            row.addView(lamp, lampLp);
            // Filled icon button: 40dp primary container
            // inside a 48dp target, onPrimary glyph.
            android.widget.FrameLayout playWrap =
                new android.widget.FrameLayout(this);
            View playBgView = new View(this);
            playBgView.setBackground(m3Shape(M3_PRIMARY, 20));
            android.widget.FrameLayout.LayoutParams pbLp =
                new android.widget.FrameLayout.LayoutParams(
                    dp(40), dp(40));
            pbLp.gravity = android.view.Gravity.CENTER;
            playWrap.addView(playBgView, pbLp);
            M3IconView play = new M3IconView(
                ICON_PLAY, M3_ON_PRIMARY);
            play.setContentDescription("Start guest " + slot);
            play.setBackground(m3Ripple(0x00000000, 24,
                (M3_ON_PRIMARY & 0x00FFFFFF) | 0x1F000000));
            playWrap.addView(play,
                new android.widget.FrameLayout.LayoutParams(
                    dp(48), dp(48)));
            row.addView(playWrap, new LinearLayout.LayoutParams(
                dp(48), dp(48)));
            M3IconView menu = m3IconButton(ICON_SETTINGS,
                M3_ON_SURFACE_VARIANT,
                "Guest settings " + slot);
            row.addView(menu);
            View.OnClickListener start = new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (guestRunning && !slot.equals(activeGuest)) {
                        Toast.makeText(MainActivity.this,
                            "Stop the running guest first",
                            Toast.LENGTH_SHORT).show();
                        return;
                    }
                    activeGuest = slot;
                    enterGuestScreen();
                    if (!guestRunning) new Thread(new Runnable() {
                        @Override public void run() { startStage2(); }
                    }).start();
                }
            };
            play.setOnClickListener(start);
            View.OnClickListener openSettings =
                new View.OnClickListener() {
                @Override public void onClick(View v) {
                    openGuestSettings(slot);
                }
            };
            row.setOnClickListener(openSettings);
            menu.setOnClickListener(openSettings);
            LinearLayout.LayoutParams rowLp =
                new LinearLayout.LayoutParams(-1,-2);
            rowLp.bottomMargin = dp(8);
            homeList.addView(row, rowLp);
        }
    }


    // --- Settings pages (0.7.34) ---
    // Shape checked against guest-list emulator apps on
    // GitHub (NestBox machine cards + separate Settings
    // screen; AEmulator-Plus per-VM settings): home keeps
    // one global settings entry, each guest row opens that
    // guest's own settings page, actions live inside the
    // page grouped, no popup menu over the home list.
    private View settingsShell(LinearLayout body) {
        android.widget.FrameLayout root =
            new android.widget.FrameLayout(this);
        root.setBackgroundColor(M3_SURFACE);
        ScrollView sc = new ScrollView(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, 0, 0, dp(24));
        sc.addView(body, new android.widget.FrameLayout
            .LayoutParams(-1,-2));
        root.addView(sc, new android.widget.FrameLayout
            .LayoutParams(-1,-1));
        root.setVisibility(View.GONE);
        return root;
    }
    // Small top app bar: 64dp, leading icon button,
    // titleLarge headline, labelMedium subtitle.
    private void settingsHeader(LinearLayout body, String title,
            String subtitle) {
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(android.view.Gravity.CENTER_VERTICAL);
        top.setPadding(dp(4), 0, dp(16), 0);
        M3IconView back = m3IconButton(ICON_BACK,
            M3_ON_SURFACE, "Back");
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                closeSettings();
            }
        });
        top.addView(back);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        m3Type(t, 22, false, M3_ON_SURFACE);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(t);
        if (subtitle != null) {
            TextView st = new TextView(this);
            st.setText(subtitle);
            m3Type(st, 12, true, M3_ON_SURFACE_VARIANT);
            st.setSingleLine(true);
            st.setEllipsize(android.text.TextUtils
                .TruncateAt.END);
            texts.addView(st);
        }
        LinearLayout.LayoutParams lp =
            new LinearLayout.LayoutParams(0,-2,1f);
        lp.leftMargin = dp(4);
        top.addView(texts, lp);
        body.addView(top, new LinearLayout.LayoutParams(
            -1, dp(64)));
    }
    // Section header: titleSmall in primary, 16dp
    // leading padding (Android settings shape).
    private void settingsSection(LinearLayout body, String name) {
        TextView t = new TextView(this);
        t.setText(name);
        m3Type(t, 14, true, M3_PRIMARY);
        t.setPadding(dp(16), dp(24), dp(16), dp(8));
        body.addView(t, new LinearLayout.LayoutParams(-1,-2));
    }
    // M3 list item: 24dp leading icon, bodyLarge
    // headline, bodyMedium supporting text, 16dp
    // horizontal padding, 56/72dp min height,
    // state-layer ripple, no card container.
    private void settingsRow(LinearLayout body, int icon,
            String title, String subtitle, boolean danger,
            View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(subtitle == null ? 56 : 72));
        row.setPadding(dp(16), dp(8), dp(16), dp(8));
        if (click != null) {
            row.setBackground(m3Ripple(0x00000000, 0,
                (M3_ON_SURFACE & 0x00FFFFFF) | 0x14000000));
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(click);
        }
        M3IconView iv = new M3IconView(icon,
            danger ? M3_ERROR : M3_ON_SURFACE_VARIANT);
        iv.setClickable(false);
        iv.setFocusable(false);
        row.addView(iv, new LinearLayout.LayoutParams(
            dp(24), dp(24)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        m3Type(t, 16, false, danger ? M3_ERROR : M3_ON_SURFACE);
        texts.addView(t);
        if (subtitle != null) {
            TextView st = new TextView(this);
            st.setText(subtitle);
            m3Type(st, 14, false, M3_ON_SURFACE_VARIANT);
            LinearLayout.LayoutParams stLp =
                new LinearLayout.LayoutParams(-2,-2);
            stLp.topMargin = dp(2);
            texts.addView(st, stLp);
        }
        LinearLayout.LayoutParams lp =
            new LinearLayout.LayoutParams(0,-2,1f);
        lp.leftMargin = dp(16);
        row.addView(texts, lp);
        body.addView(row, new LinearLayout.LayoutParams(-1,-2));
    }
    private void closeSettings() {
        if (guestSettingsView != null)
            guestSettingsView.setVisibility(View.GONE);
        if (globalSettingsView != null)
            globalSettingsView.setVisibility(View.GONE);
        if (homeView != null)
            homeView.setVisibility(View.VISIBLE);
        rebuildHomeList();
    }
    @Override public void onBackPressed() {
        if (guestSheetView != null) {
            dismissGuestSheet();
            return;
        }
        if ((guestSettingsView != null
                && guestSettingsView.getVisibility() == View.VISIBLE)
            || (globalSettingsView != null
                && globalSettingsView.getVisibility()
                    == View.VISIBLE)) {
            closeSettings();
            return;
        }
        super.onBackPressed();
    }
    private void startGuestSlot(final String slot) {
        if (guestRunning && !slot.equals(activeGuest)) {
            Toast.makeText(this, "Stop the running guest first",
                Toast.LENGTH_SHORT).show();
            return;
        }
        activeGuest = slot;
        if (guestSettingsView != null)
            guestSettingsView.setVisibility(View.GONE);
        enterGuestScreen();
        if (!guestRunning) new Thread(new Runnable() {
            @Override public void run() { startStage2(); }
        }).start();
    }
    private void copyLog() {
        ClipboardManager cm = (ClipboardManager)
            getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText(
            "paxdroid", log.toString()));
        Toast.makeText(this, "copied", Toast.LENGTH_SHORT).show();
    }
    private void showLogs() {
        if (guestSettingsView != null)
            guestSettingsView.setVisibility(View.GONE);
        if (globalSettingsView != null)
            globalSettingsView.setVisibility(View.GONE);
        if (homeView != null) homeView.setVisibility(View.GONE);
        logScroll.setVisibility(View.VISIBLE);
        fbView.setVisibility(View.GONE);
        scheduleLogRender();
    }
    private void openGuestSettings(final String slot) {
        settingsSlot = slot;
        String rel = guestProp(slot, "ro.build.version.release");
        String sdk = guestProp(slot, "ro.build.version.sdk");
        String model = guestProp(slot, "ro.product.model");
        if (rel == null) rel = "2.3";
        if (sdk == null) sdk = "10";
        if (model == null) model = "Nexus S";
        guestSettingsBody.removeAllViews();
        settingsHeader(guestSettingsBody,
            model + " \u00b7 Android " + rel,
            "Guest settings \u00b7 " + slot);
        settingsSection(guestSettingsBody, "Guest");
        settingsRow(guestSettingsBody, ICON_PHONE, "Android " + rel,
            "API " + sdk + " \u00b7 480\u00d7800 \u00b7 imported",
            false, null);
        boolean live = guestRunning && slot.equals(activeGuest);
        settingsRow(guestSettingsBody, ICON_INFO,
            live ? "Running" : "Stopped",
            live ? (guestGreen ? "Desktop reached" : "Starting")
                 : "Not running", false, null);
        settingsSection(guestSettingsBody, "Actions");
        settingsRow(guestSettingsBody, ICON_PLAY, "Start",
            "Boot this guest", false,
            new View.OnClickListener() {
                @Override public void onClick(View v) {
                    startGuestSlot(slot);
                }
            });
        settingsRow(guestSettingsBody, ICON_STOP, "Stop",
            "Stop the running guest", false,
            new View.OnClickListener() {
                @Override public void onClick(View v) {
                    stopGuest();
                    closeSettings();
                }
            });
        settingsRow(guestSettingsBody, ICON_DOWNLOAD, "Import firmware",
            "Replace this guest tree (" + slot + ")", false,
            new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (guestRunning) {
                        Toast.makeText(MainActivity.this,
                            "Stop the running guest first",
                            Toast.LENGTH_SHORT).show();
                        return;
                    }
                    importGuest = slot;
                    Intent i = new Intent(
                        Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(i, REQ_IMPORT);
                }
            });
        settingsSection(guestSettingsBody, "Logs");
        settingsRow(guestSettingsBody, ICON_LIST, "Logs",
            "View host log", false,
            new View.OnClickListener() {
                @Override public void onClick(View v) { showLogs(); }
            });
        settingsRow(guestSettingsBody, ICON_DOWNLOAD, "Log file",
            "Save log to Download", false,
            new View.OnClickListener() {
                @Override public void onClick(View v) {
                    downloadLog();
                }
            });
        settingsRow(guestSettingsBody, ICON_COPY, "Copy log", null, false,
            new View.OnClickListener() {
                @Override public void onClick(View v) { copyLog(); }
            });
        settingsSection(guestSettingsBody, "Data");
        settingsRow(guestSettingsBody, ICON_DELETE, "Clear data",
            "Erase guest settings and installed apps", true,
            new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (guestRunning
                            && !slot.equals(activeGuest)) {
                        Toast.makeText(MainActivity.this,
                            "Stop the running guest first",
                            Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (!guestRunning) activeGuest = slot;
                    confirmClearData();
                }
            });
        guestSettingsView.setVisibility(View.VISIBLE);
        guestSettingsView.bringToFront();
    }
    private void openGlobalSettings() {
        globalSettingsBody.removeAllViews();
        settingsHeader(globalSettingsBody, "Settings",
            "PaxDroid " + versionName());
        settingsSection(globalSettingsBody, "Logs");
        settingsRow(globalSettingsBody, ICON_LIST, "Logs",
            "View host log", false,
            new View.OnClickListener() {
                @Override public void onClick(View v) { showLogs(); }
            });
        settingsRow(globalSettingsBody, ICON_DOWNLOAD, "Log file",
            "Save log to Download", false,
            new View.OnClickListener() {
                @Override public void onClick(View v) {
                    downloadLog();
                }
            });
        settingsRow(globalSettingsBody, ICON_COPY, "Copy log", null, false,
            new View.OnClickListener() {
                @Override public void onClick(View v) { copyLog(); }
            });
        settingsSection(globalSettingsBody, "Diagnostics");
        settingsRow(globalSettingsBody, ICON_LIST,
            "Native engine probe", probeState, false,
            new View.OnClickListener() {
                @Override public void onClick(View v) {
                    runNativeProbe();
                }
            });
        settingsSection(globalSettingsBody, "About");
        settingsRow(globalSettingsBody, ICON_INFO, "PaxDroid",
            versionName(), false, null);
        globalSettingsView.setVisibility(View.VISIBLE);
        globalSettingsView.bringToFront();
    }

    // Native-engine stage 0 probe (reduced 2026-12-18):
    // runs libn64probe.so, which forks an arm64 guest
    // payload under a ptrace supervisor and checks uname
    // answering, /system path translation into the probe
    // tree, and the virtual uid/gid round-trip. Output
    // lands in the host log verbatim
    // (downloadable via Log file); verdict is the probe's
    // own SUP verdict line, never assumed here.
    private void runNativeProbe() {
        if ("Running\u2026".equals(probeState)) return;
        probeState = "Running\u2026";
        openGlobalSettings();
        new Thread(new Runnable() {
            @Override public void run() {
                String verdict = "FAIL (no verdict line)";
                try {
                    String exe = new File(
                        getApplicationInfo().nativeLibraryDir,
                        "libn64probe.so").getAbsolutePath();
                    File root = new File(getFilesDir(),
                        "n64probe-root");
                    append("\n== native probe start ==\n");
                    Process proc = new ProcessBuilder(exe,
                        root.getAbsolutePath())
                        .redirectErrorStream(true).start();
                    java.io.BufferedReader br =
                        new java.io.BufferedReader(
                            new java.io.InputStreamReader(
                                proc.getInputStream(),
                                StandardCharsets.UTF_8));
                    String line;
                    while ((line = br.readLine()) != null) {
                        append("probe: " + line + "\n");
                        if (line.startsWith("SUP verdict"))
                            verdict = line.substring(12);
                    }
                    int rc = proc.waitFor();
                    append("== native probe end rc=" + rc
                        + " ==\n");
                    if (rc != 0 && verdict.endsWith("PASS"))
                        verdict = "FAIL rc=" + rc;
                } catch (Exception e) {
                    append("probe failed to run: " + e + "\n");
                    verdict = "FAIL (" + e + ")";
                }
                probeState = "Stage 0 verdict: " + verdict;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        Toast.makeText(MainActivity.this,
                            probeState, Toast.LENGTH_LONG).show();
                        if (globalSettingsView != null
                            && globalSettingsView
                                .getVisibility() == View.VISIBLE)
                            openGlobalSettings();
                    }
                });
            }
        }).start();
    }

    // M3 modal bottom sheet (m3.material.io bottom
    // sheets specs): scrim, surfaceContainerLow
    // container, extra-large 28dp top corners, drag
    // handle 32x4dp in a 48dp target, list-item rows.
    // Chosen over an M3 menu: seven grouped actions
    // with icons read as a sheet, matching the guest
    // settings page grouping; a menu is for short
    // ungrouped choices anchored to its button.
    private void dismissGuestSheet() {
        if (guestSheetView != null
                && guestSheetView.getParent() != null)
            ((android.view.ViewGroup) guestSheetView
                .getParent()).removeView(guestSheetView);
        guestSheetView = null;
    }
    private View.OnClickListener sheetAction(
            final Runnable r) {
        return new View.OnClickListener() {
            @Override public void onClick(View v) {
                dismissGuestSheet();
                r.run();
            }
        };
    }
    private void showGuestSheet() {
        dismissGuestSheet();
        final android.widget.FrameLayout overlay =
            new android.widget.FrameLayout(this);
        overlay.setBackgroundColor(0x52000000);
        overlay.setClickable(true);
        overlay.setOnClickListener(
            new View.OnClickListener() {
            @Override public void onClick(View v) {
                dismissGuestSheet();
            }
        });
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable bg =
            new android.graphics.drawable.GradientDrawable();
        bg.setColor(M3_SURFACE_CONTAINER_LOW);
        float r = dp(28);
        bg.setCornerRadii(new float[]{
            r, r, r, r, 0, 0, 0, 0});
        sheet.setBackground(bg);
        sheet.setElevation(dp(1));
        sheet.setClickable(true);
        sheet.setPadding(0, 0, 0, dp(16));
        android.widget.FrameLayout handleBox =
            new android.widget.FrameLayout(this);
        View handle = new View(this);
        handle.setBackground(m3Shape(
            M3_ON_SURFACE_VARIANT, 2));
        android.widget.FrameLayout.LayoutParams hLp =
            new android.widget.FrameLayout.LayoutParams(
                dp(32), dp(4));
        hLp.gravity = android.view.Gravity.CENTER;
        handleBox.addView(handle, hLp);
        sheet.addView(handleBox,
            new LinearLayout.LayoutParams(-1, dp(48)));
        ScrollView sheetScroll = new ScrollView(this);
        LinearLayout sheetBody = new LinearLayout(this);
        sheetBody.setOrientation(LinearLayout.VERTICAL);
        sheetScroll.addView(sheetBody,
            new android.widget.FrameLayout
                .LayoutParams(-1, -2));
        sheet.addView(sheetScroll,
            new LinearLayout.LayoutParams(-1, -2));
        settingsSection(sheetBody, "Actions");
        settingsRow(sheetBody, ICON_PLAY, "Start",
            "Boot this guest", false, sheetAction(
            new Runnable() { @Override public void run() {
                startGuestSlot(activeGuest);
            }}));
        settingsRow(sheetBody, ICON_STOP, "Stop",
            "Stop the running guest", false, sheetAction(
            new Runnable() { @Override public void run() {
                stopGuest();
            }}));
        settingsRow(sheetBody, ICON_DOWNLOAD, "Import firmware",
            "Replace this guest tree (" + activeGuest + ")",
            false, sheetAction(
            new Runnable() { @Override public void run() {
                if (guestRunning) {
                    Toast.makeText(MainActivity.this,
                        "Stop the running guest first",
                        Toast.LENGTH_SHORT).show();
                    return;
                }
                importGuest = activeGuest;
                Intent i = new Intent(
                    Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                startActivityForResult(i, REQ_IMPORT);
            }}));
        settingsSection(sheetBody, "Logs");
        settingsRow(sheetBody, ICON_LIST, "Logs",
            "View host log", false, sheetAction(
            new Runnable() { @Override public void run() {
                showLogs();
            }}));
        settingsRow(sheetBody, ICON_DOWNLOAD, "Log file",
            "Save log to Download", false, sheetAction(
            new Runnable() { @Override public void run() {
                downloadLog();
            }}));
        settingsRow(sheetBody, ICON_COPY, "Copy log", null,
            false, sheetAction(
            new Runnable() { @Override public void run() {
                copyLog();
            }}));
        settingsSection(sheetBody, "Data");
        settingsRow(sheetBody, ICON_DELETE, "Clear data",
            "Erase guest settings and installed apps", true,
            sheetAction(
            new Runnable() { @Override public void run() {
                confirmClearData();
            }}));
        android.widget.FrameLayout.LayoutParams sLp =
            new android.widget.FrameLayout.LayoutParams(
                -1, -2);
        sLp.gravity = android.view.Gravity.BOTTOM;
        overlay.addView(sheet, sLp);
        guestSheetView = overlay;
        rootFrame.addView(overlay,
            new android.widget.FrameLayout
                .LayoutParams(-1, -1));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(android.view.WindowManager
            .LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (getActionBar() != null) getActionBar().hide();
        float den = getResources().getDisplayMetrics().density;
        // AE VmActivity shape (user 2026-12-13): guest screen
        // fills the window, a top-right overflow button opens
        // the host menu (log/power/actions), and a dark bottom
        // navigation strip carries line-drawn keys
        // (HoloNavigation glyphs, redrawn here, no AE assets).
        // Lamp+state ride in a small pill top-left, AE LED /
        // boot-pill position. No title row, no button grid.
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF000000);
        android.widget.FrameLayout frame =
            new android.widget.FrameLayout(this);
        rootFrame = frame;
        root.addView(frame, new LinearLayout.LayoutParams(-1, 0, 1f));
        // 0.7.41 smoothness segment 2 (RetroBox shape):
        // SurfaceView + hardware canvas drawn from the
        // dedicated preview/render thread, instead of
        // ImageView.setImageBitmap+invalidate on the UI
        // thread competing with touch dispatch.
        fbView = new android.view.SurfaceView(this);
        // No fbView background: an opaque View background paints
        // over the SurfaceView punch-hole (0.7.42 field: guest
        // alive flips=24 nzFlip near-full-frame, screen black).
        // root is already black; drawFbSurface drawColors black.
        fbView.getHolder().addCallback(
            new android.view.SurfaceHolder.Callback() {
            @Override public void surfaceCreated(
                    android.view.SurfaceHolder h) {
                fbSurfaceReady = true;
                fbSurfaceDirty = true;
            }
            @Override public void surfaceChanged(
                    android.view.SurfaceHolder h,
                    int f, int w, int ht) {
                fbSurfaceDirty = true;
            }
            @Override public void surfaceDestroyed(
                    android.view.SurfaceHolder h) {
                fbSurfaceReady = false;
            }
        });
        frame.addView(fbView, new android.widget.FrameLayout
            .LayoutParams(-1, -1));
        logView = new TextView(this);
        logView.setTextIsSelectable(true);
        logView.setTextSize(10);
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        logView.setTextColor(M3_ON_SURFACE);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(logView);
        scroll.setBackgroundColor(0xF2101613);
        logScroll = scroll;
        scroll.setVisibility(View.GONE);
        frame.addView(scroll, new android.widget.FrameLayout
            .LayoutParams(-1, -1));
        int pad = (int) (8 * den);
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(android.view.Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(12), dp(8), dp(12), dp(8));
        android.graphics.drawable.GradientDrawable pillBg =
            new android.graphics.drawable.GradientDrawable();
        pillBg.setColor(M3_SURFACE_CONTAINER);
        pillBg.setCornerRadius(999f);
        pill.setBackground(pillBg);
        lampView = new View(this);
        int dot = dp(8);
        lampView.setLayoutParams(
            new LinearLayout.LayoutParams(dot, dot));
        setLampDrawable(0xFFD32F2F);
        pill.addView(lampView);
        statusView = new TextView(this);
        m3Type(statusView, 12, true, M3_ON_SURFACE);
        LinearLayout.LayoutParams stlp =
            new LinearLayout.LayoutParams(-2, -2);
        stlp.leftMargin = dp(8);
        pill.addView(statusView, stlp);
        android.widget.FrameLayout.LayoutParams pillLp =
            new android.widget.FrameLayout.LayoutParams(-2, -2);
        pillLp.gravity = android.view.Gravity.TOP
            | android.view.Gravity.START;
        pillLp.setMargins(pad, pad, pad, pad);
        frame.addView(pill, pillLp);
        final M3IconView menuBtn = m3IconButton(
            ICON_MORE, M3_ON_SURFACE, "Menu");
        menuBtn.setBackground(m3Ripple(
            M3_SURFACE_CONTAINER, 24,
            (M3_ON_SURFACE & 0x00FFFFFF) | 0x1F000000));
        android.widget.FrameLayout.LayoutParams menuLp =
            new android.widget.FrameLayout.LayoutParams(
                dp(48), dp(48));
        menuLp.gravity = android.view.Gravity.TOP
            | android.view.Gravity.END;
        menuLp.setMargins(pad, pad, pad, pad);
        frame.addView(menuBtn, menuLp);
        View hairline = new View(this);
        hairline.setBackgroundColor(M3_OUTLINE_VARIANT);
        hairlineView = hairline;
        hairline.setVisibility(View.GONE);
        root.addView(hairline, new LinearLayout.LayoutParams(
            -1, Math.max(1, (int) den)));
        LinearLayout navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.HORIZONTAL);
        navBar.setBackgroundColor(M3_SURFACE_CONTAINER);
        String[] keyNames = {"Back", "Home", "Menu", "Power"};
        final int[] keyCodes = {158, 172, 139, 116};
        for (int i = 0; i < keyNames.length; i++) {
            NavGlyphView kb = new NavGlyphView(this, i);
            kb.setContentDescription(keyNames[i]);
            final int code = keyCodes[i];
            kb.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    v.performHapticFeedback(android.view
                        .HapticFeedbackConstants.VIRTUAL_KEY);
                    if (code == 116) togglePower();
                    else if (code == 172) goHome();
                    else sendKey(code);
                }
            });
            navBar.addView(kb, new LinearLayout.LayoutParams(
                0, (int) (56 * den), 1f));
        }
        navBarView = navBar;
        navBar.setVisibility(View.GONE);
        root.addView(navBar);
        fbView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v,
                    android.view.MotionEvent e) {
                int vw = v.getWidth(), vh = v.getHeight();
                if (vw == 0 || vh == 0) return true;
                // FIT_CENTER: guest 480x800 letterboxed.
                float scale = Math.min(vw / 480f, vh / 800f);
                float ox = (vw - 480f * scale) / 2f;
                float oy = (vh - 800f * scale) / 2f;
                int gx = (int) ((e.getX() - ox) / scale);
                int gy = (int) ((e.getY() - oy) / scale);
                gx = Math.max(0, Math.min(479, gx));
                gy = Math.max(0, Math.min(799, gy));
                int a = e.getActionMasked();
                if (a == android.view.MotionEvent.ACTION_DOWN
                        || a == android.view.MotionEvent.ACTION_MOVE
                        || a == android.view.MotionEvent.ACTION_UP
                        || a == android.view.MotionEvent.ACTION_CANCEL)
                    if (a == android.view.MotionEvent.ACTION_DOWN
                            || a == android.view.MotionEvent.ACTION_UP)
                        append("input: touch "
                            + (a == android.view.MotionEvent
                                .ACTION_DOWN ? "down" : "up")
                            + " " + gx + "," + gy + "\n");
                    sendTouch(a, gx, gy);
                return true;
            }
        });

        // Home UI 0.7.35: Material Design 3 per
        // m3.material.io (user 2026-12-18: follow the
        // Google Android design spec). Small top app
        // bar 64dp (titleLarge + trailing settings icon
        // button), Guests section label, filled guest
        // cards, medium FAB 56dp primaryContainer.
        android.widget.FrameLayout homeRoot =
            new android.widget.FrameLayout(this);
        homeRoot.setBackgroundColor(M3_SURFACE);
        LinearLayout home = new LinearLayout(this);
        home.setOrientation(LinearLayout.VERTICAL);
        LinearLayout appBar = new LinearLayout(this);
        appBar.setOrientation(LinearLayout.HORIZONTAL);
        appBar.setGravity(android.view.Gravity.CENTER_VERTICAL);
        appBar.setPadding(dp(16), 0, dp(4), 0);
        TextView title = new TextView(this);
        title.setText("PaxDroid");
        m3Type(title, 22, false, M3_ON_SURFACE);
        appBar.addView(title, new LinearLayout.LayoutParams(
            0, -2, 1f));
        final M3IconView settingsBtn = m3IconButton(
            ICON_SETTINGS, M3_ON_SURFACE_VARIANT, "Settings");
        appBar.addView(settingsBtn);
        home.addView(appBar, new LinearLayout.LayoutParams(
            -1, dp(64)));
        TextView subtitle = new TextView(this);
        subtitle.setText("Guests");
        m3Type(subtitle, 14, true, M3_PRIMARY);
        subtitle.setPadding(dp(16), dp(8), dp(16), dp(8));
        home.addView(subtitle,
            new LinearLayout.LayoutParams(-1,-2));
        ScrollView homeScroll = new ScrollView(this);
        homeList = new LinearLayout(this);
        homeList.setOrientation(LinearLayout.VERTICAL);
        homeList.setPadding(dp(16), 0, dp(16), dp(88));
        homeScroll.addView(homeList,
            new android.widget.FrameLayout.LayoutParams(-1,-2));
        home.addView(homeScroll,
            new LinearLayout.LayoutParams(-1, 0, 1f));
        homeRoot.addView(home, new android.widget.FrameLayout
            .LayoutParams(-1,-1));
        // Medium FAB: 56dp, large shape (16dp),
        // primaryContainer/onPrimaryContainer, 16dp
        // margins, level-3 elevation.
        android.widget.FrameLayout fab =
            new android.widget.FrameLayout(this);
        fab.setBackground(m3Ripple(M3_PRIMARY_CONTAINER, 16,
            (M3_ON_PRIMARY_CONTAINER & 0x00FFFFFF)
                | 0x1F000000));
        fab.setElevation(dp(6));
        fab.setClickable(true);
        fab.setFocusable(true);
        fab.setContentDescription("Import firmware");
        M3IconView fabIcon = new M3IconView(
            ICON_ADD, M3_ON_PRIMARY_CONTAINER);
        fabIcon.setClickable(false);
        fabIcon.setFocusable(false);
        android.widget.FrameLayout.LayoutParams fabIconLp =
            new android.widget.FrameLayout.LayoutParams(
                dp(24), dp(24));
        fabIconLp.gravity = android.view.Gravity.CENTER;
        fab.addView(fabIcon, fabIconLp);
        android.widget.FrameLayout.LayoutParams fabLp =
            new android.widget.FrameLayout.LayoutParams(
                dp(56), dp(56));
        fabLp.gravity = android.view.Gravity.BOTTOM
            | android.view.Gravity.END;
        fabLp.setMargins(0,0,dp(16),dp(16));
        homeRoot.addView(fab, fabLp);
        homeView = homeRoot;
        frame.addView(homeRoot, new android.widget.FrameLayout
            .LayoutParams(-1,-1));
        guestSettingsBody = new LinearLayout(this);
        guestSettingsView = settingsShell(guestSettingsBody);
        frame.addView(guestSettingsView,
            new android.widget.FrameLayout.LayoutParams(-1,-1));
        globalSettingsBody = new LinearLayout(this);
        globalSettingsView = settingsShell(globalSettingsBody);
        frame.addView(globalSettingsView,
            new android.widget.FrameLayout.LayoutParams(-1,-1));
        homeMenuBtn = menuBtn;
        rebuildHomeList();
        fab.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                importGuest = firstEmptyGuestSlot();
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                startActivityForResult(i, REQ_IMPORT);
            }
        });
        settingsBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                openGlobalSettings();
            }
        });
        setContentView(root);
        setStatus("not running");
        menuBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showGuestSheet();
            }
        });
        append("PaxDroid " + versionName()
            + " ready. lamp=red (guest not running)\n");
        File sm = new File(guestRoot(), "system/bin/servicemanager");
        append(sm.exists()
            ? "guest tree present (" + sm.length() + " B servicemanager). "
              + "Tap play to start, row for guest settings.\n"
            : "no guest tree yet. Tap +, pick the "
              + "stock factory zip.\n");
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(
                getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "unknown-version";
        }
    }

    // Save the full log to the host Download folder so it can
    // be picked up from the phone file manager. MediaStore on
    // API 29+ (no permission), SAF create-document below that.
    private void downloadLog() {
        String name = "paxdroid-log-"
            + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss",
                java.util.Locale.US).format(new java.util.Date())
            + ".txt";
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try {
                android.content.ContentValues cv =
                    new android.content.ContentValues();
                cv.put(android.provider.MediaStore.Downloads.DISPLAY_NAME,
                    name);
                cv.put(android.provider.MediaStore.Downloads.MIME_TYPE,
                    "text/plain");
                cv.put(android.provider.MediaStore.Downloads.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_DOWNLOADS);
                android.net.Uri uri = getContentResolver().insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    cv);
                if (uri == null) throw new Exception("insert returned null");
                java.io.OutputStream out =
                    getContentResolver().openOutputStream(uri);
                synchronized (log) {
                    out.write(log.toString()
                        .getBytes(StandardCharsets.UTF_8));
                }
                out.close();
                append("log downloaded: Download/" + name + "\n");
                Toast.makeText(this, "saved to Download/" + name,
                    Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                append("[log download failed: " + e + "]\n");
                Toast.makeText(this, "download failed: " + e,
                    Toast.LENGTH_LONG).show();
            }
        } else {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TITLE, name);
            startActivityForResult(i, REQ_DOWNLOAD);
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        if (req == REQ_DOWNLOAD) {
            try {
                java.io.OutputStream out =
                    getContentResolver().openOutputStream(data.getData());
                synchronized (log) {
                    out.write(log.toString()
                        .getBytes(StandardCharsets.UTF_8));
                }
                out.close();
                append("log downloaded via SAF\n");
                Toast.makeText(this, "log saved",
                    Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                append("[log download failed: " + e + "]\n");
            }
            return;
        }
        if (req != REQ_IMPORT) return;
        final android.net.Uri uri = data.getData();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    append("\n== import start ==\n");
                    InputStream in = getContentResolver().openInputStream(uri);
                    activeGuest = importGuest;
                    Importer.Result r = Importer.importFirmware(in,
                        new File(getFilesDir(), importGuest),
                        new Importer.Log() {
                            @Override public void log(String s) {
                                append(s + "\n");
                            }
                        });
                    in.close();
                    loadProps(r.buildProps);
                    append("== import done: " + r.fileCount + " files, "
                        + r.totalBytes + " bytes ==\n");
                } catch (Exception e) {
                    append("[import failed: " + e + "]\n");
                }
                saveLog();
                runOnUiThread(new Runnable() {
                    @Override public void run() { rebuildHomeList(); }
                });
            }
        }).start();
    }

    // Lamp: red = not running/failed, yellow = starting,
    // green = guest boot criteria met (stage 1: servicemanager
    // and SurfaceFlinger alive + ADD_SERVICE REPLY seen).
    private void setLamp(final int color, final String why) {
        guestGreen = (color == 0xFF2E7D32);
        append("lamp=" + (guestGreen ? "green"
            : color == 0xFFF9A825 ? "yellow" : "red")
            + " (" + why + ")\n");
        setStatus(why);
        runOnUiThread(new Runnable() {
            @Override public void run() {
                setLampDrawable(color);
                if (color == 0xFFD32F2F && logScroll != null
                        && (why.contains("failed")
                            || why.contains("exception")
                            || why.contains("exited")))
                    { logScroll.setVisibility(View.VISIBLE);
                      if (fbView != null)
                          fbView.setVisibility(View.GONE); }
            }
        });
    }

    private void setLampDrawable(int color) {
        android.graphics.drawable.GradientDrawable d =
            new android.graphics.drawable.GradientDrawable();
        d.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        d.setColor(color);
        int stroke = Math.max(1,
            (int) (1.5f * getResources().getDisplayMetrics().density));
        d.setStroke(stroke, 0xFFFFFFFF);
        lampView.setBackground(d);
    }

    private String lastGlog;
    private int glogRepeat;

    private void append(final String s) {
        // Collapse consecutive identical guest-log lines (SF
        // screen loop flooded judgement in 0.4.0 field); the
        // repeat count flushes before the next distinct line,
        // so monitor/judgement stay visible and countable.
        boolean screenLoop = s.startsWith("glog/")
            && (s.contains("give-up screen")
                || s.contains("about to return"));
        if ((s.startsWith("glog/") && s.equals(lastGlog))
                || (screenLoop && lastGlog != null
                    && (lastGlog.contains("give-up screen")
                        || lastGlog.contains("about to return")))) {
            glogRepeat++;
            return;
        }
        if (glogRepeat > 0) {
            String summary = "glog: (previous line repeated x"
                + glogRepeat + ")\n";
            synchronized (log) { log.append(summary); }
            glogRepeat = 0;
        }
        lastGlog = s.startsWith("glog/") ? s : null;
        if (s.contains("ADD_SERVICE name=SurfaceFlinger"))
            sawAddService = true;
        if (sawAddService && s.contains("REPLY delivered"))
            sawReply = true;
        int ai = s.indexOf("ADD_SERVICE name=");
        if (ai >= 0) {
            String rest = s.substring(ai + 17).trim();
            int sp = rest.indexOf(' ');
            servicesSeen.add(sp > 0 ? rest.substring(0, sp) : rest);
        }
        // sys.boot_completed is written by init (absent here);
        // PowerManagerService.bootCompleted is the guest's own
        // system-ready signal (seen in 0.5.4 field log).
        // Guest pids are host pids (qemu processes); remember the
        // Launcher's so the monitor can restart it if its window
        // surface died at birth (see desktop recovery below).
        if (s.contains("Start proc com.android.launcher ")) {
            int pi = s.indexOf("pid=");
            if (pi >= 0) {
                try {
                    String rest = s.substring(pi + 4).trim();
                    int sp = rest.indexOf(' ');
                    launcherPid = Integer.parseInt(
                        sp > 0 ? rest.substring(0, sp) : rest);
                } catch (Exception ignored) {}
            }
        }
        // 0.7.5 field: missing braces here made
        // injectProvisionedPostBoot() run on the very
        // first log line (pre-boot, lines 36/52 of field
        // log) and the guard then blocked the real
        // post-boot injection; UsbService still reported
        // "Device not provisioned", keyguard suppressed.
        if (s.contains("dev.bootcomplete=1")
                || s.contains("sys.boot_completed=1")
                || s.contains("PowerManagerService: bootCompleted")) {
            sawBootCompleted = true;
            injectProvisionedPostBoot();
        }
        synchronized (log) { log.append(s); }
        scheduleLogRender();
    }

    // Log rendering is coalesced to at most 4x/s and skipped
    // while the log pane is hidden. Rendering every line with a
    // full-text setText flooded the UI queue mid-boot (thousands
    // of binderd/glog lines, ~200KB text): buttons starved and
    // the shell looked frozen (user field report 2026-12-11).
    // Orchestration already runs on a background thread; Stop
    // stays responsive because the UI queue now stays short.
    private final android.os.Handler uiHandler =
        new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile boolean logRenderPending;
    private final Runnable logRender = new Runnable() {
        @Override public void run() {
            logRenderPending = false;
            if (logScroll != null
                    && logScroll.getVisibility() == View.VISIBLE) {
                synchronized (log) {
                    // Render only the tail: full-text setText of a
                    // multi-MB log every 250ms starved buttons
                    // again in the 0.5.6 field. File keeps all.
                    int len = log.length();
                    int from = Math.max(0, len - 60000);
                    logView.setText(log.substring(from, len));
                }
            }
        }
    };

    private void scheduleLogRender() {
        if (logRenderPending) return;
        logRenderPending = true;
        uiHandler.postDelayed(logRender, 250);
    }

    private void saveLog() {
        try {
            FileOutputStream out = new FileOutputStream(
                new File(getFilesDir(), "stage2-log.txt"));
            synchronized (log) {
                out.write(log.toString().getBytes(StandardCharsets.UTF_8));
            }
            out.close();
        } catch (Exception ignored) {}
    }

    // ---- properties ----

    private void loadProps(Map<String, String> buildProps) {
        props = new PropertyStore();
        // ramdisk default.prop first, then build.prop (ro.* first wins
        // is handled inside the store; stock init order is default.prop
        // then build.prop, later ro.* duplicates are dropped).
        parsePropFile(new File(guestRoot(), "ramdisk/default.prop"));
        for (Map.Entry<String, String> e : buildProps.entrySet())
            props.set(e.getKey(), e.getValue());
        // Host-orchestration overrides, logged, minimal.
        props.set("ro.hardware", "crespo");
        props.set("ro.bootmode", "unknown");
        props.set("init.svc.servicemanager", "stopped");
        props.set("init.svc.surfaceflinger", "stopped");
        append("properties loaded: " + props.snapshot().size() + "\n");
    }

    private void parsePropFile(File f) {
        if (!f.exists()) return;
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                if (eq > 0) props.set(line.substring(0, eq),
                    line.substring(eq + 1));
            }
            r.close();
        } catch (Exception e) {
            append("[prop file " + f.getName() + ": " + e + "]\n");
        }
    }

    private void writePropArea() {
        try {
            File dev = new File(guestRoot(), "dev");
            dev.mkdirs();
            props.writeAreaFile(new File(dev, "__properties__"));
        } catch (Exception e) {
            append("[prop area write failed: " + e + "]\n");
        }
    }

    // Classic property_service protocol: one 128-byte prop_msg
    // {uint32 cmd=1; char name[32]; char value[92]} per connection.
    private void startPropertyService() throws Exception {
        File sockDir = new File(guestRoot(), "dev/socket");
        sockDir.mkdirs();
        File sock = new File(sockDir, "property_service");
        if (sock.exists()) sock.delete();
        // LocalServerSocket(String) binds the ABSTRACT
        // namespace, not a filesystem path (same trap the
        // vold stub hit in 0.5.7): guest clients connect to
        // /dev/socket/property_service, translated under the
        // guest root, and got ENOENT on every set -- 2.3
        // tolerated the failure, 4.4 SystemServer.main
        // throws on its first persist.sys.dalvik.vm.lib set
        // and zygote exits (0.7.43 field, host log had zero
        // "prop set" lines). Bind FILESYSTEM explicitly.
        propBound = new android.net.LocalSocket();
        propBound.bind(new android.net.LocalSocketAddress(
            sock.getAbsolutePath(),
            android.net.LocalSocketAddress.Namespace.FILESYSTEM));
        propServer = new LocalServerSocket(
            propBound.getFileDescriptor());
        final LocalServerSocket srv = propServer;
        propRunning = true;
        append("property service listening: " + sock.getAbsolutePath()
            + "\n");
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (propRunning && srv == propServer) {
                    try {
                        final LocalSocket c = srv.accept();
                        append("property accept: conn\n");
                        new Thread(new Runnable() {
                            @Override public void run() { handleProp(c); }
                        }).start();
                    } catch (Exception e) {
                        if (propRunning && srv == propServer)
                            append("[property accept: " + e + "]\n");
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private void handleProp(LocalSocket c) {
        try {
            InputStream in = c.getInputStream();
            byte[] msg = new byte[128];
            int got = 0;
            while (got < 128) {
                int n = in.read(msg, got, 128 - got);
                if (n < 0) break;
                got += n;
            }
            if (got < 128) {
                append("[property conn short: got=" + got
                    + " of 128]\n");
            }
            if (got >= 128) {
                int cmd = (msg[0] & 0xff) | ((msg[1] & 0xff) << 8)
                    | ((msg[2] & 0xff) << 16) | ((msg[3] & 0xff) << 24);
                String name = cstr(msg, 4, 32);
                String value = cstr(msg, 36, 92);
                if (cmd == 1) {
                    boolean ok = props.set(name, value);
                    append("prop set " + name + "=" + value
                        + (ok ? "" : " (rejected: ro.* first wins)")
                        + "\n");
                    if (ok) {
                        writePropArea();
                        if (name.startsWith("persist."))
                            savePersistProp(name, value);
                    }
                } else {
                    append("[property cmd " + cmd + " ignored]\n");
                }
            }
            c.close();
        } catch (Exception e) {
            append("[property conn: " + e + "]\n");
        }
    }

    private static String cstr(byte[] b, int off, int max) {
        int end = off;
        while (end < off + max && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    // ---- guest processes ----

    private Process spawn(String label, List<String> cmd,
                          Map<String, String> env) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.directory(guestRoot());
        pb.environment().putAll(env);
        final Process p = pb.start();
        synchronized (procs) { procs.add(p); }
        append("spawned " + label + "\n");
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    BufferedReader r = new BufferedReader(
                        new InputStreamReader(p.getInputStream(),
                            StandardCharsets.UTF_8));
                    String line;
                    while ((line = r.readLine()) != null)
                        append(label + ": " + line + "\n");
                } catch (Exception ignored) {}
                try {
                    append(label + " exited rc=" + p.waitFor() + "\n");
                    // 0.7.19 field: judgement PASS lamp=green,
                    // then dumpsys-keyguard-boot probe exited
                    // rc=0 and this turned lamp red while guest
                    // sat unlocked on desktop. Only core guest
                    // processes ending means guest fell;
                    // transient probes/helpers (dumpsys, am-*,
                    // getprop-probe, provisioned) exit normally.
                    boolean core = "zygote".equals(label)
                        || "servicemanager".equals(label)
                        || "surfaceflinger".equals(label)
                        || "binderd".equals(label);
                    if (guestGreen && core)
                        setLamp(0xFFD32F2F,
                        label + " exited");
                } catch (Exception ignored) {}
                saveLog();
            }
        });
        t.setDaemon(true);
        t.start();
        return p;
    }

    private int guestSdkCache = -1;
    private String guestSdkRoot = null;
    private int guestSdk() {
        String root = guestRoot().getAbsolutePath();
        if (guestSdkCache >= 0 && root.equals(guestSdkRoot))
            return guestSdkCache;
        guestSdkRoot = root;
        int sdk = 0;
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(new File(guestRoot(),
                    "system/build.prop")), StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null)
                if (line.startsWith("ro.build.version.sdk="))
                    sdk = Integer.parseInt(line.substring(21).trim());
            r.close();
        } catch (Exception ignored) {}
        guestSdkCache = sdk;
        return sdk;
    }

    // ramdisk/init.environ.rc exports (BOOTCLASSPATH etc.) for
    // sdk>=19 guests; the 2.3 hardcoded list lacks conscrypt/
    // framework2/... and zygote preload dies on missing classes.
    private java.util.HashMap<String, String> guestEnvironRc() {
        java.util.HashMap<String, String> m =
            new java.util.HashMap<String, String>();
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(new File(guestRoot(),
                    "ramdisk/init.environ.rc")), StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (!line.startsWith("export ")) continue;
                String rest = line.substring(7).trim();
                int sp = rest.indexOf(' ');
                if (sp > 0) m.put(rest.substring(0, sp),
                    rest.substring(sp + 1).trim());
            }
            r.close();
        } catch (Exception ignored) {}
        return m;
    }

    private java.util.HashMap<String, String> guestEnv(int uid, int gid) {
        java.util.HashMap<String, String> env =
            new java.util.HashMap<String, String>();
        env.put("ANDROID_ROOT", "/system");
        env.put("ANDROID_DATA", "/data");
        env.put("ANDROID_ASSETS", "/system/app");
        env.put("EXTERNAL_STORAGE", "/sdcard");
        env.put("LD_LIBRARY_PATH", "/system/lib");
        env.put("PATH", "/sbin:/system/bin:/system/xbin");
        env.put("GUEST_BINDER", binderSock().getAbsolutePath());
        env.put("GUEST_INPUT", inputSock().getAbsolutePath());
        // qemu guest_net redirect: guest 80/443/53 land on the
        // host proxy (startNetProxy); guest TLS is 2010-era and
        // bionic DNS does not resolve through the host stack.
        env.put("GUEST_HTTP80", "18080");
        env.put("GUEST_HTTPS443", "18443");
        env.put("GUEST_DNS53", "18053");
        env.put("GUEST_BINDER_LOG",
            new File(getFilesDir(), "binder-shim.log").getAbsolutePath());
        // qemu patches 0090/0070: who-killed-whom and guest exit
        // journals. Without these a SIGKILL death (zygote rc=137,
        // 0.3.4 field) leaves no trace anywhere.
        env.put("GUEST_KILL_LOG",
            new File(getFilesDir(), "guest-kill.log").getAbsolutePath());
        env.put("GUEST_EXIT_LOG",
            new File(getFilesDir(), "guest-exit.log").getAbsolutePath());
        // ashmem shim journal: surface-buffer allocation failures
        // (SF gralloc -> /dev/ashmem) are otherwise silent; the
        // 0.5.15 field OutOfResourcesException left no errno.
        env.put("GUEST_ASHMEM_LOG",
            new File(getFilesDir(), "guest-ashmem.log").getAbsolutePath());
        // netlink probe (0.7.40): guest_net journal; unanswered
        // non-dump requests log NETLINK-UNANSWERED lines.
        env.put("GUEST_NET_LOG",
            new File(getFilesDir(), "guest-net.log").getAbsolutePath());
        env.put("GUEST_UID", Integer.toString(uid));
        env.put("GUEST_GID", Integer.toString(gid));
        // qemu patch 0017: each guest process publishes its guest
        // uid/gid in $GUEST_CREDS/<host pid>; getsockopt(SO_PEERCRED)
        // answers with that instead of the host app uid. Without it
        // zygote sees the app uid (10xxx) for system_server's socket
        // and applyUidSecurityPolicy rejects every app launch with
        // "App UIDs may not specify uid's or gid's" (0.5.3 field:
        // services=47, System now ready, all forks refused).
        File creds = new File(getFilesDir(), "creds");
        creds.mkdirs();
        env.put("GUEST_CREDS", creds.getAbsolutePath());
        // qemu patch 0028 owner map: guest chown assignments are
        // journaled to $GUEST_OWNERS and stat answers with the
        // assigned owner. Host never set it, so every package
        // data dir stat'd as uid 0 and PM erased all 72 packages
        // every boot ("changed from uid: 0 ... old data erased",
        // 0.7.16 field) -- device_provisioned never survived to
        // keyguard construction, lockscreen mediator showed
        // (restrictedInput=true) with no window drawn. With the
        // map, installd's chown on first boot is remembered and
        // data (incl. settings.db provisioned=1) persists.
        env.put("GUEST_OWNERS",
            new File(getFilesDir(), "guest-owners")
                .getAbsolutePath());
        env.put("TMPDIR", "/data/local/tmp");
        env.put("BOOTCLASSPATH",
            "/system/framework/core.jar:/system/framework/bouncycastle.jar:"
            + "/system/framework/ext.jar:/system/framework/framework.jar:"
            + "/system/framework/android.policy.jar:"
            + "/system/framework/services.jar:"
            + "/system/framework/core-junit.jar");
        if (guestSdk() >= 19) {
            java.util.HashMap<String, String> rc = guestEnvironRc();
            String[] keys = {"BOOTCLASSPATH", "LD_LIBRARY_PATH", "PATH"};
            for (int i = 0; i < keys.length; i++)
                if (rc.containsKey(keys[i]))
                    env.put(keys[i], rc.get(keys[i]));
            if (!rc.containsKey("BOOTCLASSPATH"))
                env.put("BOOTCLASSPATH",
                    "/system/framework/core.jar"
                    + ":/system/framework/conscrypt.jar"
                    + ":/system/framework/okhttp.jar"
                    + ":/system/framework/core-junit.jar"
                    + ":/system/framework/bouncycastle.jar"
                    + ":/system/framework/ext.jar"
                    + ":/system/framework/framework.jar"
                    + ":/system/framework/framework2.jar"
                    + ":/system/framework/telephony-common.jar"
                    + ":/system/framework/voip-common.jar"
                    + ":/system/framework/mms-common.jar"
                    + ":/system/framework/android.policy.jar"
                    + ":/system/framework/services.jar"
                    + ":/system/framework/webviewchromium.jar");
            env.put("EXTERNAL_STORAGE", "/storage/emulated/0");
        }
        env.put("ANDROID_BOOTLOGO", "0");
        env.put("ASEC_MOUNTPOINT", "/mnt/asec");
        env.put("LOOP_MOUNTPOINT", "/mnt/obb");
        // Framebuffer geometry must match the fb0 backing file
        // (see ensureFramebuffer) and qemu guest_fb defaults.
        env.put("GUEST_FB_W", "480");
        env.put("GUEST_FB_H", "800");
        // Two-page flip (guest_fb GUEST_FB_FLIP): single-page
        // fb_post memcpy path never landed a frame in the
        // backing file (fbPx=0 through services=53, 0.5.6);
        // SENSES display bridge shape is flip + page file.
        env.put("GUEST_FB_FLIP",
            new File(getFilesDir(), "fb-flip").getAbsolutePath());
        return env;
    }

    // Guest /dev/graphics/fb0 is a plain backing file; qemu's
    // guest_fb intercepts FBIOGET_* ioctls on fds whose path ends
    // in dev/graphics/fb0 and answers with 480x800 RGB565 (the
    // Nexus S panel). Without the file, gralloc.default's
    // fb_device_open fails, FramebufferNativeWindow leaves the
    // device null, and SurfaceFlinger segfaults in
    // DisplayHardware::init before ADD_SERVICE (0.2.2 field log).
    private void ensureFramebuffer() throws Exception {
        File dir = new File(guestRoot(), "dev/graphics");
        dir.mkdirs();
        File fb = new File(dir, "fb0");
        long want = 480L * 800L * 2L * 2L;
        if (!fb.exists() || fb.length() != want) {
            java.io.RandomAccessFile raf =
                new java.io.RandomAccessFile(fb, "rw");
            raf.setLength(want);
            raf.close();
            append("framebuffer backing file created: dev/graphics/fb0 "
                + want + " bytes (480x800 RGB565)\n");
        } else {
            append("framebuffer backing file present: dev/graphics/fb0 "
                + fb.length() + " bytes\n");
        }
        // Zero both pages each start: a stale frame from the
        // previous run was counted as this run's desktop
        // (0.5.19 fbPx=51181 at flips=0, both pages then 0
        // all run yet judgement PASS).
        {
            java.io.RandomAccessFile raf =
                new java.io.RandomAccessFile(fb, "rw");
            raf.seek(0);
            raf.write(new byte[(int) want]);
            raf.close();
            append("framebuffer backing cleared (stale frame guard)\n");
        }
        // Flip file must exist before guest qemu opens it
        // (fb_show_page opens O_RDWR, no O_CREAT: a missing
        // file means flips are never recorded and preview
        // stays on page 0). Reset it each start so a stale
        // page/count from a previous run cannot point the
        // preview at a blank page (0.5.7 desktop flashed
        // once, then black at fbPx=105372 PASS).
        // Seek-write, never truncate: the preview thread mmaps
        // this file, and a truncate-to-0 window would SIGBUS
        // a still-live mapping from the previous run.
        java.io.RandomAccessFile ff = new java.io.RandomAccessFile(
            new File(getFilesDir(), "fb-flip"), "rw");
        if (ff.length() < 16) ff.setLength(16);
        ff.seek(0);
        ff.write(new byte[16]);
        ff.close();
    }

    // ---- stage 2 helpers ----

    private void ensureSkeleton() {
        String[] dirs = {"data", "data/data", "data/system",
            "data/misc", "data/misc/keystore", "data/misc/wifi",
            "data/misc/bluetooth", "data/misc/bluetoothd",
            "data/local", "data/local/tmp",
            "data/dalvik-cache", "cache", "cache/dalvik-cache",
            "dev/socket", "dev/graphics", "proc", "sys", "sdcard",
            "mnt/sdcard", "mnt/asec", "mnt/obb", "mnt/secure/asec",
            "acct/uid", "dev/cpuctl", "config", "data/app",
            "data/app-private", "data/property", "data/anr",
            "data/tombstones", "data/system/dropbox",
            "dev/log", "sys/power", "sys/android_power",
            "sys/class/timed_output/vibrator",
            "sys/class/leds/red", "sys/class/leds/green",
            "sys/class/leds/blue", "sys/class/leds/lcd-backlight",
            "sys/class/leds/button-backlight",
            "sys/class/leds/keyboard-backlight",
            "sys/class/leds/jogball-backlight",
            "sys/module/lowmemorykiller/parameters",
            "sys/class/power_supply/battery",
            "sys/class/power_supply/ac",
            "sys/class/power_supply/usb", "dev", "dev/input",
            "sys/class/net", "sys/class/net/lo",
            "sys/class/backlight/s5p_bl",
            "data/app-lib", "data/resource-cache",
            "data/misc/keychain", "data/security",
            "storage/emulated/0", "mnt/shell/emulated"};
        for (int i = 0; i < dirs.length; i++)
            new File(guestRoot(), dirs[i]).mkdirs();
        // Stock init.rc symlinks /system/etc -> /etc; without
        // it dbus-daemon cannot open /etc/dbus.conf.
        // Do NOT symlink /vendor (0.4.9 regression, verified
        // in soju image): HAL variant order is ro.hardware
        // (crespo) -> board (herring) -> platform (s5pc110)
        // -> default, and vendor/lib/hw/gralloc.s5pc110.so
        // is the real PowerVR HAL. With /vendor present SF
        // loads it, cannot open the PVR device ("couldn't
        // open framebuffer HAL (No such device)") and
        // segfaults in libsurfaceflinger. Without /vendor
        // the search falls through to system/lib/hw/
        // gralloc.default.so (guestfb), the 0.4.8 shape.
        // Remove the link 0.4.9 planted on imported trees.
        File vendorLink = new File(guestRoot(), "vendor");
        if (java.nio.file.Files.isSymbolicLink(
                vendorLink.toPath())) {
            vendorLink.delete();
            append("skeleton: removed vendor symlink"
                + " (HAL must fall through to gralloc.default)"
                + "\n");
        }
        String[][] links = {{"etc", "system/etc"}};
        for (int i = 0; i < links.length; i++) {
            File link = new File(guestRoot(), links[i][0]);
            try {
                if (!java.nio.file.Files.isSymbolicLink(
                        link.toPath())
                        && !link.exists()) {
                    java.nio.file.Files.createSymbolicLink(
                        link.toPath(),
                        java.nio.file.Paths.get(links[i][1]));
                    append("skeleton: symlink " + links[i][0]
                        + " -> " + links[i][1] + "\n");
                }
            } catch (Exception e) {
                append("[symlink " + links[i][0] + ": " + e + "]\n");
            }
        }
        // EventHub inotify-watches /dev/input; TrafficStats
        // lists /sys/class/net. Both errored in 0.4.8 field.
        File inputDir = new File(guestRoot(), "dev/input");
        inputDir.setReadable(true, false);
        inputDir.setExecutable(true, false);
        // EventHub scan_dir needs the node to exist; qemu
        // guest_input intercepts the open itself.
        try {
            File ev0 = new File(inputDir, "event0");
            if (!ev0.exists()) ev0.createNewFile();
        } catch (Exception ignored) {}
        ensureInputServer();
        append("skeleton: guest directories ready (stage 2 set)\n");
    }

    // Park SetupWizard out of the package scan path before every
    // start, so already-imported trees get the taming without a
    // re-import. SetupWizard declares MAIN+HOME; unprovisioned,
    // HOME resolves to it instead of Launcher2 and the guest
    // stops at lockscreen/black (0.3.5 field + SENSES same image).
    // Rename only, reversible; shape logged every start.
    private void ensureNoSetupWizard() {
        String[] wizard = {"SetupWizard.apk", "SetupWizard.odex"};
        String[] dirs = {"system/app/", "system/priv-app/"};
        for (int d = 0; d < dirs.length; d++)
        for (int i = 0; i < wizard.length; i++) {
            File f = new File(guestRoot(), dirs[d] + wizard[i]);
            File parked = new File(guestRoot(),
                dirs[d] + wizard[i] + ".parked");
            if (f.isFile() && f.renameTo(parked))
                append("taming: parked " + dirs[d] + wizard[i]
                    + " -> " + wizard[i] + ".parked\n");
            else if (parked.isFile())
                append("taming: " + dirs[d] + wizard[i]
                    + " already parked\n");
        }
        ensureHalDefault();
    }

    // sdk>=19 vendor HALs probe ion/kgsl; park so variant search
    // falls through to gralloc.default on the fake fb0.
    // 0.7.45: occam ships lights/power only as .msm8960, so
    // parking left no default at all and 4.4 died at
    // BatteryService.<init> NPE + showBootMessage NPE
    // (services=29, #114 field). Log the hw dir every boot as
    // evidence, and seed lights/power .default from the parked
    // vendor copy (guest's own binary, reversible: delete the
    // .default file) when no default exists. lights/power HALs
    // only write sysfs led/power nodes, which the skeleton
    // already fakes; they do not probe ion/kgsl like gralloc.
    private void ensureHalDefault() {
        if (guestSdk() < 19) return;
        File hw = new File(guestRoot(), "system/lib/hw");
        File[] libs = hw.listFiles();
        if (libs == null) {
            append("hal: system/lib/hw missing\n");
            return;
        }
        for (int i = 0; i < libs.length; i++) {
            String n = libs[i].getName();
            if ((n.endsWith(".msm8960.so") || n.endsWith(".mako.so"))
                    && libs[i].renameTo(new File(hw, n + ".parked")))
                append("taming: parked system/lib/hw/" + n
                    + " (HAL falls through to default)\n");
        }
        String[] seed = {"lights", "power"};
        for (int i = 0; i < seed.length; i++) {
            File def = new File(hw, seed[i] + ".default.so");
            if (def.isFile()) continue;
            File parked = new File(hw,
                seed[i] + ".msm8960.so.parked");
            if (!parked.isFile())
                parked = new File(hw, seed[i] + ".mako.so.parked");
            if (!parked.isFile()) {
                append("hal: no " + seed[i]
                    + ".default.so and no parked vendor copy\n");
                continue;
            }
            try {
                FileInputStream in = new FileInputStream(parked);
                FileOutputStream out = new FileOutputStream(def);
                byte[] buf = new byte[65536];
                int r;
                while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                in.close();
                out.close();
                def.setReadable(true, false);
                def.setExecutable(true, false);
                append("hal: seeded system/lib/hw/" + seed[i]
                    + ".default.so from parked vendor copy ("
                    + def.length() + " bytes)\n");
            } catch (Exception e) {
                append("hal: seeding " + seed[i]
                    + ".default.so failed: " + e + "\n");
            }
        }
        libs = hw.listFiles();
        if (libs != null) {
            java.util.Arrays.sort(libs,
                new java.util.Comparator<File>() {
                    public int compare(File a, File b) {
                        return a.getName().compareTo(b.getName());
                    }
                });
            StringBuilder sb = new StringBuilder("hal: hw=[");
            for (int i = 0; i < libs.length; i++) {
                if (i > 0) sb.append(", ");
                sb.append(libs[i].getName());
            }
            append(sb.append("]\n").toString());
        }
    }

    // Guest has no Bluetooth hardware. BluetoothService in
    // system_server connects to dbus-daemon with EXTERNAL auth:
    // it claims guest uid 1000 but SO_PEERCRED on the host
    // socket reports the host app uid, the daemon never replies
    // ("Did not receive a reply", 0.5.0 field), libdbus asserts
    // on the NULL connection and system_server segfaults at
    // services=24. Stock SystemServer only constructs
    // BluetoothService when FEATURE_BLUETOOTH is declared, so
    // drop that one feature line from the handheld permissions
    // file (idempotent, logged, rest of file untouched).
    // Nexus live wallpaper (com.android.wallpaper) spins in a
    // RenderScript GL error loop on software GL (0x500 x~100k,
    // 0.5.6 field), hogging CPU until Watchdog kills
    // system_server at t~95s. Park it like SetupWizard;
    // Launcher falls back to a static wallpaper.
    private void ensureNoLiveWallpaper() {
        String[] lw = {"LiveWallpapers.apk", "LiveWallpapers.odex"};
        String[] dirs = {"system/app/", "system/priv-app/"};
        for (int d = 0; d < dirs.length; d++)
        for (int i = 0; i < lw.length; i++) {
            File f = new File(guestRoot(), dirs[d] + lw[i]);
            File parked = new File(guestRoot(),
                dirs[d] + lw[i] + ".parked");
            if (f.isFile() && f.renameTo(parked))
                append("taming: parked " + dirs[d] + lw[i]
                    + " (RenderScript GL loop)\n");
            else if (parked.isFile())
                append("taming: " + dirs[d] + lw[i]
                    + " already parked\n");
        }
    }

    // 0.6.2 field: judgement FAIL fbPx=1202, both fb pages
    // nz=1208/1202 status-bar only, Launcher Displayed three
    // times, no outstanding, no REPLY refused. Root: parking
    // LiveWallpapers removed the default NexusWallpaper
    // component; WallpaperService fails starting previous AND
    // default wallpaper (Unknown component), so no wallpaper
    // surface ever draws and Launcher2's transparent workspace
    // composites over black. Seed a static wallpaper instead:
    // data/system/wallpaper bitmap + wallpaper_info.xml with
    // no live component, the shape WallpaperManagerService
    // reads for a picture wallpaper. Idempotent; only seeds
    // when the info file still names a live component or is
    // absent, never overwrites a user picture.
    private void ensureStaticWallpaper() {
        try {
            File dir = new File(guestRoot(), "data/system");
            dir.mkdirs();
            File info = new File(dir, "wallpaper_info.xml");
            String cur = "";
            if (info.isFile()) {
                byte[] b = new byte[(int) info.length()];
                FileInputStream in = new FileInputStream(info);
                int n = in.read(b); in.close();
                if (n > 0) cur = new String(b, 0, n,
                    StandardCharsets.UTF_8);
            }
            if (cur.contains("component=\"android/com.android.internal"
                    + ".service.wallpaper.ImageWallpaper\"")) {
                append("taming: static wallpaper already seeded\n");
                return;
            }
            // Persistence: a user-set wallpaper (info present,
            // not the wrong 0.6.4 systemui component) is kept;
            // seed only fills the missing/broken case.
            if (cur.length() > 0
                    && !cur.contains("com.android.systemui/")
                    && new File(dir, "wallpaper").isFile()) {
                append("taming: user wallpaper kept\n");
                return;
            }
            Bitmap bmp = Bitmap.createBitmap(960, 800,
                Bitmap.Config.ARGB_8888);
            int[] px = new int[960 * 800];
            for (int y = 0; y < 800; y++)
                for (int x = 0; x < 960; x++) {
                    int r = 16 + (x * 48) / 960;
                    int g = 48 + (y * 96) / 800;
                    int bl = 96 + ((x + y) * 64) / 1760;
                    px[y * 960 + x] = 0xff000000
                        | (r << 16) | (g << 8) | bl;
                }
            bmp.setPixels(px, 0, 960, 0, 0, 960, 800);
            File wp = new File(dir, "wallpaper");
            FileOutputStream out = new FileOutputStream(wp);
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
            out.close();
            bmp.recycle();
            // 0.6.4 field: seed named com.android.systemui/
            // ...ImageWallpaper and WallpaperService failed
            // previous on Unknown component for exactly that
            // (log line 584), then default on Nexus. The
            // service is declared in framework-res.apk
            // (package "android", manifest strings-verified
            // in soju system.raw), not SystemUI.apk (no
            // Wallpaper string at all). Correct component
            // is android/com.android.internal.service.
            // wallpaper.ImageWallpaper. Idempotent check
            // above matches the full component so the wrong
            // 0.6.4 seed on device is rewritten.
            String xml = "<?xml version='1.0' encoding='utf-8'"
                + " standalone='yes' ?>\n<wp static-seed=\"2\""
                + " width=\"960\" height=\"800\" name=\"\""
                + " component=\"android/"
                + "com.android.internal.service.wallpaper."
                + "ImageWallpaper\" />\n";
            FileOutputStream io = new FileOutputStream(info);
            io.write(xml.getBytes(StandardCharsets.UTF_8));
            io.close();
            append("taming: seeded static wallpaper"
                + " data/system/wallpaper (" + wp.length()
                + " bytes, no live component)\n");
        } catch (Exception e) {
            append("[taming static wallpaper failed: " + e + "]\n");
        }
    }


    // 0.7.0 field: EventHub fell back to qwerty.kl (no
    // guest-touch.kl in image), which lacks 172 HOME and
    // marks POWER WAKE-only. Seed the device's own layout
    // so every bridge key maps, POWER included.
    private void ensureGuestKeylayout() {
        try {
            File f = new File(guestRoot(),
                "system/usr/keylayout/guest-touch.kl");
            String kl = "key 158 BACK WAKE\n"
                + "key 172 HOME WAKE\n"
                + "key 102 HOME WAKE\n"
                + "key 139 MENU WAKE\n"
                + "key 217 SEARCH WAKE\n"
                + "key 114 VOLUME_DOWN WAKE\n"
                + "key 115 VOLUME_UP WAKE\n"
                // 0.7.6 field: POWER WAKE_DROPPED blanked
                // SF (flip108 nz1=0) but wake press never
                // resumed flips (stalled at 108, guest
                // alive, Contacts Displayed) -- GB
                // KeyLayoutMap predates WAKE_DROPPED
                // (ICS), flag not honoured as wake.
                // Plain WAKE as in stock qwerty.kl.
                + "key 116 POWER WAKE\n";
            if (f.isFile() && f.length() == kl.length()) {
                append("taming: guest-touch.kl already seeded\n");
                return;
            }
            f.getParentFile().mkdirs();
            FileOutputStream out = new FileOutputStream(f);
            out.write(kl.getBytes(StandardCharsets.UTF_8));
            out.close();
            append("taming: seeded guest-touch.kl\n");
        } catch (Exception e) {
            append("[taming guest-touch.kl failed: " + e + "]\n");
        }
    }


    // 0.7.2 field: Power off/on toggles worked (guest blanked
    // nz0=0, flips resumed) but wake went straight to desktop,
    // no keyguard, and the unchanged desktop looked stuck.
    // SetupWizard is parked and data is fresh every boot, so
    // secure device_provisioned is never set; GB
    // KeyguardViewMediator suppresses lockscreen until
    // provisioned. Seed settings.db before guest start with
    // the provider's own schema/version (soju
    // SettingsProvider.odex: DatabaseHelper version 57,
    // tables system/secure/bookmarks/bluetooth_devices).
    private void ensureProvisionedSettings() {
        try {
            File dir = new File(guestRoot(),
                "data/data/com.android.providers.settings/databases");
            dir.mkdirs();
            File dbf = new File(dir, "settings.db");
            boolean existed = dbf.isFile() && dbf.length() > 0;
            android.database.sqlite.SQLiteDatabase db =
                android.database.sqlite.SQLiteDatabase
                    .openOrCreateDatabase(dbf, null);
            // Persistence: create schema only when missing and
            // fill device_provisioned only when absent; user
            // settings in an existing db are never overwritten.
            db.execSQL("CREATE TABLE IF NOT EXISTS system (_id INTEGER"
                + " PRIMARY KEY AUTOINCREMENT,name TEXT UNIQUE ON"
                + " CONFLICT REPLACE,value TEXT);");
            db.execSQL("CREATE TABLE IF NOT EXISTS secure (_id INTEGER"
                + " PRIMARY KEY AUTOINCREMENT,name TEXT UNIQUE ON"
                + " CONFLICT REPLACE,value TEXT);");
            db.execSQL("CREATE TABLE IF NOT EXISTS bookmarks (_id"
                + " INTEGER PRIMARY KEY,title TEXT,folder TEXT,"
                + "intent TEXT,shortcut INTEGER,ordering INTEGER);");
            db.execSQL("CREATE TABLE IF NOT EXISTS bluetooth_devices"
                + " (_id INTEGER PRIMARY KEY,name TEXT,addr TEXT,"
                + "channel INTEGER,type INTEGER);");
            // 0.7.6 field: injection timing was fixed (line
            // 826, after PMS bootCompleted) yet UsbService
            // still "Device not provisioned" and no
            // keyguard. Provider loadSettings defaults
            // device_provisioned to '0', so fill-if-absent
            // never overwrote it, and post-boot direct db
            // write fires no ContentObserver -- keyguard
            // keeps its cached 0. Force REPLACE pre-boot so
            // keyguard reads 1 at construction. Not a user
            // setting; wizard is parked by design.
            db.execSQL("INSERT OR REPLACE INTO"
                + " secure(name,value) VALUES"
                + "('device_provisioned','1')");
            db.execSQL("INSERT OR REPLACE INTO"
                + " secure(name,value) VALUES"
                + "('lock_screen_disabled','0')");
            // 0.7.29 field: first two power cycles unlocked
            // fine, then host paused ~70s; guest's own
            // screen_off_timeout slept the guest (flips
            // 298->300, nz1=0) while host screenOff stayed
            // false. Every Power after that was inverted:
            // host "off" woke the guest (wakeWhenReadyLocked
            // in the off segment), host "on" slept it, preview
            // kept the stale lockscreen frame and swipes were
            // delivered to a sleeping guest (flips +4/+5, no
            // wakeWhenReadyLocked on wake). AE shape: guest
            // auto screen-off disabled, only host Power sleeps
            // the guest, so the two states cannot desync.
            db.execSQL("INSERT OR REPLACE INTO"
                + " system(name,value) VALUES"
                + "('screen_off_timeout','2147483647')");
            db.execSQL("INSERT OR REPLACE INTO"
                + " system(name,value) VALUES"
                + "('stay_on_while_plugged_in','7')");
            // 0.7.30 field: keyguard SHORT_TIMEOUT poke
            // lock re-slept guest ~6s after wake (cycle 4
            // weak flips, nz1=0, then inverted power).
            // PMS mShortKeylightDelay reads secure
            // short_keylight_delay_ms (default 6000);
            // seed 1h so lockscreen waits for the user.
            db.execSQL("INSERT OR REPLACE INTO"
                + " secure(name,value) VALUES"
                + "('short_keylight_delay_ms','3600000')");
            if (db.getVersion() == 0) db.setVersion(57);
            db.close();
            append("taming: settings.db "
                + (existed ? "kept, device_provisioned ensured"
                           : "seeded device_provisioned=1")
                + " (keyguard enabled)\n");
            // Seed provisioned helper as system/app so PMS
            // registers it and its receiver can write
            // through the provider post-boot (0.7.10).
            File appDir = new File(guestRoot(), "system/app");
            appDir.mkdirs();
            File hapk = new File(appDir, "PaxProvisioned.apk");
            java.io.InputStream hin = getAssets()
                .open("provisioned.apk");
            java.io.FileOutputStream hout =
                new java.io.FileOutputStream(hapk);
            byte[] hbuf = new byte[8192];
            int hn;
            while ((hn = hin.read(hbuf)) > 0)
                hout.write(hbuf, 0, hn);
            hout.close();
            hin.close();
            append("taming: seeded system/app/"
                + "PaxProvisioned.apk\n");
        } catch (Exception e) {
            append("[taming settings.db failed: " + e + "]\n");
        }
    }

    // 0.6.5 field: WallpaperService no longer reports Unknown
    // component and one full frame draws (nz0=367045 at flips=16,
    // static wallpaper + status bar), then both pages fall back
    // to status-bar only (nz=1293) while Launcher Displayed x3.
    // Wallpaper line is fixed; the Launcher window composites
    // black with no icons. Its database was created across many
    // boots while the parked-app set kept changing (favorites
    // referencing parked apps, search-widget bind NPE in log),
    // so workspace loads empty. Clear Launcher databases each
    // boot so favorites rebuild against the current tree.
    private void ensureFreshLauncherDb() {
        File dir = new File(guestRoot(),
            "data/data/com.android.launcher/databases");
        File[] fs = dir.listFiles();
        int n = 0;
        if (fs != null) for (File f : fs) if (f.delete()) n++;
        append("taming: cleared launcher databases (" + n
            + " files, favorites rebuild)\n");
    }

    // GenieWidget (news/weather) is the sender of the two
    // sync frames that never got replies in the 0.5.16 field
    // (pid 12378 -> system_server code=5 age=41s, code=17
    // age=31s, delivered=1): its widget update path blocks
    // on system_server while holding the boot storm open,
    // outstanding frames accumulate, txns freeze and the
    // guest draws "Process system is not responding" over a
    // PASS judgement (fbPx=44417 was status bar + ANR
    // dialog, not desktop). No network/weather in guest;
    // park it like LiveWallpapers, reversible.
    private void ensureNoGenieWidget() {
        String[] gw = {"GenieWidget.apk", "GenieWidget.odex"};
        for (int i = 0; i < gw.length; i++) {
            File f = new File(guestRoot(), "system/app/" + gw[i]);
            File parked = new File(guestRoot(),
                "system/app/" + gw[i] + ".parked");
            if (f.isFile() && f.renameTo(parked))
                append("taming: parked system/app/" + gw[i]
                    + " (widget sync frames block system_server)\n");
            else if (parked.isFile())
                append("taming: system/app/" + gw[i]
                    + " already parked\n");
        }
    }


    // 0.6.6 field: judgement never reached, monitor t=110s
    // fbPx=1297 status-bar only, txns froze 2300 (guest idle,
    // no outstanding/ANR - binder refactor holds). Full
    // wallpaper frames drew transiently (nz1=267201 flips=15,
    // nz0=367065 flips=20, nz1=286831 flips=33) then both
    // pages fell back to status-bar only: Launcher window
    // composites black over the wallpaper. LauncherProvider
    // onCreate loadFavorites still hits search-widget bind
    // NPE (bindAppWidgetId) because GoogleQuickSearchBox,
    // the search widget provider, is parked in the storm
    // batch, and the widget row is then deleted as not
    // installed - workspace rebuild aborts around it.
    // Unpark GoogleQuickSearchBox only (it was batch-parked,
    // never individually proven a storm sender; binder model
    // has since been rebuilt). Reversible.
    private void ensureSearchWidgetProvider() {
        String[] exts = {".apk", ".odex"};
        for (int i = 0; i < exts.length; i++) {
            String name = "GoogleQuickSearchBox" + exts[i];
            File parked = new File(guestRoot(),
                "system/app/" + name + ".parked");
            File f = new File(guestRoot(), "system/app/" + name);
            if (parked.isFile() && parked.renameTo(f))
                append("taming: unparked system/app/" + name
                    + " (search widget provider)\n");
            else if (f.isFile())
                append("taming: system/app/" + name
                    + " present (search widget provider)\n");
        }
    }

    // BOOT_COMPLETED storm: the Google network apps all wake
    // at boot-complete and pile sync frames onto system_server
    // (0.5.17 field: judgement PASS fbPx=51999, then txns
    // froze at 2138 with outstanding frames from YouTube
    // code=2, PartnerSetup code=47, gapps code=48 and media
    // code=29, all delivered=1 to system_server, never
    // (second field same death: outstanding=6 from gapps,
    // Launcher, PartnerSetup x2, media, Gmail; txns froze
    // 3539, stand FAIL t=90s, fbPx=49506)
    // replied; Watchdog killed system at stand t=90s).
    // Guest has no network/account; park the storm apps like
    // GenieWidget, reversible.
    private void ensureNoBootStormApps() {
        String[] apps = {"YouTube", "googlevoice", "Talk2",
            "Maps", "GooglePartnerSetup",
            "Vending", "Gmail",
            "GoogleServicesFramework", "OneTimeInitializer",
            "GoogleCalendarSyncAdapter",
            "GoogleContactsSyncAdapter",
            "GoogleBackupTransport",
            // 0.5.19 field: storm moved to the remaining
            // BOOT_COMPLETED receivers (Mms code=2 age=83s,
            // SystemUI restart code=17, both delivered to
            // system_server never replied, txns froze 2885,
            // Watchdog dumpKernelStacks). Park the
            // non-essential receivers too; SystemUI itself
            // stays (status bar), its restart was fallout.
            "Mms", "Email", "EmailGoogle", "Bluetooth", "Gallery3D",
            "Gallery3DGoogle", "VoiceDialer", "Protips", "Nfc",
            "NfcGoogle", "DeskClock", "DeskClockGoogle",
            "NetworkLocation"};
        for (int i = 0; i < apps.length; i++) {
            String[] exts = {".apk", ".odex"};
            for (int j = 0; j < exts.length; j++) {
                String name = apps[i] + exts[j];
                File f = new File(guestRoot(), "system/app/" + name);
                File parked = new File(guestRoot(),
                    "system/app/" + name + ".parked");
                if (f.isFile() && f.renameTo(parked))
                    append("taming: parked system/app/" + name
                        + " (boot-complete storm)\n");
                else if (parked.isFile())
                    append("taming: system/app/" + name
                        + " already parked\n");
            }
        }
    }


    // Option A stable boot (user approved 2026-12-11): binder
    // model rebuilt (per-thread stack), so the batch-parked
    // BOOT_COMPLETED storm apps + GenieWidget go back; only
    // LiveWallpapers (RS GL loop proven) and SetupWizard
    // (HOME capture proven) stay parked. Clear guest data/
    // every boot so cross-boot residue (launcher db, package
    // uid changes, favorites vs parked set) cannot accumulate;
    // seeds re-run after (static wallpaper below, skeleton
    // dirs recreated). RS black SurfaceView layer: dumpsys
    // probe already logs layer evidence if it persists.
    // Persistence (user approved 2026-12-11): data/ is built
    // only on first boot / when missing, then kept across
    // boots (settings, installed apps, launcher layout).
    // Marker distinguishes a lived-in data tree; a pre-0.7.4
    // tree with packages.xml counts as lived-in too. Escape
    // hatch is the Clear data button (clearGuestData).
    private void ensureGuestData() {
        File data = new File(guestRoot(), "data");
        File marker = new File(data, ".paxdroid-data-v1");
        File pkgs = new File(data, "system/packages.xml");
        if (marker.isFile() || pkgs.isFile()) {
            ensureSkeleton();
            try {
                if (!marker.isFile()) marker.createNewFile();
            } catch (Exception ignored) {}
            append("taming: guest data kept (persistent)\n");
            return;
        }
        int[] n = {0};
        deleteTree(data, n);
        ensureSkeleton();
        try { marker.createNewFile(); } catch (Exception ignored) {}
        append("taming: guest data initialized (" + n[0]
            + " stale entries cleared, first-boot shape)\n");
    }
    private void clearGuestData() {
        File data = new File(guestRoot(), "data");
        int[] n = {0};
        deleteTree(data, n);
        // Owner map records inode->uid for the erased tree;
        // stale records could mislabel reused inodes.
        new File(getFilesDir(), "guest-owners").delete();
        ensureSkeleton();
        append("taming: guest data cleared by user (" + n[0]
            + " entries); next Start is first-boot shape\n");
    }
    // persist.* props live in data/property/<name> (stock
    // shape) so guest language/timezone choices survive boots;
    // seedBootProps loads them over the defaults.
    private void savePersistProp(String name, String value) {
        try {
            File dir = new File(guestRoot(), "data/property");
            dir.mkdirs();
            FileOutputStream out = new FileOutputStream(
                new File(dir, name));
            out.write(value.getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Exception ignored) {}
    }
    private void loadPersistProps() {
        File dir = new File(guestRoot(), "data/property");
        File[] fs = dir.listFiles();
        if (fs == null) return;
        int n = 0;
        for (File f : fs) {
            if (!f.isFile() || !f.getName().startsWith("persist."))
                continue;
            try {
                byte[] b = new byte[(int) Math.min(f.length(), 91)];
                FileInputStream in = new FileInputStream(f);
                int r = in.read(b); in.close();
                if (r > 0) {
                    props.set(f.getName(), new String(b, 0, r,
                        StandardCharsets.UTF_8).trim());
                    n++;
                }
            } catch (Exception ignored) {}
        }
        if (n > 0) append("props: loaded " + n
            + " persisted properties\n");
    }
    private void deleteTree(File f, int[] n) {
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteTree(c, n);
        if (f.delete()) n[0]++;
    }
    private void ensureUnparkStormApps() {
        String[] apps = {"GenieWidget","GoogleQuickSearchBox",
            "YouTube","googlevoice","Talk2","Maps",
            "GooglePartnerSetup","Vending","Gmail",
            "GoogleServicesFramework","OneTimeInitializer",
            "GoogleCalendarSyncAdapter",
            "GoogleContactsSyncAdapter","GoogleBackupTransport",
            "Mms","Email","EmailGoogle","Bluetooth","Gallery3D",
            "Gallery3DGoogle","VoiceDialer","Protips","Nfc",
            "NfcGoogle","DeskClock","DeskClockGoogle",
            "NetworkLocation"};
        int un = 0, present = 0;
        for (String a : apps) for (String ext : new String[]{".apk",".odex"}) {
            String name = a + ext;
            File parked = new File(guestRoot(), "system/app/" + name + ".parked");
            File f = new File(guestRoot(), "system/app/" + name);
            if (parked.isFile() && parked.renameTo(f)) un++;
            else if (f.isFile()) present++;
        }
        append("taming: unparked storm apps (" + un
            + " files restored, " + present + " already present; "
            + "LiveWallpapers/SetupWizard stay parked)\n");
    }

    // RS black layer (0.6.8 field, option A applied): desktop
    // still status-bar-only fbPx=1212, services=53, no ANR.
    // dumpsys layers: ImageWallpaper + Launcher main window
    // shown/drawn, but Launcher's AllApps3D RSSurfaceView
    // (layer 21010, fmt opaque, 480x762) shown above them.
    // Guest log: RenderScript initEGL "couldn't find an
    // EGLConfig matching the screen format", GL ES-CM 1.0
    // PixelFlinger, ProgramFragment setupGL2 GL errors --
    // RS drawer needs GL2 shaders, software GL cannot draw
    // it, surface stays opaque black over workspace/icons.
    // SENSES/AE guests get host GL2 so RS renders there; we
    // have software fb only. Fix shape: point Launcher2's
    // res/layout/all_apps.xml include from all_apps_3d
    // (0x7f030003) to the shipped all_apps_2d (0x7f030002,
    // AllApps2D grid, no RS surface). Two bytes in that one
    // zip entry (string pool name + typed reference id);
    // manifest untouched, and GB PackageParser only verifies
    // the manifest entry for PARSE_IS_SYSTEM packages, so
    // system-app cert collection is unaffected. Idempotent;
    // reimport restores stock apk.
    private void ensureLauncherAllApps2D() {
        File apk = new File(guestRoot(),
            "system/app/Launcher2.apk");
        if (!apk.isFile()) {
            append("taming: no Launcher2.apk, AllApps left\n");
            return;
        }
        File tmp = new File(guestRoot(),
            "system/app/Launcher2.apk.tmp");
        try {
            ZipInputStream in = new ZipInputStream(
                new FileInputStream(apk));
            ZipOutputStream out = new ZipOutputStream(
                new FileOutputStream(tmp));
            ZipEntry e;
            boolean patched = false, already = false;
            byte[] buf = new byte[8192];
            while ((e = in.getNextEntry()) != null) {
                java.io.ByteArrayOutputStream bos =
                    new java.io.ByteArrayOutputStream();
                int r;
                while ((r = in.read(buf)) > 0)
                    bos.write(buf, 0, r);
                byte[] data = bos.toByteArray();
                if (e.getName().equals(
                        "res/layout/all_apps.xml")) {
                    String s = new String(data,
                        StandardCharsets.ISO_8859_1);
                    int si = s.indexOf(
                        "@layout/all_apps_3d");
                    int ii = indexOfId(data, 3);
                    if (si >= 0 && ii >= 0) {
                        data[si + 17] = (byte) '2';
                        data[ii] = 2;
                        patched = true;
                    } else if (s.contains(
                            "@layout/all_apps_2d")) {
                        already = true;
                    }
                }
                ZipEntry ne = new ZipEntry(e.getName());
                if (e.getMethod() == ZipEntry.STORED) {
                    ne.setMethod(ZipEntry.STORED);
                    ne.setSize(data.length);
                    java.util.zip.CRC32 crc =
                        new java.util.zip.CRC32();
                    crc.update(data);
                    ne.setCrc(crc.getValue());
                }
                out.putNextEntry(ne);
                out.write(data);
                out.closeEntry();
            }
            in.close();
            out.close();
            if (patched && tmp.renameTo(apk))
                append("taming: Launcher2 AllApps3D -> "
                    + "AllApps2D (RS drawer needs GL2, "
                    + "software GL leaves opaque black "
                    + "SurfaceView over desktop)\n");
            else {
                tmp.delete();
                append("taming: Launcher2 AllApps "
                    + (already ? "already 2D\n"
                        : "patch not applied\n"));
            }
        } catch (Exception ex) {
            tmp.delete();
            append("[taming Launcher2 AllApps2D failed: "
                + ex + "]\n");
        }
    }
    private static int indexOfId(byte[] d, int low) {
        for (int i = 0; i + 3 < d.length; i++)
            if (d[i] == low && d[i + 1] == 0
                    && d[i + 2] == 3 && d[i + 3] == 0x7f)
                return i;
        return -1;
    }
    private void ensureNoBluetoothFeature() {
        File f = new File(guestRoot(),
            "system/etc/permissions/handheld_core_hardware.xml");
        if (!f.isFile()) {
            append("taming: no handheld_core_hardware.xml"
                + ", bluetooth feature left alone\n");
            return;
        }
        try {
            StringBuilder sb = new StringBuilder();
            BufferedReader r = new BufferedReader(
                new InputStreamReader(new FileInputStream(f),
                    StandardCharsets.UTF_8));
            String line;
            boolean removed = false;
            while ((line = r.readLine()) != null) {
                if (line.contains(
                        "android.hardware.bluetooth\"")) {
                    removed = true;
                    continue;
                }
                sb.append(line).append("\n");
            }
            r.close();
            if (removed) {
                FileOutputStream out = new FileOutputStream(f);
                out.write(sb.toString()
                    .getBytes(StandardCharsets.UTF_8));
                out.close();
                append("taming: removed android.hardware.bluetooth"
                    + " feature (no BT hardware; BluetoothService"
                    + " dbus EXTERNAL auth cannot pass host"
                    + " SO_PEERCRED)\n");
            } else {
                append("taming: bluetooth feature already removed\n");
            }
        } catch (Exception e) {
            append("[taming bluetooth feature failed: " + e + "]\n");
        }
    }

    // Writable /sys nodes stock init.rc chowns/chmods and guest
    // services open at startup. Missing /sys/power/wake_lock made
    // mediaserver log "fatal error opening" in the 0.3.4 field;
    // PowerManagerService in system_server opens the same family.
    // Plain writable files in the tree: guest writes land here,
    // no host power state is touched.
    private void ensureSysFiles() {
        String[][] files = {
            {"sys/power/state", ""},
            {"sys/power/autosleep", ""},
            {"sys/power/wake", "awake\n"},
            {"sys/power/wake_lock", ""},
            {"sys/power/wake_unlock", ""},
            {"sys/class/power_supply/battery/status", "Discharging\n"},
            {"sys/class/power_supply/battery/capacity", "80\n"},
            {"sys/class/power_supply/battery/present", "1\n"},
            {"sys/class/power_supply/battery/health", "Good\n"},
            {"sys/class/power_supply/battery/technology", "Li-ion\n"},
            {"sys/class/power_supply/battery/voltage_now", "4000000\n"},
            {"sys/class/power_supply/battery/temp", "250\n"},
            {"sys/class/power_supply/battery/type", "Battery\n"},
            {"sys/class/power_supply/ac/type", "Mains\n"},
            {"sys/class/power_supply/ac/online", "0\n"},
            {"sys/class/power_supply/usb/type", "USB\n"},
            {"sys/class/power_supply/usb/online", "0\n"},
            {"dev/tty0", ""},
            {"sys/class/net/lo/address", "00:00:00:00:00:00\n"},
            {"sys/class/net/lo/operstate", "up\n"},
            {"sys/class/net/lo/mtu", "16436\n"},
            {"sys/class/net/lo/type", "772\n"},
            {"sys/android_power/state", "wake\n"},
            {"sys/android_power/request_state", "wake\n"},
            {"sys/android_power/acquire_full_wake_lock", ""},
            {"sys/android_power/acquire_partial_wake_lock", ""},
            {"sys/android_power/release_wake_lock", ""},
            {"sys/class/timed_output/vibrator/enable", "0\n"},
            {"sys/class/leds/red/brightness", "0\n"},
            {"sys/class/leds/green/brightness", "0\n"},
            {"sys/class/leds/blue/brightness", "0\n"},
            {"sys/class/leds/lcd-backlight/brightness", "255\n"},
            {"sys/class/backlight/s5p_bl/brightness", "255\n"},
            {"sys/class/leds/button-backlight/brightness", "0\n"},
            {"sys/class/leds/keyboard-backlight/brightness", "0\n"},
            {"sys/class/leds/jogball-backlight/brightness", "0\n"},
            {"sys/module/lowmemorykiller/parameters/adj",
                "0,1,2,4,7,15\n"},
            {"sys/module/lowmemorykiller/parameters/minfree",
                "2048,3072,4096,6144,7168,8192\n"},
        };
        for (int i = 0; i < files.length; i++) {
            File f = new File(guestRoot(), files[i][0]);
            try {
                if (!f.exists()) {
                    FileOutputStream out = new FileOutputStream(f);
                    out.write(files[i][1].getBytes(StandardCharsets.UTF_8));
                    out.close();
                }
                f.setWritable(true, false);
            } catch (Exception e) {
                append("[sys file " + files[i][0] + ": " + e + "]\n");
            }
        }
        // Power state nodes reset every start: guest sleep
        // writes "mem" into sys/power/state (plain file in
        // tree), and the persisted tree kept it, so the next
        // boot/wake read a sleeping state (wake flips stalled
        // 0.7.2-0.7.9). SENSES shape: /sys/power/wake answers
        // "awake", wait_for_fb_wake answers "awake" at once,
        // wait_for_fb_sleep blocks (qemu guest_fs fbwait).
        String[][] powerReset = {
            {"sys/power/state", ""},
            {"sys/power/autosleep", ""},
            {"sys/power/wake", "awake\n"},
            {"sys/android_power/state", "wake\n"},
            {"sys/android_power/request_state", "wake\n"},
        };
        for (int i = 0; i < powerReset.length; i++) {
            File f = new File(guestRoot(), powerReset[i][0]);
            try {
                f.getParentFile().mkdirs();
                FileOutputStream out = new FileOutputStream(f);
                out.write(powerReset[i][1]
                    .getBytes(StandardCharsets.UTF_8));
                out.close();
                f.setWritable(true, false);
            } catch (Exception e) {
                append("[power reset " + powerReset[i][0]
                    + ": " + e + "]\n");
            }
        }
        // wait_for_fb_* must NOT exist as plain files: qemu
        // (SENSES guest_fs fbwait) answers those nodes only
        // when absent from the tree -- sleep blocks forever,
        // wake says "awake". Planted empty files (0.3.9)
        // disabled that and SF's early-suspend thread spun
        // give-up/return screen on instant EOF (0.4.0 field).
        // 0.7.29: qemu fbwait intercept never fired on device
        // (0.7.27/0.7.28: SF still "Couldn't open wait_for_fb_*",
        // no fbwait open line in log) although unconditional on
        // the exact guest path. Belt and braces: plant real
        // FIFO nodes in the tree and feed one byte per Power
        // transition from the host. SF opens O_RDWR (never
        // blocks on a FIFO) and reads one byte; the host holds
        // O_RDWR|O_NONBLOCK ends so reads block until the
        // transition byte arrives. If the qemu intercept (now
        // suffix-matched) claims the open first, the FIFOs are
        // simply unused.
        fbSleepFifo = plantFbwaitFifo("sys/power/wait_for_fb_sleep");
        fbWakeFifo = plantFbwaitFifo("sys/power/wait_for_fb_wake");
        plantFbwaitFifo("sys/android_power/wait_for_fb_sleep");
        plantFbwaitFifo("sys/android_power/wait_for_fb_wake");
        writeScreenState(false);
        append("skeleton: /sys power/led nodes ready\n");
    }

    // Guest log buffers are plain files in the tree (SENSES shape:
    // qemu patch 0011 forces O_APPEND on /dev/log/* so processes
    // do not overwrite each other). We never created them before
    // 0.3.5, so every guest Log.* line -- including the exception
    // stack behind zygote's rc=137 self-kill -- was lost. Create
    // fresh buffers per start and tail-parse them into the app log.
    private void ensureGuestLogFiles() {
        String[] names = {"main", "system", "radio", "events"};
        File dir = new File(guestRoot(), "dev/log");
        dir.mkdirs();
        for (int i = 0; i < names.length; i++) {
            try {
                FileOutputStream out =
                    new FileOutputStream(new File(dir, names[i]), false);
                out.close();
            } catch (Exception e) {
                append("[guest log file " + names[i] + ": " + e + "]\n");
            }
        }
        new File(getFilesDir(), "guest-kill.log").delete();
        new File(getFilesDir(), "guest-exit.log").delete();
        new File(getFilesDir(), "guest-net.log").delete();
        append("guest log buffers ready: dev/log/{main,system,radio,events}\n");
    }

    // Tail one guest log buffer. The guest writes raw liblog
    // payloads {u8 priority, tag\0, msg\0} back to back: the
    // 20-byte logger_entry header is added by the kernel logger
    // driver on READ, it is not in the file. Parsing the file
    // as headed records (0.3.5-0.3.9) garbled or dropped every
    // real record. Parse payload framing instead, resyncing
    // byte-by-byte on a torn/interleaved write: a record starts
    // at a priority byte 2..7 followed by a printable tag and
    // NUL, then msg up to NUL (msg may contain newlines, e.g.
    // exception stacks, kept whole).
    private void startGuestLogTail(final String name) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                File f = new File(guestRoot(), "dev/log/" + name);
                long off = 0;
                byte[] pending = new byte[0];
                String prio = "  VDIWEF";
                while (propRunning) {
                    try {
                        Thread.sleep(600);
                        if (!f.exists()) continue;
                        if (f.length() < off) { off = 0; pending = new byte[0]; }
                        if (f.length() == off) continue;
                        FileInputStream in = new FileInputStream(f);
                        in.skip(off);
                        byte[] chunk = new byte[(int) (f.length() - off)];
                        int got = 0;
                        while (got < chunk.length) {
                            int n = in.read(chunk, got, chunk.length - got);
                            if (n < 0) break;
                            got += n;
                        }
                        in.close();
                        off += got;
                        byte[] buf = new byte[pending.length + got];
                        System.arraycopy(pending, 0, buf, 0, pending.length);
                        System.arraycopy(chunk, 0, buf, pending.length, got);
                        int pos = 0;
                        while (pos < buf.length) {
                            int pr = buf[pos] & 0xff;
                            if (pr < 2 || pr > 7) { pos++; continue; }
                            int tagEnd = -1;
                            for (int i = pos + 1;
                                    i < buf.length && i < pos + 64; i++) {
                                if (buf[i] == 0) { tagEnd = i; break; }
                                if (buf[i] < 0x20 || buf[i] == 0x7f) break;
                            }
                            if (tagEnd <= pos + 1) {
                                // Incomplete tail vs garbage: if the
                                // bytes so far are a plausible tag
                                // prefix reaching buffer end, wait.
                                boolean prefix = buf.length - pos < 64;
                                for (int i = pos + 1; prefix
                                        && i < buf.length; i++)
                                    if (buf[i] < 0x20 || buf[i] == 0x7f)
                                        prefix = false;
                                if (prefix) break;
                                pos++; continue;
                            }
                            int msgEnd = -1;
                            for (int i = tagEnd + 1; i < buf.length; i++)
                                if (buf[i] == 0) { msgEnd = i; break; }
                            if (msgEnd < 0) {
                                if (buf.length - pos > 16384) { pos++; continue; }
                                break; // wait for rest of record
                            }
                            String tag = new String(buf, pos + 1,
                                tagEnd - pos - 1, StandardCharsets.UTF_8);
                            String msg = new String(buf, tagEnd + 1,
                                msgEnd - tagEnd - 1, StandardCharsets.UTF_8)
                                .replaceAll("[\\x00-\\x08\\x0b\\x0c"
                                    + "\\x0e-\\x1f\\x7f]", "").trim();
                            append("glog/" + name + " "
                                + prio.charAt(pr) + "/" + tag
                                + ": " + msg + "\n");
                            pos = msgEnd + 1;
                        }
                        pending = new byte[buf.length - pos];
                        System.arraycopy(buf, pos, pending, 0, pending.length);
                    } catch (Exception ignored) {}
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private void dumpJournal(String label, String fileName) {
        try {
            File f = new File(getFilesDir(), fileName);
            if (!f.exists() || f.length() == 0) {
                append(label + ": (empty)\n");
                return;
            }
            BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8));
            java.util.ArrayList<String> lines =
                new java.util.ArrayList<String>();
            String line;
            while ((line = r.readLine()) != null) lines.add(line);
            r.close();
            int from = Math.max(0, lines.size() - 40);
            append(label + ": last " + (lines.size() - from) + " of "
                + lines.size() + " lines\n");
            for (int i = from; i < lines.size(); i++)
                append(label + ": " + translateJournal(lines.get(i)) + "\n");
        } catch (Exception e) {
            append("[" + label + " dump: " + e + "]\n");
        }
    }

    // Guest ANR stack traces live in the guest tree at
    // data/anr/traces.txt (0.5.16 field: dalvikvm wrote them
    // on SIGQUIT, host never read them, so the ANR deadlock
    // had no stack evidence). Dump the tail into the host
    // log at judgement and at stand end.
    private void dumpAnrTraces() {
        try {
            File f = new File(guestRoot(), "data/anr/traces.txt");
            if (!f.isFile() || f.length() == 0) {
                append("anr-traces: (none)\n");
                return;
            }
            BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8));
            java.util.ArrayList<String> lines =
                new java.util.ArrayList<String>();
            String line;
            while ((line = r.readLine()) != null) lines.add(line);
            r.close();
            // First pid section is system_server (SIGQUIT order);
            // the tail is the phone process (0.5.17 field: last
            // 200 of 1109 lines were all phone threads, the
            // deadlock stacks were cut off). Dump the head.
            int to = Math.min(lines.size(), 350);
            append("anr-traces: first " + to
                + " of " + lines.size() + " lines\n");
            for (int i = 0; i < to; i++)
                append("anr-traces: " + lines.get(i) + "\n");
        } catch (Exception e) {
            append("[anr-traces dump: " + e + "]\n");
        }
    }

    // qemu kill/exit journals carry Russian labels from the SENSES
    // patches. Translate at presentation only; raw files untouched.
    private static String translateJournal(String line) {
        return line.replace("\u0441\u0438\u0433\u043d\u0430\u043b",
                "signal")
            .replace("\u0433\u043e\u0441\u0442\u044c", "guest")
            .replace("\u0443\u043f\u0430\u043b", "crashed")
            .replace("\u0441\u043e\u0441\u0442\u043e\u044f\u043d\u0438\u0435",
                "state")
            .replace("\u043f\u0440\u043e\u0446\u0435\u0441\u0441\u043e\u0440\u0430",
                "cpu")
            .replace("\u0431\u0430\u0439\u0442\u044b", "bytes")
            .replace("\u0441\u043b\u0435\u0434", "trace")
            .replace("\u0432\u043e\u0437\u0432\u0440\u0430\u0442",
                "return");
    }

    // ---- guest network via host proxy ----
    // qemu guest_net redirects guest 53/80/443 to these host
    // loopback ports (GUEST_DNS53/GUEST_HTTP80/GUEST_HTTPS443).
    // DNS: answer A queries from host resolution (guest bionic
    // DNS does not resolve through the host stack), AAAA empty.
    // HTTP: forward by Host header. HTTPS: relay raw bytes to
    // the SNI host (guest TLS 1.0; sites that still accept it
    // work, modern-only sites will refuse -- MITM with a guest
    // CA is a later stage, not faked here).
    private volatile boolean netProxyRunning;
    private java.net.DatagramSocket dnsSock;
    private java.net.ServerSocket httpSrv;
    private java.net.ServerSocket httpsSrv;
    private void startNetProxy() {
        if (netProxyRunning) return;
        netProxyRunning = true;
        Thread dns = new Thread(new Runnable() {
            @Override public void run() { dnsLoop(); }
        });
        dns.setDaemon(true); dns.start();
        Thread http = new Thread(new Runnable() {
            @Override public void run() { tcpProxyLoop(18080, false); }
        });
        http.setDaemon(true); http.start();
        Thread https = new Thread(new Runnable() {
            @Override public void run() { tcpProxyLoop(18443, true); }
        });
        https.setDaemon(true); https.start();
        append("net: host proxy listening dns=18053 http=18080"
            + " https=18443 (guest 53/80/443 redirected)\n");
    }
    private void dnsLoop() {
        try {
            java.net.DatagramSocket sock =
                new java.net.DatagramSocket(18053,
                    java.net.InetAddress.getByName("127.0.0.1"));
            dnsSock = sock;
            if (!netProxyRunning) { sock.close(); return; }
            byte[] buf = new byte[2048];
            while (netProxyRunning) {
                java.net.DatagramPacket pkt =
                    new java.net.DatagramPacket(buf, buf.length);
                sock.receive(pkt);
                final byte[] q = java.util.Arrays.copyOf(
                    pkt.getData(), pkt.getLength());
                final java.net.InetAddress from = pkt.getAddress();
                final int fromPort = pkt.getPort();
                final java.net.DatagramSocket s = sock;
                new Thread(new Runnable() {
                    @Override public void run() {
                        try {
                            byte[] resp = dnsAnswer(q);
                            if (resp != null) s.send(
                                new java.net.DatagramPacket(resp,
                                    resp.length, from, fromPort));
                        } catch (Exception ignored) {}
                    }
                }).start();
            }
        } catch (Exception e) {
            if (netProxyRunning)
                append("[net dns proxy: " + e + "]\n");
        }
    }
    private byte[] dnsAnswer(byte[] q) {
        try {
            if (q.length < 12) return null;
            int qd = ((q[4] & 0xff) << 8) | (q[5] & 0xff);
            if (qd < 1) return null;
            StringBuilder name = new StringBuilder();
            int i = 12;
            while (i < q.length && q[i] != 0) {
                int len = q[i] & 0xff;
                if (name.length() > 0) name.append('.');
                name.append(new String(q, i + 1, len,
                    StandardCharsets.UTF_8));
                i += len + 1;
            }
            int qend = i + 5; // root byte + qtype + qclass
            if (qend > q.length) return null;
            int qtype = ((q[i + 1] & 0xff) << 8) | (q[i + 2] & 0xff);
            java.io.ByteArrayOutputStream out =
                new java.io.ByteArrayOutputStream();
            out.write(q[0]); out.write(q[1]); // id
            out.write(0x81); out.write(0x80); // response, no error
            out.write(0); out.write(1);       // qdcount
            byte[] addr = null;
            if (qtype == 1) { // A
                for (java.net.InetAddress a :
                        java.net.InetAddress.getAllByName(
                            name.toString())) {
                    if (a instanceof java.net.Inet4Address) {
                        addr = a.getAddress(); break;
                    }
                }
            }
            out.write(0); out.write(addr != null ? 1 : 0); // ancount
            out.write(0); out.write(0); // nscount
            out.write(0); out.write(0); // arcount
            out.write(q, 12, qend - 12); // question
            if (addr != null) {
                out.write(0xc0); out.write(0x0c); // name pointer
                out.write(0); out.write(1);       // type A
                out.write(0); out.write(1);       // class IN
                out.write(0); out.write(0);
                out.write(0); out.write(60);      // ttl
                out.write(0); out.write(4);       // rdlength
                out.write(addr);
                append("net: dns " + name + " -> "
                    + java.net.InetAddress.getByAddress(addr)
                        .getHostAddress() + "\n");
            }
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }
    private void tcpProxyLoop(int port, final boolean tls) {
        try {
            java.net.ServerSocket srv = new java.net.ServerSocket(
                port, 50, java.net.InetAddress.getByName("127.0.0.1"));
            if (tls) httpsSrv = srv; else httpSrv = srv;
            if (!netProxyRunning) { srv.close(); return; }
            while (netProxyRunning) {
                final java.net.Socket c = srv.accept();
                new Thread(new Runnable() {
                    @Override public void run() {
                        proxyConn(c, tls);
                    }
                }).start();
            }
        } catch (Exception e) {
            if (netProxyRunning)
                append("[net tcp proxy " + port + ": " + e + "]\n");
        }
    }
    private void proxyConn(java.net.Socket c, boolean tls) {
        java.net.Socket up = null;
        try {
            c.setSoTimeout(30000);
            InputStream cin = c.getInputStream();
            // Peek the first chunk: HTTP headers carry Host,
            // TLS ClientHello carries SNI.
            byte[] first = new byte[8192];
            int n = cin.read(first);
            if (n <= 0) { c.close(); return; }
            String host = tls ? sniHost(first, n)
                              : httpHost(first, n);
            if (host == null) { c.close(); return; }
            int port = tls ? 443 : 80;
            int colon = host.lastIndexOf(':');
            if (!tls && colon > 0) {
                try {
                    port = Integer.parseInt(
                        host.substring(colon + 1));
                    host = host.substring(0, colon);
                } catch (Exception ignored) {}
            }
            append("net: " + (tls ? "https" : "http") + " -> "
                + host + ":" + port + "\n");
            up = new java.net.Socket();
            up.connect(new java.net.InetSocketAddress(host, port),
                15000);
            up.setSoTimeout(60000);
            java.io.OutputStream uout = up.getOutputStream();
            uout.write(first, 0, n);
            uout.flush();
            final java.net.Socket fc = c, fu = up;
            Thread back = new Thread(new Runnable() {
                @Override public void run() {
                    relay(fu, fc);
                }
            });
            back.setDaemon(true); back.start();
            relay(c, up);
        } catch (Exception e) {
            append("[net proxy conn: " + e + "]\n");
        } finally {
            try { c.close(); } catch (Exception ignored) {}
            if (up != null)
                try { up.close(); } catch (Exception ignored) {}
        }
    }
    private void relay(java.net.Socket from, java.net.Socket to) {
        try {
            InputStream in = from.getInputStream();
            java.io.OutputStream out = to.getOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (Exception ignored) {}
        try { to.shutdownOutput(); } catch (Exception ignored) {}
    }
    private String httpHost(byte[] b, int n) {
        String head = new String(b, 0, n, StandardCharsets.UTF_8);
        for (String line : head.split("\r\n")) {
            if (line.regionMatches(true, 0, "Host:", 0, 5))
                return line.substring(5).trim();
        }
        return null;
    }
    private String sniHost(byte[] b, int n) {
        try {
            // TLS record -> handshake -> ClientHello -> extensions
            // -> server_name. Bounds-checked throughout.
            int i = 5; // record header
            if (n < i + 4 || b[0] != 22) return null;
            i += 4;    // handshake header
            i += 2 + 32; // version + random
            if (i >= n) return null;
            i += 1 + (b[i] & 0xff); // session id
            if (i + 2 > n) return null;
            int cs = ((b[i] & 0xff) << 8) | (b[i + 1] & 0xff);
            i += 2 + cs; // cipher suites
            if (i >= n) return null;
            i += 1 + (b[i] & 0xff); // compression methods
            if (i + 2 > n) return null;
            int extTotal = ((b[i] & 0xff) << 8) | (b[i + 1] & 0xff);
            i += 2;
            int extEnd = Math.min(n, i + extTotal);
            while (i + 4 <= extEnd) {
                int type = ((b[i] & 0xff) << 8) | (b[i + 1] & 0xff);
                int len = ((b[i + 2] & 0xff) << 8) | (b[i + 3] & 0xff);
                if (type == 0 && i + 4 + len <= n && len > 5) {
                    int j = i + 4 + 2; // list len
                    // name_type(1) + name len(2)
                    int nl = ((b[j + 1] & 0xff) << 8)
                        | (b[j + 2] & 0xff);
                    return new String(b, j + 3, nl,
                        StandardCharsets.UTF_8);
                }
                i += 4 + len;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void seedBootProps() {
        // init.rc "on boot" adj/mem table: AMS reads these.
        String[][] kv = {
            {"ro.FOREGROUND_APP_ADJ", "0"}, {"ro.VISIBLE_APP_ADJ", "1"},
            {"ro.PERCEPTIBLE_APP_ADJ", "2"}, {"ro.HEAVY_WEIGHT_APP_ADJ", "3"},
            {"ro.SECONDARY_SERVER_ADJ", "4"}, {"ro.BACKUP_APP_ADJ", "5"},
            {"ro.HOME_APP_ADJ", "6"}, {"ro.HIDDEN_APP_MIN_ADJ", "7"},
            {"ro.EMPTY_APP_ADJ", "15"},
            {"ro.FOREGROUND_APP_MEM", "2048"}, {"ro.VISIBLE_APP_MEM", "3072"},
            {"ro.PERCEPTIBLE_APP_MEM", "4096"},
            {"ro.HEAVY_WEIGHT_APP_MEM", "4096"},
            {"ro.SECONDARY_SERVER_MEM", "6144"}, {"ro.BACKUP_APP_MEM", "6144"},
            {"ro.HOME_APP_MEM", "6144"}, {"ro.HIDDEN_APP_MEM", "7168"},
            {"ro.EMPTY_APP_MEM", "8192"},
            {"net.tcp.buffersize.default", "4096,87380,110208,4096,16384,110208"},
            {"net.hostname", "localhost"},
            {"ro.config.nocheckin", "1"},
            {"ro.sf.lcd_density", "240"},
            {"ro.com.android.dataroaming", "false"},
            {"ro.setupwizard.mode", "DISABLED"},
            // 2.3 SystemServer registers a null BluetoothService
            // when ro.kernel.qemu=1 (services.odex strings:
            // "Registering null Bluetooth Service (emulator)");
            // feature removal alone did not stop it (0.5.2 field).
            // Launcher died Locale.<init> NPE reading
            // Configuration from relayout reply (0.5.11
            // field): no locale was ever seeded.
            {"persist.sys.language", "en"},
            {"persist.sys.country", "US"},
            // Guest epoch already tracks host realtime via qemu;
            // 0.6.9 field clock was exactly 8h behind host
            // (guest 13:59 vs host 21:59 Taipei) = UTC default.
            // 2.3 libcore TimeZone reads persist.sys.timezone.
            {"persist.sys.timezone",
             java.util.TimeZone.getDefault().getID()},
            {"ro.product.locale.language", "en"},
            {"ro.product.locale.region", "US"},
            {"ro.kernel.qemu", "1"},
            // Guest network via host proxy: bionic resolver
            // reads net.dns1; qemu guest_net redirects the
            // 53/80/443 traffic to the host proxy ports.
            {"net.dns1", "8.8.8.8"},
            {"net.dns2", "8.8.4.4"},
            {"net.eth0.dns1", "8.8.8.8"},
            {"dhcp.eth0.ipaddress", "10.0.2.15"},
            {"dhcp.eth0.gateway", "10.0.2.2"},
            {"dhcp.eth0.dns1", "8.8.8.8"},
            {"dhcp.eth0.mask", "255.255.255.0"},
        };
        for (int i = 0; i < kv.length; i++) props.set(kv[i][0], kv[i][1]);
        // Heap seeds are 2.3-sized; 32m growth limit OOMs a 4.4
        // system_server. sdk>=19 keeps build.prop-class values.
        if (guestSdk() >= 19) {
            props.set("dalvik.vm.heapsize", "512m");
            props.set("dalvik.vm.heapstartsize", "8m");
            props.set("dalvik.vm.heapgrowthlimit", "192m");
        } else {
            props.set("dalvik.vm.heapsize", "32m");
            props.set("dalvik.vm.heapstartsize", "5m");
            props.set("dalvik.vm.heapgrowthlimit", "32m");
        }
        // User persist.* choices (language/timezone) win over
        // the defaults above; defaults only fill missing.
        loadPersistProps();
    }

    // vold is stubbed host-side (AE precedent): accept, log the
    // command, answer generic success. Clearly logged as stub.
    private void startVoldStub() {
        try {
            File sockDir = new File(guestRoot(), "dev/socket");
            sockDir.mkdirs();
            File sock = new File(sockDir, "vold");
            if (sock.exists()) sock.delete();
            // LocalServerSocket(String) binds the ABSTRACT
            // namespace, not a filesystem path: guest vold
            // clients connect to /dev/socket/vold (translated
            // under guest root) and got ENOENT every retry,
            // MountService never ready, Watchdog killed
            // system_server at ~109s (0.5.7 second field).
            // Bind a FILESYSTEM address explicitly.
            voldBound = new android.net.LocalSocket();
            voldBound.bind(new android.net.LocalSocketAddress(
                sock.getAbsolutePath(),
                android.net.LocalSocketAddress.Namespace.FILESYSTEM));
            voldServer = new LocalServerSocket(
                voldBound.getFileDescriptor());
            final LocalServerSocket srv = voldServer;
            append("vold stub listening: " + sock.getAbsolutePath() + "\n");
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    while (propRunning) {
                        try {
                            final LocalSocket c = srv.accept();
                            new Thread(new Runnable() {
                                @Override public void run() {
                                    try {
                                        // vold protocol frames
                                        // commands/responses with
                                        // NUL, not newline
                                        // (NativeDaemonConnector).
                                        java.io.InputStream rin =
                                            c.getInputStream();
                                        StringBuilder cmd =
                                            new StringBuilder();
                                        int ch;
                                        while ((ch = rin.read()) >= 0) {
                                            if (ch == 0 || ch == '\n') {
                                                if (cmd.length() > 0) {
                                                    append("vold-stub cmd: "
                                                        + cmd + "\n");
                                                    // MountService
                                                    // doGetShareMethod-
                                                    // Available expects
                                                    // code 210
                                                    // (ShareStatusResult)
                                                    // with tok[2]=
                                                    // "available"; 212
                                                    // is ShareEnabled-
                                                    // Result and logged
                                                    // Unexpected response
                                                    // code (0.5.13 field).
                                                    // UMS unavailable.
                                                    String resp =
                                                        cmd.toString()
                                                        .startsWith(
                                                        "share status")
                                                        ? "210 0 ums "
                                                        + "unavailable\0"
                                                        : "200 0 "
                                                        + "Command okay\0";
                                                    cmd.setLength(0);
                                                    c.getOutputStream()
                                                        .write(resp
                                                        .getBytes(
                                                        StandardCharsets
                                                            .UTF_8));
                                                    c.getOutputStream()
                                                        .flush();
                                                }
                                            } else {
                                                cmd.append((char) ch);
                                            }
                                        }
                                    } catch (Exception ignored) {}
                                    try { c.close(); } catch (Exception e) {}
                                }
                            }).start();
                        } catch (Exception e) {
                            if (propRunning)
                                append("[vold stub accept: " + e + "]\n");
                            return;
                        }
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        } catch (Exception e) {
            append("[vold stub failed: " + e + "]\n");
        }
    }

    private Process spawnGuest(String label, String guestPath,
                               String[] guestArgs, int uid, int gid,
                               String socketName) throws Exception {
        return spawnGuest(label, guestPath, guestArgs, uid, gid,
            socketName, null);
    }

    private Process spawnGuest(String label, String guestPath,
                               String[] guestArgs, int uid, int gid,
                               String socketName,
                               java.util.Map<String, String> extraEnv)
            throws Exception {
        String nativeDir = getApplicationInfo().nativeLibraryDir;
        List<String> cmd = new ArrayList<String>();
        // Every guest goes through the launcher: Gingerbread
        // bionic reads properties only from the fd named by
        // ANDROID_PROPERTY_WORKSPACE, never /dev/__properties__
        // (soju libc.so has no such path string). Without this
        // every property read returns empty -- SF reported
        // ro.sf.lcd_density undefined and AMS <clinit> died
        // parsing '' in getIntProp (0.4.4 field, full stack).
        cmd.add(new File(nativeDir, "liblauncher.so")
            .getAbsolutePath());
        cmd.add("proparea=" + new File(guestRoot(),
            "dev/__properties__").getAbsolutePath());
        if (socketName != null)
            cmd.add(socketName + "=" + new File(guestRoot(),
                "dev/socket/" + socketName).getAbsolutePath());
        cmd.add("--");
        cmd.add(new File(nativeDir, "libqemu.so").getAbsolutePath());
        cmd.add("-L");
        cmd.add(guestRoot().getAbsolutePath());
        cmd.add("-0");
        cmd.add(guestPath);
        cmd.add(new File(guestRoot(), guestPath.substring(1))
            .getAbsolutePath());
        if (guestArgs != null)
            for (int i = 0; i < guestArgs.length; i++)
                cmd.add(guestArgs[i]);
        java.util.Map<String, String> env = guestEnv(uid, gid);
        if (extraEnv != null) env.putAll(extraEnv);
        Process p = spawn(label, cmd, env);
        props.set("init.svc." + label, "running");
        writePropArea();
        return p;
    }

    // True-pixel fb preview / render thread.
    // 0.7.32 segment 1: 16ms flip poll, flip page only,
    // sampled nz, RGB_565 double-buffered Bitmap.
    // 0.7.41 segment 2 (RetroBox shape): framebuffer and
    // flip file are mmap'd (no per-frame RAF readFully of
    // 768KB), and frames are drawn from this dedicated
    // thread onto a SurfaceView hardware canvas instead
    // of ImageView on the UI thread. Judgement gates are
    // unchanged: nz sampling + fuller-page fallback only
    // when flip page is blank/status-bar-only, never
    // replace a good frame with black, flip-mid-read
    // retry. Lock-screen fbwait path untouched.
    // Measurement: perf line every 5s (flips/s, shown/s,
    // moves/s, tickMs).
    private void startFbPreview() {
        if (fbPreviewRunning) return;
        fbPreviewRunning = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                File fb = new File(guestRoot(), "dev/graphics/fb0");
                File flipFile = new File(getFilesDir(), "fb-flip");
                final int pageBytes = 480 * 800 * 2;
                Bitmap[] bmps = new Bitmap[2];
                int bmpIdx = 0;
                Bitmap lastBmp = null;
                java.io.RandomAccessFile fbRaf = null;
                java.io.RandomAccessFile flipRaf = null;
                java.nio.MappedByteBuffer fbMap = null;
                java.nio.ByteBuffer flipMap = null;
                long lastCount = Long.MIN_VALUE;
                int lastShow = -1;
                long winStartMs = System.currentTimeMillis();
                long winFlips = -1, winShown = 0, winMoves = 0;
                long shown = 0, skipped = 0;
                long tickTotalNs = 0, tickMaxNs = 0, tickN = 0;
                android.graphics.Paint paint =
                    new android.graphics.Paint(
                        android.graphics.Paint.FILTER_BITMAP_FLAG);
                while (propRunning) {
                    try {
                        Thread.sleep(16);
                        long nowMs = System.currentTimeMillis();
                        if (nowMs - winStartMs >= 5000) {
                            long dFlips = winFlips < 0 ? 0
                                : Math.max(0, fbFlipsSeen - winFlips);
                            long dMoves = inputMovesTotal - winMoves;
                            if (dFlips > 0 || dMoves > 0) {
                                double secs =
                                    (nowMs - winStartMs) / 1000.0;
                                append("perf: flips/s="
                                    + Math.round(dFlips / secs)
                                    + " shown/s="
                                    + Math.round((shown - winShown)
                                        / secs)
                                    + " moves/s="
                                    + Math.round(dMoves / secs)
                                    + " tickMs avg="
                                    + (tickN == 0 ? 0
                                        : tickTotalNs / tickN
                                            / 1000000)
                                    + " max=" + tickMaxNs / 1000000
                                    + " skipped=" + skipped + "\n");
                            }
                            winStartMs = nowMs;
                            winFlips = fbFlipsSeen;
                            winShown = shown;
                            winMoves = inputMovesTotal;
                            tickTotalNs = 0; tickMaxNs = 0; tickN = 0;
                            skipped = 0;
                        }
                        if (fbSurfaceDirty && lastBmp != null
                                && !screenOff) {
                            fbSurfaceDirty = false;
                            drawFbSurface(lastBmp, paint);
                        }
                        if (!fb.exists()
                                || fb.length() < pageBytes * 2L
                                || !flipFile.exists()
                                || flipFile.length() < 16)
                            continue;
                        if (flipMap == null) {
                            flipRaf = new java.io.RandomAccessFile(
                                flipFile, "r");
                            flipMap = flipRaf.getChannel().map(
                                java.nio.channels.FileChannel
                                    .MapMode.READ_ONLY, 0, 16)
                                .order(java.nio.ByteOrder
                                    .LITTLE_ENDIAN);
                        }
                        if (fbMap == null) {
                            fbRaf = new java.io.RandomAccessFile(
                                fb, "r");
                            fbMap = fbRaf.getChannel().map(
                                java.nio.channels.FileChannel
                                    .MapMode.READ_ONLY, 0,
                                pageBytes * 2L);
                        }
                        long[] before = readFlip(flipMap);
                        if (before[1] < 0) continue;
                        if (before[1] == lastCount) continue;
                        long t0 = System.nanoTime();
                        int flipPage = (int) (before[0] & 1);
                        long nzFlip = sampledNz(fbMap,
                            flipPage * pageBytes, pageBytes);
                        int show = flipPage;
                        long nzShow = nzFlip;
                        long nzOther = -1;
                        long[] after = readFlip(flipMap);
                        if (after[1] != before[1]) {
                            skipped++;
                            continue; // flip mid-read, retry
                        }
                        if (nzFlip <= 10000) {
                            nzOther = sampledNz(fbMap,
                                (1 - flipPage) * pageBytes,
                                pageBytes);
                            long[] after2 = readFlip(flipMap);
                            if (after2[1] != before[1]) {
                                skipped++;
                                lastCount = Long.MIN_VALUE;
                                continue;
                            }
                            if (nzOther > nzFlip) {
                                show = 1 - flipPage;
                                nzShow = nzOther;
                            }
                        }
                        lastCount = after[1];
                        fbFlipsSeen = after[1];
                        if (show != lastShow) {
                            lastShow = show;
                            append("fb preview: flipPage="
                                + flipPage + " flips=" + after[1]
                                + " nzFlip=" + nzFlip
                                + " nzOther=" + nzOther
                                + " show=" + show + "\n");
                        }
                        if (nzShow == 0 && fbHasGoodFrame) {
                            fbNonZeroPx = 0;
                            fbBlanked = true;
                            continue; // keep last good frame
                        }
                        if (nzShow > 10000) fbBlanked = false;
                        fbNonZeroPx = nzShow;
                        if (nzShow > 10000) fbHasGoodFrame = true;
                        if (screenOff) continue;
                        if (bmps[0] == null) {
                            bmps[0] = Bitmap.createBitmap(480, 800,
                                Bitmap.Config.RGB_565);
                            bmps[1] = Bitmap.createBitmap(480, 800,
                                Bitmap.Config.RGB_565);
                        }
                        bmpIdx ^= 1;
                        final Bitmap bmp = bmps[bmpIdx];
                        java.nio.ByteBuffer page = fbMap.duplicate();
                        page.position(show * pageBytes);
                        page.limit(show * pageBytes + pageBytes);
                        bmp.copyPixelsFromBuffer(page);
                        // Page may have flipped during copy;
                        // drop torn frame, retry next tick.
                        if (readFlip(flipMap)[1] != before[1]) {
                            skipped++;
                            lastCount = Long.MIN_VALUE;
                            continue;
                        }
                        lastBmp = bmp;
                        if (drawFbSurface(bmp, paint)) {
                            shown++;
                            fbFrames++;
                        }
                        long dt = System.nanoTime() - t0;
                        tickTotalNs += dt; tickN++;
                        if (dt > tickMaxNs) tickMaxNs = dt;
                    } catch (Exception e) {
                        // Reopen/remap on next tick (file
                        // recreated by a new guest boot).
                        try { if (fbRaf != null) fbRaf.close(); }
                        catch (Exception ignored) {}
                        try { if (flipRaf != null) flipRaf.close(); }
                        catch (Exception ignored) {}
                        fbRaf = null; flipRaf = null;
                        fbMap = null; flipMap = null;
                        lastCount = Long.MIN_VALUE;
                    }
                }
                fbPreviewRunning = false;
            }
        });
        t.setDaemon(true);
        t.setName("guest-render");
        t.start();
    }

    // Draw one 480x800 frame letterboxed (FIT_CENTER
    // shape, same mapping as touch) on the hardware
    // canvas. Returns false when surface is not ready.
    private boolean drawFbSurface(Bitmap bmp,
            android.graphics.Paint paint) {
        synchronized (fbSurfaceLock) {
            if (!fbSurfaceReady || fbView == null
                    || screenOff) return false;
            int vw = fbView.getWidth(), vh = fbView.getHeight();
            if (vw == 0 || vh == 0) return false;
            try {
                android.graphics.Canvas c = fbView.getHolder()
                    .lockHardwareCanvas();
                if (c == null) return false;
                try {
                    float scale = Math.min(vw / 480f, vh / 800f);
                    float w = 480f * scale, h = 800f * scale;
                    android.graphics.RectF dst =
                        new android.graphics.RectF(
                            (vw - w) / 2f, (vh - h) / 2f,
                            (vw + w) / 2f, (vh + h) / 2f);
                    c.drawColor(0xFF000000);
                    c.drawBitmap(bmp, null, dst, paint);
                } finally {
                    fbView.getHolder().unlockCanvasAndPost(c);
                }
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }

    // Non-zero pixel estimate over an mmap'd page: sample
    // every 16th pixel; exact scan when estimate is near
    // blank/threshold so the gates stay exact.
    private long sampledNz(java.nio.ByteBuffer buf,
            int offset, int length) {
        long sampled = 0;
        for (int i = offset; i < offset + length; i += 32)
            if (buf.get(i) != 0 || buf.get(i + 1) != 0)
                sampled++;
        long est = sampled * 16;
        if (est >= 20000) return est;
        long nz = 0;
        for (int i = offset; i < offset + length; i += 2)
            if (buf.get(i) != 0 || buf.get(i + 1) != 0) nz++;
        return nz;
    }

    // Flip file: 16 bytes LE {magic,page,count,pages}.
    // Returns {page,count}; {-1,-1} when unreadable.
    private long[] readFlip(java.nio.ByteBuffer flip) {
        try {
            return new long[]{flip.getInt(4) & 0xffffffffL,
                flip.getInt(8) & 0xffffffffL};
        } catch (Exception e) {
            return new long[]{-1, -1};
        }
    }

    private void startStage2() {
        guestRunning = true;
        acquireWakeLock();
        screenOff = false;
        provisionedInjected = false;
        lastPowerMs = 0;
        try {
            File sm = new File(guestRoot(), "system/bin/servicemanager");
            if (!sm.exists()) {
                append("[no guest tree: import firmware first]\n");
                return;
            }
            if (props.snapshot().isEmpty()) {
                java.util.HashMap<String, String> bp =
                    new java.util.HashMap<String, String>();
                File bf = new File(guestRoot(), "system/build.prop");
                BufferedReader r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(bf), StandardCharsets.UTF_8));
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    int eq = line.indexOf('=');
                    if (eq > 0) bp.put(line.substring(0, eq),
                        line.substring(eq + 1));
                }
                r.close();
                loadProps(bp);
            }
            sawAddService = false;
            sawReply = false;
            sawBootCompleted = false;
            tracesDumped = false;
            launcherPid = 0;
            servicesSeen.clear();
            fbFrames = 0;
            fbHasGoodFrame = false;
            fbNonZeroPx = 0;
            guestStartMs = System.currentTimeMillis();
            append("\n== stage 2 start == PaxDroid "
                + versionName() + "\n");
            setLamp(0xFFF9A825, "starting");
            ensureSkeleton();
            ensureNoSetupWizard();
            ensureNoLiveWallpaper();
            ensureGuestData();
            ensureStaticWallpaper();
            ensureGuestKeylayout();
            ensureProvisionedSettings();
            ensureUnparkStormApps();
            ensureLauncherAllApps2D();
            ensureNoBluetoothFeature();
            // Stale ANR traces from a previous boot would be
            // misread as this boot's evidence; clear them.
            File anrOld = new File(guestRoot(), "data/anr/traces.txt");
            if (anrOld.isFile() && anrOld.delete())
                append("taming: cleared stale data/anr/traces.txt\n");
            ensureSysFiles();
            ensureGuestLogFiles();
            File fwRes = new File(guestRoot(),
                "system/framework/framework-res.apk");
            append("framework-res.apk: "
                + (fwRes.isFile() ? fwRes.length() + " bytes"
                    : "MISSING") + "\n");
            ensureFramebuffer();
            startNetProxy();
            seedBootProps();
            writePropArea();
            append("prop area: " + props.snapshot().size()
                + " properties, workspace fd>=32"
                + " sdk=" + props.get("ro.build.version.sdk", "?")
                + " lcd_density="
                + props.get("ro.sf.lcd_density", "?")
                + " FOREGROUND_APP_ADJ="
                + props.get("ro.FOREGROUND_APP_ADJ", "?") + "\n");
            // Guest-side probe: read two properties back through
            // guest bionic itself (getprop) before any service
            // starts, so the log proves fd/env/area end to end --
            // or shows exactly which leg is broken. Empty output
            // lines mean __system_properties_init rejected the
            // area (0.4.6 field shape).
            String[] probeProps = {"ro.sf.lcd_density",
                "ro.FOREGROUND_APP_ADJ"};
            for (int i = 0; i < probeProps.length; i++) {
                Process gp = spawnGuest("getprop-probe",
                    "/system/bin/getprop",
                    new String[]{probeProps[i]}, 0, 0, null);
                // Never let the probe wedge orchestration
                // (0.4.7: odd prop serial futex-waited forever,
                // lamp yellow, nothing after spawned line).
                long deadline = System.currentTimeMillis() + 5000;
                boolean done = false;
                while (System.currentTimeMillis() < deadline) {
                    try { gp.exitValue(); done = true; break; }
                    catch (IllegalThreadStateException e) {
                        Thread.sleep(100);
                    }
                }
                if (!done) {
                    append("getprop-probe: TIMEOUT 5s on "
                        + probeProps[i]
                        + ", killing probe, continuing\n");
                    gp.destroy();
                }
                Thread.sleep(120);
            }
            if (!propRunning) startPropertyService();
            startGuestLogTail("main");
            startGuestLogTail("system");
            startVoldStub();
            startFbPreview();
            String nativeDir = getApplicationInfo().nativeLibraryDir;
            if (binderSock().exists()) binderSock().delete();
            List<String> bd = new ArrayList<String>();
            bd.add(new File(nativeDir, "libbinderd.so").getAbsolutePath());
            bd.add(binderSock().getAbsolutePath());
            spawn("binderd", bd, new java.util.HashMap<String, String>());
            for (int i = 0; i < 50 && !binderSock().exists(); i++)
                Thread.sleep(100);
            append("binder socket present: " + binderSock().exists()
                + "\n");
            // AE order: servicemanager -> SF -> keystore/installd/
            // netd/media -> zygote last. bootanimation never runs,
            // vold is the host stub above.
            Process smProc = spawnGuest("servicemanager",
                "/system/bin/servicemanager", null, 1000, 1000, null);
            Thread.sleep(1200);
            append("servicemanager alive: " + isAlive(smProc) + "\n");
            Process sfProc = spawnGuest("surfaceflinger",
                "/system/bin/surfaceflinger", null, 1000, 1000, null);
            Thread.sleep(2500);
            append("surfaceflinger alive: " + isAlive(sfProc)
                + " addService=" + sawAddService + " reply=" + sawReply
                + "\n");
            // Regression gate: SF is the display root; if it
            // died or never registered, later services only
            // burn minutes to the same FAIL (0.4.9 ran the
            // whole chain at services=4). Stop here, judge
            // now, keep the journals as evidence.
            if (!isAlive(sfProc) || !sawAddService) {
                append("stage 2 judgement: surfaceflinger"
                    + " gate FAILED (alive=" + isAlive(sfProc)
                    + " addService=" + sawAddService
                    + ") -> FAIL, orchestration stopped\n");
                Thread.sleep(800);
                dumpJournal("kill-log", "guest-kill.log");
                dumpJournal("exit-log", "guest-exit.log");
                setLamp(0xFFD32F2F, "stage 2 failed (SF gate)");
                saveLog();
                return;
            }
            Process ksProc = spawnGuest("keystore",
                "/system/bin/keystore",
                new String[]{"/data/misc/keystore"}, 1000, 1000,
                "keystore");
            Thread.sleep(600);
            append("keystore alive: " + isAlive(ksProc) + "\n");
            Process idProc = spawnGuest("installd",
                "/system/bin/installd", null, 0, 0, "installd");
            Thread.sleep(600);
            append("installd alive: " + isAlive(idProc) + "\n");
            Process ndProc = spawnGuest("netd",
                "/system/bin/netd", null, 0, 0, "netd");
            Thread.sleep(600);
            append("netd alive: " + isAlive(ndProc) + "\n");
            Process mdProc = spawnGuest("media",
                "/system/bin/mediaserver", null, 1000, 1000, null);
            Thread.sleep(1200);
            append("media alive: " + isAlive(mdProc) + "\n");
            // Stock order has debuggerd before zygote; without it a
            // native crash in system_server has nowhere to report.
            Process ddProc = spawnGuest("debuggerd",
                "/system/bin/debuggerd", null, 0, 0, null);
            Thread.sleep(600);
            append("debuggerd alive: " + isAlive(ddProc) + "\n");
            // Stock init.rc starts dbus (bluetoothd stays
            // disabled until BT is enabled). Without the bus,
            // BluetoothService in system_server connects to a
            // missing /dev/socket/dbus, libdbus asserts on the
            // NULL connection and system_server segfaults
            // (0.4.8 field at services=24). Stock init
            // pre-creates the socket: dbus-daemon expects
            // the listening fd in ANDROID_SOCKET_dbus and
            // exits rc=1 "Could not obtain fd for android
            // socket dbus" without it (0.4.9 field). Same
            // launcher shape as keystore/installd.
            File dbusSock = new File(guestRoot(),
                "dev/socket/dbus");
            // 4.2+ guests (Bluedroid) have no dbus-daemon; spawn
            // only when the binary exists, log the skip.
            if (new File(guestRoot(),
                    "system/bin/dbus-daemon").isFile()) {
                Process dbProc = spawnGuest("dbus",
                    "/system/bin/dbus-daemon",
                    new String[]{"--system", "--nofork"},
                    1002, 1002, "dbus");
                Thread.sleep(800);
                append("dbus alive: " + isAlive(dbProc)
                    + " socket=" + dbusSock.exists() + "\n");
            } else {
                append("dbus: no system/bin/dbus-daemon"
                    + " in guest, skipped\n");
            }
            Process zyProc = spawnGuest("zygote",
                "/system/bin/app_process",
                new String[]{"-Xzygote", "/system/bin", "--zygote",
                    "--start-system-server"},
                0, 0, "zygote");
            // Monitor: desktop criteria = boot_completed seen +
            // nonzero fb frame + zygote still alive. Up to 120s,
            // progress line every 10s. No zygote restart masking:
            // if zygote dies, the field is judged failed as-is.
            boolean pass = false;
            boolean dumpsysDone = false;
            int recoveryAttempts = 0;
            int lastRecoveryT = -100;
            for (int t = 0; t < 120; t += 5) {
                Thread.sleep(5000);
                append("monitor t=" + (t + 5) + "s zygote="
                    + isAlive(zyProc) + " sm=" + isAlive(smProc)
                    + " sf=" + isAlive(sfProc)
                    + " bootCompleted=" + sawBootCompleted
                    + " fbPx=" + fbNonZeroPx
                    + " services=" + servicesSeen.size() + " "
                    + servicesSeen + "\n");
                saveLog();
                if (!isAlive(zyProc)) break;
                if (sawBootCompleted && fbNonZeroPx > 10000) {
                    pass = true;
                    break;
                }

                if (!dumpsysDone && sawBootCompleted
                        && fbNonZeroPx <= 10000 && t + 5 >= 35) {
                    dumpsysDone = true;
                    try {
                        spawnGuest("dumpsys-window",
                            "/system/bin/dumpsys",
                            new String[]{"window", "windows"},
                            1000, 1000, null);
                    } catch (Exception e) {
                        append("[dumpsys failed: " + e + "]\n");
                    }
                }
                // Desktop recovery (0.5.15 field): boot completed,
                // services=53, Launcher Displayed, yet fb stayed
                // status-bar-only (fbPx=1197) for 100s+. One
                // WindowManager OutOfResourcesException creating
                // surface during the boot app storm, no second
                // failure, flips kept coming: the Launcher window
                // surface died at birth and its ViewRoot never
                // redraws (GB WMS waits a bit, kills apps, but the
                // client is not re-laid-out). Wallpaper/IMemory/
                // RenderScript lines also occur in the 0.5.7 PASS
                // log, so they are not the cause. Recovery: after
                // the storm (t>=25s, bootCompleted seen, desktop
                // still absent) kill the Launcher process so AMS
                // restarts HOME with a fresh window/surface, then
                // re-send the HOME intent. At most twice.
                if (sawBootCompleted && fbNonZeroPx <= 10000
                        && t + 5 >= 25 && recoveryAttempts < 2
                        && t + 5 - lastRecoveryT >= 25) {
                    recoveryAttempts++;
                    lastRecoveryT = t + 5;
                    append("desktop recovery attempt "
                        + recoveryAttempts + " at t=" + (t + 5)
                        + "s fbPx=" + fbNonZeroPx
                        + " launcherPid=" + launcherPid + "\n");
                    if (launcherPid > 0)
                        android.os.Process.killProcess(launcherPid);
                    Thread.sleep(3000);
                    try {
                        spawnGuest("am-home", "/system/bin/app_process",
                            new String[]{"/system/bin",
                                "com.android.commands.am.Am", "start",
                                "-a", "android.intent.action.MAIN",
                                "-c", "android.intent.category.HOME"},
                            1000, 1000, null,
                            java.util.Collections.singletonMap(
                                "CLASSPATH",
                                "/system/framework/am.jar"));
                    } catch (Exception e) {
                        append("[desktop recovery am failed: " + e
                            + "]\n");
                    }
                }
            }
            append("stage 2 judgement: zygote=" + isAlive(zyProc)
                + " sm=" + isAlive(smProc) + " sf=" + isAlive(sfProc)
                + " bootCompleted=" + sawBootCompleted
                + " fbPx=" + fbNonZeroPx
                + " services=" + servicesSeen
                + " -> " + (pass ? "PASS" : "FAIL") + "\n");
            // Who-killed-whom / exit journals: the rc=137 evidence.
            Thread.sleep(800);
            dumpJournal("kill-log", "guest-kill.log");
            dumpJournal("exit-log", "guest-exit.log");
            dumpJournal("ashmem-log", "guest-ashmem.log");
            dumpJournal("net-log", "guest-net.log");
            dumpAnrTraces();
            setLamp(pass ? 0xFF2E7D32 : 0xFFD32F2F,
                pass ? "desktop criteria met" : "stage 2 failed");
            saveLog();
            if (!pass && !retriedOnce) {
                // 0.7.20 field: system_server died on framework
                // resource -75 (114 hits, previous boot 0),
                // zygote exited, judgement FAIL at t=10s.
                // Intermittent guest resource mmap failure;
                // restart guest once automatically.
                retriedOnce = true;
                append("stage 2 FAIL: auto-restart guest once\n");
                stopGuest();
                Thread.sleep(1500);
                startStage2();
                return;
            }
            if (pass) retriedOnce = false;
            // Stand test (stage 2 first milestone): after PASS,
            // watch the desktop stand for 5 minutes, one line
            // every 30s. Guest keeps running either way; Stop
            // kills zygote and ends this loop as a stand fail
            // only if it happens before the user pressed Stop
            // is indistinguishable here, so a death line is
            // evidence, not a verdict change.
            if (pass) {
                boolean stood = true;
                for (int s = 30; s <= 300; s += 30) {
                    Thread.sleep(30000);
                    append("stand t=" + s + "s zygote="
                        + isAlive(zyProc)
                        + " bootCompleted=" + sawBootCompleted
                        + " fbPx=" + fbNonZeroPx
                        + " services=" + servicesSeen.size()
                        + "\n");
                    saveLog();
                    // 0.5.19 field log ended at Watchdog
                    // dumpKernelStacks before stand end, so
                    // the traces dump never ran. Dump as
                    // soon as traces appear during stand.
                    File traces = new File(guestRoot(),
                        "data/anr/traces.txt");
                    if (traces.isFile() && traces.length() > 0
                            && !tracesDumped) {
                        tracesDumped = true;
                        dumpJournal("net-log", "guest-net.log");
                        dumpAnrTraces();
                        saveLog();
                    }
                    if (!isAlive(zyProc)) { stood = false; break; }
                }
                dumpJournal("net-log", "guest-net.log");
                dumpAnrTraces();
                append("stand judgement: "
                    + (stood ? "PASS 300s" : "FAIL zygote died")
                    + "\n");
                if (!stood) setLamp(0xFFD32F2F,
                    "desktop fell during stand test");
                saveLog();
            }
        } catch (Exception e) {
            append("[stage2 failed: " + e + "]\n");
            setLamp(0xFFD32F2F, "stage 2 exception");
            saveLog();
        }
    }

    private static boolean isAlive(Process p) {
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    private void stopGuest() {
        guestRunning = false;
        releaseWakeLock();
        synchronized (procs) {
            for (Process p : procs) p.destroy();
            procs.clear();
        }
        propRunning = false;
        // Release every host listener before any restart:
        // auto-restart after FAIL rebinds property_service
        // and died "Address already in use" (0.7.43 field)
        // because the old abstract-namespace listener was
        // still bound. Close server AND its bound socket,
        // vold pair, and the net proxy ports; startStage2
        // re-creates all of them.
        try {
            if (propServer != null) propServer.close();
        } catch (Exception ignored) {}
        propServer = null;
        try {
            if (propBound != null) propBound.close();
        } catch (Exception ignored) {}
        propBound = null;
        try {
            if (voldServer != null) voldServer.close();
        } catch (Exception ignored) {}
        voldServer = null;
        try {
            if (voldBound != null) voldBound.close();
        } catch (Exception ignored) {}
        voldBound = null;
        netProxyRunning = false;
        try {
            if (dnsSock != null) dnsSock.close();
        } catch (Exception ignored) {}
        dnsSock = null;
        try {
            if (httpSrv != null) httpSrv.close();
        } catch (Exception ignored) {}
        httpSrv = null;
        try {
            if (httpsSrv != null) httpsSrv.close();
        } catch (Exception ignored) {}
        httpsSrv = null;
        setLamp(0xFFD32F2F, "guest stopped");
        append("guest stopped.\n");
        saveLog();
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (homeView != null)
                    homeView.setVisibility(View.VISIBLE);
                if (navBarView != null)
                    navBarView.setVisibility(View.GONE);
                if (hairlineView != null)
                    hairlineView.setVisibility(View.GONE);
                rebuildHomeList();
            }
        });
    }
}
