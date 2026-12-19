package com.watchuu.ramenflix

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class RamenflixPlugin : Plugin() {
    override fun load(context: Context) {
        // register first, so the provider is live even if the WebView transport cannot start
        registerMainAPI(RamenflixProvider())
        runCatching { RamenflixSettings.init(context) }
        runCatching { RamenflixBrowser.init(context) }
        // the gear icon: bypass mode, solve now, test connection, cookies
        openSettings = { ctx -> RamenflixSettings.show(ctx) }
    }
}
