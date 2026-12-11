package com.yongshuai.paxdroid;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private TextView logView;
    private StringBuilder log = new StringBuilder();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Button run = new Button(this);
        run.setText("Run stage 0 test");
        Button copy = new Button(this);
        copy.setText("Copy log");
        logView = new TextView(this);
        logView.setTextIsSelectable(true);
        logView.setTextSize(12);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(logView);
        root.addView(run);
        root.addView(copy);
        root.addView(scroll);
        setContentView(root);
        run.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                new Thread(new Runnable() {
                    @Override public void run() { runTest(); }
                }).start();
            }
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
        append("PaxDroid 0.1.0-stage0 ready. Tap Run stage 0 test.\n");
    }

    private void append(final String s) {
        log.append(s);
        runOnUiThread(new Runnable() {
            @Override public void run() { logView.setText(log.toString()); }
        });
    }

    private File extractAsset(String name) throws Exception {
        File f = new File(getFilesDir(), name);
        InputStream in = getAssets().open(name);
        FileOutputStream out = new FileOutputStream(f);
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close(); out.close();
        f.setExecutable(true, false);
        return f;
    }

    private void runCmd(String label, String... cmd) {
        append("\n$ " + label + "\n");
        long t0 = System.nanoTime();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            pb.directory(getFilesDir());
            Process p = pb.start();
            BufferedReader r = new BufferedReader(new InputStreamReader(
                p.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) append(line + "\n");
            int rc = p.waitFor();
            long ms = (System.nanoTime() - t0) / 1000000;
            append("[exit=" + rc + " " + ms + "ms]\n");
        } catch (Exception e) {
            append("[error: " + e + "]\n");
        }
    }

    private void runTest() {
        log = new StringBuilder();
        try {
            String qemu = new File(getApplicationInfo().nativeLibraryDir,
                "libqemu.so").getAbsolutePath();
            append("qemu: " + qemu + "\n");
            append("qemu exists: " + new File(qemu).exists()
                + " size=" + new File(qemu).length() + "\n");
            File busybox = extractAsset("busybox-arm");
            File hello = extractAsset("hello-arm");
            append("busybox size=" + busybox.length()
                + " hello size=" + hello.length() + "\n");
            runCmd("qemu-arm --version", qemu, "--version");
            runCmd("busybox uname -a", qemu, busybox.getAbsolutePath(),
                "uname", "-a");
            runCmd("busybox ls /", qemu, busybox.getAbsolutePath(),
                "ls", "/");
            runCmd("busybox echo paxdroid-stage0-ok", qemu,
                busybox.getAbsolutePath(), "echo", "paxdroid-stage0-ok");
            runCmd("hello", qemu, hello.getAbsolutePath());
            append("\nDONE\n");
        } catch (Exception e) {
            append("[fatal: " + e + "]\n");
        }
        try {
            File f = new File(getFilesDir(), "stage0-log.txt");
            FileOutputStream out = new FileOutputStream(f);
            out.write(log.toString().getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Exception ignored) {}
    }
}
