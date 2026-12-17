package com.watchuu.movieshub

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MoviesHubPlugin : Plugin() {
    override fun load(context: Context) {
        MoviesHubSettings.init(context)
        registerMainAPI(MoviesHubProvider())
        openSettings = { ctx -> MoviesHubSettings.show(ctx) }
    }
}
