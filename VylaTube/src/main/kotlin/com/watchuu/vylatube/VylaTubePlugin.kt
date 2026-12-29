package com.watchuu.vylatube

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VylaTubePlugin : Plugin() {
    override fun load(context: Context) {
        PagePlayer.attach(context)
        val site = VylaTubeProvider()
        registerMainAPI(site)
        openSettings = { HumanCheck.show(it, site.checks(), site.mainUrl + "/") }
    }
}
