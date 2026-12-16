package com.watchuu.dashreels

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DashreelsPlugin : Plugin() {
    override fun load(context: Context) {
        DashreelsSettings.init(context)
        registerMainAPI(DashreelsProvider())
        openSettings = { ctx -> DashreelsSettings.show(ctx) }
    }
}
