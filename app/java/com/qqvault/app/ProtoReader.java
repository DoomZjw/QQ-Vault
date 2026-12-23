package com.qqvault.app;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Minimal protobuf wire-format reader (no runtime dependency). */
final class ProtoReader {
    static final class Field {
        int num, wire;
        long v;
        byte[] b;
    }

    static List<Field> parse(byte[] buf) {
        return parse(buf, 0, buf.length);
    }

    static List<Field> parse(byte[] buf, int off, int end) {
        List<Field> out = new ArrayList<>();
        int i = off;
        while (i < end) {
            long tag = 0; int shift = 0;
            while (true) {
                if (i >= end) return out;
                int x = buf[i++] & 0xff;
                tag |= (long) (x & 0x7f) << shift;
                if (x < 0x80) break;
                shift += 7;
                if (shift > 63) return out;
            }
            int num = (int) (tag >>> 3), wire = (int) (tag & 7);
            Field f = new Field(); f.num = num; f.wire = wire;
            if (wire == 0) {
                long v = 0; int s = 0;
                while (true) {
                    if (i >= end) return out;
                    int x = buf[i++] & 0xff;
                    v |= (long) (x & 0x7f) << s;
                    if (x < 0x80) break;
                    s += 7;
                    if (s > 63) return out;
                }
                f.v = v;
            } else if (wire == 1) {
                if (i + 8 > end) return out;
                byte[] b = new byte[8]; System.arraycopy(buf, i, b, 0, 8); i += 8;
                f.b = b;
            } else if (wire == 2) {
                long ln = 0; int s = 0;
                while (true) {
                    if (i >= end) return out;
                    int x = buf[i++] & 0xff;
                    ln |= (long) (x & 0x7f) << s;
                    if (x < 0x80) break;
                    s += 7;
                    if (s > 63) return out;
                }
                if (ln < 0 || i + ln > end) return out;
                byte[] b = new byte[(int) ln]; System.arraycopy(buf, i, b, 0, (int) ln); i += (int) ln;
                f.b = b;
            } else if (wire == 5) {
                if (i + 4 > end) return out;
                byte[] b = new byte[4]; System.arraycopy(buf, i, b, 0, 4); i += 4;
                f.b = b;
            } else {
                return out;
            }
            out.add(f);
        }
        return out;
    }

    static Map<Integer, List<Field>> byNum(List<Field> fs) {
        Map<Integer, List<Field>> m = new HashMap<>();
        for (Field f : fs) m.computeIfAbsent(f.num, k -> new ArrayList<>()).add(f);
        return m;
    }

    static Field first(Map<Integer, List<Field>> m, int num) {
        List<Field> l = m.get(num);
        return (l == null || l.isEmpty()) ? null : l.get(0);
    }

    static String str(Map<Integer, List<Field>> m, int num, String def) {
        Field f = first(m, num);
        if (f == null || f.b == null) return def;
        return new String(f.b, java.nio.charset.StandardCharsets.UTF_8);
    }

    static long num(Map<Integer, List<Field>> m, int num, long def) {
        Field f = first(m, num);
        return f == null ? def : f.v;
    }
}
