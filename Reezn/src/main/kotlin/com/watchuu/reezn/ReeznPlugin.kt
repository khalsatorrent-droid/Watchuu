package com.watchuu.reezn

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class ReeznPlugin : Plugin() {
    override fun load(context: Context) {
        ReeznSettings.init(context)
        registerMainAPI(ReeznProvider())
        openSettings = { ctx -> ReeznSettings.show(ctx) }
    }
}
