package com.watchuu.moovlix

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MoovlixPlugin : Plugin() {
    override fun load(context: Context) {
        MoovlixSettings.init(context)
        registerMainAPI(MoovlixProvider())
        openSettings = { ctx -> MoovlixSettings.show(ctx) }
    }
}
