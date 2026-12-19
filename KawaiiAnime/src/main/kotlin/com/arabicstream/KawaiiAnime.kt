package com.arabicstream

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPage
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.net.URLEncoder

private const val SITE_URL = "https://kawaiianime.cc"
private const val ANILIST_FALLBACK_URL = "https://graphql.anilist.co"
private const val PAGE_SIZE = 24
private const val BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

private const val PAGE_QUERY = """
query(${'$'}p:Int,${'$'}pp:Int,${'$'}sort:[MediaSort],${'$'}format:MediaFormat,${'$'}status:MediaStatus){
  Page(page:${'$'}p,perPage:${'$'}pp){
    pageInfo{hasNextPage}
    media(type:ANIME,sort:${'$'}sort,format:${'$'}format,status:${'$'}status,isAdult:false){
      id
      title{romaji english}
      coverImage{extraLarge large medium}
      seasonYear
      episodes
      format
      status
    }
  }
}
"""

private const val SEARCH_QUERY = """
query(${'$'}q:String,${'$'}p:Int,${'$'}pp:Int){
  Page(page:${'$'}p,perPage:${'$'}pp){
    pageInfo{hasNextPage}
    media(type:ANIME,search:${'$'}q,sort:POPULARITY_DESC,isAdult:false){
      id
      title{romaji english}
      coverImage{extraLarge large medium}
      seasonYear
      episodes
      format
      status
    }
  }
}
"""

private const val DETAIL_QUERY = """
query(${'$'}id:Int){
  Media(id:${'$'}id,type:ANIME){
    id
    title{romaji english native}
    description(asHtml:false)
    coverImage{extraLarge large medium}
    bannerImage
    seasonYear
    episodes
    format
    status
    genres
    averageScore
    duration
    nextAiringEpisode{episode}
  }
}
"""

