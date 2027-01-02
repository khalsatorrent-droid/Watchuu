package com.watchuu.animotv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AnimoTVPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AnimoTVProvider())
    }
}
