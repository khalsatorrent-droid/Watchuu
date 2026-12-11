package com.watchuu.tgmusic.mtproto;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Inflater;

/**
 * Schema driven TL (Type Language) reader and writer.
 *
 * The Telegram API has well over a thousand constructors; writing a class for each by hand
 * is not realistic, so the schema is shipped as data ({@link TlSchemaData}) and objects are
 * read into {@link Obj} maps. Values are: Integer, Long, Double, String, byte[] (bytes and
 * int128/int256), Boolean, List, Obj.
 */
public final class Tl {
    private Tl() {}

    public static final int VECTOR = 0x1cb5c415;
    public static final int GZIP = 0x3072cfa1;
    public static final int BOOL_TRUE = 0x997275b5;
    public static final int BOOL_FALSE = 0xbc799737;

    /** One decoded or to-be-encoded TL object. */
    public static final class Obj {
        public final String name;
        public final Map<String, Object> f = new LinkedHashMap<>();

        public Obj(String name) { this.name = name; }

        public Obj put(String key, Object value) { f.put(key, value); return this; }

        public Object get(String key) { return f.get(key); }
        public Obj obj(String key) { Object v = f.get(key); return v instanceof Obj ? (Obj) v : null; }
        public String str(String key) { Object v = f.get(key); return v instanceof String ? (String) v : null; }
        public byte[] bytes(String key) { Object v = f.get(key); return v instanceof byte[] ? (byte[]) v : null; }
        public int i(String key) { Object v = f.get(key); return v instanceof Number ? ((Number) v).intValue() : 0; }
        public long l(String key) { Object v = f.get(key); return v instanceof Number ? ((Number) v).longValue() : 0L; }
        public boolean has(String key) { return f.get(key) != null; }
        public boolean flag(String key) { return Boolean.TRUE.equals(f.get(key)); }

        @SuppressWarnings("unchecked")
        public List<Object> list(String key) {
            Object v = f.get(key);
            return v instanceof List ? (List<Object>) v : new ArrayList<Object>();
        }

        public List<Obj> objs(String key) {
            List<Obj> out = new ArrayList<>();
            for (Object o : list(key)) if (o instanceof Obj) out.add((Obj) o);
            return out;
        }

        public boolean is(String n) { return name.equals(n); }

        @Override public String toString() { return name + f; }
    }

    /** Already-serialized TL bytes, used for the generic `!X` query parameter. */
    public static final class Raw {
        public final byte[] data;
        public Raw(byte[] data) { this.data = data; }
    }

    public static final class Param {
        final String name;
        final String type;      // base type after stripping the flag condition
        final int flagBit;      // -1 when unconditional
        final String flagField; // which flags field the bit lives in
        Param(String name, String type, int flagBit, String flagField) {
            this.name = name; this.type = type; this.flagBit = flagBit; this.flagField = flagField;
        }
    }

    public static final class Ctor {
        final String name;
        final int id;
        final String result;
        final boolean function;
        final List<Param> params = new ArrayList<>();
        Ctor(String name, int id, String result, boolean function) {
            this.name = name; this.id = id; this.result = result; this.function = function;
        }
    }

    private static final Map<Integer, Ctor> BY_ID = new HashMap<>();
    private static final Map<String, Ctor> BY_NAME = new HashMap<>();
    private static boolean loaded;

    private static synchronized void load() {
        if (loaded) return;
        for (String chunk : TlSchemaData.CHUNKS) {
            for (String line : chunk.split("\n")) {
                if (line.isEmpty()) continue;
                // "C|F name hexid ResultType param param ..."
                String[] parts = line.split(" ");
                boolean fn = parts[0].equals("F");
                Ctor c = new Ctor(parts[1], (int) Long.parseLong(parts[2], 16), parts[3], fn);
                for (int i = 4; i < parts.length; i++) {
                    String p = parts[i];
                    int colon = p.indexOf(':');
                    if (colon < 0) continue;
                    String pname = p.substring(0, colon);
                    String ptype = p.substring(colon + 1);
                    int bit = -1;
                    String field = null;
                    int q = ptype.indexOf('?');
                    if (q > 0) {
                        String cond = ptype.substring(0, q);
                        int dot = cond.indexOf('.');
                        field = cond.substring(0, dot);
                        bit = Integer.parseInt(cond.substring(dot + 1));
                        ptype = ptype.substring(q + 1);
                    }
                    c.params.add(new Param(pname, ptype, bit, field));
                }
                if (!BY_ID.containsKey(c.id) || fn == false) BY_ID.put(c.id, c);
                BY_NAME.put(c.name, c);
            }
        }
        loaded = true;
    }