class KawaiiAnime : MainAPI() {
    override var mainUrl = SITE_URL
    override var name = "KawaiiAnime"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)
    override var lang = "ar"
    override val hasMainPage = true

    override val mainPage = listOf(
        mainPage("latest", "أحدث الحلقات"),
        mainPage("trending", "الرائج الآن"),
        mainPage("popular", "الأكثر شعبية"),
        mainPage("top", "الأعلى تقييماً"),
        mainPage("airing", "المستمر حالياً"),
        mainPage("movies", "أفلام الأنمي"),
    )

    private val mapper = ObjectMapper()

    private fun siteHeaders(): Map<String, String> = mapOf(
        "user-agent" to BROWSER_UA,
        "origin" to SITE_URL,
        "referer" to "$SITE_URL/",
        "x-subtitle-lang" to "arabic",
    )

    private fun JsonNode.optText(key: String): String? =
        get(key)?.takeUnless { it.isNull }?.asText()?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonNode.optInt(key: String): Int? =
        get(key)?.takeUnless { it.isNull }?.asInt()

    private fun encodeUnsafeUrlChars(rawUrl: String): String {
        val sb = StringBuilder(rawUrl.length)
        for (ch in rawUrl.trim()) {
            when {
                ch == ' ' -> sb.append("%20")
                ch == '[' -> sb.append("%5B")
                ch == ']' -> sb.append("%5D")
                ch.code < 128 -> sb.append(ch)
                else -> sb.append(URLEncoder.encode(ch.toString(), "UTF-8"))
            }
        }
        return sb.toString()
    }

    private suspend fun anilistQuery(query: String, variables: Map<String, Any?>): JsonNode? {
        val bodyJson = mapper.writeValueAsString(mapOf("query" to query, "variables" to variables))
        val mediaType = "application/json; charset=utf-8".toMediaTypeOrNull()

        val endpoints = listOf("$SITE_URL/api/anilist", ANILIST_FALLBACK_URL)
        for (endpoint in endpoints) {
            try {
                val headers = if (endpoint.startsWith(SITE_URL)) {
                    siteHeaders()
                } else {
                    mapOf("user-agent" to BROWSER_UA, "accept" to "application/json")
                }
                val resp = app.post(
                    endpoint,
                    headers = headers,
                    requestBody = bodyJson.toRequestBody(mediaType)
                )
                if (resp.code !in 200..299) continue
                val root = runCatching { mapper.readTree(resp.text) }.getOrNull() ?: continue
                val data = root.get("data")
                if (data != null && !data.isNull) return data
            } catch (_: Exception) {
                continue
            }
        }
        return null
    }

    private fun formatToTvType(format: String?): TvType = when (format?.uppercase()) {
        "MOVIE" -> TvType.AnimeMovie
        "OVA", "SPECIAL" -> TvType.OVA
        else -> TvType.Anime
    }

    private fun mediaNodeToSearchResponse(node: JsonNode): SearchResponse? {
        val id = node.optInt("id") ?: return null
        val titleNode = node.get("title")
        val english = titleNode?.optText("english")
        val romaji = titleNode?.optText("romaji")
        val displayTitle = english ?: romaji ?: return null
        val coverNode = node.get("coverImage")
        val poster = coverNode?.optText("extraLarge")
            ?: coverNode?.optText("large")
            ?: coverNode?.optText("medium")
        val format = node.optText("format")
        val tvType = formatToTvType(format)
        val yearVal = node.optInt("seasonYear")
        val itemUrl = "$SITE_URL/watch/$id"

        return if (tvType == TvType.AnimeMovie) {
            newMovieSearchResponse(displayTitle, itemUrl, tvType) {
                this.posterUrl = poster
                this.year = yearVal
            }
        } else {
            newAnimeSearchResponse(displayTitle, itemUrl, tvType) {
                this.posterUrl = poster
                this.year = yearVal
            }
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        if (request.data == "latest") {
            if (page > 1) return newHomePageResponse(request.name, emptyList(), hasNext = false)
            val resp = app.get("$SITE_URL/api/latest-episodes", headers = siteHeaders())
            val root = runCatching { mapper.readTree(resp.text) }.getOrNull()
            val items = root?.get("items")
            val seen = linkedSetOf<Int>()
            val results = mutableListOf<SearchResponse>()
            if (items != null && items.isArray) {
                for (item in items) {
                    val id = item.optInt("anilistId") ?: continue
                    if (!seen.add(id)) continue
                    val title = item.optText("titleEnglish") ?: item.optText("title") ?: continue
                    val poster = item.optText("cover")
                    val tvType = formatToTvType(item.optText("format"))
                    val itemUrl = "$SITE_URL/watch/$id"
                    results += if (tvType == TvType.AnimeMovie) {
                        newMovieSearchResponse(title, itemUrl, tvType) {
                            this.posterUrl = poster
                        }
                    } else {
                        newAnimeSearchResponse(title, itemUrl, tvType) {
                            this.posterUrl = poster
                        }
                    }
                }
            }
            return newHomePageResponse(request.name, results, hasNext = false)
        }

        val variables = mutableMapOf<String, Any?>(
            "p" to page,
            "pp" to PAGE_SIZE,
        )
        when (request.data) {
            "trending" -> variables["sort"] = listOf("TRENDING_DESC")
            "popular" -> variables["sort"] = listOf("POPULARITY_DESC")
            "top" -> variables["sort"] = listOf("SCORE_DESC")
            "airing" -> {
                variables["sort"] = listOf("TRENDING_DESC")
                variables["status"] = "RELEASING"
            }
            "movies" -> {
                variables["sort"] = listOf("POPULARITY_DESC")
                variables["format"] = "MOVIE"
            }
            else -> variables["sort"] = listOf("TRENDING_DESC")
        }

        val data = anilistQuery(PAGE_QUERY, variables)
        val pageNode = data?.get("Page")
        val media = pageNode?.get("media")
        val hasNext = pageNode?.get("pageInfo")?.get("hasNextPage")?.asBoolean(false) ?: false
        val results = if (media != null && media.isArray) {
            media.mapNotNull { mediaNodeToSearchResponse(it) }
        } else {
            emptyList()
        }
        return newHomePageResponse(request.name, results, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        return search(query, 1)?.items
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return newSearchResponseList(emptyList(), false)

        val data = anilistQuery(
            SEARCH_QUERY,
            mapOf("q" to cleanQuery, "p" to page, "pp" to PAGE_SIZE)
        )
        val pageNode = data?.get("Page")
        val media = pageNode?.get("media")
        val hasNext = pageNode?.get("pageInfo")?.get("hasNextPage")?.asBoolean(false) ?: false
        val results = if (media != null && media.isArray) {
            media.mapNotNull { mediaNodeToSearchResponse(it) }
        } else {
            emptyList()
        }
        return newSearchResponseList(results, hasNext = hasNext)
    }

    private suspend fun fetchCachedEpisodeNumbers(anilistId: Int): List<Int> {
        return try {
            val resp = app.get(
                "$SITE_URL/api/cached-episodes?anilistId=$anilistId",
                headers = siteHeaders()
            )
            val epsNode = mapper.readTree(resp.text)?.get("eps")
            if (epsNode != null && epsNode.isArray) {
                epsNode.mapNotNull { it.takeUnless(JsonNode::isNull)?.asInt() }
                    .filter { it > 0 }
                    .distinct()
                    .sorted()
            } else {
                emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun extractAnilistId(url: String): Int? {
        val clean = url.trim().substringBefore('?').substringBefore('#')
        return Regex("""/(?:watch|anime)/(\d+)""").find(clean)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: clean.toIntOrNull()
    }

    override suspend fun load(url: String): LoadResponse? {
        val anilistId = extractAnilistId(url) ?: return null
        val data = anilistQuery(DETAIL_QUERY, mapOf("id" to anilistId))
        val media = data?.get("Media") ?: return null
        if (media.isNull || !media.isObject) return null

        val titleNode = media.get("title")
        val title = titleNode?.optText("english")
            ?: titleNode?.optText("romaji")
            ?: titleNode?.optText("native")
            ?: "Anime $anilistId"
        val coverNode = media.get("coverImage")
        val poster = coverNode?.optText("extraLarge")
            ?: coverNode?.optText("large")
            ?: coverNode?.optText("medium")
        val banner = media.optText("bannerImage")
        val rawDesc = media.optText("description")
        val cleanPlot = rawDesc?.let { Jsoup.parse(it).text().trim() }
        val genres = media.get("genres")?.takeIf { it.isArray }
            ?.mapNotNull { it.takeUnless(JsonNode::isNull)?.asText() }
        val yearVal = media.optInt("seasonYear")
        val durationVal = media.optInt("duration")?.takeIf { it > 0 }
        val format = media.optText("format")
        val tvType = formatToTvType(format)
        val statusStr = media.optText("status")?.uppercase()
        val showStatusVal = when (statusStr) {
            "RELEASING" -> ShowStatus.Ongoing
            "FINISHED" -> ShowStatus.Completed
            else -> null
        }

        val itemUrl = "$SITE_URL/watch/$anilistId"

        if (tvType == TvType.AnimeMovie) {
            val dataJson = mapper.writeValueAsString(mapOf("anilistId" to anilistId, "ep" to 1))
            return newMovieLoadResponse(title, itemUrl, tvType, dataJson) {
                this.posterUrl = poster
                this.backgroundPosterUrl = banner
                this.plot = cleanPlot
                this.tags = genres
                this.year = yearVal
                this.duration = durationVal
            }
        }

        val totalFromAnilist = media.optInt("episodes") ?: 0
        val nextAiringEp = media.get("nextAiringEpisode")?.optInt("episode") ?: 0
        val cachedEps = fetchCachedEpisodeNumbers(anilistId)

        val episodeNumbers = when {
            statusStr == "FINISHED" && totalFromAnilist > 0 -> {
                val maxEp = maxOf(totalFromAnilist, cachedEps.maxOrNull() ?: 0)
                (1..maxEp).toList()
            }
            cachedEps.isNotEmpty() -> {
                val maxEp = maxOf(
                    cachedEps.maxOrNull() ?: 0,
                    if (nextAiringEp > 1) nextAiringEp - 1 else 0
                )
                (1..maxEp).toList()
            }
            nextAiringEp > 1 -> (1 until nextAiringEp).toList()
            totalFromAnilist > 0 -> (1..totalFromAnilist).toList()
            else -> listOf(1)
        }

        val episodes = episodeNumbers.map { epNum ->
            val epData = mapper.writeValueAsString(mapOf("anilistId" to anilistId, "ep" to epNum))
            newEpisode(epData) {
                this.name = "الحلقة $epNum"
                this.episode = epNum
            }
        }

        return newAnimeLoadResponse(title, itemUrl, tvType) {
            this.posterUrl = poster
            this.backgroundPosterUrl = banner
            this.plot = cleanPlot
            this.tags = genres
            this.year = yearVal
            this.duration = durationVal
            this.showStatus = showStatusVal
            this.episodes = mutableMapOf(DubStatus.Subbed to episodes)
        }
    }

    private fun subtitleLabel(rawLang: String): String {
        return when {
            rawLang.contains("arab", ignoreCase = true) || rawLang.equals("ar", ignoreCase = true) -> "العربية"
            rawLang.contains("english", ignoreCase = true) || rawLang.equals("en", ignoreCase = true) -> "English"
            rawLang.contains("french", ignoreCase = true) || rawLang.equals("fr", ignoreCase = true) -> "Français"
            rawLang.contains("spanish", ignoreCase = true) || rawLang.equals("es", ignoreCase = true) -> "Español"
            rawLang.isNotBlank() -> rawLang
            else -> "Subtitle"
        }
    }

    private suspend fun emitMiruroResponse(
        dataNode: JsonNode,
        serverPrefix: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emittedSubs: MutableSet<String>
    ): Boolean {
        val headersMap = mutableMapOf<String, String>("User-Agent" to BROWSER_UA)
        val hdrNode = dataNode.get("headers")
        if (hdrNode != null && hdrNode.isObject) {
            val fields = hdrNode.fields()
            while (fields.hasNext()) {
                val (k, v) = fields.next()
                if (!v.isNull) headersMap[k] = v.asText()
            }
        }
        val ref = headersMap.entries
            .firstOrNull { it.key.equals("referer", ignoreCase = true) }?.value
            ?: "$SITE_URL/"

        val subsNode = dataNode.get("subtitles")
        if (subsNode != null && subsNode.isArray) {
            // Emit Arabic subtitles first so players auto-select Arabic when available.
            val orderedSubs = subsNode.toList().sortedBy { sub ->
                val l = sub.optText("lang") ?: ""
                if (l.contains("arab", ignoreCase = true) || l.equals("ar", ignoreCase = true)) 0 else 1
            }
            for (sub in orderedSubs) {
                val subUrl = sub.optText("url") ?: continue
                if (!subUrl.startsWith("http://") && !subUrl.startsWith("https://")) continue
                val safeSub = encodeUnsafeUrlChars(subUrl)
                if (emittedSubs.add(safeSub)) {
                    val label = subtitleLabel(sub.optText("lang") ?: "")
                    subtitleCallback(newSubtitleFile(label, safeSub))
                }
            }
        }

        val sourcesNode = dataNode.get("sources") ?: return false
        if (!sourcesNode.isArray || sourcesNode.isEmpty) return false

        var found = false
        for (src in sourcesNode) {
            val rawUrl = src.optText("url") ?: continue
            if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) continue
            val safeUrl = encodeUnsafeUrlChars(rawUrl)
            val isM3u8 = src.get("isM3U8")?.asBoolean(false) == true ||
                safeUrl.substringBefore('?').lowercase().endsWith(".m3u8")
            val isDash = safeUrl.substringBefore('?').lowercase().endsWith(".mpd")
            val linkType = when {
                isM3u8 -> ExtractorLinkType.M3U8
                isDash -> ExtractorLinkType.DASH
                else -> ExtractorLinkType.VIDEO
            }
            val qualityStr = src.optText("quality") ?: "1080p"
            val label = "$serverPrefix ($qualityStr)"
            callback(
                newExtractorLink(name, label, safeUrl, linkType) {
                    this.referer = ref
                    this.quality = getQualityFromName(qualityStr)
                    this.headers = headersMap
                }
            )
            found = true
        }
        return found
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = runCatching { mapper.readTree(data.trim()) }.getOrNull()
            ?: throw IllegalStateException("KawaiiAnime: invalid episode payload")
        val anilistId = payload.optInt("anilistId") ?: return false
        val ep = payload.optInt("ep") ?: 1

        val emittedSubs = linkedSetOf<String>()
        var found = false

        // 1. Primary source: /api/miruro (direct 1080p MP4 + Arabic/English VTT subtitles)
        try {
            val resp = app.get(
                "$SITE_URL/api/miruro?anilistId=$anilistId&ep=$ep&category=sub",
                headers = siteHeaders(),
                timeout = 45
            )
            if (resp.code in 200..299) {
                val dataNode = runCatching { mapper.readTree(resp.text)?.get("data") }.getOrNull()
                if (dataNode != null && !dataNode.isNull) {
                    found = emitMiruroResponse(dataNode, "KawaiiAnime", subtitleCallback, callback, emittedSubs) || found
                }
            }
        } catch (_: Exception) {
            // Fall through to video-cache fallback
        }

        // 2. Fallback: /api/video-cache?episodeId={anilistId}-ep{ep}
        if (!found) {
            try {
                val epId = "$anilistId-ep$ep"
                val resp = app.get(
                    "$SITE_URL/api/video-cache?episodeId=$epId",
                    headers = siteHeaders()
                )
                if (resp.code in 200..299) {
                    val root = runCatching { mapper.readTree(resp.text) }.getOrNull()
                    if (root?.get("cached")?.asBoolean(false) == true) {
                        val videoUrl = root.optText("url")
                        if (!videoUrl.isNullOrBlank()) {
                            val subs = root.get("subtitles")
                            if (subs != null && subs.isArray) {
                                for (sub in subs) {
                                    val subUrl = sub.optText("url") ?: continue
                                    val safeSub = encodeUnsafeUrlChars(subUrl)
                                    if (emittedSubs.add(safeSub)) {
                                        subtitleCallback(newSubtitleFile(subtitleLabel(sub.optText("lang") ?: "Arabic"), safeSub))
                                    }
                                }
                            }
                            val safeUrl = encodeUnsafeUrlChars(videoUrl)
                            val isM3u8 = safeUrl.substringBefore('?').lowercase().endsWith(".m3u8")
                            callback(
                                newExtractorLink(
                                    name,
                                    "KawaiiAnime Cache",
                                    safeUrl,
                                    if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                                ) {
                                    this.referer = "$SITE_URL/"
                                    this.quality = getQualityFromName("1080p")
                                    this.headers = mapOf("User-Agent" to BROWSER_UA)
                                }
                            )
                            found = true
                        }
                    }
                }
            } catch (_: Exception) {
                // Handled below
            }
        }

        if (!found) {
            throw IllegalStateException("KawaiiAnime: no playable links returned for anilistId=$anilistId ep=$ep")
        }
        return true
    }
}