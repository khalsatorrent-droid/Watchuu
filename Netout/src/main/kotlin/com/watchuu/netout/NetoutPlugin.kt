package com.watchuu.netout

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class NetoutPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(NetoutProvider())
    }
}
