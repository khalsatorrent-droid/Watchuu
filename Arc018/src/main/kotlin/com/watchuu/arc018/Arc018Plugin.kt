package com.watchuu.arc018

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class Arc018Plugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Arc018Provider())
    }
}
