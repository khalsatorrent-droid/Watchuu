package com.watchuu.flixoid

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class FlixoidPlugin : Plugin() {
    override fun load(context: Context) {
        FlixoidSettings.init(context)
        registerMainAPI(FlixoidProvider())
        openSettings = { ctx -> FlixoidSettings.show(ctx) }
    }
}
