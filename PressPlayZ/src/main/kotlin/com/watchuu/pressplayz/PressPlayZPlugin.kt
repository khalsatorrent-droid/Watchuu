package com.watchuu.pressplayz

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class PressPlayZPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(PressPlayZProvider())
    }
}
