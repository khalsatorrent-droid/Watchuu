package com.watchuu.subsl

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class SubSLPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(SubSLProvider())
    }
}
