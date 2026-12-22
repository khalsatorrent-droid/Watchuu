package com.watchuu.storytv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class StoryTvPlugin : Plugin() {
    override fun load(context: Context) {
        StoryTvSettings.init(context)
        registerMainAPI(StoryTvProvider())
        openSettings = { ctx -> StoryTvSettings.show(ctx) }
    }
}
