package com.watchuu.storyreel

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class StoryReelPlugin : Plugin() {
    override fun load(context: Context) {
        StoryReelSettings.init(context)
        registerMainAPI(StoryReelProvider())
        openSettings = { ctx -> StoryReelSettings.show(ctx) }
    }
}
