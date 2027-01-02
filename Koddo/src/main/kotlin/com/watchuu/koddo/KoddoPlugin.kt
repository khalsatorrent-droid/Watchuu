package com.watchuu.koddo

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class KoddoPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(KoddoProvider())
    }
}
