package com.watchuu.mydrama

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MyDramaPlugin : Plugin() {
    override fun load(context: Context) {
        MyDramaSettings.init(context)
        registerMainAPI(MyDramaProvider())
        openSettings = { ctx -> MyDramaSettings.show(ctx) }
    }
}