    static Ctor ctor(String name) {
        load();
        Ctor c = BY_NAME.get(name);
        if (c == null) throw new IllegalArgumentException("unknown TL constructor " + name);
        return c;
    }

    // ================================================================== reader

    public static final class Reader {
        private final byte[] buf;
        private int pos;
        private final int end;

        public Reader(byte[] data) { this(data, 0, data.length); }
        public Reader(byte[] data, int off, int len) { this.buf = data; this.pos = off; this.end = off + len; }

        public int position() { return pos; }
        public int remaining() { return end - pos; }

        private void need(int n) {
            if (n < 0 || pos + n > end) throw new IllegalStateException("TL: read past end (" + n + " at " + pos + "/" + end + ")");
        }

        public int readInt() {
            need(4);
            int v = (buf[pos] & 0xff) | ((buf[pos + 1] & 0xff) << 8) | ((buf[pos + 2] & 0xff) << 16) | ((buf[pos + 3] & 0xff) << 24);
            pos += 4;
            return v;
        }

        public long readLong() {
            long lo = readInt() & 0xffffffffL;
            long hi = readInt() & 0xffffffffL;
            return (hi << 32) | lo;
        }

        public double readDouble() { return Double.longBitsToDouble(readLong()); }

        public byte[] readRaw(int n) {
            need(n);
            byte[] out = new byte[n];
            System.arraycopy(buf, pos, out, 0, n);
            pos += n;
            return out;
        }

        public byte[] readBytes() {
            need(1);
            int len = buf[pos++] & 0xff;
            int hdr = 1;
            if (len >= 254) {
                need(3);
                len = (buf[pos] & 0xff) | ((buf[pos + 1] & 0xff) << 8) | ((buf[pos + 2] & 0xff) << 16);
                pos += 3;
                hdr = 4;
            }
            byte[] out = readRaw(len);
            int pad = (4 - ((len + hdr) % 4)) % 4;
            need(pad);
            pos += pad;
            return out;
        }

        public String readString() {
            return new String(readBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }

        /** A boxed object: the constructor id comes first. */
        public Object readBoxed() {
            int id = readInt();
            switch (id) {
                case BOOL_TRUE: return Boolean.TRUE;
                case BOOL_FALSE: return Boolean.FALSE;
                case VECTOR: {
                    int n = readInt();
                    if (n < 0 || n > 1_000_000) throw new IllegalStateException("TL: bad vector length " + n);
                    List<Object> out = new ArrayList<>(Math.min(n, 4096));
                    for (int i = 0; i < n; i++) out.add(readBoxed());
                    return out;
                }
                case GZIP: {
                    byte[] packed = readBytes();
                    return new Reader(inflate(packed)).readBoxed();
                }
                default:
                    load();
                    Ctor c = BY_ID.get(id);
                    if (c == null) throw new IllegalStateException(String.format("TL: unknown constructor %08x", id));
                    return readBody(c);
            }
        }

        public Obj readObj() {
            Object o = readBoxed();
            if (o instanceof Obj) return (Obj) o;
            throw new IllegalStateException("TL: expected an object, got " + o);
        }

        Obj readBody(Ctor c) {
            Obj out = new Obj(c.name);
            Map<String, Integer> flags = new HashMap<>();
            for (Param p : c.params) {
                if (p.flagBit >= 0) {
                    Integer fv = flags.get(p.flagField);
                    if (fv == null || ((fv >> p.flagBit) & 1) == 0) continue;
                }
                Object v = readType(p.type);
                if (p.type.equals("#")) flags.put(p.name, (Integer) v);
                if (!(v == null)) out.f.put(p.name, v);
            }
            return out;
        }

        Object readType(String t) {
            switch (t) {
                case "#": case "int": return readInt();
                case "long": return readLong();
                case "double": return readDouble();
                case "string": return readString();
                case "bytes": return readBytes();
                case "int128": return readRaw(16);
                case "int256": return readRaw(32);
                case "true": return Boolean.TRUE;
                case "Bool": return readBoxed();
                case "Object": return readBoxed();
                default:
            }
            String lower = t.toLowerCase();
            if (lower.startsWith("vector<")) {
                String inner = t.substring(7, t.length() - 1);
                boolean boxed = t.charAt(0) == 'V';
                // `Vector<X>` is boxed (carries the vector id); `vector<X>` is bare
                if (boxed) {
                    int id = readInt();
                    if (id != VECTOR) throw new IllegalStateException(String.format("TL: expected vector, got %08x", id));
                }
                int n = readInt();
                if (n < 0 || n > 1_000_000) throw new IllegalStateException("TL: bad vector length " + n);
                List<Object> out = new ArrayList<>(Math.min(n, 4096));
                for (int i = 0; i < n; i++) out.add(readType(inner));
                return out;
            }
            if (t.startsWith("%")) {
                return readBody(ctor(t.substring(1)));
            }
            // lowercase first letter (after any namespace) means a bare type
            if (isBare(t)) return readBody(ctor(t));
            return readBoxed();
        }
    }

