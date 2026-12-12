package com.watchuu.javct

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class JavctPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Javct())
        registerExtractorAPI(F4Cdn())
        registerExtractorAPI(F4Stream())
        registerExtractorAPI(F4SPlay())
        registerExtractorAPI(RyderJet())
        registerExtractorAPI(TrailerHg())
    }
}
