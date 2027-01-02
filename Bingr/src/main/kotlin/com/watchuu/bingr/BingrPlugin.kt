package com.watchuu.bingr

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class BingrPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(BingrProvider())
    }
}
