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
import android.widget.ImageView;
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
    private View lampView;
    private ImageView fbView;
    private volatile long fbNonZeroPx;
    private volatile long fbFrames;
    private volatile long guestStartMs;
    private volatile String guestState = "not running";

    // SENSES-shaped bottom small line, English labels, real
    // values only: avg guest frame rate since start, system
    // state + uptime, input/touch honestly "none" until the
    // input bridge exists.
    private String bottomLine(String state) {
        long up = guestStartMs > 0
            ? (System.currentTimeMillis() - guestStartMs) / 1000 : 0;
        double fps = up > 0 ? (double) fbFrames / up : 0;
        return String.format(java.util.Locale.US,
            "%.1f fps \u00b7 sys: %s %d:%02d"
            + " \u00b7 in: none \u00b7 touch: none",
            fps, state, up / 60, up % 60);
    }
    private volatile boolean sawBootCompleted;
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

    private File guestRoot() { return new File(getFilesDir(), "guest"); }
    private File binderSock() { return new File(getFilesDir(), "binder.sock"); }

    private TextView statusView;
    private View panelView;
    private View logScroll;
    private View bottomBar;
    private TextView bottomStatus;

    // Dark-gray rounded panel button with a colored label.
    private void stylePanelButton(Button b, int color, float den) {
        android.graphics.drawable.GradientDrawable bg =
            new android.graphics.drawable.GradientDrawable();
        bg.setColor(0xFF2C2C2E);
        bg.setCornerRadius(8 * den);
        b.setBackground(bg);
        b.setTextColor(color);
        b.setTextSize(12);
        b.setPadding(0, 0, 0, 0);
        b.setAllCaps(false);
        b.setMinHeight((int) (36 * den));
        b.setMinimumHeight((int) (36 * den));
    }

    private LinearLayout gridRow(float den, Button a, Button b,
            Button c, Button d) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        int gap = (int) (4 * den);
        row.setPadding(0, gap, 0, 0);
        Button[] bs = {a, b, c, d};
        for (int i = 0; i < bs.length; i++) {
            if (bs[i] == null) {
                row.addView(new View(this),
                    new LinearLayout.LayoutParams(0, 1, 1f));
                continue;
            }
            LinearLayout.LayoutParams lp =
                new LinearLayout.LayoutParams(0, -2, 1f);
            if (i > 0) lp.leftMargin = gap;
            row.addView(bs[i], lp);
        }
        return row;
    }

    // Back/home icons drawn as vector strokes in one shared
    // bounding box: text glyphs (U+2039 vs U+2302) at equal sp
    // have unequal ink size -- home looked bigger than back
    // (0.4.8 field). Same box, same stroke, same visual size.
    private static class BarIconDrawable
            extends android.graphics.drawable.Drawable {
        private final boolean home;
        private final float den;
        BarIconDrawable(boolean home, float den) {
            this.home = home; this.den = den;
        }
        @Override public void draw(android.graphics.Canvas c) {
            android.graphics.Rect b = getBounds();
            float box = 30 * den;
            float cx = b.exactCenterX(), cy = b.exactCenterY();
            float l = cx - box / 2, t = cy - box / 2;
            float r = cx + box / 2, bo = cy + box / 2;
            android.graphics.Paint paint =
                new android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG);
            paint.setColor(0xFFCCCCCC);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeWidth(3.2f * den);
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            paint.setStrokeJoin(android.graphics.Paint.Join.ROUND);
            android.graphics.Path path = new android.graphics.Path();
            if (home) {
                path.moveTo(l, cy - box * 0.05f);
                path.lineTo(cx, t);
                path.lineTo(r, cy - box * 0.05f);
                path.moveTo(l + box * 0.14f, cy - box * 0.18f);
                path.lineTo(l + box * 0.14f, bo);
                path.lineTo(r - box * 0.14f, bo);
                path.lineTo(r - box * 0.14f, cy - box * 0.18f);
            } else {
                path.moveTo(r - box * 0.18f, t);
                path.lineTo(l + box * 0.18f, cy);
                path.lineTo(r - box * 0.18f, bo);
            }
            c.drawPath(path, paint);
        }
        @Override public void setAlpha(int a) {}
        @Override public void setColorFilter(
            android.graphics.ColorFilter f) {}
        @Override public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    private void styleBarIcon(Button b, float den, boolean home) {
        b.setBackground(new BarIconDrawable(home, den));
        b.setText("");
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth((int) (128 * den));
        b.setMinHeight((int) (56 * den));
    }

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
                statusView.setText("stage: display surface\n"
                    + "stage: " + (tree ? "tree ready"
                        : "no tree") + "\n"
                    + "state: free memory, MB = " + freeMb);
                if (bottomStatus != null)
                    bottomStatus.setText(bottomLine(state));
            }
        });
    }

    private boolean immersiveOn = false;

    private void applyImmersive() {
        // Default OFF (user correction 2026-12-11): host status
        // and navigation bars stay visible; Fullscreen toggles.
        if (!immersiveOn) {
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_VISIBLE);
            return;
        }
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersive();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (getActionBar() != null) getActionBar().hide();
        float den = getResources().getDisplayMetrics().density;
        // SENSES-shaped layout, written from scratch: guest
        // frame fills the screen, small status line top-left,
        // bottom control bar (Menu | PaxDroid + lamp | Log),
        // expandable panel above it with the real actions.
        // No fake buttons: only implemented functions appear.
        android.widget.FrameLayout root =
            new android.widget.FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        fbView = new ImageView(this);
        fbView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        fbView.setBackgroundColor(0xFF000000);
        root.addView(fbView, new android.widget.FrameLayout
            .LayoutParams(-1, -1));
        statusView = new TextView(this);
        statusView.setTextSize(10);
        statusView.setTypeface(android.graphics.Typeface.MONOSPACE);
        statusView.setTextColor(0xFFCCCCCC);
        statusView.setBackgroundColor(0x66000000);
        int pad = (int) (6 * den);
        statusView.setPadding(pad, pad, pad, pad);
        android.widget.FrameLayout.LayoutParams slp =
            new android.widget.FrameLayout.LayoutParams(-2, -2);
        slp.gravity = android.view.Gravity.TOP
            | android.view.Gravity.START;
        root.addView(statusView, slp);
        // Log overlay: toggled from the bottom bar, auto-shown
        // on failure so judgement is always readable.
        logView = new TextView(this);
        logView.setTextIsSelectable(true);
        logView.setTextSize(10);
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        logView.setTextColor(0xFFEEEEEE);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(logView);
        scroll.setBackgroundColor(0xE6111111);
        logScroll = scroll;
        scroll.setVisibility(View.GONE);
        android.widget.FrameLayout.LayoutParams llp =
            new android.widget.FrameLayout.LayoutParams(-1, -1);
        llp.bottomMargin = (int) (74 * den);
        root.addView(scroll, llp);
        // Expandable panel (bottom sheet shape): dark rounded
        // sheet, drag handle, firmware row with purple action,
        // grid of dark-gray rounded buttons with colored labels.
        // Shape/colors written from scratch; real actions only.
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable sheet =
            new android.graphics.drawable.GradientDrawable();
        sheet.setColor(0xFF1C1C1E);
        float r = 18 * den;
        sheet.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        panel.setBackground(sheet);
        panel.setPadding((int) (10 * den), (int) (8 * den),
            (int) (10 * den), (int) (10 * den));
        View handle = new View(this);
        android.graphics.drawable.GradientDrawable hd =
            new android.graphics.drawable.GradientDrawable();
        hd.setColor(0xFF48484A);
        hd.setCornerRadius(2 * den);
        handle.setBackground(hd);
        LinearLayout.LayoutParams hlp = new LinearLayout
            .LayoutParams((int) (40 * den), (int) (4 * den));
        hlp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = (int) (12 * den);
        panel.addView(handle, hlp);
        LinearLayout fwRow = new LinearLayout(this);
        fwRow.setOrientation(LinearLayout.HORIZONTAL);
        fwRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        final TextView fwStatus = new TextView(this);
        fwStatus.setTextColor(0xFFEEEEEE);
        fwStatus.setTextSize(13);
        File sm0 = new File(guestRoot(),
            "system/bin/servicemanager");
        fwStatus.setText(sm0.exists()
            ? "Firmware: soju 2.3.6 imported"
            : "Firmware: none imported");
        Button imp = new Button(this);
        imp.setText("Firmware");
        stylePanelButton(imp, 0xFFBF5AF2, den);
        fwRow.addView(fwStatus, new LinearLayout.LayoutParams(
            0, -2, 1f));
        fwRow.addView(imp);
        panel.addView(fwRow);
        Button start = new Button(this);
        start.setText("Start");
        stylePanelButton(start, 0xFF30D158, den);
        Button stop = new Button(this);
        stop.setText("Stop");
        stylePanelButton(stop, 0xFFFF453A, den);
        Button logs = new Button(this);
        logs.setText("Logs");
        stylePanelButton(logs, 0xFFFF9F0A, den);
        Button copy = new Button(this);
        copy.setText("Copy log");
        stylePanelButton(copy, 0xFFEEEEEE, den);
        Button full = new Button(this);
        full.setText("Fullscreen");
        stylePanelButton(full, 0xFF64D2FF, den);
        panel.addView(gridRow(den, start, stop, logs, full));
        panel.addView(gridRow(den, copy, null, null, null));
        panelView = panel;
        panel.setVisibility(View.GONE);
        android.widget.FrameLayout.LayoutParams plp =
            new android.widget.FrameLayout.LayoutParams(-1, -2);
        plp.gravity = android.view.Gravity.BOTTOM;
        plp.bottomMargin = (int) (74 * den);
        root.addView(panel, plp);
        // Bottom control bar: back icon | PaxDroid + lamp at
        // its right | home icon. Icons are text glyphs drawn
        // by the platform font; no bundled assets.
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(0xFF000000);
        bottomStatus = new TextView(this);
        bottomStatus.setTextSize(9);
        bottomStatus.setSingleLine(true);
        bottomStatus.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bottomStatus.setTypeface(android.graphics.Typeface.MONOSPACE);
        bottomStatus.setTextColor(0xFF8E8E93);
        bottomStatus.setGravity(android.view.Gravity.CENTER);
        bar.addView(bottomStatus, new LinearLayout.LayoutParams(
            -1, (int) (18 * den)));
        LinearLayout barRow = new LinearLayout(this);
        barRow.setOrientation(LinearLayout.HORIZONTAL);
        barRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        bar.addView(barRow, new LinearLayout.LayoutParams(
            -1, (int) (56 * den)));
        Button logBtn = new Button(this);
        logBtn.setContentDescription("Back: close panel and log");
        styleBarIcon(logBtn, den, false);
        Button fullBtn = new Button(this);
        fullBtn.setContentDescription("Home: open menu panel");
        styleBarIcon(fullBtn, den, true);
        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.HORIZONTAL);
        center.setGravity(android.view.Gravity.CENTER);
        // Central square key (feature-phone center-key shape,
        // user-specified): plain black rounded square, no
        // text, lamp at its right; tap toggles the panel.
        // Sized/placed in the measured SENSES center zone.
        Button title = new Button(this);
        title.setText("");
        title.setContentDescription("Menu: toggle panel");
        android.graphics.drawable.GradientDrawable key =
            new android.graphics.drawable.GradientDrawable();
        key.setColor(0xFF1C1C1E);
        key.setCornerRadius(8 * den);
        key.setStroke(Math.max(1, (int) den), 0xFF48484A);
        title.setBackground(key);
        title.setMinWidth(0);
        title.setMinimumWidth(0);
        title.setMinHeight(0);
        title.setMinimumHeight(0);
        title.setPadding(0, 0, 0, 0);
        title.setLayoutParams(new LinearLayout.LayoutParams(
            (int) (64 * den), (int) (40 * den)));
        lampView = new View(this);
        int dot = (int) (12 * den);
        LinearLayout.LayoutParams lp =
            new LinearLayout.LayoutParams(dot, dot);
        lp.leftMargin = dot / 2;
        lp.gravity = android.view.Gravity.CENTER_VERTICAL;
        lampView.setLayoutParams(lp);
        setLampDrawable(0xFFD32F2F);
        center.addView(title);
        center.addView(lampView);
        barRow.addView(logBtn);
        barRow.addView(center, new LinearLayout.LayoutParams(
            0, -2, 1f));
        barRow.addView(fullBtn);
        bottomBar = bar;
        android.widget.FrameLayout.LayoutParams blp =
            new android.widget.FrameLayout.LayoutParams(-1,
                (int) (74 * den));
        blp.gravity = android.view.Gravity.BOTTOM;
        root.addView(bar, blp);
        setContentView(root);
        applyImmersive();
        setStatus("not running");
        // Tap the center PaxDroid name/icon (lamp at its
        // right) to pop the menu panel up, SENSES shape.
        center.setClickable(true);
        View.OnClickListener centerTap =
            new View.OnClickListener() {
            @Override public void onClick(View v) {
                panelView.setVisibility(panelView.getVisibility()
                    == View.VISIBLE ? View.GONE : View.VISIBLE);
            }
        };
        center.setOnClickListener(centerTap);
        title.setOnClickListener(centerTap);
        fullBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                panelView.setVisibility(View.VISIBLE);
            }
        });
        logBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                panelView.setVisibility(View.GONE);
                logScroll.setVisibility(View.GONE);
                statusView.setVisibility(View.VISIBLE);
            }
        });
        logs.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                panelView.setVisibility(View.GONE);
                boolean show = logScroll.getVisibility() != View.VISIBLE;
                logScroll.setVisibility(show ? View.VISIBLE : View.GONE);
                statusView.setVisibility(show ? View.GONE : View.VISIBLE);
            }
        });
        full.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                immersiveOn = !immersiveOn;
                applyImmersive();
                panelView.setVisibility(View.GONE);
            }
        });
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
                panelView.setVisibility(View.GONE);
                new Thread(new Runnable() {
                    @Override public void run() { startStage2(); }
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
        append("PaxDroid 0.4.9-stage2 ready. lamp=red (guest not running)\n");
        File sm = new File(guestRoot(), "system/bin/servicemanager");
        append(sm.exists()
            ? "guest tree present (" + sm.length() + " B servicemanager). "
              + "Tap Start stage 2.\n"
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
        setStatus(why);
        runOnUiThread(new Runnable() {
            @Override public void run() {
                setLampDrawable(color);
                if (color == 0xFFD32F2F && logScroll != null
                        && (why.contains("failed")
                            || why.contains("exception")
                            || why.contains("exited")))
                    { logScroll.setVisibility(View.VISIBLE);
                      statusView.setVisibility(View.GONE); }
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
        if (s.contains("dev.bootcomplete=1")
                || s.contains("sys.boot_completed=1"))
            sawBootCompleted = true;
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
        // qemu patches 0090/0070: who-killed-whom and guest exit
        // journals. Without these a SIGKILL death (zygote rc=137,
        // 0.3.4 field) leaves no trace anywhere.
        env.put("GUEST_KILL_LOG",
            new File(getFilesDir(), "guest-kill.log").getAbsolutePath());
        env.put("GUEST_EXIT_LOG",
            new File(getFilesDir(), "guest-exit.log").getAbsolutePath());
        env.put("GUEST_UID", Integer.toString(uid));
        env.put("GUEST_GID", Integer.toString(gid));
        env.put("TMPDIR", "/data/local/tmp");
        env.put("BOOTCLASSPATH",
            "/system/framework/core.jar:/system/framework/bouncycastle.jar:"
            + "/system/framework/ext.jar:/system/framework/framework.jar:"
            + "/system/framework/android.policy.jar:"
            + "/system/framework/services.jar:"
            + "/system/framework/core-junit.jar");
        env.put("ANDROID_BOOTLOGO", "0");
        env.put("ASEC_MOUNTPOINT", "/mnt/asec");
        env.put("LOOP_MOUNTPOINT", "/mnt/obb");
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
            "sys/class/net", "sys/class/net/lo"};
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
        for (int i = 0; i < wizard.length; i++) {
            File f = new File(guestRoot(), "system/app/" + wizard[i]);
            File parked = new File(guestRoot(),
                "system/app/" + wizard[i] + ".parked");
            if (f.isFile() && f.renameTo(parked))
                append("taming: parked system/app/" + wizard[i]
                    + " -> " + wizard[i] + ".parked"
                    + " (HOME goes to Launcher2)\n");
            else if (parked.isFile())
                append("taming: system/app/" + wizard[i]
                    + " already parked (HOME goes to Launcher2)\n");
            else
                append("taming: no system/app/" + wizard[i]
                    + ", left alone\n");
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
            {"sys/power/state", "on\n"},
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
        // wait_for_fb_* must NOT exist as plain files: qemu
        // (SENSES guest_fs fbwait) answers those nodes only
        // when absent from the tree -- sleep blocks forever,
        // wake says "awake". Planted empty files (0.3.9)
        // disabled that and SF's early-suspend thread spun
        // give-up/return screen on instant EOF (0.4.0 field).
        String[] fbwait = {"sys/power/wait_for_fb_sleep",
            "sys/power/wait_for_fb_wake"};
        for (int i = 0; i < fbwait.length; i++) {
            File f = new File(guestRoot(), fbwait[i]);
            if (f.exists() && f.delete())
                append("skeleton: removed planted " + fbwait[i]
                    + " (qemu answers fb-wait nodes)\n");
        }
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
            {"dalvik.vm.heapsize", "32m"},
            {"dalvik.vm.heapstartsize", "5m"},
            {"dalvik.vm.heapgrowthlimit", "32m"},
            {"ro.com.android.dataroaming", "false"},
            {"ro.setupwizard.mode", "DISABLED"},
        };
        for (int i = 0; i < kv.length; i++) props.set(kv[i][0], kv[i][1]);
    }

    // vold is stubbed host-side (AE precedent): accept, log the
    // command, answer generic success. Clearly logged as stub.
    private void startVoldStub() {
        try {
            File sockDir = new File(guestRoot(), "dev/socket");
            sockDir.mkdirs();
            File sock = new File(sockDir, "vold");
            if (sock.exists()) sock.delete();
            final LocalServerSocket srv =
                new LocalServerSocket(sock.getAbsolutePath());
            append("vold stub listening: " + sock.getAbsolutePath() + "\n");
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    while (propRunning) {
                        try {
                            final LocalSocket c = srv.accept();
                            new Thread(new Runnable() {
                                @Override public void run() {
                                    try {
                                        BufferedReader r = new BufferedReader(
                                            new InputStreamReader(
                                                c.getInputStream(),
                                                StandardCharsets.UTF_8));
                                        String line;
                                        while ((line = r.readLine()) != null) {
                                            append("vold-stub cmd: " + line
                                                + "\n");
                                            c.getOutputStream().write(
                                                "200 0 Command okay\n"
                                                .getBytes(
                                                    StandardCharsets.UTF_8));
                                            c.getOutputStream().flush();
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
        Process p = spawn(label, cmd, guestEnv(uid, gid));
        props.set("init.svc." + label, "running");
        writePropArea();
        return p;
    }

    // True-pixel fb preview: poll the fb0 backing file, decode
    // RGB565, show it. No decoration, no overlay.
    private void startFbPreview() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                File fb = new File(guestRoot(), "dev/graphics/fb0");
                byte[] buf = new byte[480 * 800 * 2];
                while (propRunning) {
                    try {
                        Thread.sleep(700);
                        if (!fb.exists() || fb.length() < buf.length)
                            continue;
                        FileInputStream in = new FileInputStream(fb);
                        int got = 0;
                        while (got < buf.length) {
                            int n = in.read(buf, got, buf.length - got);
                            if (n < 0) break;
                            got += n;
                        }
                        in.close();
                        if (got < buf.length) continue;
                        int[] px = new int[480 * 800];
                        long nz = 0;
                        for (int i = 0; i < px.length; i++) {
                            int v = (buf[i * 2] & 0xff)
                                | ((buf[i * 2 + 1] & 0xff) << 8);
                            if (v != 0) nz++;
                            int r = ((v >> 11) & 0x1f) << 3;
                            int g = ((v >> 5) & 0x3f) << 2;
                            int b = (v & 0x1f) << 3;
                            px[i] = 0xff000000 | (r << 16) | (g << 8) | b;
                        }
                        if (nz != fbNonZeroPx) fbFrames++;
                        fbNonZeroPx = nz;
                        final String bl = bottomLine(guestState);
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                if (bottomStatus != null)
                                    bottomStatus.setText(bl);
                            }
                        });
                        final Bitmap bmp = Bitmap.createBitmap(px, 480, 800,
                            Bitmap.Config.ARGB_8888);
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                fbView.setImageBitmap(bmp);
                            }
                        });
                    } catch (Exception ignored) {}
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private void startStage2() {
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
            servicesSeen.clear();
            fbFrames = 0;
            guestStartMs = System.currentTimeMillis();
            append("\n== stage 2 start ==\n");
            setLamp(0xFFF9A825, "starting");
            ensureSkeleton();
            ensureNoSetupWizard();
            ensureSysFiles();
            ensureGuestLogFiles();
            File fwRes = new File(guestRoot(),
                "system/framework/framework-res.apk");
            append("framework-res.apk: "
                + (fwRes.isFile() ? fwRes.length() + " bytes"
                    : "MISSING") + "\n");
            ensureFramebuffer();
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
                Thread.sleep(300);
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
            Process dbProc = spawnGuest("dbus",
                "/system/bin/dbus-daemon",
                new String[]{"--system", "--nofork"},
                1002, 1002, "dbus");
            Thread.sleep(800);
            append("dbus alive: " + isAlive(dbProc)
                + " socket=" + dbusSock.exists() + "\n");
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
            setLamp(pass ? 0xFF2E7D32 : 0xFFD32F2F,
                pass ? "desktop criteria met" : "stage 2 failed");
            saveLog();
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
