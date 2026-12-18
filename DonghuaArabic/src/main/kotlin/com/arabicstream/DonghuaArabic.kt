package com.arabicstream

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType

/**
 * Initial provider scaffold for DonghuaArabic.
 *
 * The site is a JavaScript/Supabase application. Search, catalogue and episode
 * extraction will be implemented after the site's public response formats are
 * mapped and verified. No temporary media URLs or session tokens belong here.
 */
class DonghuaArabic : MainAPI() {
    override var mainUrl = "https://www.donghuarabic.com/"
    override var name = "DonghuaArabic"
    override val supportedTypes = setOf(TvType.Anime)
    override var lang = "ar"
    override val hasMainPage = true

    override suspend fun search(query: String): List<SearchResponse> {
        // TODO: implement against the verified public catalogue/search endpoint.
        return emptyList()
    }
}
