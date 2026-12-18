package com.watchuu.bikiniflix

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class BikiniFlixPlugin : Plugin() {
    override fun load(context: Context) {
        BikiniFlixSettings.init(context)
        registerMainAPI(BikiniFlixProvider())
        openSettings = { ctx -> BikiniFlixSettings.show(ctx) }
    }
}
