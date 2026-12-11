package com.yongshuai.paxdroid;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Guest property store plus serializer for the Gingerbread bionic prop area
 * (guest /dev/__properties__, mmap'ed read-only by guest libc). The socket
 * service that feeds this store lives on the MainActivity side; this class
 * is pure Java so it can be unit-tested on the host.
 *
 * Prop area layout is the Gingerbread flat format (see serialization
 * section below for the disassembly evidence). The file is exactly
 * 128 KiB, zero padded.
 */
public final class PropertyStore {
    public static final int AREA_SIZE = 131072;
    public static final int NAME_MAX = 32;   // including NUL
    public static final int VALUE_MAX = 92;  // including NUL
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private final LinkedHashMap<String, String> props =
            new LinkedHashMap<String, String>();
    private final Map<String, Integer> serials = new LinkedHashMap<String, Integer>();
    private int serialCounter;

    /**
     * Sets a property. ro.* is first-write-wins (returns false if already
     * set); everything else overwrites. Returns whether the value took effect.
     */
    public synchronized boolean set(String key, String value) {
        validate(key, value);
        if (key.startsWith("ro.") && props.containsKey(key)) return false;
        props.put(key, value);
        serials.put(key, ++serialCounter);
        return true;
    }

    public synchronized String get(String key, String def) {
        String v = props.get(key);
        return v != null ? v : def;
    }

    public synchronized Map<String, String> snapshot() {
        return new LinkedHashMap<String, String>(props);
    }

    private static void validate(String key, String value) {
        if (key == null || key.length() == 0 || key.length() >= NAME_MAX)
            throw new IllegalArgumentException("bad property name: " + key);
        if (value == null || value.length() >= VALUE_MAX)
            throw new IllegalArgumentException("property value too long for " + key
                    + " (max " + (VALUE_MAX - 1) + " chars)");
        String[] seg = key.split("\\.", -1);
        for (int i = 0; i < seg.length; i++) {
            if (seg[i].length() == 0)
                throw new IllegalArgumentException("empty segment in property name: " + key);
            for (int j = 0; j < seg[i].length(); j++) {
                char c = seg[i].charAt(j);
                boolean ok = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z'
                        || c >= '0' && c <= '9' || c == '_' || c == '-';
                if (!ok) throw new IllegalArgumentException(
                        "bad character '" + c + "' in property name: " + key);
            }
        }
        if (value.indexOf('\0') >= 0)
            throw new IllegalArgumentException("NUL in property value for " + key);
    }

    // ---- prop area serialization -----------------------------------------
    // Gingerbread (2.3) flat format, verified by disassembling soju
    // libc.so __system_properties_init/__system_property_find/
    // __system_property_find_nth (0.4.6 field: workspace fd and env
    // reached the guest, SF still read lcd_density as undefined):
    //   init: getenv(ANDROID_PROPERTY_WORKSPACE), atoi fd, strchr ',',
    //         atoi size, mmap(NULL,size,PROT_READ,MAP_SHARED,fd,0),
    //         requires area[8]==0x504f5250 ("PROP") and
    //         area[12]==0x45434f76, else munmap and every read is empty.
    //   find: count=area[0]; toc entries at area+32, one u32 each:
    //         (namelen<<24)|prop_info_offset; linear scan, memcmp name.
    //   prop_info: char name[32]; u32 serial; char value[92].
    // This is NOT the later BST (prop_bt) area: writing that shape
    // with version 0xfc6ed0ab made init reject the whole area.
    private static final int HEADER_SIZE = 32;

    public synchronized void writeAreaFile(File f) throws IOException {
        List<Map.Entry<String, String>> entries =
            new ArrayList<Map.Entry<String, String>>(props.entrySet());
        int tocSize = entries.size() * 4;
        int infoSize = NAME_MAX + 4 + VALUE_MAX;
        int used = HEADER_SIZE + tocSize + entries.size() * infoSize;
        if (used > AREA_SIZE)
            throw new IOException("prop area overflow: need " + used
                    + " bytes, area is " + AREA_SIZE);
        byte[] area = new byte[AREA_SIZE];
        put32(area, 0, entries.size());        // count
        put32(area, 4, serialCounter << 1);    // serial (even: bit0=updating)
        put32(area, 8, 0x504f5250);            // magic "PROP"
        put32(area, 12, 0x45434f76);           // 2.3 version
        for (int i = 0; i < entries.size(); i++) {
            Map.Entry<String, String> e = entries.get(i);
            byte[] name = e.getKey().getBytes(UTF8);
            byte[] val = e.getValue().getBytes(UTF8);
            int off = HEADER_SIZE + tocSize + i * infoSize;
            put32(area, HEADER_SIZE + i * 4,
                    (name.length << 24) | off);
            System.arraycopy(name, 0, area, off, name.length);
            // Serial bit0 is the writer-updating flag: guest
            // __system_property_read futex-waits while it is set
            // (soju libc.so disassembly, 0.4.7 getprop probe hung
            // forever on an odd serial). Keep serials even.
            int serial = (val.length << 24)
                    | ((serials.get(e.getKey()).intValue() << 1)
                        & 0xffffff);
            put32(area, off + NAME_MAX, serial);
            System.arraycopy(val, 0, area, off + NAME_MAX + 4, val.length);
        }
        File parent = f.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        // Rewrite in place WITHOUT truncating: running guests
        // mmap this file via ANDROID_PROPERTY_WORKSPACE, and a
        // truncate-to-zero window would SIGBUS them.
        java.io.RandomAccessFile raf =
            new java.io.RandomAccessFile(f, "rw");
        try {
            raf.seek(0);
            raf.write(area);
            raf.setLength(AREA_SIZE);
        } finally { raf.close(); }
    }

    private static void put32(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }
}
