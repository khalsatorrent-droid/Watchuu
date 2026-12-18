package com.watchuu.cyneva

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CynevaPlugin : Plugin() {
    override fun load(context: Context) {
        CynevaSettings.init(context)
        registerMainAPI(CynevaProvider())
        openSettings = { ctx -> CynevaSettings.show(ctx) }
    }
}
