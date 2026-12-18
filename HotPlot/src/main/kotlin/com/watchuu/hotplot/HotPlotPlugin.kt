package com.watchuu.hotplot

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HotPlotPlugin : Plugin() {
    override fun load(context: Context) {
        HotPlotSettings.init(context)
        registerMainAPI(HotPlotProvider())
        openSettings = { ctx -> HotPlotSettings.show(ctx) }
    }
}
