package com.qqvault.app;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Multi-threaded streaming decryptor for QQ NT SQLCipher 4 databases (custom 1024-byte header stripped) plus WAL.
 * Processes 512 KB chunks across worker threads with buffered I/O (constant ~4 MB RAM even for 4+ GB DBs),
 * and handles >1 GiB databases cleanly by passing through sparse zero pages and SQLite lock-byte pages.
 */
final class SqlCipherDecrypt {
    static final int HEADER = 1024, PAGE = 4096, IV = 16, HMAC = 20, RESERVE = 48;
    static final int LOCK_PAGE_QQ = 262144;
    static final int LOCK_PAGE_STD = 262145;
    private static final int CHUNK_PAGES = 128; // 512 KB per parallel chunk
    private static final int MAX_IN_FLIGHT = 6; // ~3 MB max buffered in flight

    static byte[] readAll(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        }
    }

    static String readRand(byte[] raw) {
        if (raw == null || raw.length < 24) return null;
        int idx = -1;
        for (int i = 0; i < Math.min(raw.length - 8, 200); i++) {
            if (raw[i] == 'Q' && raw[i + 1] == 'Q' && raw[i + 2] == '_' && raw[i + 3] == 'N' && raw[i + 4] == 'T'
                    && raw[i + 5] == ' ' && raw[i + 6] == 'D' && raw[i + 7] == 'B') { idx = i; break; }
        }
        if (idx < 0 || idx + 12 > raw.length) return null;
        int len = (raw[idx + 8] & 0xff) | ((raw[idx + 9] & 0xff) << 8) | ((raw[idx + 10] & 0xff) << 16) | ((raw[idx + 11] & 0xff) << 24);
        if (len <= 0 || idx + 12 + len > raw.length) return null;
        byte[] pb = Arrays.copyOfRange(raw, idx + 12, idx + 12 + len);
        Map<Integer, List<ProtoReader.Field>> m = ProtoReader.byNum(ProtoReader.parse(pb));
        return ProtoReader.str(m, 2, null);
    }

    private static byte[] pbkdf2(byte[] pass, byte[] salt, int iter, int dkLen) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec(pass, "HmacSHA512"));
        int hLen = 64;
        int blocks = (dkLen + hLen - 1) / hLen;
        byte[] out = new byte[blocks * hLen];
        for (int b = 1; b <= blocks; b++) {
            byte[] sb = new byte[salt.length + 4];
            System.arraycopy(salt, 0, sb, 0, salt.length);
            sb[salt.length] = (byte) (b >> 24); sb[salt.length + 1] = (byte) (b >> 16);
            sb[salt.length + 2] = (byte) (b >> 8); sb[salt.length + 3] = (byte) b;
            byte[] u = mac.doFinal(sb);
            byte[] t = u.clone();
            for (int i = 1; i < iter; i++) {
                u = mac.doFinal(u);
                for (int j = 0; j < hLen; j++) t[j] ^= u[j];
            }
            System.arraycopy(t, 0, out, (b - 1) * hLen, hLen);
        }
        return Arrays.copyOf(out, dkLen);
    }

    static final class Keys {
        byte[] enc, hmac, salt;
        SecretKeySpec aesSpec;
        SecretKeySpec hmacSpec;
        Mac hmacSha1;
        Cipher aesCipher;
        int zeroPages = 0;
        int lockBypassPages = 0;
        final StringBuilder notes = new StringBuilder();
        int walFramesApplied = 0;
    }

    static Keys deriveKeys(byte[] pass, byte[] salt) throws Exception {
        Keys k = new Keys(); k.salt = salt;
        k.enc = pbkdf2(pass, salt, 4000, 32);
        byte[] ms = new byte[salt.length];
        for (int i = 0; i < salt.length; i++) ms[i] = (byte) (salt[i] ^ 0x3a);
        k.hmac = pbkdf2(k.enc, ms, 2, 32);
        k.aesSpec = new SecretKeySpec(k.enc, "AES");
        k.hmacSpec = new SecretKeySpec(k.hmac, "HmacSHA1");
        k.hmacSha1 = Mac.getInstance("HmacSHA1");
        k.hmacSha1.init(k.hmacSpec);
        k.aesCipher = Cipher.getInstance("AES/CBC/NoPadding");
        return k;
    }

    private static final byte[] SQLITE_HDR = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);

    private static boolean isAllZero(byte[] b, int off, int len) {
        int end = off + len;
        for (int i = off; i < end; i++) if (b[i] != 0) return false;
        return true;
    }

    private static final class WorkerCrypto {
        final Cipher aes;
        final Mac hmac;
        final byte[] pgBuf = new byte[4];
        WorkerCrypto(Keys k) throws Exception {
            this.aes = Cipher.getInstance("AES/CBC/NoPadding");
            this.hmac = Mac.getInstance("HmacSHA1");
            this.hmac.init(k.hmacSpec);
        }
    }

    private static final class ChunkResult {
        final byte[] out;
        final int len;
        final int endPgno;
        int zeroPages;
        int lockBypassPages;
        String note;
        ChunkResult(byte[] out, int len, int endPgno) { this.out = out; this.len = len; this.endPgno = endPgno; }
    }

    private static int decryptPageRange(byte[] raw, int rawOff, int pgno, SecretKeySpec aesSpec, Cipher aes, Mac hmac,
                                        byte[] out, int outOff, byte[] pgBuf) throws Exception {
        if (pgno > 1 && isAllZero(raw, rawOff, PAGE)) {
            Arrays.fill(out, outOff, outOff + PAGE, (byte) 0);
            return 1;
        }
        int off = (pgno == 1) ? 16 : 0;
        int size = PAGE - off - RESERVE;
        pgBuf[0] = (byte) pgno; pgBuf[1] = (byte) (pgno >> 8);
        pgBuf[2] = (byte) (pgno >> 16); pgBuf[3] = (byte) (pgno >> 24);
        hmac.reset();
        hmac.update(raw, rawOff + off, size + IV);
        hmac.update(pgBuf, 0, 4);
        byte[] calc = hmac.doFinal();
        int macOff = rawOff + off + size + IV;
        int diff = 0;
        for (int i = 0; i < HMAC; i++) diff |= (calc[i] ^ raw[macOff + i]);
        if (diff != 0) {
            if (pgno == LOCK_PAGE_QQ || pgno == LOCK_PAGE_STD) {
                Arrays.fill(out, outOff, outOff + PAGE, (byte) 0);
                return 2;
            }
            throw new SecurityException("HMAC mismatch page " + pgno);
        }
        aes.init(Cipher.DECRYPT_MODE, aesSpec, new IvParameterSpec(raw, rawOff + off + size, IV));
        if (pgno == 1) System.arraycopy(SQLITE_HDR, 0, out, outOff, 16);
        aes.doFinal(raw, rawOff + off, size, out, outOff + off);
        Arrays.fill(out, outOff + PAGE - RESERVE, outOff + PAGE, (byte) 0);
        return 0;
    }

    static void decryptPage(byte[] raw, int pgno, Keys k, byte[] outPage, byte[] pgBuf) throws Exception {
        int r = decryptPageRange(raw, 0, pgno, k.aesSpec, k.aesCipher, k.hmacSha1, outPage, 0, pgBuf);
        if (r == 1) k.zeroPages++;
        else if (r == 2) {
            k.lockBypassPages++;
            if (k.notes.length() < 120) k.notes.append("bypass#").append(pgno).append(' ');
        }
    }

    private static int readFully(InputStream in, byte[] buf, int len) throws Exception {
        int got = 0;
        while (got < len) {
            int n = in.read(buf, got, len - got);
            if (n < 0) return got;
            got += n;
        }
        return got;
    }

    interface KeyProvider {
        byte[] passwordForRand(String rand) throws Exception;
    }

    interface ProgressListener {
        void onProgress(long bytesDone);
    }

    static Keys decryptStream(InputStream rawIn, File outFile, KeyProvider keyProvider, ProgressListener progress) throws Exception {
        BufferedInputStream bin = (rawIn instanceof BufferedInputStream) ? (BufferedInputStream) rawIn : new BufferedInputStream(rawIn, 256 * 1024);
        byte[] header = new byte[HEADER];
        if (readFully(bin, header, HEADER) < HEADER) throw new IllegalArgumentException("file too small (header)");
        String rand = readRand(header);
        if (rand == null) throw new RuntimeException("无法读取数据库头部随机串");
        byte[] pass = keyProvider.passwordForRand(rand);

        byte[] page1 = new byte[PAGE];
        byte[] pageOut = new byte[PAGE];
        byte[] pgBuf = new byte[4];
        if (readFully(bin, page1, PAGE) < PAGE) throw new IllegalArgumentException("file too small (page 1)");
        byte[] salt = Arrays.copyOf(page1, 16);
        final Keys keys = deriveKeys(pass, salt);

        int cores = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
        ExecutorService pool = Executors.newFixedThreadPool(cores);
        final ThreadLocal<WorkerCrypto> tl = new ThreadLocal<WorkerCrypto>();
        ArrayDeque<Future<ChunkResult>> queue = new ArrayDeque<Future<ChunkResult>>(MAX_IN_FLIGHT + 1);
        long lastReported = 0;

        try (BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(outFile, false), 1024 * 1024)) {
            decryptPage(page1, 1, keys, pageOut, pgBuf);
            pageOut[18] = 1;
            pageOut[19] = 1;
            bos.write(pageOut, 0, PAGE);

            int nextPgno = 2;
            final int chunkBytes = CHUNK_PAGES * PAGE;
            while (true) {
                final byte[] inBuf = new byte[chunkBytes];
                int got = readFully(bin, inBuf, chunkBytes);
                final int pages = got / PAGE;
                if (pages <= 0) break;
                final int startPgno = nextPgno;
                nextPgno += pages;

                queue.addLast(pool.submit(() -> {
                    WorkerCrypto wc = tl.get();
                    if (wc == null) { wc = new WorkerCrypto(keys); tl.set(wc); }
                    byte[] ob = new byte[pages * PAGE];
                    ChunkResult cr = new ChunkResult(ob, pages * PAGE, startPgno + pages - 1);
                    for (int i = 0; i < pages; i++) {
                        int r = decryptPageRange(inBuf, i * PAGE, startPgno + i, keys.aesSpec, wc.aes, wc.hmac, ob, i * PAGE, wc.pgBuf);
                        if (r == 1) cr.zeroPages++;
                        else if (r == 2) {
                            cr.lockBypassPages++;
                            if (cr.note == null) cr.note = "bypass#" + (startPgno + i);
                        }
                    }
                    return cr;
                }));

                if (queue.size() >= MAX_IN_FLIGHT) {
                    ChunkResult cr = unwrap(queue.removeFirst());
                    bos.write(cr.out, 0, cr.len);
                    keys.zeroPages += cr.zeroPages;
                    keys.lockBypassPages += cr.lockBypassPages;
                    if (cr.note != null && keys.notes.length() < 120) keys.notes.append(cr.note).append(' ');
                    if (progress != null) {
                        long done = (long) cr.endPgno * PAGE;
                        if (done - lastReported >= 32L * 1024 * 1024) { lastReported = done; progress.onProgress(done); }
                    }
                }
            }
            while (!queue.isEmpty()) {
                ChunkResult cr = unwrap(queue.removeFirst());
                bos.write(cr.out, 0, cr.len);
                keys.zeroPages += cr.zeroPages;
                keys.lockBypassPages += cr.lockBypassPages;
                if (cr.note != null && keys.notes.length() < 120) keys.notes.append(cr.note).append(' ');
                if (progress != null) {
                    long done = (long) cr.endPgno * PAGE;
                    if (done - lastReported >= 32L * 1024 * 1024) { lastReported = done; progress.onProgress(done); }
                }
            }
            bos.flush();
        } finally {
            pool.shutdownNow();
        }
        return keys;
    }

    private static ChunkResult unwrap(Future<ChunkResult> f) throws Exception {
        try { return f.get(); }
        catch (java.util.concurrent.ExecutionException ee) {
            Throwable c = ee.getCause();
            if (c instanceof Exception) throw (Exception) c;
            throw new RuntimeException(c);
        }
    }

    static void applyWal(File walFile, File outFile, Keys keys) {
        if (walFile == null || !walFile.exists() || walFile.length() < 32 || keys == null) return;
        try (RandomAccessFile wal = new RandomAccessFile(walFile, "r");
             RandomAccessFile out = new RandomAccessFile(outFile, "rw")) {
            byte[] wh = new byte[32];
            wal.readFully(wh);
            ByteBuffer wb = ByteBuffer.wrap(wh).order(ByteOrder.BIG_ENDIAN);
            long magic = wb.getInt(0) & 0xffffffffL;
            if (magic != 0x377f0682L && magic != 0x377f0683L) return;
            int pageSize = wb.getInt(8);
            if (pageSize != PAGE) return;
            int hs1 = wb.getInt(16), hs2 = wb.getInt(20);
            long frameSize = 24L + pageSize;
            long totalFrames = (wal.length() - 32L) / frameSize;
            byte[] fh = new byte[24];
            ByteBuffer fb = ByteBuffer.wrap(fh).order(ByteOrder.BIG_ENDIAN);
            long lastCommitFrame = -1;
            int committedPages = (int) (out.length() / PAGE);
            for (long f = 0; f < totalFrames; f++) {
                wal.seek(32L + f * frameSize);
                wal.readFully(fh);
                int pgno = fb.getInt(0);
                int dbSize = fb.getInt(4);
                int fs1 = fb.getInt(8), fs2 = fb.getInt(12);
                if (pgno <= 0 || fs1 != hs1 || fs2 != hs2) break;
                if (dbSize > 0) { lastCommitFrame = f; committedPages = dbSize; }
            }
            if (lastCommitFrame >= 0) {
                byte[] pageIn = new byte[PAGE];
                byte[] pageOut = new byte[PAGE];
                byte[] pgBuf = new byte[4];
                for (long f = 0; f <= lastCommitFrame; f++) {
                    wal.seek(32L + f * frameSize);
                    wal.readFully(fh);
                    int pgno = fb.getInt(0);
                    wal.readFully(pageIn);
                    decryptPage(pageIn, pgno, keys, pageOut, pgBuf);
                    out.seek((long) (pgno - 1) * PAGE);
                    out.write(pageOut);
                    keys.walFramesApplied++;
                }
                out.setLength((long) committedPages * PAGE);
                if (committedPages > 0) {
                    out.seek(18);
                    out.writeByte(1);
                    out.writeByte(1);
                }
            }
        } catch (Exception ignored) { /* fall back to base DB snapshot */ }
    }

    static void decrypt(File rawFile, File walFile, File outFile, final byte[] pass) throws Exception {
        Keys keys;
        try (FileInputStream in = new FileInputStream(rawFile)) {
            keys = decryptStream(in, outFile, rand -> pass, null);
        }
        applyWal(walFile, outFile, keys);
    }
}
