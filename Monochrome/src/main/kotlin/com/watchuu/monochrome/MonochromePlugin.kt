package com.watchuu.monochrome

import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@CloudstreamPlugin
class MonochromePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(MonochromeProvider())
        runCatching { MonochromeSession.init(context) }
        // gear icon: see the playback session, run the check now, or forget it
        openSettings = { ctx -> showSettings(ctx) }
    }

    private fun showSettings(ctx: Context) {
        val act = CommonActivity.activity ?: return
        val status = MonochromeSession.current()?.let {
            "Playback session: active, about ${MonochromeSession.expiresInMinutes() / 60} h ${MonochromeSession.expiresInMinutes() % 60} min left."
        } ?: ("Playback session: none yet. It is fetched automatically the first time you play a song." +
            (MonochromeSession.lastProblem?.let { "\n\nLast problem: $it" } ?: ""))
        AlertDialog.Builder(act)
            .setTitle("Monochrome")
            .setMessage(
                "$status\n\nMonochrome now checks each listener with Cloudflare before it serves audio. " +
                    "The check is normally invisible; if Cloudflare wants a tap, a small window shows it once. " +
                    "A session lasts about ten hours."
            )
            .setPositiveButton("Run the check now") { _, _ ->
                CoroutineScope(Dispatchers.IO).launch {
                    MonochromeSession.forget()
                    val ok = MonochromeSession.ensure(allowWindow = true) != null
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            act,
                            if (ok) "Monochrome: playback check passed" else "Monochrome: ${MonochromeSession.lastProblem ?: "check failed"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNeutralButton("Forget session") { _, _ ->
                MonochromeSession.forget()
                Toast.makeText(act, "Monochrome: session forgotten", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
