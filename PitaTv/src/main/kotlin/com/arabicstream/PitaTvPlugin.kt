package com.arabicstream

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class PitaTvPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(PitaTv())
    }
}
