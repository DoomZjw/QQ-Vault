package com.qqvault.app;

/** QQ Android image cache file name rule: "Cache_" + signed CRC64(folder + ":" + MD5_UPPER). */
final class CacheName {
    private static final long POLY = -7661587058870466123L; // 0x95AC9329AC4BC9B5 as signed 64-bit
    private static long[] TABLE;

    private static long[] table() {
        if (TABLE == null) {
            long[] t = new long[256];
            for (int i = 0; i < 256; i++) {
                long bf = i;
                for (int k = 0; k < 8; k++) bf = (bf & 1) != 0 ? ((bf >> 1) ^ POLY) : (bf >> 1);
                t[i] = bf;
            }
            TABLE = t;
        }
        return TABLE;
    }

    static String cacheName(String folder, String md5) {
        long[] t = table();
        long v = -1L;
        String s = folder + ":" + md5;
        for (int i = 0; i < s.length(); i++) v = t[(int) ((s.charAt(i) ^ v) & 255)] ^ (v >> 8);
        if (v < 0) return "Cache_-" + Long.toHexString(-v);
        return "Cache_" + Long.toHexString(v);
    }
}
