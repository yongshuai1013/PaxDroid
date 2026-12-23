package com.yongshuai.paxdroid;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Stage-1 firmware importer: factory zip / inner image zip / bare system.img
 * -> guest root tree (system/ + ramdisk/ + skeleton). Pure Java, no Android
 * API; java.nio.file is used only to create symlinks (minSdk 26 has it).
 * The image is never bundled with the app; failures throw, never fake success.
 */
public final class Importer {
    private Importer() {}

    public interface Log { void log(String s); }

    public static class Result {
        public Map<String, String> buildProps = new LinkedHashMap<String, String>();
        /** Regular files extracted from the system image. */
        public int fileCount;
        /** Sum of regular-file sizes in the system image. */
        public long totalBytes;
        /** "path (N bytes)" for the key files checked after import. */
        public List<String> keyFiles = new ArrayList<String>();
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String[] PARKED = {
        "bootanimation", "vold", "rild", "netd", "installd", "mediaserver",
        "zygote", "adbd", "debuggerd", "dbus-daemon", "bluetoothd", "wpa_supplicant"
    };
    private static final String[] KEY_BIN = {
        "system/bin/servicemanager", "system/bin/surfaceflinger",
        "system/bin/app_process", "system/bin/linker"
    };

    public static Result importFirmware(InputStream in, File guestRoot, Log log) throws Exception {
        final Log lg = log != null ? log : new Log() { public void log(String s) {} };
        if (in == null) throw new IOException("input stream is null");
        if (!guestRoot.isDirectory() && !guestRoot.mkdirs())
            throw new IOException("cannot create guest root " + guestRoot);
        File tmp = new File(guestRoot, ".import-tmp");
        deleteRecursive(tmp);
        if (!tmp.mkdirs()) throw new IOException("cannot create temp dir " + tmp);
        try {
            File[] imgs = locateImages(in, tmp, lg); // [system.img, boot.img or null]
            if (imgs[0] == null)
                throw new IOException("no system.img found (expected factory zip, "
                        + "image-*.zip, or bare system.img)");
            File raw = new File(tmp, "system.raw");
            expandSparse(imgs[0], raw, lg);

            lg.log("ext4: extracting system tree");
            Ext4 ext4 = new Ext4(raw, lg);
            File systemDir = new File(guestRoot, "system");
            ensureDir(systemDir);
            ext4.extractTree(systemDir);
            lg.log("ext4: done, " + ext4.fileCount + " files, " + ext4.totalBytes
                    + " bytes, " + ext4.dirCount + " dirs, " + ext4.symlinkCount
                    + " symlinks, " + ext4.skippedCount + " skipped (device/fifo/socket)");

            if (imgs[1] != null) extractRamdisk(imgs[1], new File(guestRoot, "ramdisk"), lg);
            else lg.log("ramdisk: no boot.img in input, skipped");

            makeSkeleton(guestRoot, lg);
            Result r = new Result();
            r.fileCount = ext4.fileCount;
            r.totalBytes = ext4.totalBytes;
            r.buildProps = parseBuildProp(new File(systemDir, "build.prop"), lg);
            int sdk = 0;
            try { sdk = Integer.parseInt(
                r.buildProps.get("ro.build.version.sdk")); }
            catch (Exception ignored) {}
            tame(guestRoot, lg, sdk);
            checkKeyFiles(guestRoot, r, lg);
            lg.log("import complete: " + r.fileCount + " files, " + r.totalBytes + " bytes");
            return r;
        } finally {
            deleteRecursive(tmp);
        }
    }

    // ---- locating system.img / boot.img ---------------------------------

    /** Returns {system.img, boot.img-or-null} as temp files. */
    private static File[] locateImages(InputStream in, File tmp, Log lg) throws Exception {
        BufferedInputStream bin = new BufferedInputStream(in, 65536);
        bin.mark(4);
        byte[] magic = new byte[4];
        int n = readUpTo(bin, magic);
        bin.reset();
        boolean isZip = n == 4 && magic[0] == 'P' && magic[1] == 'K'
                && magic[2] == 3 && magic[3] == 4;
        boolean isGzip = n >= 2 && (magic[0] & 0xff) == 0x1f
                && (magic[1] & 0xff) == 0x8b;
        if (isGzip) {
            // occam-style factory .tgz wrapping image-*.zip.
            File imageZip = scanTarGz(bin, tmp, lg);
            if (imageZip == null)
                throw new IOException("tgz contains no image-*.zip");
            lg.log("input: factory tgz, inner image zip = "
                    + imageZip.getName());
            FileInputStream fis = new FileInputStream(imageZip);
            try {
                File[] inner = scanZip(
                    new BufferedInputStream(fis, 65536), tmp, lg, "inner");
                if (inner[0] == null)
                    throw new IOException(
                        "inner image zip contains no system.img");
                return new File[]{inner[0], inner[1]};
            } finally { fis.close(); imageZip.delete(); }
        }
        if (!isZip) {
            lg.log("input: bare system.img (not a zip)");
            File sys = new File(tmp, "system.img");
            copy(bin, sys);
            return new File[]{sys, null};
        }
        File[] found = scanZip(bin, tmp, lg, "outer");
        if (found[2] != null) { // image-*.zip inside a factory zip
            lg.log("input: factory zip, inner image zip = " + found[2].getName());
            FileInputStream fis = new FileInputStream(found[2]);
            try {
                File[] inner = scanZip(new BufferedInputStream(fis, 65536), tmp, lg, "inner");
                if (inner[0] == null)
                    throw new IOException("inner image zip contains no system.img");
                return new File[]{inner[0], inner[1]};
            } finally { fis.close(); found[2].delete(); }
        }
        if (found[0] != null) lg.log("input: inner image zip (system.img at top level)");
        return new File[]{found[0], found[1]};
    }

