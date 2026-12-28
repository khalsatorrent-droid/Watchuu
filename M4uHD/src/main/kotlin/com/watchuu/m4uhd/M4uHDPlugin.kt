package com.watchuu.m4uhd

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class M4uHDPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(M4uHDProvider())
    }
}
