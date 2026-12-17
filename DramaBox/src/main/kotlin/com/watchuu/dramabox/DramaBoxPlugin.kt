package com.watchuu.dramabox

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DramaBoxPlugin : Plugin() {
    override fun load(context: Context) {
        DramaBoxSettings.init(context)
        registerMainAPI(DramaBoxProvider())
        openSettings = { ctx -> DramaBoxSettings.show(ctx) }
    }
}
