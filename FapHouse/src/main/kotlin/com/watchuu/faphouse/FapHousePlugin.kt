package com.watchuu.faphouse

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class FapHousePlugin : Plugin() {
    override fun load(context: Context) {
        FapHouseSettings.init(context)
        registerMainAPI(FapHouseProvider())
        openSettings = { ctx -> FapHouseSettings.show(ctx) }
    }
}
