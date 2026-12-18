package com.watchuu.cinetv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CineTvPlugin : Plugin() {
    override fun load(context: Context) {
        CineTvSettings.init(context)
        registerMainAPI(CineTvProvider())
        openSettings = { ctx -> CineTvSettings.show(ctx) }
    }
}
