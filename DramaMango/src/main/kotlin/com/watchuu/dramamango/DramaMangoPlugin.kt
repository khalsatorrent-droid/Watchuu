package com.watchuu.dramamango

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DramaMangoPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(DramaMangoProvider())
    }
}