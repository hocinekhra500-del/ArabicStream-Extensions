package com.arabicstream

import android.util.Base64
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPage
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private const val SITE_URL = "https://bladii-sport.live"
private const val SCHEDULE_HOST = "https://wf.bladii-sport.live"
private const val PLAYER_ORIGIN =
    "https://xn--ngbc3a9dog.xn------qzeahbfhme8cd9ira8hqcahh2d4be.online"
private const val BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

class BladiiSport : MainAPI() {
    override var mainUrl = SITE_URL
    override var name = "BladiiSport"
    override val supportedTypes = setOf(TvType.Live)
    override var lang = "ar"
    override val hasMainPage = true

    override val mainPage = listOf(
        mainPage("live_today", "مباريات البث المباشر (اليوم)"),
        mainPage("today", "جدول مباريات اليوم"),
        mainPage("tomorrow", "مباريات الغد"),
        mainPage("yesterday", "مباريات الأمس"),
    )

    private val mapper = ObjectMapper()

    private fun baghdadDateString(dayOffset: Int = 0): String {
        val millis = System.currentTimeMillis() + dayOffset * 86_400_000L
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("Asia/Baghdad")
        return fmt.format(Date(millis))
    }

    private fun JsonNode.optText(key: String): String? =
        get(key)?.takeUnless { it.isNull }?.asText()?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonNode.optBool(key: String): Boolean =
        get(key)?.takeUnless { it.isNull }?.asBoolean(false) ?: false

    private fun JsonNode.optInt(key: String): Int =
        get(key)?.takeUnless { it.isNull }?.asInt(0) ?: 0

    private suspend fun fetchScheduleMatches(dateStr: String): List<JsonNode> {
        val urls = listOf(
            "$SCHEDULE_HOST/schedule/$dateStr.json",
            "$SITE_URL/schedule/$dateStr.json",
        )
        for (url in urls) {
            try {
                val resp = app.get(
                    url,
                    headers = mapOf(
                        "User-Agent" to BROWSER_UA,
                        "Referer" to "$SITE_URL/",
                        "Accept" to "application/json",
                    )
                )
                if (resp.code !in 200..299) continue
                val root = runCatching { mapper.readTree(resp.text) }.getOrNull() ?: continue
                val matchesNode = root.get("matches")
                if (matchesNode != null && matchesNode.isArray) {
                    return matchesNode.toList()
                        .filter { !it.optBool("hidden") }
                        .sortedWith(
                            compareByDescending<JsonNode> { it.optBool("watch_enabled") }
                                .thenBy { it.optInt("sort_order") }
                        )
                }
            } catch (_: Exception) {
                continue
            }
        }
        return emptyList()
    }

