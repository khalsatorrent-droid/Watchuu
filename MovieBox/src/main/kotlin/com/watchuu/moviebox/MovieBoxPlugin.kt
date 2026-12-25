package com.watchuu.moviebox

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class MovieBoxPlugin : Plugin() {
    override fun load(context: Context) {
        MovieBoxSettings.init(context)
        registerMainAPI(MovieBoxProvider())
        openSettings = { ctx -> MovieBoxSettings.show(ctx) }
    }
}
