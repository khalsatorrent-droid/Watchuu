package com.watchuu.tungtube

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class TungTubePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(TungTubeProvider())
    }
}
