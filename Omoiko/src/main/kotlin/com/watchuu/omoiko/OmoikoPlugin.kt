package com.watchuu.omoiko

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class OmoikoPlugin : Plugin() {
    override fun load(context: Context) {
        val site = OmoikoProvider()
        registerMainAPI(site)
        openSettings = { HumanCheck.show(it) }
    }
}
