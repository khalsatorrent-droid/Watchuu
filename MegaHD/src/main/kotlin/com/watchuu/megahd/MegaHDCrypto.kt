package com.watchuu.megahd

import android.util.Base64
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * The AES scheme of the MegaBox HD app.
 *
 * The app derives its keys at runtime from the package name, version code and version name:
 *
 *   extra_1 = MD5(packageName).uppercase()
 *   material = ("102" + "1.0.2" + extra_1).take(15)
 *   md5      = MD5(material)
 *   key A    = md5[0..16]   (API responses)   key B = md5[5..21]   (media links)
 *
 * Both keys are AES/ECB/PKCS5Padding and the values are base64. With this derivation the
 * encrypted `my_url` resource of the APK decodes to the server address in
 * MegaHDSettings.DEFAULT_BASE_URL, which confirms the scheme.
 */
object MegaHDCrypto {
    private const val PACKAGE = "com.dndevteam.megahd"
    private const val VERSION_CODE = "102"
    private const val VERSION_NAME = "1.0.2"

    private fun md5Hex(value: String): String =
        MessageDigest.getInstance("MD5").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }

    val extra1: String get() = md5Hex(PACKAGE).uppercase()

    private val md5Key: String get() = md5Hex((VERSION_CODE + VERSION_NAME + extra1).take(15))

    val keyA: String get() = md5Key.substring(0, 16)
    val keyB: String get() = md5Key.substring(5, 21)

    /** The `token` parameter: MD5 of the epoch seconds, as the app sends it. */
    fun token(epochSeconds: String): String = md5Hex(epochSeconds)

    /**
     * Decrypts one base64 AES/ECB/PKCS5 value. Returns null when the value is not valid
     * ciphertext (wrong key, plain JSON, html error page), so callers can fall back to the
     * original text.
     */
    fun decrypt(value: String?, key: String): String? {
        if (value.isNullOrBlank()) return null
        return try {
            val bytes = Base64.decode(value, Base64.DEFAULT)
            if (bytes.isEmpty() || bytes.size % 16 != 0) return null
            val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key.toByteArray(), "AES"))
            val plain = cipher.doFinal(bytes)
            val text = String(plain, Charsets.UTF_8)
            if (text.all { it == '\n' || it == '\r' || it == '\t' || it.code in 32..126 || it.code > 160 }) text else null
        } catch (_: Throwable) {
            null
        }
    }
}
