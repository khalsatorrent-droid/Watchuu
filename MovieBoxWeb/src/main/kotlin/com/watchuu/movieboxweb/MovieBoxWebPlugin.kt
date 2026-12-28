package com.watchuu.movieboxweb

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MovieBoxWebPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(MovieBoxWebProvider())
    }
}
