package com.watchuu.vysetv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VyseTVPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(VyseTVProvider())
    }
}
