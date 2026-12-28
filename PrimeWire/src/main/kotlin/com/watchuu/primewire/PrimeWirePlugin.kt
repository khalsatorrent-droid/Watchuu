package com.watchuu.primewire

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class PrimeWirePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(PrimeWireProvider())
    }
}
