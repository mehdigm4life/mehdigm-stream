package com.animeblkom

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AnimeBlkomPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AnimeBlkom(context))
    }
}
