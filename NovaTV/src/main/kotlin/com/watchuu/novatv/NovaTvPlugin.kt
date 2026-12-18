package com.watchuu.novatv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class NovaTvPlugin : Plugin() {
    override fun load(context: Context) {
        NovaTvSettings.init(context)
        registerMainAPI(NovaTvProvider())
        openSettings = { ctx -> NovaTvSettings.show(ctx) }
    }
}
