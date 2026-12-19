package com.arabicstream

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class BladiiSportPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(BladiiSport())
    }
}