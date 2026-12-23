package com.qqvault.app;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Decrypts QQ NT SQLCipher 4 databases (custom 1024-byte header stripped) plus optional WAL.
 * Parameters verified against sqlcipher CLI on QQ 9.3.5 Android:
 *   page_size=4096, kdf_iter=4000, HMAC_SHA1, KDF PBKDF2_HMAC_SHA512, reserve=48, salt mask 0x3a.
 */
final class SqlCipherDecrypt {
    static final int HEADER = 1024, PAGE = 4096, IV = 16, HMAC = 20, RESERVE = 48;

    static String readRand(byte[] raw) {
        if (raw.length < HEADER + 64) return null;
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
        // Raw-byte PBKDF2-HMAC-SHA512 (PBEKeySpec would UTF-8 encode non-ASCII bytes).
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
    }

    static Keys deriveKeys(byte[] pass, byte[] salt) throws Exception {
        Keys k = new Keys(); k.salt = salt;
        k.enc = pbkdf2(pass, salt, 4000, 32);
        byte[] ms = new byte[salt.length];
        for (int i = 0; i < salt.length; i++) ms[i] = (byte) (salt[i] ^ 0x3a);
        k.hmac = pbkdf2(k.enc, ms, 2, 32);
        return k;
    }

    private static byte[] hmc(byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(key, "HmacSHA1"));
        return mac.doFinal(data);
    }

    /** Decrypt one encrypted page (page number starting at 1). */
    static byte[] decryptPage(byte[] raw, int pgno, Keys k) throws Exception {
        if (raw.length != PAGE) throw new IllegalArgumentException("bad page length " + raw.length);
        int off = (pgno == 1) ? 16 : 0;
        int size = PAGE - off - RESERVE;
        byte[] ct = Arrays.copyOfRange(raw, off, off + size);
        byte[] iv = Arrays.copyOfRange(raw, off + size, off + size + IV);
        byte[] mac = Arrays.copyOfRange(raw, off + size + IV, off + size + IV + HMAC);
        byte[] pg = {(byte) pgno, (byte) (pgno >> 8), (byte) (pgno >> 16), (byte) (pgno >> 24)};
        byte[] md = new byte[ct.length + IV + 4];
        System.arraycopy(ct, 0, md, 0, ct.length);
        System.arraycopy(iv, 0, md, ct.length, IV);
        System.arraycopy(pg, 0, md, ct.length + IV, 4);
        if (!MessageDigest.isEqual(hmc(k.hmac, md), mac)) throw new SecurityException("HMAC mismatch page " + pgno);
        Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(k.enc, "AES"), new IvParameterSpec(iv));
        byte[] dec = c.doFinal(ct);
        byte[] page = new byte[PAGE];
        int outOff = (pgno == 1) ? 16 : 0;
        if (pgno == 1) {
            byte[] hdr = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(hdr, 0, page, 0, 16);
        }
        System.arraycopy(dec, 0, page, outOff, dec.length);
        return page;
    }

    static byte[] readAll(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 20]; int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        }
    }

    static void decrypt(File rawFile, File walFile, File outFile, byte[] pass) throws Exception {
        byte[] raw = readAll(rawFile);
        if (raw.length < HEADER + PAGE) throw new IllegalArgumentException("file too small");
        byte[] db = Arrays.copyOfRange(raw, HEADER, raw.length);
        byte[] salt = Arrays.copyOfRange(db, 0, 16);
        Keys keys = deriveKeys(pass, salt);
        int pages = db.length / PAGE;
        byte[][] out = new byte[Math.max(pages, 64)][];
        for (int i = 0; i < pages; i++) {
            byte[] p = Arrays.copyOfRange(db, i * PAGE, (i + 1) * PAGE);
            out[i] = decryptPage(p, i + 1, keys);
        }
        int nPages = pages;
        if (walFile != null && walFile.exists() && walFile.length() >= 32) {
            byte[] wal = readAll(walFile);
            ByteBuffer wb = ByteBuffer.wrap(wal).order(ByteOrder.BIG_ENDIAN);
            long magic = wb.getInt(0) & 0xffffffffL;
            if (magic == 0x377f0682L || magic == 0x377f0683L) {
                try {
                    int pageSize = wb.getInt(8);
                    int frameSize = 24 + pageSize;
                    if (pageSize == PAGE) {
                        int n = (wal.length - 32) / frameSize;
                        int committed = nPages;
                        int hs1 = wb.getInt(16), hs2 = wb.getInt(20);
                        int frame = 0;
                        while (frame < n) {
                            int foff = 32 + frame * frameSize;
                            int pgno = wb.getInt(foff);
                            int dbSize = wb.getInt(foff + 4);
                            int fs1 = wb.getInt(foff + 8), fs2 = wb.getInt(foff + 12);
                            if (pgno <= 0) break;
                            if (fs1 != hs1 || fs2 != hs2) break;
                            byte[] pdata = Arrays.copyOfRange(wal, foff + 24, foff + 24 + PAGE);
                            byte[] plain = decryptPage(pdata, pgno, keys);
                            if (pgno > out.length) out = Arrays.copyOf(out, Math.max(pgno, out.length * 2));
                            out[pgno - 1] = plain;
                            if (dbSize > 0) committed = dbSize;
                            frame++;
                        }
                        nPages = committed;
                    }
                } catch (Exception ignored) { /* fall back to base DB snapshot */ }
            }
        }
        try (FileOutputStream fo = new FileOutputStream(outFile)) {
            byte[] header = new byte[PAGE];
            if (nPages > 0 && out[0] != null) {
                header = out[0].clone();
                header[18] = 1; header[19] = 1; // rollback journal mode
                fo.write(header);
            }
            for (int i = 1; i < nPages; i++) {
                byte[] p = out[i];
                if (p == null) p = new byte[PAGE];
                fo.write(p);
            }
        }
    }
}
