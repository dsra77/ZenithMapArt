package com.dsra77.zenithmapart.litematic;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Minimal NBT reader (big-endian), just enough for `.litematic` files.
 * Produces plain Java objects:
 * Compound -> Map&lt;String,Object&gt;, List -> List&lt;Object&gt;,
 * ByteArray -> byte[], IntArray -> int[], LongArray -> long[],
 * String -> String, numbers -> their boxed types.
 */
public final class Nbt {

    private Nbt() {
    }

    public static Map<String, Object> read(Path file) throws IOException {
        try (InputStream raw = Files.newInputStream(file)) {
            return read(raw);
        }
    }

    public static Map<String, Object> read(InputStream rawStream) throws IOException {
        InputStream in = new BufferedInputStream(maybeGzip(rawStream), 64 * 1024);
        DataInputStream din = new DataInputStream(in);
        int type = din.readUnsignedByte();
        if (type != TAG_COMPOUND) {
            throw new IOException("Root tag is not a compound: " + type);
        }
        readString(din);
        Object root = readPayload(din, type);
        if (!(root instanceof Map)) {
            throw new IOException("Root payload is not a compound");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) root;
        return map;
    }

    /** Some tools produce already-decompressed NBT, detect the gzip magic instead of assuming. */
    private static InputStream maybeGzip(InputStream in) throws IOException {
        if (!in.markSupported()) {
            in = new BufferedInputStream(in);
        }
        in.mark(2);
        int b1 = in.read();
        int b2 = in.read();
        in.reset();
        if (b1 == 0x1F && b2 == 0x8B) {
            return new GZIPInputStream(in, 64 * 1024);
        }
        return in;
    }

    public static final int TAG_END = 0;
    public static final int TAG_BYTE = 1;
    public static final int TAG_SHORT = 2;
    public static final int TAG_INT = 3;
    public static final int TAG_LONG = 4;
    public static final int TAG_FLOAT = 5;
    public static final int TAG_DOUBLE = 6;
    public static final int TAG_BYTE_ARRAY = 7;
    public static final int TAG_STRING = 8;
    public static final int TAG_LIST = 9;
    public static final int TAG_COMPOUND = 10;
    public static final int TAG_INT_ARRAY = 11;
    public static final int TAG_LONG_ARRAY = 12;

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readUnsignedShort();
        byte[] bytes = new byte[len];
        in.readFully(bytes);
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static Object readPayload(DataInputStream in, int type) throws IOException {
        switch (type) {
            case TAG_BYTE:
                return in.readByte();
            case TAG_SHORT:
                return in.readShort();
            case TAG_INT:
                return in.readInt();
            case TAG_LONG:
                return in.readLong();
            case TAG_FLOAT:
                return in.readFloat();
            case TAG_DOUBLE:
                return in.readDouble();
            case TAG_BYTE_ARRAY: {
                int len = in.readInt();
                byte[] bytes = new byte[len];
                in.readFully(bytes);
                return bytes;
            }
            case TAG_STRING:
                return readString(in);
            case TAG_LIST: {
                int elemType = in.readUnsignedByte();
                int len = in.readInt();
                List<Object> list = new ArrayList<>(Math.max(0, Math.min(len, 4096)));
                if (elemType == TAG_END) {
                    return list;
                }
                for (int i = 0; i < len; i++) {
                    list.add(readPayload(in, elemType));
                }
                return list;
            }
            case TAG_COMPOUND: {
                Map<String, Object> map = new HashMap<>();
                while (true) {
                    int childType = in.readUnsignedByte();
                    if (childType == TAG_END) {
                        return map;
                    }
                    String name = readString(in);
                    map.put(name, readPayload(in, childType));
                }
            }
            case TAG_INT_ARRAY: {
                int len = in.readInt();
                int[] values = new int[len];
                for (int i = 0; i < len; i++) {
                    values[i] = in.readInt();
                }
                return values;
            }
            case TAG_LONG_ARRAY: {
                int len = in.readInt();
                long[] values = new long[len];
                for (int i = 0; i < len; i++) {
                    values[i] = in.readLong();
                }
                return values;
            }
            default:
                throw new EOFException("Unknown NBT tag type: " + type);
        }
    }

    // ---- typed accessors -------------------------------------------------

    @SuppressWarnings("unchecked")
    public static Map<String, Object> compound(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> list(Object o) {
        return o instanceof List ? (List<Object>) o : null;
    }

    public static int[] ints(Object o) {
        if (o instanceof int[]) {
            return (int[]) o;
        }
        if (o instanceof byte[]) {
            byte[] b = (byte[]) o;
            int[] r = new int[b.length];
            for (int i = 0; i < b.length; i++) {
                r[i] = b[i];
            }
            return r;
        }
        if (o instanceof List) {
            List<Object> l = list(o);
            int[] r = new int[l.size()];
            for (int i = 0; i < r.length; i++) {
                r[i] = ((Number) l.get(i)).intValue();
            }
            return r;
        }
        return null;
    }

    public static long[] longs(Object o) {
        if (o instanceof long[]) {
            return (long[]) o;
        }
        if (o instanceof List) {
            List<Object> l = list(o);
            long[] r = new long[l.size()];
            for (int i = 0; i < r.length; i++) {
                r[i] = ((Number) l.get(i)).longValue();
            }
            return r;
        }
        return null;
    }

    public static String string(Object o) {
        return o instanceof String ? (String) o : null;
    }

    public static int intValue(Object o, int def) {
        return o instanceof Number ? ((Number) o).intValue() : def;
    }
}
