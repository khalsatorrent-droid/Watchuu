package com.watchuu.movies07prime

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class Movies07PrimePlugin : Plugin() {
    override fun load(context: Context) {
        Movies07PrimeSettings.init(context)
        registerMainAPI(Movies07PrimeProvider())
        openSettings = { ctx -> Movies07PrimeSettings.show(ctx) }
    }
}
