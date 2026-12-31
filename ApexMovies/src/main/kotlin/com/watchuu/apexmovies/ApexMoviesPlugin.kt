package com.watchuu.apexmovies

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class ApexMoviesPlugin : Plugin() {
    override fun load(context: Context) {
        VidSrc.context = context.applicationContext
        registerMainAPI(ApexMoviesProvider())
    }
}
