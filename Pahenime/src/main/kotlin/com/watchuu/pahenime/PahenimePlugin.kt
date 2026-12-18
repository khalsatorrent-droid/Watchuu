package com.watchuu.pahenime

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class PahenimePlugin : Plugin() {
    override fun load(context: Context) {
        PahenimeSettings.init(context)
        registerMainAPI(PahenimeProvider())
        openSettings = { ctx -> PahenimeSettings.show(ctx) }
    }
}
