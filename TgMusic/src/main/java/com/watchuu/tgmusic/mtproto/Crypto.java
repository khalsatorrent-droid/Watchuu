package com.watchuu.tgmusic.mtproto;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Cryptographic building blocks of MTProto 2.0 and the 2FA password (SRP) proof. */
public final class Crypto {
    private Crypto() {}

    static final SecureRandom RNG = new SecureRandom();

    // ------------------------------------------------------------------ hashing

    public static byte[] sha1(byte[]... parts) { return digest("SHA-1", parts); }
    public static byte[] sha256(byte[]... parts) { return digest("SHA-256", parts); }

    private static byte[] digest(String algo, byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance(algo);
            for (byte[] p : parts) md.update(p);
            return md.digest();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] random(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }

    public static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int o = 0;
        for (byte[] p : parts) { System.arraycopy(p, 0, out, o, p.length); o += p.length; }
        return out;
    }

    public static byte[] slice(byte[] b, int from, int to) { return Arrays.copyOfRange(b, from, to); }

    public static byte[] xor(byte[] a, byte[] b) {
        byte[] out = new byte[a.length];
        for (int i = 0; i < a.length; i++) out[i] = (byte) (a[i] ^ b[i]);
        return out;
    }

    // ------------------------------------------------------------------ AES-IGE

    private static Cipher aes(byte[] key, int mode) {
        try {
            Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
            c.init(mode, new SecretKeySpec(key, "AES"));
            return c;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** AES-256 IGE; {@code iv} is 32 bytes (y0 || x0). */
    public static byte[] igeEncrypt(byte[] data, byte[] key, byte[] iv) {
        if (data.length % 16 != 0) throw new IllegalArgumentException("IGE data must be a multiple of 16");
        Cipher c = aes(key, Cipher.ENCRYPT_MODE);
        byte[] out = new byte[data.length];
        byte[] prevY = Arrays.copyOfRange(iv, 0, 16);
        byte[] prevX = Arrays.copyOfRange(iv, 16, 32);
        byte[] block = new byte[16];
        try {
            for (int off = 0; off < data.length; off += 16) {
                for (int i = 0; i < 16; i++) block[i] = (byte) (data[off + i] ^ prevY[i]);
                byte[] enc = c.doFinal(block);
                for (int i = 0; i < 16; i++) enc[i] ^= prevX[i];
                System.arraycopy(enc, 0, out, off, 16);
                prevX = Arrays.copyOfRange(data, off, off + 16);
                prevY = enc;
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    public static byte[] igeDecrypt(byte[] data, byte[] key, byte[] iv) {
        if (data.length % 16 != 0) throw new IllegalArgumentException("IGE data must be a multiple of 16");
        Cipher c = aes(key, Cipher.DECRYPT_MODE);
        byte[] out = new byte[data.length];
        byte[] prevY = Arrays.copyOfRange(iv, 0, 16);
        byte[] prevX = Arrays.copyOfRange(iv, 16, 32);
        byte[] block = new byte[16];
        try {
            for (int off = 0; off < data.length; off += 16) {
                for (int i = 0; i < 16; i++) block[i] = (byte) (data[off + i] ^ prevX[i]);
                byte[] dec = c.doFinal(block);
                for (int i = 0; i < 16; i++) dec[i] ^= prevY[i];
                System.arraycopy(dec, 0, out, off, 16);
                prevY = Arrays.copyOfRange(data, off, off + 16);
                prevX = dec;
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    // ------------------------------------------------------------------ big numbers

    public static BigInteger big(byte[] b) { return new BigInteger(1, b); }

    /** Unsigned big endian, left padded to {@code len}; fails when the value is wider. */
    public static byte[] fixed(BigInteger v, int len) {
        byte[] raw = v.toByteArray();
        int start = raw.length > 1 && raw[0] == 0 ? 1 : 0;
        int n = raw.length - start;
        if (n > len) throw new IllegalArgumentException("number does not fit in " + len + " bytes");
        byte[] out = new byte[len];
        System.arraycopy(raw, start, out, len - n, n);
        return out;
    }

    /** Unsigned big endian without leading zeros, as MTProto sends p, q, g_b. */
    public static byte[] minimal(BigInteger v) {
        byte[] raw = v.toByteArray();
        int start = 0;
        while (start < raw.length - 1 && raw[start] == 0) start++;
        return Arrays.copyOfRange(raw, start, raw.length);
    }

    // ------------------------------------------------------------------ RSA

    public static final class RsaKey {
        public final BigInteger n;
        public final BigInteger e;
        public RsaKey(BigInteger n, BigInteger e) { this.n = n; this.e = e; }

        /** TL-serialized (n, e) hashed with SHA-1, low 64 bits of the digest tail. */
        public long fingerprint() {
            Tl.Writer w = new Tl.Writer();
            w.writeBytes(minimal(n));
            w.writeBytes(minimal(e));
            byte[] h = sha1(w.toByteArray());
            long v = 0;
            for (int i = 0; i < 8; i++) v |= (h[12 + i] & 0xffL) << (8 * i);
            return v;
        }
    }

    /** Parses an RSAPublicKey (PKCS#1) DER structure: SEQUENCE { INTEGER n, INTEGER e }. */
    public static RsaKey parsePkcs1(byte[] der) {
        int[] pos = {0};
        expect(der, pos, 0x30);
        readLen(der, pos);
        expect(der, pos, 0x02);
        int nl = readLen(der, pos);
        BigInteger n = new BigInteger(1, Arrays.copyOfRange(der, pos[0], pos[0] + nl));
        pos[0] += nl;
        expect(der, pos, 0x02);
        int el = readLen(der, pos);
        BigInteger e = new BigInteger(1, Arrays.copyOfRange(der, pos[0], pos[0] + el));
        return new RsaKey(n, e);
    }

    private static void expect(byte[] d, int[] pos, int tag) {
        if ((d[pos[0]++] & 0xff) != tag) throw new IllegalArgumentException("bad DER tag");
    }

    private static int readLen(byte[] d, int[] pos) {
        int b = d[pos[0]++] & 0xff;
        if (b < 0x80) return b;
        int n = b & 0x7f;
        int v = 0;
        for (int i = 0; i < n; i++) v = (v << 8) | (d[pos[0]++] & 0xff);
        return v;
    }

    /**
     * RSA_PAD (the scheme used with p_q_inner_data_dc), as in
     * https://core.telegram.org/mtproto/auth_key. {@code data} is at most 144 bytes.
     */
    public static byte[] rsaPad(byte[] data, RsaKey key) {
        if (data.length > 144) throw new IllegalArgumentException("inner data longer than 144 bytes");
        byte[] withPadding = new byte[192];
        System.arraycopy(data, 0, withPadding, 0, data.length);
        byte[] pad = random(192 - data.length);
        System.arraycopy(pad, 0, withPadding, data.length, pad.length);
        byte[] reversed = new byte[192];
        for (int i = 0; i < 192; i++) reversed[i] = withPadding[191 - i];
        while (true) {
            byte[] tempKey = random(32);
            byte[] withHash = concat(reversed, sha256(tempKey, withPadding));
            byte[] aesEncrypted = igeEncrypt(withHash, tempKey, new byte[32]);
            byte[] tempKeyXor = xor(tempKey, sha256(aesEncrypted));
            byte[] keyAesEncrypted = concat(tempKeyXor, aesEncrypted);
            BigInteger v = big(keyAesEncrypted);
            if (v.compareTo(key.n) >= 0) continue;
            return fixed(v.modPow(key.e, key.n), 256);
        }
    }

    // ------------------------------------------------------------------ pq / DH

    /** Splits pq (at most 63 bits) into primes p < q. */
    public static BigInteger[] decomposePq(BigInteger pq) {
        if (pq.testBit(0) == false) return ordered(BigInteger.valueOf(2), pq.shiftRight(1));
        BigInteger one = BigInteger.ONE;
        for (int attempt = 0; attempt < 64; attempt++) {
            BigInteger c = BigInteger.valueOf(1 + RNG.nextInt(1 << 20));
            BigInteger x = BigInteger.valueOf(2 + RNG.nextInt(1 << 20));
            BigInteger y = x;
            BigInteger d = one;
            while (d.equals(one)) {
                x = x.multiply(x).add(c).mod(pq);
                y = y.multiply(y).add(c).mod(pq);
                y = y.multiply(y).add(c).mod(pq);
                d = x.subtract(y).abs().gcd(pq);
            }
            if (!d.equals(pq)) return ordered(d, pq.divide(d));
        }
        throw new IllegalStateException("could not factor pq");
    }

    private static BigInteger[] ordered(BigInteger a, BigInteger b) {
        return a.compareTo(b) < 0 ? new BigInteger[] {a, b} : new BigInteger[] {b, a};
    }

    /** g must be 2..7 and a quadratic residue mod p (see core.telegram.org/api/srp). */
    public static void checkGp(int g, BigInteger p) {
        int m;
        switch (g) {
            case 2: m = p.mod(BigInteger.valueOf(8)).intValue(); if (m != 7) throw new IllegalStateException("bad g/p"); break;
            case 3: m = p.mod(BigInteger.valueOf(3)).intValue(); if (m != 2) throw new IllegalStateException("bad g/p"); break;
            case 4: break;
            case 5: m = p.mod(BigInteger.valueOf(5)).intValue(); if (m != 1 && m != 4) throw new IllegalStateException("bad g/p"); break;
            case 6: m = p.mod(BigInteger.valueOf(24)).intValue(); if (m != 19 && m != 23) throw new IllegalStateException("bad g/p"); break;
            case 7: m = p.mod(BigInteger.valueOf(7)).intValue(); if (m != 3 && m != 5 && m != 6) throw new IllegalStateException("bad g/p"); break;
            default: throw new IllegalStateException("g must be 2..7");
        }
    }

    public static void checkDhPrime(int g, BigInteger p) {
        if (p.bitLength() != 2048) throw new IllegalStateException("dh_prime must be 2048 bits");
        checkGp(g, p);
        if (!p.isProbablePrime(30)) throw new IllegalStateException("dh_prime is not prime");
        if (!p.subtract(BigInteger.ONE).shiftRight(1).isProbablePrime(30)) throw new IllegalStateException("(dh_prime-1)/2 is not prime");
    }

    public static void checkDhParams(BigInteger p, BigInteger g, BigInteger ga, BigInteger gb) {
        BigInteger one = BigInteger.ONE;
        BigInteger pm1 = p.subtract(one);
        if (!(g.compareTo(one) > 0 && g.compareTo(pm1) < 0)) throw new IllegalStateException("bad g");
        if (!(ga.compareTo(one) > 0 && ga.compareTo(pm1) < 0)) throw new IllegalStateException("bad g_a");
        if (!(gb.compareTo(one) > 0 && gb.compareTo(pm1) < 0)) throw new IllegalStateException("bad g_b");
        BigInteger min = BigInteger.ONE.shiftLeft(2048 - 64);
        BigInteger max = p.subtract(min);
        if (!(ga.compareTo(min) > 0 && ga.compareTo(max) < 0)) throw new IllegalStateException("g_a out of safety range");
        if (!(gb.compareTo(min) > 0 && gb.compareTo(max) < 0)) throw new IllegalStateException("g_b out of safety range");
    }

    /** Keys protecting the DH answers: (key 32 bytes, iv 32 bytes). */
    public static byte[][] tempAesKeys(byte[] newNonce, byte[] serverNonce) {
        byte[] a = sha1(newNonce, serverNonce);
        byte[] b = sha1(serverNonce, newNonce);
        byte[] c = sha1(newNonce, newNonce);
        byte[] key = concat(a, slice(b, 0, 12));
        byte[] iv = concat(slice(b, 12, 20), c, slice(newNonce, 0, 4));
        return new byte[][] {key, iv};
    }

    /** answer := SHA1(data) + data + padding to a multiple of 16, then IGE. */
    public static byte[] encryptExchange(byte[] data, byte[] key, byte[] iv) {
        byte[] withHash = concat(sha1(data), data);
        int pad = (16 - withHash.length % 16) % 16;
        return igeEncrypt(concat(withHash, random(pad)), key, iv);
    }

    /** Returns the data after the SHA-1 prefix; the caller parses it and ignores trailing padding. */
    public static byte[] decryptExchange(byte[] enc, byte[] key, byte[] iv) {
        byte[] plain = igeDecrypt(enc, key, iv);
        return slice(plain, 20, plain.length);
    }

    // ------------------------------------------------------------------ MTProto 2.0 messages

    public static final class AuthKey {
        public final byte[] key;      // 256 bytes
        public final long id;
        public AuthKey(byte[] key) {
            if (key.length != 256) throw new IllegalArgumentException("auth key must be 256 bytes");
            this.key = key;
            byte[] h = sha1(key);
            long v = 0;
            for (int i = 0; i < 8; i++) v |= (h[12 + i] & 0xffL) << (8 * i);
            this.id = v;
        }
    }

    /** x = 0 for client to server, 8 for server to client. */
    static byte[][] aesKeyIv(byte[] authKey, byte[] msgKey, int x) {
        byte[] a = sha256(msgKey, slice(authKey, x, x + 36));
        byte[] b = sha256(slice(authKey, 40 + x, 40 + x + 36), msgKey);
        byte[] key = concat(slice(a, 0, 8), slice(b, 8, 24), slice(a, 24, 32));
        byte[] iv = concat(slice(b, 0, 8), slice(a, 8, 24), slice(b, 24, 32));
        return new byte[][] {key, iv};
    }

    static byte[] msgKey(byte[] authKey, byte[] plaintextPadded, int x) {
        byte[] large = sha256(slice(authKey, 88 + x, 88 + x + 32), plaintextPadded);
        return slice(large, 8, 24);
    }

    /** Builds auth_key_id + msg_key + ciphertext for a plaintext (salt, session, msg id, seq, len, body). */
    public static byte[] encryptMessage(AuthKey ak, byte[] plaintext) {
        int pad = 12 + RNG.nextInt(16);
        pad += (16 - (plaintext.length + pad) % 16) % 16;
        byte[] padded = concat(plaintext, random(pad));
        byte[] mk = msgKey(ak.key, padded, 0);
        byte[][] ki = aesKeyIv(ak.key, mk, 0);
        byte[] enc = igeEncrypt(padded, ki[0], ki[1]);
        Tl.Writer w = new Tl.Writer();
        w.writeLong(ak.id);
        return concat(w.toByteArray(), mk, enc);
    }

    /** Decrypts a server packet (without framing). Returns the padded plaintext after msg_key verification. */
    public static byte[] decryptMessage(AuthKey ak, byte[] packet) {
        if (packet.length < 8 + 16 + 16) throw new IllegalStateException("short encrypted packet");
        Tl.Reader r = new Tl.Reader(packet);
        long id = r.readLong();
        if (id != ak.id) throw new IllegalStateException("auth_key_id mismatch");
        byte[] mk = slice(packet, 8, 24);
        byte[] enc = slice(packet, 24, packet.length);
        if (enc.length % 16 != 0) throw new IllegalStateException("bad ciphertext length");
        byte[][] ki = aesKeyIv(ak.key, mk, 8);
        byte[] plain = igeDecrypt(enc, ki[0], ki[1]);
        byte[] expected = msgKey(ak.key, plain, 8);
        if (!MessageDigest.isEqual(expected, mk)) throw new IllegalStateException("msg_key mismatch");
        return plain;
    }

    // ------------------------------------------------------------------ 2FA (SRP)

    private static byte[] saltHash(byte[] data, byte[] salt) { return sha256(salt, data, salt); }

    private static byte[] pbkdf2Sha512(byte[] password, byte[] salt, int iterations) {
        try {
            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(password, "HmacSHA512"));
            mac.update(salt);
            mac.update(new byte[] {0, 0, 0, 1});
            byte[] u = mac.doFinal();
            byte[] t = u.clone();
            for (int i = 1; i < iterations; i++) {
                u = mac.doFinal(u);
                for (int j = 0; j < t.length; j++) t[j] ^= u[j];
            }
            return t; // 64 bytes: exactly one block
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] passwordX(String password, byte[] salt1, byte[] salt2) {
        byte[] pw = password.getBytes(StandardCharsets.UTF_8);
        byte[] primary = saltHash(saltHash(pw, salt1), salt2);
        return saltHash(pbkdf2Sha512(primary, salt1, 100000), salt2);
    }

    /** Returns {A, M1} for auth.checkPassword. */
    public static byte[][] srpAnswer(String password, byte[] srpB, byte[] salt1, byte[] salt2, int g, byte[] pBytes) {
        return srpAnswer(password, srpB, salt1, salt2, g, pBytes, random(256));
    }

    static byte[][] srpAnswer(String password, byte[] srpB, byte[] salt1, byte[] salt2, int g, byte[] pBytes, byte[] aBytes) {
        BigInteger p = big(pBytes);
        checkDhPrime(g, p);
        BigInteger gBig = BigInteger.valueOf(g);
        byte[] gBytes = fixed(gBig, 256);
        BigInteger a = big(aBytes);
        byte[] ga = fixed(gBig.modPow(a, p), 256);
        byte[] gb = pad256(srpB);
        BigInteger u = big(sha256(ga, gb));
        BigInteger x = big(passwordX(password, salt1, salt2));
        BigInteger v = gBig.modPow(x, p);
        BigInteger k = big(sha256(pBytes, gBytes));
        BigInteger kv = k.multiply(v).mod(p);
        BigInteger t = big(srpB).subtract(kv);
        if (t.signum() < 0) t = t.add(p);
        BigInteger sa = t.modPow(u.multiply(x).add(a), p);
        byte[] ka = sha256(fixed(sa, 256));
        byte[] m1 = sha256(
                xor(sha256(pBytes), sha256(gBytes)),
                sha256(salt1),
                sha256(salt2),
                ga, gb, ka);
        return new byte[][] {ga, m1};
    }

    static byte[] pad256(byte[] b) {
        if (b.length >= 256) return slice(b, b.length - 256, b.length);
        byte[] out = new byte[256];
        System.arraycopy(b, 0, out, 256 - b.length, b.length);
        return out;
    }
}
