package com.watchuu.popupblocker

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class PopupBlockerPlugin : Plugin() {
    override fun load(context: Context) {
        PopupBlockerSettings.init(context)
        PopupWatcher.start()
        openSettings = { ctx -> PopupBlockerSettings.show(ctx) }
    }

    override fun beforeUnload() {
        PopupWatcher.stop()
    }
}
