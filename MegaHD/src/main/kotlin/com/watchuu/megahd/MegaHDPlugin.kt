package com.watchuu.megahd

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MegaHDPlugin : Plugin() {
    override fun load(context: Context) {
        MegaHDSettings.init(context)
        registerMainAPI(MegaHDProvider())
        openSettings = { ctx -> MegaHDSettings.show(ctx) }
    }
}
