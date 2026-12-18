package com.arabicstream

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class ArabicStreamPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(DonghuaArabic())
    }
}
