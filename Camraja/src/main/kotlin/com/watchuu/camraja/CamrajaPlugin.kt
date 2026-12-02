package com.watchuu.camraja

import android.content.Context
import com.lagradost.cloudstream3.extractors.LuluStream
import com.lagradost.cloudstream3.extractors.MixDrop
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CamrajaPlugin : Plugin() {
    override fun load(context: Context) {
        // register first, so the provider is live even if the WebView transport cannot start
        registerMainAPI(CamrajaProvider())
        // the two hosts the posts link to, as mirror domains of Cloudstream's own extractors
        registerExtractorAPI(Lplaygo())
        registerExtractorAPI(MixDropTop())
        runCatching { CamrajaSettings.init(context) }
        runCatching { CamrajaBrowser.init(context) }
        // the gear icon: bypass mode, solve now, test connection, cookies
        openSettings = { ctx -> CamrajaSettings.show(ctx) }
    }
}

/** lplaygo.com is a LuluStream mirror: its player page is titled "<code> - Lulustream.mp4". */
class Lplaygo : LuluStream() {
    override val mainUrl = "https://lplaygo.com"
}

/** The posts' second link: mixdrop.top/f/<code>. */
class MixDropTop : MixDrop() {
    override var mainUrl = "https://mixdrop.top"
}
