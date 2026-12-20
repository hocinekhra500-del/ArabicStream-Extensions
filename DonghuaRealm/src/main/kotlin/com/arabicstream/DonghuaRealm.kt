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
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.parser.Parser
import java.net.URLEncoder

private const val SITE_URL = "https://donghua-ar.me"
private const val TRPC_BASE = "$SITE_URL/api/trpc"
private const val BUNNY_LIBRARY_ID = "608792"
private const val BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

private data class VideoCandidate(
    val label: String,
    val url: String,
    val qualityHint: String? = null,
)

class DonghuaRealm : MainAPI() {
    override var mainUrl = SITE_URL
    override var name = "DonghuaRealm"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)
    override var lang = "ar"
    override val hasMainPage = true

    override val mainPage = listOf(
        mainPage("latest", "أحدث المسلسلات"),
        mainPage("featured", "المميزة"),
        mainPage("popular", "الأكثر مشاهدة"),
        mainPage("movies", "الأفلام"),
        mainPage("all_series", "جميع المسلسلات"),
    )

    private val mapper = ObjectMapper()

    private fun trpcHeaders(): Map<String, String> = mapOf(
        "x-trpc-source" to "client",
        "accept" to "application/json",
        "origin" to SITE_URL,
        "referer" to "$SITE_URL/",
        "user-agent" to BROWSER_UA,
    )

    private suspend fun callTrpc(procedure: String, input: Map<String, Any?>? = null): JsonNode? {
        val url = if (input != null) {
            val payload = mapper.writeValueAsString(mapOf("json" to input))
            val encoded = URLEncoder.encode(payload, "UTF-8")
            "$TRPC_BASE/$procedure?input=$encoded"
        } else {
            val encoded = URLEncoder.encode("""{"json":{}}""", "UTF-8")
            "$TRPC_BASE/$procedure?input=$encoded"
        }

        val response = app.get(url, headers = trpcHeaders())
        if (response.code !in 200..299) {
            throw IllegalStateException("DonghuaRealm tRPC $procedure returned HTTP ${response.code}")
        }
        val root = runCatching { mapper.readTree(response.text) }.getOrNull()
            ?: throw IllegalStateException("DonghuaRealm tRPC $procedure returned invalid JSON")

        val errorNode = root.get("error")
        if (errorNode != null && !errorNode.isNull) {
            val message = errorNode.get("json")?.get("message")?.asText()
                ?: errorNode.get("message")?.asText()
                ?: errorNode.toString().take(240)
            throw IllegalStateException("DonghuaRealm tRPC $procedure error: $message")
        }
        return root.get("result")?.get("data")?.get("json")
    }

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

    private fun parseQualityInt(hint: String?): Int {
        if (hint.isNullOrBlank()) return getQualityFromName(null)
        val normalized = when {
            hint.contains("4k", ignoreCase = true) || hint.contains("2160") -> "2160p"
            hint.contains("2k", ignoreCase = true) || hint.contains("1440") -> "1440p"
            hint.contains("1080") -> "1080p"
            hint.contains("720") -> "720p"
            hint.contains("480") -> "480p"
            hint.contains("360") -> "360p"
            hint.contains("240") -> "240p"
            hint.contains("144") -> "144p"
            else -> hint
        }
        return getQualityFromName(normalized)
    }

    private fun nodeToSearchResponse(node: JsonNode, forceMovie: Boolean = false): SearchResponse? {
        val slug = node.optText("slug") ?: return null
        val title = node.optText("title") ?: node.optText("titleEn") ?: return null
        val isMovie = forceMovie || node.optText("type").equals("movie", ignoreCase = true)
        val poster = node.optText("image")?.let { encodeUnsafeUrlChars(it) }
        val yearVal = node.optInt("year")
        val other = node.optText("titleEn")

        return if (isMovie) {
            newMovieSearchResponse(title, "$SITE_URL/movies/$slug", TvType.AnimeMovie) {
                this.posterUrl = poster
                this.year = yearVal
            }
        } else {
            newAnimeSearchResponse(title, "$SITE_URL/series/$slug", TvType.Anime) {
                this.posterUrl = poster
                this.year = yearVal
            }
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        if (page > 1) {
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }

        val (procedure, input, isMovieList) = when (request.data) {
            "featured" -> Triple("series.featured", mapOf<String, Any?>("limit" to 20), false)
            "popular" -> Triple("series.popular", mapOf<String, Any?>("limit" to 20), false)
            "movies" -> Triple("movies.latest", mapOf<String, Any?>("limit" to 30), true)
            "all_series" -> Triple("series.list", mapOf<String, Any?>("limit" to 200), false)
            else -> Triple("series.latest", mapOf<String, Any?>("limit" to 24), false)
        }

        val data = callTrpc(procedure, input)
        val results = if (data != null && data.isArray) {
            data.mapNotNull { nodeToSearchResponse(it, forceMovie = isMovieList) }
        } else {
            emptyList()
        }
        return newHomePageResponse(request.name, results, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        return search(query, 1)?.items
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        if (page > 1) return newSearchResponseList(emptyList(), false)
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return newSearchResponseList(emptyList(), false)

        val data = callTrpc("globalSearch.search", mapOf("query" to cleanQuery, "limit" to 50))
        val results = if (data != null && data.isArray) {
            data.mapNotNull { nodeToSearchResponse(it) }
        } else {
            emptyList()
        }
        return newSearchResponseList(results, hasNext = false)
    }

    private fun extractGenres(node: JsonNode): List<String> {
        val genresNode = node.get("genres") ?: return emptyList()
        if (!genresNode.isArray) return emptyList()
        return genresNode.mapNotNull { g ->
            when {
                g.isTextual -> g.asText().trim().takeIf { it.isNotEmpty() }
                g.isObject -> g.optText("name") ?: g.optText("nameEn")
                else -> null
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val cleanUrl = url.trim().substringBefore('?').substringBefore('#')
        val isMovie = "/movies/" in cleanUrl
        val slug = when {
            isMovie -> cleanUrl.substringAfter("/movies/", "")
            "/series/" in cleanUrl -> cleanUrl.substringAfter("/series/", "")
            else -> ""
        }.trim('/').substringBefore('/')
        if (slug.isBlank()) return null

        if (isMovie) {
            val movie = callTrpc("movies.getBySlug", mapOf("slug" to slug)) ?: return null
            if (!movie.isObject || movie.isEmpty) return null
            val title = movie.optText("title") ?: movie.optText("titleEn") ?: slug
            val dataJson = mapper.writeValueAsString(mapOf("type" to "movie", "slug" to slug))
            return newMovieLoadResponse(title, "$SITE_URL/movies/$slug", TvType.AnimeMovie, dataJson) {
                this.posterUrl = movie.optText("image")?.let { encodeUnsafeUrlChars(it) }
                this.backgroundPosterUrl = movie.optText("bannerImage")?.let { encodeUnsafeUrlChars(it) }
                this.plot = movie.optText("description")
                this.year = movie.optInt("year")
                this.duration = movie.optInt("duration")
                this.tags = extractGenres(movie)
            }
        }

        val series = callTrpc("series.getBySlug", mapOf("slug" to slug)) ?: return null
        if (!series.isObject || series.isEmpty) return null
        val seriesId = series.optInt("id") ?: return null
        val title = series.optText("title") ?: series.optText("titleEn") ?: slug

        val episodeArray = callTrpc("episodes.listBySeries", mapOf("seriesId" to seriesId))
        val sortedNodes = if (episodeArray != null && episodeArray.isArray) {
            episodeArray.toList().sortedBy { it.optInt("sortOrder") ?: Int.MAX_VALUE }
        } else {
            emptyList()
        }

        val episodes = sortedNodes.mapIndexedNotNull { idx, epNode ->
            val episodeNumber = epNode.optText("episodeNumber") ?: return@mapIndexedNotNull null
            val episodeId = epNode.optInt("id")
            val epTitle = epNode.optText("title")
            val sortOrder = epNode.optInt("sortOrder") ?: (idx + 1)
            val displayName = buildString {
                if (episodeNumber.matches(Regex("""^\d+$"""))) {
                    append("الحلقة ").append(episodeNumber)
                } else {
                    append(episodeNumber)
                }
                if (!epTitle.isNullOrBlank()) {
                    append(" - ").append(epTitle)
                }
            }
            val dataJson = mapper.writeValueAsString(
                mapOf(
                    "type" to "episode",
                    "seriesId" to seriesId,
                    "episodeNumber" to episodeNumber,
                    "episodeId" to episodeId,
                )
            )
            newEpisode(dataJson) {
                this.name = displayName
                this.episode = sortOrder
                this.posterUrl = epNode.optText("thumbnail")?.let { encodeUnsafeUrlChars(it) }
            }
        }

        val status = when (series.optText("status")?.lowercase()) {
            "completed" -> ShowStatus.Completed
            "ongoing" -> ShowStatus.Ongoing
            else -> null
        }

        return newAnimeLoadResponse(title, "$SITE_URL/series/$slug", TvType.Anime) {
            this.posterUrl = series.optText("image")?.let { encodeUnsafeUrlChars(it) }
            this.backgroundPosterUrl = series.optText("bannerImage")?.let { encodeUnsafeUrlChars(it) }
            this.plot = series.optText("description")
            this.year = series.optInt("year")
            this.tags = extractGenres(series)
            this.showStatus = status
            this.episodes = mutableMapOf(DubStatus.Subbed to episodes)
        }
    }

    private fun collectCandidates(node: JsonNode): List<VideoCandidate> {
        val softQ = node.optText("softsubQuality")
        val hardQ = node.optText("hardsubQuality")
        val list = mutableListOf<VideoCandidate>()

        fun add(field: String, label: String, quality: String?) {
            val value = node.optText(field) ?: return
            if (value.equals("available", ignoreCase = true)) return
            list += VideoCandidate(label, value, quality)
        }

        add("videoUrl", "سيرفر 1 (ترجمة منفصلة)", softQ)
        add("videoUrl2", "سيرفر 2 (ترجمة مدمجة)", hardQ)
        add("videoUrl3", "سيرفر 3", hardQ ?: softQ)

        val bunnyId = node.optText("bunnyVideoId")
        if (!bunnyId.isNullOrBlank()) {
            val bunnyUrl = if (bunnyId.startsWith("http://") || bunnyId.startsWith("https://")) {
                bunnyId
            } else {
                "https://iframe.mediadelivery.net/embed/$BUNNY_LIBRARY_ID/$bunnyId"
            }
            list += VideoCandidate("Bunny Stream", bunnyUrl, softQ ?: hardQ)
        }

        add("filemoonUrl", "Byse / Filemoon", hardQ ?: softQ)
        add("earnvidsUrl", "Earnvids", hardQ ?: softQ)
        add("vipServerUrl", "VIP سيرفر", softQ ?: hardQ)

        // Prefer lighter progressive resolutions ahead of heavy 4K downloads.
        add("downloadUrl1080p", "تحميل 1080p", "1080p")
        add("downloadUrl720p", "تحميل 720p", "720p")
        add("downloadUrl480p", "تحميل 480p", "480p")
        add("earnvidsDownload1080p", "Earnvids 1080p", "1080p")
        add("earnvidsDownload720p", "Earnvids 720p", "720p")
        add("earnvidsDownload480p", "Earnvids 480p", "480p")
        add("downloadUrl4k", "تحميل 4K", "2160p")
        add("earnvidsDownload4k", "Earnvids 4K", "2160p")

        return list.distinctBy { it.url }
    }

    private suspend fun loadSubtitles(episodeId: Int, subtitleCallback: (SubtitleFile) -> Unit) {
        val subsNode = try {
            callTrpc("subtitles.listByEpisode", mapOf("episodeId" to episodeId))
        } catch (_: Exception) {
            null
        } ?: return
        if (!subsNode.isArray) return

        for (sub in subsNode) {
            val subUrl = sub.optText("url")
                ?: sub.optText("fileUrl")
                ?: sub.optText("subtitleUrl")
                ?: continue
            if (!subUrl.startsWith("http://") && !subUrl.startsWith("https://")) continue
            val label = sub.optText("label")
                ?: sub.optText("language")
                ?: sub.optText("lang")
                ?: "العربية"
            subtitleCallback(newSubtitleFile(label, encodeUnsafeUrlChars(subUrl)))
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = runCatching { mapper.readTree(data.trim()) }.getOrNull()
            ?: throw IllegalStateException("DonghuaRealm: invalid episode data payload")

        val type = payload.optText("type") ?: "episode"
        val itemNode = if (type == "movie") {
            val slug = payload.optText("slug") ?: return false
            callTrpc("movies.getBySlug", mapOf("slug" to slug))
        } else {
            val seriesId = payload.optInt("seriesId") ?: return false
            val episodeNumber = payload.optText("episodeNumber") ?: return false
            val epId = payload.optInt("episodeId")
            if (epId != null && epId > 0) {
                loadSubtitles(epId, subtitleCallback)
            }
            callTrpc(
                "episodes.getByNumber",
                mapOf("seriesId" to seriesId, "episodeNumber" to episodeNumber)
            )
        } ?: return false

        val candidates = collectCandidates(itemNode)
        if (candidates.isEmpty()) {
            throw IllegalStateException("DonghuaRealm: no video sources found for this item")
        }

        var found = false
        for (candidate in candidates) {
            val rawUrl = candidate.url.trim()
            if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) continue

            val ok = try {
                resolveCandidate(rawUrl, candidate.label, candidate.qualityHint, subtitleCallback, callback)
            } catch (_: Exception) {
                false
            }
            found = found || ok
        }

        if (!found) {
            val preview = candidates.joinToString(" | ") { "${it.label}: ${it.url.take(120)}" }
            throw IllegalStateException("DonghuaRealm: found ${candidates.size} source(s), but none produced a playable link. Sources: $preview")
        }
        return true
    }

    private suspend fun probeContentLength(url: String, headers: Map<String, String>): Long? {
        return runCatching {
            val resp = app.head(url, headers = headers)
            resp.headers["content-length"]?.toLongOrNull()
                ?: resp.headers["Content-Length"]?.toLongOrNull()
        }.getOrNull()
    }

    private fun formatFileSize(bytes: Long?): String? {
        if (bytes == null || bytes <= 0L) return null
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(java.util.Locale.US, "%.1f GB", mb / 1024.0)
        } else {
            String.format(java.util.Locale.US, "%.0f MB", mb)
        }
    }

    private fun normalizedQualityLabel(hint: String?): String? {
        if (hint.isNullOrBlank()) return null
        return when {
            hint.contains("4k", ignoreCase = true) || hint.contains("2160") -> "4K"
            hint.contains("2k", ignoreCase = true) || hint.contains("1440") -> "2K"
            hint.contains("1080") -> "1080p"
            hint.contains("720") -> "720p"
            hint.contains("480") -> "480p"
            hint.contains("360") -> "360p"
            else -> hint.trim()
        }
    }

    private suspend fun resolveCandidate(
        url: String,
        label: String,
        qualityHint: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val lower = url.lowercase()
        val pathLower = url.substringBefore('?').substringBefore('#').lowercase()

        // 1. GoFile direct links (HTTP 206 Partial Content, zero auth required)
        if ("gofile.io/download/direct/" in lower) {
            val safeUrl = encodeUnsafeUrlChars(url)
            val host = safeUrl.substringAfter("://").substringBefore('/').lowercase()
            val isColdNode = host.startsWith("cold")
            val isMkv = pathLower.endsWith(".mkv")
            val linkType = when {
                pathLower.endsWith(".m3u8") -> ExtractorLinkType.M3U8
                pathLower.endsWith(".mpd") -> ExtractorLinkType.DASH
                else -> ExtractorLinkType.VIDEO
            }
            val containerTag = when {
                pathLower.endsWith(".m3u8") -> "HLS"
                pathLower.endsWith(".mpd") -> "DASH"
                isMkv -> "MKV"
                else -> "MP4"
            }
            val reqHeaders = mapOf("User-Agent" to BROWSER_UA, "Referer" to "$SITE_URL/")
            val sizeBytes = probeContentLength(safeUrl, reqHeaders)
            val sizeLabel = formatFileSize(sizeBytes)
            val isHuge = sizeBytes != null && sizeBytes >= 900L * 1024L * 1024L
            val qHint = qualityFromUrl(url) ?: qualityHint
            val realQualityInt = parseQualityInt(qHint)
            val realQualityTag = normalizedQualityLabel(qHint)

            // Cold GoFile archive nodes (cold-*.gofile.io) throttle single TCP streams (~4-5 Mbps)
            // and large 1-2+ GB progressive MKV/4K uploads stall even on fast connections.
            // Lower their CloudStream auto-select quality priority while displaying the true resolution,
            // container, size, and server tier so users can still pick them manually.
            val effectiveQuality = when {
                isColdNode && (realQualityInt >= 2160 || isHuge || isMkv) -> parseQualityInt("480p")
                isColdNode -> parseQualityInt("720p")
                isHuge && (realQualityInt >= 2160 || isMkv) -> parseQualityInt("720p")
                isHuge -> parseQualityInt("1080p")
                else -> realQualityInt
            }

            val metaParts = buildList {
                add("GoFile $containerTag")
                if (realQualityTag != null) add(realQualityTag)
                if (sizeLabel != null) add(sizeLabel)
                when {
                    isColdNode -> add("خادم بارد - قد يقطع")
                    isHuge -> add("حجم كبير")
                    !isMkv -> add("سريع")
                }
            }

            callback(
                newExtractorLink(name, "$label (${metaParts.joinToString(" · ")})", safeUrl, linkType) {
                    this.referer = "$SITE_URL/"
                    this.quality = effectiveQuality
                    this.headers = mapOf("User-Agent" to BROWSER_UA)
                }
            )
            return true
        }

        // 2. Google Drive links via drive.usercontent.google.com (HTTP 206 verified)
        if ("drive.google.com" in lower || "drive.usercontent.google.com" in lower) {
            val fileId = extractGoogleDriveId(url)
            if (fileId != null) {
                val directUrl =
                    "https://drive.usercontent.google.com/download?id=$fileId&export=download&confirm=t"
                val sizeBytes = probeContentLength(directUrl, mapOf("User-Agent" to BROWSER_UA))
                val sizeLabel = formatFileSize(sizeBytes)
                val qTag = normalizedQualityLabel(qualityHint)
                val metaParts = buildList {
                    add("Google Drive")
                    if (qTag != null) add(qTag)
                    if (sizeLabel != null) add(sizeLabel)
                }
                callback(
                    newExtractorLink(name, "$label (${metaParts.joinToString(" · ")})", directUrl, ExtractorLinkType.VIDEO) {
                        this.quality = parseQualityInt(qualityHint)
                        this.headers = mapOf("User-Agent" to BROWSER_UA)
                    }
                )
                return true
            }
            return loadExtractor(url, "$SITE_URL/", subtitleCallback, callback)
        }

        // 3. Direct media files (e.g. ddl.rocks-team.net, workers.dev, raw MP4/MKV/M3U8/MPD)
        val isKnownHosterPage = listOf(
            "bysezoxexe.", "filemoon.", "earnvids.", "4meplayer.",
            "streamtape.", "myvidplay.", "dood.", "mixdrop.", "voe."
        ).any { it in lower }

        if (!isKnownHosterPage && (
                pathLower.endsWith(".m3u8") ||
                    pathLower.endsWith(".mpd") ||
                    pathLower.endsWith(".mp4") ||
                    pathLower.endsWith(".mkv") ||
                    pathLower.endsWith(".m4v")
                )
        ) {
            val safeUrl = encodeUnsafeUrlChars(url)
            val isMkv = pathLower.endsWith(".mkv")
            val linkType = when {
                pathLower.endsWith(".m3u8") -> ExtractorLinkType.M3U8
                pathLower.endsWith(".mpd") -> ExtractorLinkType.DASH
                else -> ExtractorLinkType.VIDEO
            }
            val qHint = qualityFromUrl(url) ?: qualityHint
            val sizeBytes = if (linkType == ExtractorLinkType.VIDEO) {
                probeContentLength(safeUrl, mapOf("User-Agent" to BROWSER_UA, "Referer" to "$SITE_URL/"))
            } else null
            val sizeLabel = formatFileSize(sizeBytes)
            val isHuge = sizeBytes != null && sizeBytes >= 900L * 1024L * 1024L
            val effectiveQuality = if (isHuge && isMkv) parseQualityInt("720p") else parseQualityInt(qHint)
            val suffixParts = buildList {
                when (linkType) {
                    ExtractorLinkType.M3U8 -> add("HLS")
                    ExtractorLinkType.DASH -> add("DASH")
                    else -> add(if (isMkv) "MKV" else "MP4")
                }
                normalizedQualityLabel(qHint)?.let { add(it) }
                if (sizeLabel != null) add(sizeLabel)
            }
            callback(
                newExtractorLink(name, "$label (${suffixParts.joinToString(" · ")})", safeUrl, linkType) {
                    this.referer = "$SITE_URL/"
                    this.quality = effectiveQuality
                    this.headers = mapOf("User-Agent" to BROWSER_UA)
                }
            )
            return true
        }

        // 4. OK.ru (HLS + MP4 + DASH)
        if ("ok.ru" in lower || "odnoklassniki.ru" in lower) {
            return extractOkRu(url, label, qualityHint, callback) ||
                loadExtractor(normalizeOkRuEmbed(url) ?: url, "$SITE_URL/", subtitleCallback, callback)
        }

        // 5. Bunny Stream embed
        if ("mediadelivery.net" in lower) {
            return extractDirectMediaFromHtml(url, label, qualityHint, "https://iframe.mediadelivery.net/", callback) ||
                loadExtractor(url, "$SITE_URL/", subtitleCallback, callback)
        }

        // 6. Delegate everything else (Byse/Filemoon, Earnvids, etc.) to CloudStream extractors
        return loadExtractor(url, "$SITE_URL/", subtitleCallback, callback) ||
            extractDirectMediaFromHtml(url, label, qualityHint, url, callback)
    }

    private fun extractGoogleDriveId(url: String): String? {
        return Regex("""/file/d/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.getOrNull(1)
            ?: Regex("""[?&]id=([A-Za-z0-9_-]+)""").find(url)?.groupValues?.getOrNull(1)
    }

    private fun qualityFromUrl(url: String): String? {
        return when {
            Regex("""(2160p|4K)""", RegexOption.IGNORE_CASE).containsMatchIn(url) -> "2160p"
            Regex("""(1440p|2K)""", RegexOption.IGNORE_CASE).containsMatchIn(url) -> "1440p"
            Regex("""1080p""", RegexOption.IGNORE_CASE).containsMatchIn(url) -> "1080p"
            Regex("""720p""", RegexOption.IGNORE_CASE).containsMatchIn(url) -> "720p"
            Regex("""480p""", RegexOption.IGNORE_CASE).containsMatchIn(url) -> "480p"
            Regex("""360p""", RegexOption.IGNORE_CASE).containsMatchIn(url) -> "360p"
            else -> null
        }
    }

    private fun normalizeOkRuEmbed(url: String): String? {
        val id = Regex("""/videoembed/(\d+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.getOrNull(1)
            ?: Regex("""/video/(\d+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.getOrNull(1)
            ?: Regex("""ok\.ru/.*?(\d{8,})""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.getOrNull(1)
            ?: return null
        return "https://ok.ru/videoembed/$id"
    }

    private suspend fun extractOkRu(
        inputUrl: String,
        label: String,
        episodeQuality: String?,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedUrl = normalizeOkRuEmbed(inputUrl) ?: return false
        val html = try {
            app.get(embedUrl, headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to "$SITE_URL/")).text
        } catch (_: Exception) {
            return false
        }

        val dataOptionsRaw = Regex("data-options=\"([^\"]+)\"")
            .find(html)?.groupValues?.getOrNull(1)
            ?: return false
        val decoded = Parser.unescapeEntities(dataOptionsRaw, false)
        val optionsNode = runCatching { mapper.readTree(decoded) }.getOrNull() ?: return false
        val metaRaw = optionsNode.get("flashvars")?.get("metadata") ?: return false
        val metaNode = if (metaRaw.isTextual) {
            runCatching { mapper.readTree(metaRaw.asText()) }.getOrNull() ?: return false
        } else metaRaw

        val added = linkedSetOf<String>()
        suspend fun emitOk(mediaUrl: String, type: ExtractorLinkType, qualityHint: String?, suffix: String) {
            val clean = mediaUrl.trim()
            if (clean.isBlank() || !added.add(clean)) return
            callback(
                newExtractorLink(name, "$label (OK.ru $suffix)", clean, type) {
                    this.referer = "https://ok.ru/"
                    this.quality = parseQualityInt(qualityHint ?: episodeQuality)
                    this.headers = mapOf(
                        "Origin" to "https://ok.ru",
                        "User-Agent" to BROWSER_UA,
                    )
                }
            )
        }

        // Prefer adaptive HLS over MP4/DASH for smoother ExoPlayer playback.
        metaNode.get("hlsManifestUrl")?.takeUnless { it.isNull }?.asText()?.let {
            emitOk(it, ExtractorLinkType.M3U8, episodeQuality ?: "1080p", "HLS Adaptive")
        }
        metaNode.get("ondemandHls")?.takeUnless { it.isNull }?.asText()?.let {
            emitOk(it, ExtractorLinkType.M3U8, episodeQuality ?: "1080p", "HLS Adaptive")
        }

        val qualityMap = mapOf(
            "mobile" to "144p",
            "lowest" to "240p",
            "low" to "360p",
            "sd" to "480p",
            "hd" to "720p",
            "full" to "1080p",
            "quad" to "1440p",
            "ultra" to "2160p",
        )
        val videoNodes = metaNode.get("videos")?.takeIf { it.isArray }
        if (videoNodes != null) {
            for (videoNode in videoNodes) {
                val videoUrl = videoNode.get("url")?.takeUnless { it.isNull }?.asText() ?: continue
                val qName = videoNode.get("name")?.takeUnless { it.isNull }?.asText()?.lowercase()
                val mapped = qualityMap[qName] ?: qName
                emitOk(videoUrl, ExtractorLinkType.VIDEO, mapped, "MP4 ${mapped ?: ""}".trim())
            }
        }

        metaNode.get("ondemandDash")?.takeUnless { it.isNull }?.asText()?.let {
            emitOk(it, ExtractorLinkType.DASH, episodeQuality, "DASH")
        }
        return added.isNotEmpty()
    }

    private suspend fun extractDirectMediaFromHtml(
        pageUrl: String,
        label: String,
        qualityHint: String?,
        linkReferer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = try {
            app.get(pageUrl, headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to "$SITE_URL/")).text
        } catch (_: Exception) {
            return false
        }
        val normalized = html.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
        val allMatches = Regex(
            """https?://[^\s"'<>\\]+?\.(?:m3u8|mpd|mp4|mkv)(?:\?[^\s"'<>\\]*)?""",
            RegexOption.IGNORE_CASE
        ).findAll(normalized).map { it.value.trimEnd(',', ';', ')', ']') }.distinct().toList()

        // For Bunny Stream (mediadelivery.net) and similar embeds, prefer the adaptive HLS master
        // playlist (playlist.m3u8) instead of emitting preview clips or single-quality files.
        val masterPlaylists = allMatches.filter {
            val p = it.substringBefore('?').lowercase()
            p.endsWith("/playlist.m3u8") || p.endsWith("/master.m3u8")
        }
        val matches = if (masterPlaylists.isNotEmpty()) masterPlaylists else allMatches

        for (mediaUrl in matches) {
            val safeUrl = encodeUnsafeUrlChars(mediaUrl)
            val path = safeUrl.substringBefore('?').lowercase()
            val type = when {
                path.endsWith(".m3u8") -> ExtractorLinkType.M3U8
                path.endsWith(".mpd") -> ExtractorLinkType.DASH
                else -> ExtractorLinkType.VIDEO
            }
            val suffix = when (type) {
                ExtractorLinkType.M3U8 -> if (masterPlaylists.isNotEmpty()) "HLS Adaptive" else "HLS"
                ExtractorLinkType.DASH -> "DASH"
                else -> if (path.endsWith(".mkv")) "MKV" else "MP4"
            }
            callback(
                newExtractorLink(name, "$label ($suffix)", safeUrl, type) {
                    this.referer = linkReferer
                    this.quality = parseQualityInt(qualityFromUrl(safeUrl) ?: qualityHint ?: "1080p")
                    this.headers = mapOf(
                        "User-Agent" to BROWSER_UA,
                        "Origin" to linkReferer.trimEnd('/'),
                    )
                }
            )
        }
        return matches.isNotEmpty()
    }
}