    private fun matchToSearchResponse(match: JsonNode): SearchResponse? {
        val home = match.optText("home_team") ?: return null
        val away = match.optText("away_team") ?: return null
        val matchDate = match.optText("match_date") ?: baghdadDateString(0)
        val sourceId = match.optText("source_id") ?: match.optText("id") ?: return null
        val watchId = match.optText("watch_id")
        val status = match.optText("status") ?: ""
        val time = match.optText("match_time") ?: ""
        val comp = match.optText("competition") ?: ""

        val prefix = when {
            status.contains("مباشر") -> "🔴 "
            match.optBool("watch_enabled") && !watchId.isNullOrBlank() -> "📺 "
            else -> ""
        }
        val title = buildString {
            append(prefix).append(home).append(" × ").append(away)
            if (time.isNotBlank()) append(" (").append(time).append(")")
        }

        val itemUrl = buildString {
            append(SITE_URL).append("/match/")
            append(URLEncoder.encode(matchDate, "UTF-8")).append("/")
            append(URLEncoder.encode(sourceId, "UTF-8"))
            if (!watchId.isNullOrBlank()) {
                append("?watchId=").append(URLEncoder.encode(watchId, "UTF-8"))
            }
        }

        val poster = match.optText("home_logo") ?: match.optText("away_logo")
        return newLiveSearchResponse(title, itemUrl, TvType.Live) {
            this.posterUrl = poster
            this.otherName = comp.takeIf { it.isNotBlank() }
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        if (page > 1) return newHomePageResponse(request.name, emptyList(), hasNext = false)

        val dayOffset = when (request.data) {
            "tomorrow" -> 1
            "yesterday" -> -1
            else -> 0
        }
        val matches = fetchScheduleMatches(baghdadDateString(dayOffset))
        val filtered = if (request.data == "live_today") {
            matches.filter { it.optBool("watch_enabled") && !it.optText("watch_id").isNullOrBlank() }
        } else {
            matches
        }
        val results = filtered.mapNotNull { matchToSearchResponse(it) }
        return newHomePageResponse(request.name, results, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        return search(query, 1)?.items
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        if (page > 1) return newSearchResponseList(emptyList(), false)
        val q = query.trim().lowercase()
        if (q.isBlank()) return newSearchResponseList(emptyList(), false)

        val allMatches = (fetchScheduleMatches(baghdadDateString(0)) +
            fetchScheduleMatches(baghdadDateString(1)))
            .distinctBy { it.optText("id") ?: "${it.optText("home_team")}_${it.optText("away_team")}" }

        val matched = allMatches.filter { m ->
            val hay = listOfNotNull(
                m.optText("home_team"),
                m.optText("away_team"),
                m.optText("competition"),
                m.optText("channel"),
            ).joinToString(" ").lowercase()
            q in hay
        }.mapNotNull { matchToSearchResponse(it) }

        return newSearchResponseList(matched, hasNext = false)
    }

    override suspend fun load(url: String): LoadResponse? {
        val cleanPath = url.substringBefore('?').substringBefore('#')
        val afterMatch = cleanPath.substringAfter("/match/", "").trim('/')
        val parts = afterMatch.split('/')
        val dateStr = parts.getOrNull(0)?.takeIf { it.matches(Regex("""\d{4}-\d{2}-\d{2}""")) }
            ?: baghdadDateString(0)
        val sourceId = parts.getOrNull(1).orEmpty()
        val queryWatchId = Regex("""[?&]watchId=([^&]+)""").find(url)?.groupValues?.getOrNull(1)

        val matches = fetchScheduleMatches(dateStr)
        val match = matches.firstOrNull {
            (sourceId.isNotBlank() && (it.optText("source_id") == sourceId || it.optText("id") == sourceId)) ||
                (!queryWatchId.isNullOrBlank() && it.optText("watch_id") == queryWatchId)
        }

        val home = match?.optText("home_team") ?: "بث مباشر"
        val away = match?.optText("away_team") ?: ""
        val title = if (away.isNotBlank()) "$home × $away" else home
        val watchId = match?.optText("watch_id") ?: queryWatchId ?: ""
        val comp = match?.optText("competition")
        val channel = match?.optText("channel")
        val status = match?.optText("status")
        val time = match?.optText("match_time")

        val plotBuilder = StringBuilder()
        if (!comp.isNullOrBlank()) plotBuilder.append("البطولة: ").append(comp).append('\n')
        if (!time.isNullOrBlank()) plotBuilder.append("الموعد: ").append(time).append('\n')
        if (!status.isNullOrBlank()) plotBuilder.append("الحالة: ").append(status).append('\n')
        if (!channel.isNullOrBlank()) plotBuilder.append("القناة: ").append(channel).append('\n')
        val infoNode = match?.get("details")?.get("info")
        if (infoNode != null && infoNode.isArray) {
            for (pair in infoNode) {
                if (pair.isArray && pair.size() >= 2) {
                    val k = pair[0].asText("").trim()
                    val v = pair[1].asText("").trim()
                    if (k.isNotBlank() && v.isNotBlank() && k != "القناة") {
                        plotBuilder.append(k).append(": ").append(v).append('\n')
                    }
                }
            }
        }

        val dataJson = mapper.writeValueAsString(
            mapOf(
                "watchId" to watchId,
                "title" to title,
                "channel" to (channel ?: ""),
                "status" to (status ?: ""),
            )
        )

        return newMovieLoadResponse(title, url, TvType.Live, dataJson) {
            this.posterUrl = match?.optText("home_logo") ?: match?.optText("away_logo")
            this.backgroundPosterUrl = match?.optText("away_logo") ?: match?.optText("home_logo")
            this.plot = plotBuilder.toString().trim().takeIf { it.isNotEmpty() }
            this.tags = listOfNotNull(comp, channel).distinct()
        }
    }

    private fun decodeSrc(encoded: String?): String? {
        if (encoded.isNullOrBlank()) return null
        return try {
            val reversed = encoded.trim().reversed()
            val decodedBytes = Base64.decode(reversed, Base64.DEFAULT)
            val rawUrl = String(decodedBytes, Charsets.UTF_8).trim()
            if (!rawUrl.startsWith("http://", true) && !rawUrl.startsWith("https://", true)) {
                null
            } else {
                rawUrl.replace(Regex("^https://live\\.bladisport\\.xyz(?=/)", RegexOption.IGNORE_CASE), "https://smarter.orderbladi.com")
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchWatchData(watchId: String): JsonNode? {
        val urls = listOf(
            "$SCHEDULE_HOST/w/$watchId.js",
            "$SITE_URL/w/$watchId.js",
            "$SITE_URL/api/public/match-watch?match=$watchId",
        )
        for (url in urls) {
            try {
                val resp = app.get(
                    url,
                    headers = mapOf(
                        "User-Agent" to BROWSER_UA,
                        "Referer" to "$PLAYER_ORIGIN/",
                        "Accept" to "application/json",
                    )
                )
                if (resp.code !in 200..299) continue
                val node = runCatching { mapper.readTree(resp.text) }.getOrNull()
                if (node != null && node.isObject) return node
            } catch (_: Exception) {
                continue
            }
        }
        return null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = runCatching { mapper.readTree(data.trim()) }.getOrNull()
            ?: throw IllegalStateException("BladiiSport: invalid match payload")
        val watchId = payload.optText("watchId")
            ?: throw IllegalStateException("البث المباشر غير مفعل لهذه المباراة حالياً.")

        val watchData = fetchWatchData(watchId)
            ?: throw IllegalStateException("تعذر الاتصال بخادم البث للمباراة.")

        val state = watchData.optText("state")?.lowercase() ?: ""
        when (state) {
            "missing" -> throw IllegalStateException("رابط المباراة غير متوفر حالياً.")
            "ended" -> throw IllegalStateException("انتهت المباراة.")
            "stopped" -> throw IllegalStateException("البث متوقف حالياً.")
        }

        val channelName = watchData.optText("channel") ?: payload.optText("channel") ?: "BladiiSport Live"
        val serversNode = watchData.get("servers")?.takeIf { it.isArray && !it.isEmpty }

        var found = false
        suspend fun emitStream(rawUrl: String, streamType: String?, serverLabel: String?, hasClearKey: Boolean) {
            val typeLower = streamType?.lowercase().orEmpty()
            val pathLower = rawUrl.substringBefore('?').lowercase()
            val linkType = when {
                typeLower == "hls" || pathLower.endsWith(".m3u8") -> ExtractorLinkType.M3U8
                typeLower == "dash" || pathLower.endsWith(".mpd") -> ExtractorLinkType.DASH
                else -> ExtractorLinkType.DASH
            }
            val label = buildString {
                append(serverLabel?.takeIf { it.isNotBlank() } ?: channelName)
                if (hasClearKey) append(" (ClearKey)")
            }
            val isShahidEdge = Regex("""^https://shahid-sports-[1-3]-enc\.edgenextcdn\.net/""", RegexOption.IGNORE_CASE)
                .containsMatchIn(rawUrl)

            callback(
                newExtractorLink(name, label, rawUrl, linkType) {
                    this.referer = if (isShahidEdge) "" else "$PLAYER_ORIGIN/"
                    this.quality = Qualities.P1080.value
                    this.headers = mapOf("User-Agent" to BROWSER_UA)
                }
            )
            found = true
        }

        if (serversNode != null) {
            for (srv in serversNode) {
                val decoded = decodeSrc(srv.optText("src")) ?: continue
                val hasCk = srv.get("clearKeys")?.let { !it.isNull && it.isObject && !it.isEmpty } ?: false
                emitStream(decoded, srv.optText("type"), srv.optText("label"), hasCk)
            }
        }

        if (!found) {
            val decoded = decodeSrc(watchData.optText("src"))
            if (decoded != null) {
                val hasCk = watchData.get("clearKeys")?.let { !it.isNull && it.isObject && !it.isEmpty } ?: false
                emitStream(decoded, watchData.optText("type"), channelName, hasCk)
            }
        }

        if (!found) {
            if (state == "scheduled") {
                val opensAt = watchData.optText("opensAt") ?: ""
                throw IllegalStateException("البث لم يبدأ بعد (موعد الفتح: $opensAt)")
            }
            throw IllegalStateException("المشاهدة غير متوفرة حالياً (state=$state)")
        }
        return true
    }
}