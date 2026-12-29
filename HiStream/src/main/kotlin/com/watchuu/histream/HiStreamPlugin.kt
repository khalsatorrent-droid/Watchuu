package com.watchuu.histream

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HiStreamPlugin : Plugin() {
    override fun load(context: Context) {
        PagePlayer.attach(context)
        val site = HiStreamProvider()
        registerMainAPI(site)
        openSettings = { HumanCheck.show(it, site.checks(), site.mainUrl + "/") }
    }
}
