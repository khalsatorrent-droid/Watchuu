package com.watchuu.storyreel

import android.util.Base64
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import kotlin.random.Random

/**
 * Exact replication of StoryReel's login request signing (t5.* classes in the APK).
 *
 * The app signs tourist login (initLogin / umbrellaLogin / loginMobile) with a hybrid
 * RSA + RC4 scheme:
 *
 *   1. A random 32-char RC4 key K is generated (cl.wis.U / r5.hap.ur(32)).
 *   2. secretKey (a form field) = Base64( RSA/ECB/PKCS1(K.bytes, serverPublicKey) )   [t5.ova.ova → t5.fi.ur]
 *   3. The request is signed:
 *        concat     = <form values in order> + androidVersion
 *        TraceParam = hex( RC4( MD5hex(concat).bytes, K ) )                            [t5.ov.to( t5.to.ur(concat), K )]
 *      added as an HTTP header "TraceParam".
 *
 * Decompiled primitives:
 *   t5.to.ur(s)      = lowercase MD5 hex of s
 *   t5.ov.ag(key)    = RC4 key-scheduling (S-box)
 *   t5.ov.tw(d,key)  = RC4 PRGA  (encrypt/decrypt)
 *   t5.ov.cen(s)     = hex-encode (each char&255 -> 2 lowercase hex digits)
 *   t5.ov.to(d,key)  = cen( rc4(d.bytes, key) )   == hex( rc4(d, key) )
 *   t5.fi.ur(d,pk,2) = Base64.NO_WRAP( RSA/ECB/PKCS1(d, pk) ), chunked at 117 bytes
 */
object StoryReelCrypto {

    // RSA public key (X.509, base64) extracted from t5.tw.ur() — 1024-bit.
    private const val RSA_PUBLIC_KEY =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDG3JTiyF3BfPcr/PqkJYKq6lIquEnqWlYDgg7u" +
        "hPew8eYT08ob0hhxUqzUrAvtIqce0NcOUPrHSi3zj6pRGLSRK6EzC/GKYMqLP3M415ghFXKGtjp" +
        "EAVohhdxHPMg40e6nZXFALrn9fIFEWuFYLLHDGObKEBVC8i8xq8R/b+zdvQIDAQAB"

    private const val CHARSET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    /** Random 32-char RC4 key, matching r5.hap.ur.ur(32). */
    fun randomKey(len: Int = 32): String =
        buildString { repeat(len) { append(CHARSET[Random.nextInt(CHARSET.length)]) } }

    /** t5.to.ur — lowercase MD5 hex. */
    fun md5Hex(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return buildString { for (b in d) append("%02x".format(b.toInt() and 0xFF)) }
    }

    /** t5.ov.tw — RC4 encrypt/decrypt. */
    private fun rc4(data: ByteArray, key: String): ByteArray {
        val s = IntArray(256) { it }
        val k = key.toByteArray()
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (k[i % k.size].toInt() and 0xFF)) and 0xFF
            val t = s[i]; s[i] = s[j]; s[j] = t
        }
        val out = ByteArray(data.size)
        var a = 0; var b = 0
        for (i in data.indices) {
            a = (a + 1) and 0xFF
            b = (b + s[a]) and 0xFF
            val t = s[a]; s[a] = s[b]; s[b] = t
            out[i] = (s[(s[a] + s[b]) and 0xFF] xor (data[i].toInt() and 0xFF)).toByte()
        }
        return out
    }

    /** t5.ov.to(d,key) == hex( rc4(d.bytes, key) ). Used for the login signature AND
     *  for encrypting request bodies of non-whitelisted (data) endpoints. */
    fun signHex(data: String, key: String): String {
        val enc = rc4(data.toByteArray(Charsets.UTF_8), key)
        return buildString { for (b in enc) append("%02x".format(b.toInt() and 0xFF)) }
    }

    /** t5.ov.ova(d,key) == new String( rc4( hexdecode(d), key ) ). Decrypts an
     *  encrypted API response body back to its JSON string. */
    fun decryptHex(hexData: String, key: String): String {
        val clean = hexData.trim()
        val bytes = ByteArray(clean.length / 2)
        for (i in bytes.indices) {
            bytes[i] = ((Character.digit(clean[i * 2], 16) shl 4) + Character.digit(clean[i * 2 + 1], 16)).toByte()
        }
        return String(rc4(bytes, key), Charsets.UTF_8)
    }

    /** t5.fi.ur — RSA/ECB/PKCS1 encrypt (chunked at 117), Base64.NO_WRAP output. */
    fun rsaEncrypt(data: ByteArray): String {
        val keyBytes = Base64.decode(RSA_PUBLIC_KEY, Base64.NO_WRAP)
        val pub = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(keyBytes))
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, pub)
        val out = java.io.ByteArrayOutputStream()
        var offset = 0
        while (offset < data.size) {
            val chunk = minOf(117, data.size - offset)
            val enc = cipher.doFinal(data, offset, chunk)
            out.write(enc, 0, enc.size)
            offset += 117
        }
        val bytes = out.toByteArray(); out.close()
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    /**
     * Build the signed login payload for a tourist login, using a (persistent) RC4 key.
     * @return Pair(secretKey, traceParam)
     */
    fun buildLoginSignature(deviceCode: String, seq: String, androidVersion: String, rc4key: String): Pair<String, String> {
        val secretKey = rsaEncrypt(rc4key.toByteArray(Charsets.UTF_8))
        // form field order: deviceCode, seq, secretKey — then append androidVersion header value
        val concat = deviceCode + seq + secretKey + androidVersion
        val traceParam = signHex(md5Hex(concat), rc4key)
        return secretKey to traceParam
    }
}
