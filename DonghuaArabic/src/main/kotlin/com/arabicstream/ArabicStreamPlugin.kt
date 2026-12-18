package com.arabicstream

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class ArabicStreamPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(DonghuaArabic())
    }
}
