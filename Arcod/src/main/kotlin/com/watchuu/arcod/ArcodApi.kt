package com.watchuu.arcod

import android.content.Context
import android.content.SharedPreferences
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Arcod - player.arcod.xyz
 *
 * The site is a Qobuz front end behind a login. Everything below was read off its own traffic:
 *
 *   POST /api/auth/login            {email, password}      -> {success, token, user{…}}
 *   GET  /api/player/search         q limit offset         -> {data:{most_popular:{items[]},
 *                                                              albums:{items[]}, …}}
 *   GET  /api/player/get-album      album_id=<slug>        -> {data:{…album…, tracks:{items[]}}}
 *   GET  /api/player/stream/<id>    quality=27|7|6|5       -> {url, mimeType, quality, trackId}
 *
 * Re-read from the site's own bundle (assets/index-*.js) on 2026-12-09:
 *  - the app's default quality is "27" (Qobuz's 24-bit up-to-192kHz tier), above 7/6/5
 *  - the token is a JWT; the app drops it once its `exp` has passed instead of sending it stale
 *  - the login lowercases the email before sending it
 *  - errors come back as {success:false, error:"<reason>"}; the reason is worth showing, because
 *    the server's own Qobuz pool can run dry ("No healthy Qobuz tokens available") and then search
 *    and albums fail for everyone, whatever the extension does
 *  - the stream call answers with a signed url for any id without checking it; whether it plays is
 *    only known when the player opens it, so every quality is offered as its own link
 */
object ArcodApi {
    const val SITE = "https://player.arcod.xyz"
    const val BUILD = "v6"

