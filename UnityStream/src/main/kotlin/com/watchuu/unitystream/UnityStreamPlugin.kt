package com.watchuu.unitystream

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class UnityStreamPlugin : Plugin() {
    override fun load(context: Context) {
        // Register first, so the provider is live even if the setup below fails.
        registerMainAPI(UnityStreamProvider())
        runCatching { UnityTmdb.init(context) }
        runCatching { UnityPrefs.init(context) }
        runCatching { UnityPopups.start() }
        // remembered matches and learned id links live in the plugin's cache folder
        runCatching { TitleMemory.init(context.cacheDir) }
        // Gear icon in Extensions -> this plugin.
        openSettings = { ctx -> UnitySettings.show(ctx) }
    }

    override fun beforeUnload() {
        UnityPopups.stop()
    }
}