    static boolean isBare(String t) {
        int dot = t.lastIndexOf('.');
        char ch = t.charAt(dot + 1);
        return Character.isLowerCase(ch) && !t.equals("true");
    }

    /**
     * gzip_packed carries a real gzip file (1f 8b header, deflate body, crc trailer). v7 fed it to a
     * zlib Inflater, which rejects the gzip header, so every answer Telegram compressed (the
     * bot's user record, message lists) failed with "inflate failed" and nothing was sent.
     */
    public static byte[] inflate(byte[] data) {
        try {
            if (data.length >= 2 && (data[0] & 0xff) == 0x1f && (data[1] & 0xff) == 0x8b) {
                java.util.zip.GZIPInputStream in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(data));
                ByteArrayOutputStream out = new ByteArrayOutputStream(data.length * 4);
                byte[] tmp = new byte[8192];
                int n;
                while ((n = in.read(tmp)) > 0) out.write(tmp, 0, n);
                in.close();
                return out.toByteArray();
            }
            // not gzip: zlib first, then raw deflate
            for (boolean raw : new boolean[]{false, true}) {
                try {
                    Inflater inf = new Inflater(raw);
                    inf.setInput(data);
                    ByteArrayOutputStream out = new ByteArrayOutputStream(data.length * 4);
                    byte[] tmp = new byte[8192];
                    while (!inf.finished()) {
                        int n = inf.inflate(tmp);
                        if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                        out.write(tmp, 0, n);
                    }
                    inf.end();
                    if (out.size() > 0) return out.toByteArray();
                } catch (java.util.zip.DataFormatException ignored) {
                }
            }
            throw new java.io.IOException("not gzip, zlib or deflate data");
        } catch (Exception e) {
            throw new IllegalStateException("TL: gzip_packed inflate failed", e);
        }
    }

    // ================================================================== writer

    public static final class Writer {
        private byte[] buf = new byte[256];
        private int len;

        private void ensure(int n) {
            if (len + n > buf.length) {
                byte[] bigger = new byte[Math.max(buf.length * 2, len + n)];
                System.arraycopy(buf, 0, bigger, 0, len);
                buf = bigger;
            }
        }

        public Writer writeInt(int v) {
            ensure(4);
            buf[len++] = (byte) v; buf[len++] = (byte) (v >> 8); buf[len++] = (byte) (v >> 16); buf[len++] = (byte) (v >> 24);
            return this;
        }

        public Writer writeLong(long v) { writeInt((int) v); writeInt((int) (v >> 32)); return this; }

        public Writer writeDouble(double d) { return writeLong(Double.doubleToLongBits(d)); }

        public Writer writeRaw(byte[] b) { return writeRaw(b, 0, b.length); }

        public Writer writeRaw(byte[] b, int off, int n) {
            ensure(n);
            System.arraycopy(b, off, buf, len, n);
            len += n;
            return this;
        }