    /** The server's own reason for the last failed call, shown in search errors and the settings. */
    @Volatile
    var lastError: String? = null
        private set

    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences("arcod_prefs", Context.MODE_PRIVATE)
        }
    }

    private fun str(k: String) = prefs?.getString(k, "")?.trim().orEmpty()
    private fun put(k: String, v: String) {
        prefs?.edit()?.putString(k, v.trim())?.apply()
    }

    var email: String
        get() = str("email")
        set(v) = put("email", v)

    var password: String
        get() = str("password")
        set(v) = put("password", v)

    @Volatile
    private var token: String? = null

    var displayName: String
        get() = str("display_name")
        private set(v) = put("display_name", v)

    fun hasToken(): Boolean = (token ?: str("token")).let { it.isNotBlank() && !expired(it) }

    /**
     * Za() in the site's bundle: the token is a JWT, and once `exp` has passed the app treats the
     * session as gone. Sending it anyway only earns a refusal, so it is renewed a minute early.
     */
    private fun expired(jwt: String): Boolean {
        val parts = jwt.split(".")
        if (parts.size != 3) return false
        val payload = runCatching {
            String(android.util.Base64.decode(parts[1], android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP))
        }.getOrNull() ?: return false
        val exp = runCatching { JSONObject(payload).optLong("exp", 0L) }.getOrDefault(0L)
        return exp > 0 && exp * 1000 <= System.currentTimeMillis() + 60_000
    }

    fun logout() {
        token = null
        put("token", "")
        put("display_name", "")
    }

    private fun headers(): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["Accept"] = "application/json"
        h["Content-Type"] = "application/json"
        h["Origin"] = SITE
        h["Referer"] = "$SITE/"
        val t = token ?: str("token")
        if (t.isNotBlank()) h["Authorization"] = "Bearer $t"
        return h
    }

    /** signs in and keeps the token; returns null on success or a sentence explaining the failure */
    suspend fun login(userEmail: String = email, userPassword: String = password): String? {
        if (userEmail.isBlank() || userPassword.isBlank()) return "Email and password are both needed"
        // signInWithPassword() sends the email trimmed and lowercased
        val body = JSONObject().put("email", userEmail.trim().lowercase()).put("password", userPassword)
        return try {
            val r = app.post(
                "$SITE/api/auth/login",
                headers = headers(),
                requestBody = body.toString().toRequestBody("application/json".toMediaType()),
                timeout = 25_000L
            )
            val json = runCatching { JSONObject(r.text) }.getOrNull()
            if (r.code !in 200..299 || json == null) {
                json?.optString("error")?.takeIf { it.isNotBlank() }?.let { "Sign in refused: $it" }
                    ?: "Sign in refused (HTTP ${r.code}) - check the email and password"
            } else {
                val t = json.optString("token").ifBlank { return "Signed in but no token came back" }
                token = t
                put("token", t)
                put("email", userEmail.trim())
                put("password", userPassword)
                displayName = json.optJSONObject("user")?.optString("displayName").orEmpty()
                null
            }
        } catch (e: Throwable) {
            "Sign in failed: ${e.message}"
        }
    }

    /** One sign-in at a time: several requests can find the token missing or refused at the same moment. */
    private val signIn = kotlinx.coroutines.sync.Mutex()

    /** makes sure there is a usable token, signing in with the saved credentials if needed */
    suspend fun ensureToken(): String? {
        token?.let { if (it.isNotBlank() && !expired(it)) return it }
        return signIn.withLock { ensureTokenNow() }
    }

    private suspend fun ensureTokenNow(): String? {
        token?.let { if (it.isNotBlank() && !expired(it)) return it }
        val saved = str("token")
        if (saved.isNotBlank() && !expired(saved)) {
            token = saved
            return saved
        }
        // expired or missing: forget it, so it is not sent, and sign in again if we can
        token = null
        if (saved.isNotBlank()) put("token", "")
        if (email.isBlank() || password.isBlank()) return null
        login()
        return token?.takeIf { it.isNotBlank() }
    }

    suspend fun get(path: String, params: Map<String, String> = emptyMap(), retry: Boolean = true): JSONObject? {
        ensureToken()
        val q = buildString {
            params.forEach { (k, v) ->
                if (isNotEmpty()) append("&")
                append(k).append("=").append(java.net.URLEncoder.encode(v, "UTF-8"))
            }
        }
        val url = "$SITE$path" + if (q.isNotEmpty()) "?$q" else ""
        val used = token
        return try {
            val r = app.get(url, headers = headers(), timeout = 25_000L)
            // a refused token (401, or 403 on some routes): sign in again once and repeat the call
            if ((r.code == 401 || r.code == 403) && retry && email.isNotBlank() && password.isNotBlank()) {
                val signedIn = signIn.withLock {
                    if (token != used && token != null) true // another request has signed in again meanwhile
                    else { token = null; put("token", ""); login() == null }
                }
                if (signedIn) return get(path, params, retry = false)
                lastError = "The site refused the saved sign-in and signing in again failed"
                return null
            }
            val json = runCatching { JSONObject(r.text) }.getOrNull()
            if (r.code !in 200..299 || json?.optBoolean("success", true) == false) {
                // {success:false, error:"…"} - keep the server's own words
                lastError = json?.optString("error")?.takeIf { it.isNotBlank() }
                    ?: json?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: "HTTP ${r.code} from the site"
                null
            } else {
                lastError = null
                json
            }
        } catch (e: Throwable) {
            lastError = "Could not reach the site: ${e.message}"
            null
        }
    }

    class Stream(val url: String, val label: String, val rank: Int)

    /**
     * One signed url per quality, best first. The stream call does not check that the track can be
     * served, it signs a url for whatever is asked; so asking for 7 and stopping at the first answer
     * meant a single link, and when that one failed in the player there was nothing to fall back to.
     */
    suspend fun streams(trackId: String): List<Stream> {
        ensureToken()
        // all four at the same time: one after the other they took four round trips before the first note
        val answers = coroutineScope {
            listOf("27", "7", "6", "5").map { quality -> async { quality to get("/api/player/stream/$trackId", mapOf("quality" to quality)) } }.awaitAll()
        }
        val out = ArrayList<Stream>()
        for ((quality, json) in answers) {
            val url = json?.optString("url") ?: continue
            if (!url.startsWith("http") || out.any { it.url == url }) continue
            val served = json.optString("quality").ifBlank { quality }
            out.add(Stream(url, qualityName(served, json.optString("mimeType")), rank(served)))
        }
        return out
    }

    /**
     * Qobuz's format ids: 27 = 24-bit up to 192kHz, 7 = 24-bit up to 96kHz, 6 = 16-bit CD, 5 = MP3.
     * The numbers follow the scale the CNCVerse bridge reads (2000+ hi-res, 1000-1999 lossless,
     * otherwise kbps), and they order the links in Cloudstream too.
     */
    private fun rank(quality: String): Int = when (quality) {
        "27" -> 2192
        "7" -> 2096
        "6" -> 1411
        "5" -> 320
        else -> 0
    }

    private fun qualityName(quality: String, mime: String): String {
        val mp3 = mime.contains("mpeg", true) || mime.contains("mp3", true)
        return when {
            mp3 || quality == "5" -> "MP3 320kbps"
            quality == "27" -> "FLAC Hi-Res (24-bit, up to 192kHz)"
            quality == "7" -> "FLAC Hi-Res (24-bit, up to 96kHz)"
            quality == "6" -> "FLAC (16-bit CD)"
            else -> mime.removePrefix("audio/").uppercase().ifBlank { "Audio" }
        }
    }

    fun report(): String = buildString {
        append("Arcod build: $BUILD\n")
        append("account: ${if (email.isNotBlank()) "saved" else "none"}\n")
        append("signed in: ${if (hasToken()) "yes" else "no"}\n")
        append("name: ${displayName.ifBlank { "-" }}\n")
        append("last server error: ${lastError ?: "none"}")
    }
}