    /** Streams a gzip tar; extracts only image-*.zip, skips the rest. */
    private static File scanTarGz(InputStream in, File tmp, Log lg)
            throws Exception {
        InputStream tar = new BufferedInputStream(
            new GZIPInputStream(in, 65536), 65536);
        byte[] hdr = new byte[512];
        byte[] buf = new byte[65536];
        File imageZip = null;
        while (true) {
            int got = readUpTo(tar, hdr);
            if (got == 0) break;
            if (got < 512) throw new IOException("tar: truncated header");
            boolean zero = true;
            for (int i = 0; i < 512; i++) if (hdr[i] != 0) zero = false;
            if (zero) break;
            String name = tarStr(hdr, 0, 100);
            String prefix = tarStr(hdr, 345, 155);
            if (prefix.length() > 0) name = prefix + "/" + name;
            long size = tarOctal(hdr, 124, 12);
            char type = (char) hdr[156];
            checkTraversal(name);
            String base = name.substring(
                name.lastIndexOf('/') + 1).toLowerCase();
            boolean want = (type == '0' || type == 0)
                && base.startsWith("image-") && base.endsWith(".zip");
            if (want) {
                imageZip = new File(tmp, base);
                lg.log("tgz: extracting " + name + " (" + size + " bytes)");
                OutputStream out = new BufferedOutputStream(
                    new FileOutputStream(imageZip), 65536);
                try { copyExact(tar, out, size, buf); }
                finally { out.close(); }
            } else {
                skipBytes(tar, size, buf);
            }
            long pad = (512 - (size & 511)) & 511;
            if (pad > 0) skipBytes(tar, pad, buf);
        }
        return imageZip;
    }

    private static String tarStr(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, UTF8);
    }

    private static long tarOctal(byte[] b, int off, int len)
            throws IOException {
        long v = 0; boolean any = false;
        for (int i = off; i < off + len; i++) {
            int c = b[i];
            if (c == 0 || c == ' ') { if (any) break; else continue; }
            if (c < '0' || c > '7')
                throw new IOException("tar: bad octal size field");
            v = (v << 3) + (c - '0'); any = true;
        }
        return v;
    }

