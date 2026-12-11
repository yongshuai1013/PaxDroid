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
import java.util.Comparator;
import java.util.TreeMap;

/**
 * Guest property store plus serializer for the Gingerbread bionic prop area
 * (guest /dev/__properties__, mmap'ed read-only by guest libc). The socket
 * service that feeds this store lives on the MainActivity side; this class
 * is pure Java so it can be unit-tested on the host.
 *
 * Prop area layout (all little-endian, offsets relative to area start):
 *   prop_area { u32 bytes_used, serial, magic=0x504f5250, version=0xfc6ed0ab,
 *               u32 reserved[28], u32 toc[1] }   toc[0] = first-segment BST root
 *   prop_bt   { u32 namelen, prop, left, right, children; char name[] }
 *             one node per '.'-separated segment; left/right form a BST over
 *             sibling segments, children roots the next segment level, prop
 *             points at the prop_info for the full name ending here (or 0)
 *   prop_info { char name[32]; u32 serial; char value[92] }
 *             serial high byte = value length, low 24 bits = change counter
 * The file is exactly 128 KiB, zero padded.
 */
public final class PropertyStore {
    public static final int AREA_SIZE = 131072;
    public static final int NAME_MAX = 32;   // including NUL
    public static final int VALUE_MAX = 92;  // including NUL
    private static final int HEADER_SIZE = 132; // 4*4 + 28*4 + 4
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

    private static final class Node {
        final String segment;
        // bionic find_bt orders siblings by (namelen, memcmp),
        // NOT plain lexicographic. A lexicographic BST leaves
        // most properties unreachable (69/72 in the soju set,
        // incl. ro.build.version.sdk -> Build.SDK_INT parse
        // NumberFormatException inside AMS <clinit>, and
        // ro.sf.lcd_density reading as undefined in the field).
        final TreeMap<String, Node> children =
            new TreeMap<String, Node>(new Comparator<String>() {
                @Override public int compare(String a, String b) {
                    if (a.length() != b.length())
                        return a.length() - b.length();
                    return a.compareTo(b);
                }
            });
        String fullName;      // non-null if a property ends at this node
        int offset, propOffset, leftOffset, rightOffset, childrenOffset;
        Node(String segment) { this.segment = segment; }
    }

    public synchronized void writeAreaFile(File f) throws IOException {
        Node root = new Node("");
        for (Map.Entry<String, String> e : props.entrySet()) {
            String[] seg = e.getKey().split("\\.", -1);
            Node cur = root;
            for (int i = 0; i < seg.length; i++) {
                Node next = cur.children.get(seg[i]);
                if (next == null) {
                    next = new Node(seg[i]);
                    cur.children.put(seg[i], next);
                }
                cur = next;
            }
            cur.fullName = e.getKey();
        }

        // Allocate: walk the trie, giving every bt node and prop_info an
        // offset. Sibling BSTs are built balanced (median root) so guest
        // lookup stays shallow regardless of insertion order.
        Alloc alloc = new Alloc();
        int toc = allocateLevel(new ArrayList<Node>(root.children.values()), alloc);
        if (alloc.cursor > AREA_SIZE)
            throw new IOException("prop area overflow: need " + alloc.cursor
                    + " bytes, area is " + AREA_SIZE);

        byte[] area = new byte[AREA_SIZE];
        put32(area, 0, alloc.cursor);          // bytes_used
        put32(area, 4, serialCounter);         // serial
        put32(area, 8, 0x504f5250);            // magic "PROP"
        put32(area, 12, 0xfc6ed0ab);          // version
        put32(area, 128, toc);                 // toc[0]
        writeLevel(new ArrayList<Node>(root.children.values()), area);
        // prop_info records were allocated alongside their nodes; emit them
        // by walking the trie once more.
        writeInfos(root, area);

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

    private static final class Alloc {
        int cursor = HEADER_SIZE;
        int alloc(int size) {
            int off = cursor;
            cursor += (size + 3) & ~3;
            return off;
        }
    }

    /** Allocates one sibling level as a balanced BST; returns root offset. */
    private int allocateLevel(List<Node> level, Alloc alloc) {
        if (level.isEmpty()) return 0;
        return allocateBst(level, 0, level.size() - 1, alloc);
    }

    private int allocateBst(List<Node> level, int lo, int hi, Alloc alloc) {
        if (lo > hi) return 0;
        int mid = (lo + hi) >>> 1;
        Node n = level.get(mid);
        n.offset = alloc.alloc(20 + n.segment.getBytes(UTF8).length + 1);
        if (n.fullName != null) n.propOffset = alloc.alloc(NAME_MAX + 4 + VALUE_MAX);
        n.leftOffset = allocateBst(level, lo, mid - 1, alloc);
        n.rightOffset = allocateBst(level, mid + 1, hi, alloc);
        n.childrenOffset = allocateLevel(
                new ArrayList<Node>(n.children.values()), alloc);
        return n.offset;
    }

    private void writeLevel(List<Node> level, byte[] area) {
        for (int i = 0; i < level.size(); i++) {
            Node n = level.get(i);
            byte[] name = n.segment.getBytes(UTF8);
            put32(area, n.offset, name.length);
            put32(area, n.offset + 4, n.propOffset);
            put32(area, n.offset + 8, n.leftOffset);
            put32(area, n.offset + 12, n.rightOffset);
            put32(area, n.offset + 16, n.childrenOffset);
            System.arraycopy(name, 0, area, n.offset + 20, name.length);
            writeLevel(new ArrayList<Node>(n.children.values()), area);
        }
    }

    private void writeInfos(Node n, byte[] area) {
        if (n.fullName != null) {
            String value = props.get(n.fullName);
            byte[] name = n.fullName.getBytes(UTF8);
            byte[] val = value.getBytes(UTF8);
            System.arraycopy(name, 0, area, n.propOffset, name.length);
            int serial = (val.length << 24)
                    | (serials.get(n.fullName).intValue() & 0xffffff);
            put32(area, n.propOffset + NAME_MAX, serial);
            System.arraycopy(val, 0, area, n.propOffset + NAME_MAX + 4, val.length);
        }
        for (Node c : n.children.values()) writeInfos(c, area);
    }

    private static void put32(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }
}