        public Writer writeBytes(byte[] b) {
            int n = b.length;
            if (n < 254) {
                ensure(1);
                buf[len++] = (byte) n;
            } else {
                ensure(4);
                buf[len++] = (byte) 254;
                buf[len++] = (byte) n; buf[len++] = (byte) (n >> 8); buf[len++] = (byte) (n >> 16);
            }
            writeRaw(b);
            int pad = (4 - (len % 4)) % 4;
            ensure(pad);
            for (int i = 0; i < pad; i++) buf[len++] = 0;
            return this;
        }

        public Writer writeString(String s) { return writeBytes(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }

        public int size() { return len; }

        public byte[] toByteArray() {
            byte[] out = new byte[len];
            System.arraycopy(buf, 0, out, 0, len);
            return out;
        }

        /** Boxed write of a constructor, flags are computed from which optional fields are set. */
        public Writer writeObj(Obj o) {
            Ctor c = ctor(o.name);
            writeInt(c.id);
            return writeBody(c, o);
        }

        Writer writeBody(Ctor c, Obj o) {
            // compute every flags field first
            Map<String, Integer> flagValues = new HashMap<>();
            for (Param p : c.params) {
                if (p.type.equals("#")) flagValues.put(p.name, 0);
            }
            for (Param p : c.params) {
                if (p.flagBit >= 0) {
                    Object v = o.f.get(p.name);
                    boolean present = v != null && !(p.type.equals("true") && !Boolean.TRUE.equals(v));
                    if (present) flagValues.put(p.flagField, flagValues.get(p.flagField) | (1 << p.flagBit));
                }
            }
            for (Param p : c.params) {
                if (p.type.equals("#")) {
                    Object explicit = o.f.get(p.name);
                    int fv = flagValues.get(p.name);
                    if (explicit instanceof Number) fv |= ((Number) explicit).intValue();
                    writeInt(fv);
                    continue;
                }
                if (p.flagBit >= 0) {
                    if ((flagValues.get(p.flagField) >> p.flagBit & 1) == 0) continue;
                    if (p.type.equals("true")) continue;
                }
                Object v = o.f.get(p.name);
                if (v == null) throw new IllegalArgumentException(c.name + ": missing field " + p.name);
                writeType(p.type, v);
            }
            return this;
        }

        @SuppressWarnings("unchecked")
        void writeType(String t, Object v) {
            switch (t) {
                case "int": writeInt(((Number) v).intValue()); return;
                case "long": writeLong(((Number) v).longValue()); return;
                case "double": writeDouble(((Number) v).doubleValue()); return;
                case "string": writeString((String) v); return;
                case "bytes": writeBytes((byte[]) v); return;
                case "int128": writeFixed((byte[]) v, 16); return;
                case "int256": writeFixed((byte[]) v, 32); return;
                case "Bool": writeInt(Boolean.TRUE.equals(v) ? BOOL_TRUE : BOOL_FALSE); return;
                case "true": return;
                default:
            }
            if (t.toLowerCase().startsWith("vector<")) {
                String inner = t.substring(7, t.length() - 1);
                if (t.charAt(0) == 'V') writeInt(VECTOR);
                List<Object> list = (List<Object>) v;
                writeInt(list.size());
                for (Object item : list) writeType(inner, item);
                return;
            }
            if (v instanceof Raw) { writeRaw(((Raw) v).data); return; }
            if (v instanceof Obj) {
                if (isBare(t)) writeBody(ctor(((Obj) v).name), (Obj) v);
                else writeObj((Obj) v);
                return;
            }
            throw new IllegalArgumentException("TL: cannot write " + v.getClass() + " as " + t);
        }

        private void writeFixed(byte[] b, int n) {
            if (b.length != n) throw new IllegalArgumentException("expected " + n + " bytes, got " + b.length);
            writeRaw(b);
        }
    }

    /** Serializes a single object (boxed). */
    public static byte[] encode(Obj o) {
        return new Writer().writeObj(o).toByteArray();
    }

    public static Obj decode(byte[] data) {
        return new Reader(data).readObj();
    }

    public static Obj obj(String name) { return new Obj(name); }

    /** True when {@code o} is the named constructor. */
    public static boolean isA(Object o, String name) {
        return o instanceof Obj && ((Obj) o).name.equals(name);
    }
}