    private static void copyExact(InputStream in, OutputStream out,
            long n, byte[] buf) throws IOException {
        long left = n;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r < 0) throw new IOException("tar: truncated entry");
            out.write(buf, 0, r); left -= r;
        }
    }

    /** Streams one zip level; extracts system.img/boot.img/image-*.zip only. */
    private static File[] scanZip(InputStream in, File tmp, Log lg, String level)
            throws Exception {
        File sys = null, boot = null, imageZip = null;
        ZipInputStream zin = new ZipInputStream(in);
        ZipEntry e;
        while ((e = zin.getNextEntry()) != null) {
            String name = e.getName();
            checkTraversal(name);
            if (e.isDirectory()) continue;
            String base = name.substring(name.lastIndexOf('/') + 1).toLowerCase();
            File dst = null;
            if (base.equals("system.img")) dst = sys = new File(tmp, level + "-system.img");
            else if (base.equals("boot.img")) dst = boot = new File(tmp, level + "-boot.img");
            else if (base.startsWith("image-") && base.endsWith(".zip"))
                dst = imageZip = new File(tmp, base);
            if (dst != null) {
                lg.log(level + " zip: extracting " + name);
                copy(zin, dst);
            }
            zin.closeEntry();
        }
        return new File[]{sys, boot, imageZip};
    }

    private static void checkTraversal(String name) throws IOException {
        String[] parts = name.split("/");
        for (int i = 0; i < parts.length; i++)
            if (parts[i].equals(".."))
                throw new IOException("path traversal rejected: " + name);
    }

    private static int readUpTo(InputStream in, byte[] buf) throws IOException {
        int off = 0, r;
        while (off < buf.length && (r = in.read(buf, off, buf.length - off)) >= 0) off += r;
        return off;
    }

    private static void copy(InputStream in, File dst) throws IOException {
        OutputStream out = new BufferedOutputStream(new FileOutputStream(dst), 65536);
        try {
            byte[] buf = new byte[65536];
            int r;
            while ((r = in.read(buf)) >= 0) if (r > 0) out.write(buf, 0, r);
        } finally { out.close(); }
    }

    // ---- Android sparse image -------------------------------------------

    private static void expandSparse(File img, File raw, Log lg) throws Exception {
        RandomAccessFile in = new RandomAccessFile(img, "r");
        try {
            byte[] hdr = new byte[28];
            if (in.length() < 28 || in.read(hdr) < 28)
                throw new IOException("system.img too small: " + in.length() + " bytes");
            long magic = u32(hdr, 0);
            if (magic != 0xed26ff3aL) {
                lg.log("sparse: no sparse magic (0x" + Long.toHexString(magic)
                        + "), treating system.img as raw ext4");
                in.seek(0);
                OutputStream out = new BufferedOutputStream(new FileOutputStream(raw), 65536);
                try {
                    byte[] buf = new byte[65536];
                    int r;
                    while ((r = in.read(buf)) >= 0) if (r > 0) out.write(buf, 0, r);
                } finally { out.close(); }
                return;
            }
            int fileHdrSz = u16(hdr, 8), chunkHdrSz = u16(hdr, 10);
            long blkSz = u32(hdr, 12), totalBlks = u32(hdr, 16), totalChunks = u32(hdr, 20);
            if (fileHdrSz < 28 || chunkHdrSz < 12 || blkSz == 0 || blkSz > 1048576)
                throw new IOException("bad sparse header: fileHdr=" + fileHdrSz
                        + " chunkHdr=" + chunkHdrSz + " blkSz=" + blkSz);
            lg.log("sparse: expanding " + totalChunks + " chunks, block " + blkSz
                    + ", output " + (totalBlks * blkSz) + " bytes");
            in.seek(fileHdrSz);
            RandomAccessFile out = new RandomAccessFile(raw, "rw");
            try {
                out.setLength(0);
                byte[] chdr = new byte[chunkHdrSz];
                byte[] buf = new byte[65536];
                long writtenBlks = 0;
                for (long c = 0; c < totalChunks; c++) {
                    readFully(in, chdr, 0, chunkHdrSz);
                    int type = u16(chdr, 0);
                    long chunkBlks = u32(chdr, 4), totalSz = u32(chdr, 8);
                    long dataSz = totalSz - chunkHdrSz;
                    if (dataSz < 0) throw new IOException("bad sparse chunk size " + totalSz);
                    long outBytes = chunkBlks * blkSz;
                    if (type == 0xcac1) { // RAW
                        if (dataSz != outBytes)
                            throw new IOException("sparse RAW chunk size mismatch");
                        long left = outBytes;
                        while (left > 0) {
                            int want = (int) Math.min(buf.length, left);
                            readFully(in, buf, 0, want);
                            out.write(buf, 0, want);
                            left -= want;
                        }
                    } else if (type == 0xcac2) { // FILL
                        if (dataSz != 4) throw new IOException("bad sparse FILL chunk");
                        byte[] fill = new byte[4];
                        readFully(in, fill, 0, 4);
                        byte[] block = new byte[(int) blkSz];
                        for (int i = 0; i < block.length; i++) block[i] = fill[i & 3];
                        for (long b = 0; b < chunkBlks; b++) out.write(block);
                    } else if (type == 0xcac3) { // DONT_CARE: hole (zeros)
                        if (dataSz != 0) skipFully(in, dataSz);
                        out.seek(out.getFilePointer() + outBytes);
                    } else if (type == 0xcac4) { // CRC32: not verified, skipped
                        skipFully(in, dataSz);
                        continue;
                    } else {
                        throw new IOException("unknown sparse chunk type 0x"
                                + Integer.toHexString(type));
                    }
                    writtenBlks += chunkBlks;
                }
                out.setLength(totalBlks * blkSz);
                if (writtenBlks != totalBlks)
                    throw new IOException("sparse block count mismatch: wrote "
                            + writtenBlks + " of " + totalBlks);
            } finally { out.close(); }
        } finally { in.close(); }
    }

    private static void readFully(RandomAccessFile in, byte[] buf, int off, int len)
            throws IOException {
        int got = 0;
        while (got < len) {
            int r = in.read(buf, off + got, len - got);
            if (r < 0) throw new IOException("unexpected end of file");
            got += r;
        }
    }

    private static void skipFully(RandomAccessFile in, long n) throws IOException {
        in.seek(in.getFilePointer() + n);
    }

    // ---- boot.img ramdisk (gzip cpio newc) -------------------------------

    private static void extractRamdisk(File bootImg, File ramdiskDir, Log lg) throws Exception {
        RandomAccessFile in = new RandomAccessFile(bootImg, "r");
        try {
            byte[] hdr = new byte[48];
            if (in.length() < 48 || in.read(hdr) < 48
                    || !"ANDROID!".equals(new String(hdr, 0, 8, "US-ASCII")))
                throw new IOException("boot.img: bad Android boot image magic");
            long kernelSz = u32(hdr, 8), ramdiskSz = u32(hdr, 16), pageSz = u32(hdr, 36);
            if (pageSz == 0 || (pageSz & (pageSz - 1)) != 0)
                throw new IOException("boot.img: bad page size " + pageSz);
            long ramdiskOff = pageSz + ((kernelSz + pageSz - 1) / pageSz) * pageSz;
            if (ramdiskSz == 0) { lg.log("ramdisk: boot.img has no ramdisk"); return; }
            if (ramdiskOff + ramdiskSz > in.length())
                throw new IOException("boot.img: ramdisk extends past end of file");
            lg.log("ramdisk: " + ramdiskSz + " bytes at offset " + ramdiskOff);
            in.seek(ramdiskOff);
            byte[] gz = new byte[(int) ramdiskSz];
            readFully(in, gz, 0, gz.length);
            InputStream cpio;
            if (gz.length > 2 && (gz[0] & 0xff) == 0x1f && (gz[1] & 0xff) == 0x8b) {
                cpio = new GZIPInputStream(new java.io.ByteArrayInputStream(gz));
            } else if (gz.length > 6 && gz[0] == '0' && gz[1] == '7') {
                cpio = new java.io.ByteArrayInputStream(gz);
            } else {
                throw new IOException("ramdisk: unsupported compression (first bytes "
                        + Integer.toHexString(gz[0] & 0xff) + " "
                        + Integer.toHexString(gz[1] & 0xff) + "), only gzip/raw cpio");
            }
            ensureDir(ramdiskDir);
            int files = 0, skipped = 0;
            byte[] buf = new byte[65536];
            while (true) {
                byte[] h = new byte[110];
                int got = readUpTo(cpio, h);
                if (got == 0) break;
                if (got < 110) throw new IOException("cpio: truncated header");
                String magic = new String(h, 0, 6, "US-ASCII");
                if (!magic.equals("070701") && !magic.equals("070702"))
                    throw new IOException("cpio: bad magic " + magic);
                long mode = hex(h, 14), fileSz = hex(h, 54), nameSz = hex(h, 94);
                if (nameSz <= 0 || nameSz > 4096)
                    throw new IOException("cpio: bad name size " + nameSz);
                byte[] nameBuf = new byte[(int) nameSz];
                if (readUpTo(cpio, nameBuf) < nameSz)
                    throw new IOException("cpio: truncated name");
                String name = new String(nameBuf, 0, (int) nameSz - 1, UTF8);
                skipPad(cpio, 110 + nameSz);
                if (name.equals("TRAILER!!!")) break;
                String rel = name;
                while (rel.startsWith("./")) rel = rel.substring(2);
                if (rel.startsWith("/")) rel = rel.substring(1);
                checkTraversal(rel);
                long type = mode & 0170000;
                if (rel.length() > 0 && type == 0040000) { // directory
                    ensureDir(new File(ramdiskDir, rel));
                    skipBytes(cpio, fileSz, buf);
                } else if (rel.length() > 0 && type == 0100000) { // regular file
                    File dst = new File(ramdiskDir, rel);
                    ensureDir(dst.getParentFile());
                    if (Files.isSymbolicLink(dst.toPath())) dst.delete();
                    OutputStream out = new BufferedOutputStream(
                            new FileOutputStream(dst), 65536);
                    try {
                        long left = fileSz;
                        while (left > 0) {
                            int r = cpio.read(buf, 0, (int) Math.min(buf.length, left));
                            if (r < 0) throw new IOException("cpio: truncated file " + rel);
                            out.write(buf, 0, r);
                            left -= r;
                        }
                    } finally { out.close(); }
                    if ((mode & 0111) != 0) dst.setExecutable(true, false);
                    files++;
                } else { // symlink/device/fifo: stage 1 takes files+dirs only
                    if (rel.length() > 0) skipped++;
                    skipBytes(cpio, fileSz, buf);
                }
                skipPad(cpio, fileSz);
            }
            cpio.close();
            lg.log("ramdisk: extracted " + files + " files, skipped " + skipped
                    + " non-regular entries");
        } finally { in.close(); }
    }

    private static long hex(byte[] b, int off) throws IOException {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            int c = b[off + i];
            int d = c >= '0' && c <= '9' ? c - '0'
                    : c >= 'a' && c <= 'f' ? c - 'a' + 10
                    : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
            if (d < 0) throw new IOException("cpio: bad hex field");
            v = (v << 4) | d;
        }
        return v;
    }

    private static void skipPad(InputStream in, long n) throws IOException {
        long pad = (4 - (n & 3)) & 3;
        skipBytes(in, pad, new byte[4]);
    }

    private static void skipBytes(InputStream in, long n, byte[] buf) throws IOException {
        long left = n;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r < 0) throw new IOException("unexpected end of stream");
            left -= r;
        }
    }

    // ---- skeleton, taming, integrity -------------------------------------

    private static void makeSkeleton(File guestRoot, Log lg) throws IOException {
        String[] dirs = {"data", "dev/socket", "proc", "sys", "cache", "sdcard",
                "system", "data/data", "data/system", "data/misc", "data/local/tmp",
                "data/app-lib", "data/resource-cache", "data/misc/keychain",
                "data/security", "storage/emulated/0", "mnt/shell/emulated"};
        for (int i = 0; i < dirs.length; i++) ensureDir(new File(guestRoot, dirs[i]));
        lg.log("skeleton: guest directories ready");
    }

    private static void tame(File guestRoot, Log lg, int sdk) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("# PaxDroid stage 1: services the host orchestrator does NOT start.\n");
        sb.append("# Files stay in the tree; parking is a host decision, nothing deleted.\n");
        for (int i = 0; i < PARKED.length; i++) sb.append(PARKED[i]).append('\n');
        writeText(new File(guestRoot, "parked-services.txt"), sb.toString());
        lg.log("taming: parked-services.txt written (" + PARKED.length + " services)");

        File egl = new File(guestRoot, "system/lib/egl/egl.cfg");
        if (egl.isFile()) {
            String orig = readText(egl).trim().replace('\n', ';');
            writeText(egl, "0 0 android\n");
            lg.log("taming: egl.cfg [" + orig + "] -> [0 0 android] (software GL)");
        } else {
            lg.log("taming: no system/lib/egl/egl.cfg, left alone");
        }

        // SetupWizard also declares MAIN+HOME; on a fresh userdata
        // (device_provisioned unset) HOME resolves to the wizard,
        // which needs account/network and never reaches a desktop
        // (field: lockscreen shows, no desktop). Park it out of the
        // package scan path so HOME goes straight to Launcher2.
        // Rename only, nothing deleted; reversible by hand.
        String[] wizard = {"SetupWizard.apk", "SetupWizard.odex",
                "LiveWallpapers.apk", "LiveWallpapers.odex"};
        String[] appDirs = {"system/app/", "system/priv-app/"};
        for (int d = 0; d < appDirs.length; d++)
        for (int i = 0; i < wizard.length; i++) {
            File f = new File(guestRoot, appDirs[d] + wizard[i]);
            File parked = new File(guestRoot,
                    appDirs[d] + wizard[i] + ".parked");
            if (f.isFile() && f.renameTo(parked))
                lg.log("taming: parked " + appDirs[d] + wizard[i]
                        + " -> " + wizard[i] + ".parked");
            else if (parked.isFile())
                lg.log("taming: " + appDirs[d] + wizard[i]
                        + " already parked");
        }
        // sdk>=19 vendor HALs (gralloc.msm8960 etc.) probe ion/kgsl
        // nodes the guest does not have; park them so HAL variant
        // search falls through to gralloc.default (fake fb0).
        if (sdk >= 19) {
            File hw = new File(guestRoot, "system/lib/hw");
            File[] libs = hw.listFiles();
            if (libs != null) for (int i = 0; i < libs.length; i++) {
                String n = libs[i].getName();
                if ((n.endsWith(".msm8960.so") || n.endsWith(".mako.so"))
                        && libs[i].renameTo(
                            new File(hw, n + ".parked")))
                    lg.log("taming: parked system/lib/hw/" + n
                            + " (HAL falls through to default)");
            }
        }
    }

    private static Map<String, String> parseBuildProp(File f, Log lg) throws IOException {
        if (!f.isFile()) throw new IOException("system/build.prop missing after import");
        Map<String, String> props = new LinkedHashMap<String, String>();
        String[] lines = readText(f).split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.length() == 0 || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq > 0) props.put(line.substring(0, eq).trim(),
                    line.substring(eq + 1).trim());
        }
        lg.log("build.prop: " + props.size() + " properties, ro.build.fingerprint="
                + props.get("ro.build.fingerprint"));
        return props;
    }

    private static void checkKeyFiles(File guestRoot, Result r, Log lg) throws IOException {
        List<String> missing = new ArrayList<String>();
        for (int i = 0; i < KEY_BIN.length; i++) {
            File f = new File(guestRoot, KEY_BIN[i]);
            if (!f.isFile()) { missing.add(KEY_BIN[i]); continue; }
            if (!f.canExecute()) f.setExecutable(true, false);
            if (!f.canExecute()) missing.add(KEY_BIN[i] + " (not executable)");
            else r.keyFiles.add(KEY_BIN[i] + " (" + f.length() + " bytes)");
        }
        if (!missing.isEmpty())
            throw new IOException("key binaries missing/unusable: " + missing);
        String[] extra = {"system/build.prop", "system/lib/libbinder.so",
                "ramdisk/init", "ramdisk/init.rc"};
        for (int i = 0; i < extra.length; i++) {
            File f = new File(guestRoot, extra[i]);
            if (f.isFile()) r.keyFiles.add(extra[i] + " (" + f.length() + " bytes)");
            else lg.log("key file absent (not fatal): " + extra[i]);
        }
        for (int i = 0; i < r.keyFiles.size(); i++) lg.log("key file: " + r.keyFiles.get(i));
    }

    private static String readText(File f) throws IOException {
        InputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) >= 0) if (r > 0) bos.write(buf, 0, r);
            return new String(bos.toByteArray(), UTF8);
        } finally { in.close(); }
    }

    private static void writeText(File f, String s) throws IOException {
        OutputStream out = new FileOutputStream(f);
        try { out.write(s.getBytes(UTF8)); } finally { out.close(); }
    }

    private static void ensureDir(File dir) throws IOException {
        if (dir == null) return;
        if (Files.isSymbolicLink(dir.toPath())) dir.delete();
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
            throw new IOException("cannot create directory " + dir);
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists() && !Files.isSymbolicLink(f.toPath())) return;
        if (f.isDirectory() && !Files.isSymbolicLink(f.toPath())) {
            File[] kids = f.listFiles();
            if (kids != null) for (int i = 0; i < kids.length; i++) deleteRecursive(kids[i]);
        }
        f.delete();
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static long u32(byte[] b, int off) {
        return (b[off] & 0xffL) | ((b[off + 1] & 0xffL) << 8)
                | ((b[off + 2] & 0xffL) << 16) | ((b[off + 3] & 0xffL) << 24);
    }

    // ---- read-only ext4 (extents + direct/indirect blocks) ---------------

    private static final class Ext4 {
        private final RandomAccessFile raf;
        private final Log lg;
        private final int blockSize, inodeSize, inodesPerGroup, descSize;
        private final long inodeCount;
        private final long[] inodeTable; // per group, in blocks
        int fileCount, dirCount, symlinkCount, skippedCount;
        long totalBytes;

        Ext4(File img, Log lg) throws IOException {
            this.lg = lg;
            raf = new RandomAccessFile(img, "r");
            byte[] sb = new byte[1024];
            if (raf.length() < 2048) throw new IOException("ext4: image too small");
            raf.seek(1024);
            readFully(raf, sb, 0, 1024);
            if (u16(sb, 56) != 0xef53)
                throw new IOException("ext4: bad superblock magic 0x"
                        + Integer.toHexString(u16(sb, 56)));
            inodeCount = u32(sb, 0);
            long blocks = u32(sb, 4);
            long firstData = u32(sb, 20);
            int logBs = (int) u32(sb, 24);
            if (logBs > 6) throw new IOException("ext4: unsupported block size log " + logBs);
            blockSize = 1024 << logBs;
            long blocksPerGroup = u32(sb, 32);
            inodesPerGroup = (int) u32(sb, 40);
            long rev = u32(sb, 76);
            inodeSize = rev >= 1 ? u16(sb, 88) : 128;
            long incompat = u32(sb, 96);
            descSize = (incompat & 0x80) != 0 && u16(sb, 254) >= 32 ? u16(sb, 254) : 32;
            if (blocksPerGroup == 0 || inodesPerGroup == 0 || inodeSize < 128)
                throw new IOException("ext4: bad geometry");
            int groups = (int) ((blocks - firstData + blocksPerGroup - 1) / blocksPerGroup);
            inodeTable = new long[groups];
            long gdtOff = (blockSize == 1024 ? 2L : 1L) * blockSize;
            byte[] desc = new byte[descSize];
            for (int g = 0; g < groups; g++) {
                raf.seek(gdtOff + (long) g * descSize);
                readFully(raf, desc, 0, descSize);
                long lo = u32(desc, 8);
                long hi = descSize >= 64 ? u32(desc, 40) : 0;
                inodeTable[g] = lo | (hi << 32);
            }
            lg.log("ext4: block " + blockSize + ", inode " + inodeSize + ", "
                    + groups + " groups, " + inodeCount + " inodes, incompat 0x"
                    + Long.toHexString(incompat));
        }

        private static final class Inode {
            int mode;
            long size, flags, mtime;
            final byte[] block = new byte[60]; // i_block
        }

        private Inode readInode(long ino) throws IOException {
            if (ino < 1 || ino > inodeCount)
                throw new IOException("ext4: inode out of range " + ino);
            int group = (int) ((ino - 1) / inodesPerGroup);
            int index = (int) ((ino - 1) % inodesPerGroup);
            if (group >= inodeTable.length)
                throw new IOException("ext4: inode group out of range " + ino);
            byte[] raw = new byte[inodeSize];
            raf.seek(inodeTable[group] * blockSize + (long) index * inodeSize);
            readFully(raf, raw, 0, inodeSize);
            Inode n = new Inode();
            n.mode = u16(raw, 0);
            n.size = u32(raw, 4);
            if ((n.mode & 0170000) == 0100000) n.size |= u32(raw, 108) << 32;
            n.mtime = u32(raw, 16);
            n.flags = u32(raw, 32);
            System.arraycopy(raw, 40, n.block, 0, 60);
            return n;
        }

        private byte[] readBlock(long blk) throws IOException {
            byte[] buf = new byte[blockSize];
            if (blk == 0) return buf; // hole
            raf.seek(blk * blockSize);
            readFully(raf, buf, 0, blockSize);
            return buf;
        }

        /** One extent: logical block, length, physical block (0 = hole/zero). */
        private static final class Extent {
            long logical, length, physical;
        }

        private List<Extent> extentsOf(Inode n) throws IOException {
            List<Extent> out = new ArrayList<Extent>();
            collectExtents(n.block, 0, out);
            // insertion order is already logical order in a valid tree; sort anyway
            java.util.Collections.sort(out, new java.util.Comparator<Extent>() {
                public int compare(Extent a, Extent b) {
                    return a.logical < b.logical ? -1 : a.logical == b.logical ? 0 : 1;
                }
            });
            return out;
        }

        private void collectExtents(byte[] node, int depth, List<Extent> out)
                throws IOException {
            if (depth > 5) throw new IOException("ext4: extent tree too deep");
            if (u16(node, 0) != 0xf30a)
                throw new IOException("ext4: bad extent header magic 0x"
                        + Integer.toHexString(u16(node, 0)));
            int entries = u16(node, 2), max = u16(node, 4), nodeDepth = u16(node, 6);
            if (entries > max || 12 + entries * 12 > node.length)
                throw new IOException("ext4: bad extent entry count " + entries);
            for (int i = 0; i < entries; i++) {
                int off = 12 + i * 12;
                if (nodeDepth == 0) {
                    Extent e = new Extent();
                    e.logical = u32(node, off);
                    int len = u16(node, off + 4);
                    boolean uninit = len > 32768;
                    e.length = uninit ? len - 32768 : len;
                    e.physical = uninit ? 0
                            : u32(node, off + 8) | ((long) u16(node, off + 6) << 32);
                    out.add(e);
                } else {
                    long child = u32(node, off + 4) | ((long) u16(node, off + 8) << 32);
                    collectExtents(readBlock(child), depth + 1, out);
                }
            }
        }

        /** Physical block for a logical block via direct/indirect pointers. */
        private long indirectBlock(Inode n, long logical) throws IOException {
            long perBlock = blockSize / 4;
            if (logical < 12) return u32(n.block, (int) logical * 4);
            logical -= 12;
            if (logical < perBlock)
                return pointerAt(u32(n.block, 48), logical);
            logical -= perBlock;
            if (logical < perBlock * perBlock) {
                long mid = pointerAt(u32(n.block, 52), logical / perBlock);
                return pointerAt(mid, logical % perBlock);
            }
            logical -= perBlock * perBlock;
            long a = pointerAt(u32(n.block, 56), logical / (perBlock * perBlock));
            long b = pointerAt(a, (logical / perBlock) % perBlock);
            return pointerAt(b, logical % perBlock);
        }

        private long pointerAt(long blk, long index) throws IOException {
            if (blk == 0) return 0;
            byte[] buf = new byte[4];
            raf.seek(blk * blockSize + index * 4);
            readFully(raf, buf, 0, 4);
            return u32(buf, 0);
        }

        /** Streams inode content to out, zero-filling holes. */
        private void streamTo(Inode n, OutputStream out) throws IOException {
            long left = n.size;
            if (left == 0) return;
            if ((n.flags & 0x80000) != 0) { // EXTENTS
                List<Extent> exts = extentsOf(n);
                long logical = 0;
                for (int i = 0; i < exts.size() && left > 0; i++) {
                    Extent e = exts.get(i);
                    if (e.logical > logical) // hole before this extent
                        left -= writeZeros(out, Math.min(left,
                                (e.logical - logical) * blockSize));
                    logical = Math.max(logical, e.logical);
                    for (long b = 0; b < e.length && left > 0; b++) {
                        long phys = e.physical == 0 ? 0 : e.physical + b;
                        left -= writeBlock(out, phys, left);
                        logical++;
                    }
                }
                if (left > 0) writeZeros(out, left);
            } else {
                long blocks = (n.size + blockSize - 1) / blockSize;
                for (long lb = 0; lb < blocks && left > 0; lb++)
                    left -= writeBlock(out, indirectBlock(n, lb), left);
            }
        }

        private long writeBlock(OutputStream out, long phys, long left) throws IOException {
            int want = (int) Math.min(blockSize, left);
            if (phys == 0) return writeZeros(out, want);
            byte[] buf = readBlock(phys);
            out.write(buf, 0, want);
            return want;
        }

        private long writeZeros(OutputStream out, long n) throws IOException {
            byte[] zeros = new byte[8192];
            long left = n;
            while (left > 0) {
                int want = (int) Math.min(zeros.length, left);
                out.write(zeros, 0, want);
                left -= want;
            }
            return n;
        }

        private byte[] readAll(Inode n) throws IOException {
            if (n.size > 67108864L)
                throw new IOException("ext4: refusing to load " + n.size + " bytes in memory");
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) n.size);
            streamTo(n, bos);
            return bos.toByteArray();
        }

        void extractTree(File dstRoot) throws IOException {
            try {
                extractDir(2, dstRoot, "", 0, new java.util.HashSet<Long>());
            } finally { raf.close(); }
        }

        private void extractDir(long ino, File dst, String rel, int depth,
                java.util.Set<Long> ancestors) throws IOException {
            if (depth > 64) throw new IOException("ext4: directory too deep at " + rel);
            if (!ancestors.add(ino))
                throw new IOException("ext4: directory cycle at " + rel);
            Inode dir = readInode(ino);
            if ((dir.mode & 0170000) != 0040000)
                throw new IOException("ext4: inode " + ino + " is not a directory");
            byte[] data = readAll(dir);
            int pos = 0;
            while (pos + 8 <= data.length) {
                long childIno = u32(data, pos);
                int recLen = u16(data, pos + 4);
                int nameLen = data[pos + 6] & 0xff;
                if (recLen < 8 || (recLen & 3) != 0 || pos + recLen > data.length
                        || nameLen > recLen - 8)
                    throw new IOException("ext4: corrupt dir entry in /" + rel
                            + " at " + pos);
                if (childIno != 0 && nameLen > 0) {
                    String name = new String(data, pos + 8, nameLen, UTF8);
                    if (!name.equals(".") && !name.equals("..")) {
                        if (name.indexOf('/') >= 0 || name.indexOf('\0') >= 0)
                            throw new IOException("ext4: bad file name in /" + rel);
                        extractEntry(childIno, new File(dst, name),
                                rel.length() == 0 ? name : rel + "/" + name,
                                depth, ancestors);
                    }
                }
                pos += recLen;
                // entries never cross a block boundary; resync at block end
                if (pos % blockSize != 0 && data.length - pos < 8)
                    pos = ((pos / blockSize) + 1) * blockSize;
            }
            ancestors.remove(ino);
        }

        private void extractEntry(long ino, File dst, String rel, int depth,
                java.util.Set<Long> ancestors) throws IOException {
            Inode n = readInode(ino);
            int type = n.mode & 0170000;
            if (type == 0040000) {
                ensureDir(dst);
                dirCount++;
                extractDir(ino, dst, rel, depth + 1, ancestors);
            } else if (type == 0100000) {
                ensureDir(dst.getParentFile());
                if (Files.isSymbolicLink(dst.toPath())) dst.delete();
                OutputStream out = new BufferedOutputStream(
                        new FileOutputStream(dst), 65536);
                try { streamTo(n, out); } finally { out.close(); }
                if (dst.length() != n.size)
                    throw new IOException("ext4: size mismatch writing " + rel);
                if ((n.mode & 0111) != 0) dst.setExecutable(true, false);
                if (n.mtime > 0) dst.setLastModified(n.mtime * 1000L);
                fileCount++;
                totalBytes += n.size;
                if (fileCount % 500 == 0)
                    lg.log("ext4: " + fileCount + " files extracted...");
            } else if (type == 0120000) {
                String target;
                if (n.size < 60 && u16(n.block, 0) != 0xf30a) // fast symlink
                    target = new String(n.block, 0, (int) n.size, UTF8);
                else
                    target = new String(readAll(n), UTF8);
                ensureDir(dst.getParentFile());
                if (dst.exists() || Files.isSymbolicLink(dst.toPath()))
                    deleteRecursive(dst);
                Files.createSymbolicLink(dst.toPath(), Paths.get(target));
                symlinkCount++;
            } else {
                skippedCount++;
                lg.log("ext4: skipping special file " + rel + " mode 0"
                        + Integer.toOctalString(n.mode));
            }
        }
    }
}
