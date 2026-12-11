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

// Stage 1 shell: import a user-supplied stock firmware package,
// then host-orchestrate the guest: property service first, then
// binderd, servicemanager, SurfaceFlinger under qemu-arm
// translation. No guest image is bundled; no boot decoration.
public class MainActivity extends Activity {
    private static final int REQ_IMPORT = 1;
    private TextView logView;
    private TextView lampView;
    private volatile boolean sawAddService;
    private volatile boolean sawReply;
    private volatile boolean guestGreen;
    private final StringBuilder log = new StringBuilder();
    private final List<Process> procs = new ArrayList<Process>();
    private PropertyStore props = new PropertyStore();
    private volatile boolean propRunning;
    private LocalServerSocket propServer;

    private File guestRoot() { return new File(getFilesDir(), "guest"); }
    private File binderSock() { return new File(getFilesDir(), "binder.sock"); }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        lampView = new TextView(this);
        lampView.setText("\u25CF");
        lampView.setTextSize(10);
        lampView.setTextColor(0xFFD32F2F);
        TextView title = new TextView(this);
        title.setText(" PaxDroid 0.2.3-stage1");
        title.setTextSize(20);
        titleRow.addView(lampView);
        titleRow.addView(title);
        root.addView(titleRow);
        Button imp = new Button(this);
        imp.setText("Import firmware");
        Button start = new Button(this);
        start.setText("Start stage 1 (servicemanager + SurfaceFlinger)");
        Button stop = new Button(this);
        stop.setText("Stop guest");
        Button copy = new Button(this);
        copy.setText("Copy log");
        logView = new TextView(this);
        logView.setTextIsSelectable(true);
        logView.setTextSize(12);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(logView);
        root.addView(imp);
        root.addView(start);
        root.addView(stop);
        root.addView(copy);
        root.addView(scroll);
        setContentView(root);
        imp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                startActivityForResult(i, REQ_IMPORT);
            }
        });
        start.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                new Thread(new Runnable() {
                    @Override public void run() { startStage1(); }
                }).start();
            }
        });
        stop.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { stopGuest(); }
        });
        copy.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                ClipboardManager cm = (ClipboardManager)
                    getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("paxdroid",
                    log.toString()));
                Toast.makeText(MainActivity.this, "copied",
                    Toast.LENGTH_SHORT).show();
            }
        });
        append("PaxDroid 0.2.3-stage1 ready. lamp=red (guest not running)\n");
        File sm = new File(guestRoot(), "system/bin/servicemanager");
        append(sm.exists()
            ? "guest tree present (" + sm.length() + " B servicemanager). "
              + "Tap Start stage 1.\n"
            : "no guest tree yet. Tap Import firmware and pick the "
              + "stock factory zip.\n");
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_IMPORT || res != RESULT_OK || data == null) return;
        final android.net.Uri uri = data.getData();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    append("\n== import start ==\n");
                    InputStream in = getContentResolver().openInputStream(uri);
                    Importer.Result r = Importer.importFirmware(in,
                        guestRoot(), new Importer.Log() {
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
        runOnUiThread(new Runnable() {
            @Override public void run() {
                lampView.setTextColor(color);
            }
        });
    }

    private void append(final String s) {
        if (s.contains("ADD_SERVICE name=SurfaceFlinger"))
            sawAddService = true;
        if (sawAddService && s.contains("REPLY delivered"))
            sawReply = true;
        synchronized (log) { log.append(s); }
        runOnUiThread(new Runnable() {
            @Override public void run() {
                synchronized (log) { logView.setText(log.toString()); }
            }
        });
    }

    private void saveLog() {
        try {
            FileOutputStream out = new FileOutputStream(
                new File(getFilesDir(), "stage1-log.txt"));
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
        propServer = new LocalServerSocket(sock.getAbsolutePath());
        propRunning = true;
        append("property service listening: " + sock.getAbsolutePath()
            + "\n");
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (propRunning) {
                    try {
                        final LocalSocket c = propServer.accept();
                        new Thread(new Runnable() {
                            @Override public void run() { handleProp(c); }
                        }).start();
                    } catch (Exception e) {
                        if (propRunning)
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
                    if (ok) writePropArea();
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
                    if (guestGreen) setLamp(0xFFD32F2F,
                        label + " exited");
                } catch (Exception ignored) {}
                saveLog();
            }
        });
        t.setDaemon(true);
        t.start();
        return p;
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
        env.put("GUEST_BINDER_LOG",
            new File(getFilesDir(), "binder-shim.log").getAbsolutePath());
        env.put("GUEST_UID", Integer.toString(uid));
        env.put("GUEST_GID", Integer.toString(gid));
        env.put("TMPDIR", "/data/local/tmp");
        // Framebuffer geometry must match the fb0 backing file
        // (see ensureFramebuffer) and qemu guest_fb defaults.
        env.put("GUEST_FB_W", "480");
        env.put("GUEST_FB_H", "800");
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
        long want = 480L * 800L * 2L;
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
    }

    private void startStage1() {
        try {
            File sm = new File(guestRoot(), "system/bin/servicemanager");
            if (!sm.exists()) {
                append("[no guest tree: import firmware first]\n");
                return;
            }
            if (props.snapshot().isEmpty()) {
                // Tree from a previous session: reload props from disk.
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
            append("\n== stage 1 start ==\n");
            setLamp(0xFFF9A825, "starting");
            // 1. property first (AE order), area file + socket.
            ensureFramebuffer();
            writePropArea();
            if (!propRunning) startPropertyService();
            String nativeDir = getApplicationInfo().nativeLibraryDir;
            // 2. binder daemon.
            if (binderSock().exists()) binderSock().delete();
            List<String> bd = new ArrayList<String>();
            bd.add(new File(nativeDir, "libbinderd.so").getAbsolutePath());
            bd.add(binderSock().getAbsolutePath());
            spawn("binderd", bd, new java.util.HashMap<String, String>());
            for (int i = 0; i < 50 && !binderSock().exists(); i++)
                Thread.sleep(100);
            append("binder socket present: " + binderSock().exists()
                + "\n");
            String qemu = new File(nativeDir, "libqemu.so")
                .getAbsolutePath();
            // 3. servicemanager (uid system=1000).
            List<String> smCmd = new ArrayList<String>();
            smCmd.add(qemu);
            smCmd.add("-L");
            smCmd.add(guestRoot().getAbsolutePath());
            smCmd.add("-0");
            smCmd.add("/system/bin/servicemanager");
            smCmd.add(new File(guestRoot(),
                "system/bin/servicemanager").getAbsolutePath());
            Process smProc = spawn("servicemanager", smCmd,
                guestEnv(1000, 1000));
            Thread.sleep(1500);
            append("servicemanager alive after 1.5s: "
                + isAlive(smProc) + "\n");
            props.set("init.svc.servicemanager",
                isAlive(smProc) ? "running" : "stopped");
            writePropArea();
            // 4. SurfaceFlinger (uid graphics=1003). bootanimation
            // is never run.
            List<String> sfCmd = new ArrayList<String>();
            sfCmd.add(qemu);
            sfCmd.add("-L");
            sfCmd.add(guestRoot().getAbsolutePath());
            sfCmd.add("-0");
            sfCmd.add("/system/bin/surfaceflinger");
            sfCmd.add(new File(guestRoot(),
                "system/bin/surfaceflinger").getAbsolutePath());
            Process sfProc = spawn("surfaceflinger", sfCmd,
                guestEnv(1003, 1003));
            Thread.sleep(3000);
            append("surfaceflinger alive after 3s: " + isAlive(sfProc)
                + "\n");
            append("servicemanager alive: " + isAlive(smProc) + "\n");
            props.set("init.svc.surfaceflinger",
                isAlive(sfProc) ? "running" : "stopped");
            writePropArea();
            boolean pass = isAlive(smProc) && isAlive(sfProc)
                && sawAddService && sawReply;
            append("stage 1 judgement: sm=" + isAlive(smProc)
                + " sf=" + isAlive(sfProc)
                + " addService=" + sawAddService
                + " reply=" + sawReply
                + " -> " + (pass ? "PASS" : "FAIL") + "\n");
            setLamp(pass ? 0xFF2E7D32 : 0xFFD32F2F,
                pass ? "guest boot criteria met" : "stage 1 failed");
            saveLog();
        } catch (Exception e) {
            append("[stage1 failed: " + e + "]\n");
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
        synchronized (procs) {
            for (Process p : procs) p.destroy();
            procs.clear();
        }
        propRunning = false;
        try {
            if (propServer != null) propServer.close();
        } catch (Exception ignored) {}
        propServer = null;
        setLamp(0xFFD32F2F, "guest stopped");
        append("guest stopped.\n");
        saveLog();
    }
}
