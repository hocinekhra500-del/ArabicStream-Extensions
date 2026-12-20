package com.arabicstream

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URLEncoder

private const val SUPABASE_URL = "https://bufmsnhskftbrjvagftv.supabase.co"
private const val PAGE_SIZE = 12
private const val BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

@JsonIgnoreProperties(ignoreUnknown = true)
private data class AnimeItem(
    val id: String? = null,
    val title: String? = null,
    @JsonProperty("title_en") val titleEn: String? = null,
    val description: String? = null,
    @JsonProperty("cover_image") val coverImage: String? = null,
    val genres: List<String>? = null,
    @JsonProperty("episodes_count") val episodesCount: Int? = null,
    val rating: Double? = null,
    val year: Int? = null,
    val slug: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class EpisodeItem(
    val id: String? = null,
    @JsonProperty("episode_number") val episodeNumber: Double? = null,
    @JsonProperty("episode_end") val episodeEnd: Double? = null,
    val title: String? = null,
    val quality: String? = null,
    @JsonProperty("content_type") val contentType: String? = null,
    @JsonProperty("video_sources") val videoSources: JsonNode? = null,
    @JsonProperty("download_sources") val downloadSources: JsonNode? = null,
)

private data class VideoSource(val label: String, val url: String)

private fun parseAnimeItems(json: String): List<AnimeItem> {
    val mapper = ObjectMapper()
    val root = try {
        mapper.readTree(json)
    } catch (e: Exception) {
        throw IllegalStateException("Supabase returned invalid JSON: ${e.message}; body=${json.take(300)}", e)
    } ?: throw IllegalStateException("Supabase returned an empty response")
    if (!root.isArray) {
        throw IllegalStateException("Expected an array from Supabase, got ${root.nodeType}; body=${json.take(500)}")
    }
    fun text(node: JsonNode, key: String): String? =
        node.get(key)?.takeUnless { it.isNull }?.asText()
    return root.mapIndexed { index, node ->
        try {
            AnimeItem(
                id = text(node, "id"),
                title = text(node, "title"),
                titleEn = text(node, "title_en"),
                description = text(node, "description"),
                coverImage = text(node, "cover_image"),
                genres = node.get("genres")?.takeIf { it.isArray }?.mapNotNull { it.takeUnless(JsonNode::isNull)?.asText() },
                episodesCount = node.get("episodes_count")?.takeUnless { it.isNull }?.asInt(),
                rating = node.get("rating")?.takeUnless { it.isNull }?.asDouble(),
                year = node.get("year")?.takeUnless { it.isNull }?.asInt(),
                slug = text(node, "slug"),
            )
        } catch (e: Exception) {
            throw IllegalStateException("Could not parse anime row #${index + 1}: ${e.message}; row=${node.toString().take(300)}", e)
        }
    }
}

private fun parseEpisodeItems(json: String): List<EpisodeItem> {
    val mapper = ObjectMapper()
    val root = try {
        mapper.readTree(json)
    } catch (e: Exception) {
        throw IllegalStateException("Invalid episodes JSON: ${e.message}; body=${json.take(300)}", e)
    } ?: throw IllegalStateException("Supabase returned an empty episodes response")
    if (!root.isArray) {
        throw IllegalStateException("Expected episodes array, got ${root.nodeType}; body=${json.take(500)}")
    }
    fun text(node: JsonNode, key: String): String? =
        node.get(key)?.takeUnless { it.isNull }?.asText()
    fun number(node: JsonNode, key: String): Double? =
        node.get(key)?.takeUnless { it.isNull }?.asDouble()
    return root.mapIndexed { index, node ->
        try {
            EpisodeItem(
                id = text(node, "id"),
                episodeNumber = number(node, "episode_number"),
                episodeEnd = number(node, "episode_end"),
                title = text(node, "title"),
                quality = text(node, "quality"),
                contentType = text(node, "content_type"),
                videoSources = node.get("video_sources"),
                downloadSources = node.get("download_sources"),
            )
        } catch (e: Exception) {
            throw IllegalStateException("Could not parse episode row #${index + 1}: ${e.message}; row=${node.toString().take(300)}", e)
        }
    }
}

class DonghuaArabic : MainAPI() {
    override var mainUrl = "https://www.donghuarabic.com/"
    override var name = "DonghuaArabic"
    override val supportedTypes = setOf(TvType.Anime)
    override var lang = "ar"
    override val hasMainPage = true

    override val mainPage = listOf(
        com.lagradost.cloudstream3.mainPage("featured", "أنميات مختارة"),
        com.lagradost.cloudstream3.mainPage("popular", "الأكثر شعبية"),
        com.lagradost.cloudstream3.mainPage("latest", "أحدث الإضافات"),
    )

    @Volatile
    private var cachedApiKey: String? = null

    private suspend fun apiHeaders(): Map<String, String> {
        val key = cachedApiKey ?: run {
            val html = try {
                app.get(mainUrl).text
            } catch (e: Exception) {
                throw IllegalStateException("Could not open DonghuaArabic website: ${e.message}")
            }

            // Supabase legacy anon keys are JWTs; newer public keys use sb_publishable_.
            // Search both the page itself (including inline scripts) and its JavaScript bundles.
            val keyPatterns = listOf(
                Regex("""eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}"""),
                Regex("""sb_publishable_[A-Za-z0-9_-]+""")
            )
            fun findPublicKey(text: String): String? =
                keyPatterns.firstNotNullOfOrNull { pattern -> pattern.find(text)?.value }

            var discoveredKey = findPublicKey(html)
            if (discoveredKey == null) {
                val scriptUrls = runCatching {
                    Jsoup.parse(html, mainUrl).select("script[src]").mapNotNull { element ->
                        val src = element.attr("src").trim()
                        if (src.isBlank()) null
                        else runCatching { java.net.URI(mainUrl).resolve(src).toString() }.getOrNull()
                    }.distinct()
                }.getOrDefault(emptyList())

                for (scriptUrl in scriptUrls) {
                    val script = try {
                        app.get(scriptUrl).text
                    } catch (_: Exception) {
                        continue
                    }
                    discoveredKey = findPublicKey(script)
                    if (discoveredKey != null) break
                }
            }

            discoveredKey?.also { cachedApiKey = it }
                ?: throw IllegalStateException("No public Supabase key found in the website HTML or JavaScript bundles")
        }

        return mapOf(
            "apikey" to key,
            "accept" to "application/json",
            "accept-profile" to "public",
            "content-profile" to "public",
            "origin" to mainUrl.trimEnd('/'),
            "referer" to mainUrl,
        )
    }

    private suspend fun animeRows(
        params: Map<String, String>,
        throwOnEmpty: Boolean = false
    ): List<AnimeItem> {
        return try {
            val response = app.get("$SUPABASE_URL/rest/v1/anime", headers = apiHeaders(), params = params)
            val rows = parseAnimeItems(response.text)
            if (throwOnEmpty && rows.isEmpty()) {
                throw IllegalStateException("Supabase query returned 0 anime rows. Check is_published/filter values and table permissions. Query filters: ${params.filterKeys { it != "select" && it != "limit" && it != "offset" }}")
            }
            rows
        } catch (e: Exception) {
            throw IllegalStateException("DonghuaArabic: failed to load anime from Supabase: ${e.message}", e)
        }
    }

    private fun AnimeItem.toSearchResponse(): SearchResponse? {
        if (id.isNullOrBlank()) return null
        val itemSlug = slug?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Anime row ${id} has no slug; title=${title ?: titleEn ?: "(untitled)"}")
        val itemTitle = title?.takeIf { it.isNotBlank() } ?: titleEn?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Anime row ${id} has no Arabic or English title")

        return newAnimeSearchResponse(itemTitle, "${mainUrl.trimEnd('/')}/anime/$itemSlug/") {
            posterUrl = coverImage
            year = this@toSearchResponse.year
            otherName = titleEn
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val offset = ((page - 1).coerceAtLeast(0) * PAGE_SIZE).toString()
        val params = mutableMapOf(
            "select" to "id,title,title_en,cover_image,episodes_count,year,slug",
            "is_published" to "eq.true",
            "order" to "created_at.desc",
            "limit" to PAGE_SIZE.toString(),
            "offset" to offset,
        )

        when (request.data) {
            "featured" -> params["is_featured"] = "eq.true"
            "popular" -> {
                params["is_popular"] = "eq.true"
                params["order"] = "rating.desc"
            }
        }

        val results = animeRows(params, throwOnEmpty = false).mapNotNull { it.toSearchResponse() }
        return newHomePageResponse(request.name, results, hasNext = results.size == PAGE_SIZE)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        return search(query, 1)?.items
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val safeQuery = query.trim().replace(Regex("[^\\p{L}\\p{N} ._-]"), "")
        if (safeQuery.isBlank()) return newSearchResponseList(emptyList(), false)

        val offset = ((page - 1).coerceAtLeast(0) * PAGE_SIZE).toString()
        val params = mapOf(
            "select" to "id,title,title_en,cover_image,episodes_count,year,slug",
            "is_published" to "eq.true",
            "or" to "(title.ilike.*$safeQuery*,title_en.ilike.*$safeQuery*)",
            "order" to "created_at.desc",
            "limit" to PAGE_SIZE.toString(),
            "offset" to offset,
        )

        val results = animeRows(params).mapNotNull { it.toSearchResponse() }
        return newSearchResponseList(results, hasNext = results.size == PAGE_SIZE)
    }

    override suspend fun load(url: String): com.lagradost.cloudstream3.LoadResponse? {
        val slug = url.substringAfter("/anime/", "").trim('/').substringBefore('/')
        if (slug.isBlank()) return null

        val anime = animeRows(
            mapOf(
                "select" to "id,title,title_en,description,cover_image,genres,episodes_count,rating,year,slug",
                "slug" to "eq.$slug",
                "is_published" to "eq.true",
                "limit" to "1",
            )
        ).firstOrNull() ?: return null

        val animeId = anime.id ?: return null
        val episodeRows = try {
            app.get(
                "$SUPABASE_URL/rest/v1/episodes",
                headers = apiHeaders(),
                params = mapOf(
                    "select" to "id,anime_id,episode_number,episode_end,quality,title,content_type,is_published,scheduled_publish_at",
                    "anime_id" to "eq.$animeId",
                    "content_type" to "neq.trailer",
                    "is_published" to "eq.true",
                    "order" to "episode_number.asc.nullsfirst",
                )
            ).let { parseEpisodeItems(it.text) }
        } catch (_: Exception) {
            emptyList()
        }

        val episodes = episodeRows.mapNotNull { episodeItem ->
            val episodeId = episodeItem.id ?: return@mapNotNull null
            val number = episodeItem.episodeNumber?.toInt()
            newEpisode(episodeId) {
                name = episodeItem.title?.takeIf { it.isNotBlank() }
                    ?: "الحلقة ${number ?: ""}".trim()
                this.episode = number
            }
        }

        return newAnimeLoadResponse(
            anime.title?.takeIf { it.isNotBlank() } ?: anime.titleEn ?: slug,
            url,
            TvType.Anime
        ) {
            posterUrl = anime.coverImage
            plot = anime.description
            tags = anime.genres
            year = anime.year
            this.episodes = mutableMapOf(DubStatus.Subbed to episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val rawData = data.trim()
        // CloudStream normally passes the episode UUID directly. Accept wrapped
        // values too, so a serialized URL/object cannot silently become a miss.
        val episodeId = Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")
            .find(rawData)?.value
            ?: throw IllegalStateException("DonghuaArabic v12: CloudStream passed an invalid episode data value. Received: ${rawData.take(240)}")

        val episodeResponse = try {
            app.get(
                "$SUPABASE_URL/rest/v1/episodes",
                headers = apiHeaders(),
                params = mapOf(
                    "select" to "id,title,quality,video_sources,download_sources",
                    "id" to "eq.$episodeId",
                    "limit" to "1",
                )
            )
        } catch (e: Exception) {
            throw IllegalStateException("DonghuaArabic: episode request failed for id=$episodeId: ${e.message}", e)
        }

        val episodeRows = try {
            parseEpisodeItems(episodeResponse.text)
        } catch (e: Exception) {
            throw IllegalStateException("DonghuaArabic: could not read episode response for id=$episodeId: ${e.message}; response=${episodeResponse.text.take(1200)}", e)
        }
        val episode = episodeRows.firstOrNull()
            ?: throw IllegalStateException("DonghuaArabic: no episode row found for id=$episodeId; response=${episodeResponse.text.take(1200)}")

        val sources = try {
            (readVideoSources(episode.videoSources) + readVideoSources(episode.downloadSources))
                .distinctBy { it.url }
        } catch (e: Exception) {
            throw IllegalStateException("DonghuaArabic: invalid video/download sources for episode id=$episodeId: ${e.message}; video=${episode.videoSources?.toString()?.take(800)}; download=${episode.downloadSources?.toString()?.take(800)}", e)
        }
        if (sources.isEmpty()) {
            throw IllegalStateException("DonghuaArabic: episode id=$episodeId was found, but both video_sources and download_sources are empty or unsupported; video=${episode.videoSources?.toString()?.take(900) ?: "null"}; download=${episode.downloadSources?.toString()?.take(900) ?: "null"}")
        }

        var found = false
        for (source in sources) {
            val url = source.url.trim()
            if (!url.startsWith("https://") && !url.startsWith("http://")) continue

            val sourceFound = try {
                val lowerUrl = url.lowercase()
                val pathLower = url.substringBefore('?').lowercase()
                val isKnownHosterPage = listOf(
                    "streamtape.", "stape.", "mixdrop.", "dood.", "filemoon.",
                    "voe.", "usersdrive.", "mega.nz", "drive.google.", "lbx.so", "hgcloud."
                ).any { it in lowerUrl }

                val directType = if (isKnownHosterPage) null else when {
                    pathLower.endsWith(".m3u8") -> ExtractorLinkType.M3U8
                    pathLower.endsWith(".mpd") -> ExtractorLinkType.DASH
                    pathLower.endsWith(".mp4") || pathLower.endsWith(".m4v") -> ExtractorLinkType.VIDEO
                    else -> null
                }

                when {
                    directType != null -> {
                        val safeUrl = encodeNonAsciiUrl(url)
                        val linkReferer = when {
                            "bitchute.com" in lowerUrl -> "https://www.bitchute.com/"
                            "okcdn.ru" in lowerUrl || "ok.ru" in lowerUrl -> "https://ok.ru/"
                            "odycdn.com" in lowerUrl || "odysee.com" in lowerUrl -> "https://odysee.com/"
                            "rumble.cloud" in lowerUrl || "rumble.com" in lowerUrl -> "https://rumble.com/"
                            else -> mainUrl
                        }
                        callback(
                            newExtractorLink(name, sourceLabel(source.label, safeUrl), safeUrl, directType) {
                                referer = linkReferer
                                this.quality = parseQualityInt(episode.quality)
                                this.headers = mapOf("User-Agent" to BROWSER_UA)
                            }
                        )
                        true
                    }
                    "rumble.com" in lowerUrl -> {
                        extractRumble(url, source.label, episode.quality, callback) ||
                            loadExtractor(url, mainUrl, subtitleCallback, callback)
                    }
                    "bitchute.com" in lowerUrl -> {
                        extractBitChute(url, source.label, episode.quality, callback) ||
                            loadExtractor(url, mainUrl, subtitleCallback, callback)
                    }
                    "odysee.com" in lowerUrl || "odycdn.com" in lowerUrl -> {
                        extractOdysee(url, source.label, episode.quality, callback)
                    }
                    "ok.ru" in lowerUrl || "odnoklassniki.ru" in lowerUrl -> {
                        extractOkRu(url, source.label, episode.quality, callback) ||
                            loadExtractor(normalizeOkRuEmbed(url) ?: url, mainUrl, subtitleCallback, callback)
                    }
                    "player.mux.com" in lowerUrl -> {
                        extractMux(url, source.label, episode.quality, callback)
                    }
                    "dai.ly/" in lowerUrl || "dailymotion.com" in lowerUrl -> {
                        extractDailymotion(url, source.label, episode.quality, subtitleCallback, callback)
                    }
                    else -> {
                        loadExtractor(url, mainUrl, subtitleCallback, callback) ||
                            extractMediaFromEmbed(url, source.label, episode.quality, callback)
                    }
                }
            } catch (_: Exception) {
                false
            }
            found = found || sourceFound
        }
        if (!found) {
            val preview = sources.joinToString(" | ") { source ->
                "${source.label}: ${source.url.take(180)}"
            }
            throw IllegalStateException("DonghuaArabic v14: episode $episodeId returned ${sources.size} source(s), but none produced a selectable link. Sources: $preview")
        }
        return true
    }

    private fun sourceLabel(hint: String, url: String): String {
        val cleanHint = hint.trim()
        val isGenericServer = cleanHint.isBlank() ||
            cleanHint.equals("Server", ignoreCase = true) ||
            cleanHint.matches(Regex("(?i)server\\s*\\d*"))
        if (!isGenericServer) return cleanHint
        val host = url.substringAfter("://").substringBefore('/').substringBefore(':').removePrefix("www.")
        return when {
            "bitchute.com" in host -> "BitChute"
            "rumble.com" in host || "rumble.cloud" in host -> "Rumble"
            "odysee.com" in host || "odycdn.com" in host -> "Odysee"
            "ok.ru" in host || "okcdn.ru" in host -> "OK.ru"
            "dailymotion.com" in host || "dmcdn.net" in host || "dai.ly" in host -> "Dailymotion"
            "mux.com" in host -> "Mux"
            "streamtape." in host -> "Streamtape"
            host.isNotBlank() -> host
            else -> "Server"
        }
    }

    private fun encodeNonAsciiUrl(url: String): String {
        val sb = StringBuilder(url.length)
        for (ch in url) {
            if (ch.code < 128 && ch != ' ') {
                sb.append(ch)
            } else if (ch == ' ') {
                sb.append("%20")
            } else {
                sb.append(URLEncoder.encode(ch.toString(), "UTF-8"))
            }
        }
        return sb.toString()
    }

    private fun extractBalancedJsonObject(text: String, startIndex: Int): String? {
        if (startIndex < 0 || startIndex >= text.length || text[startIndex] != '{') return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in startIndex until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return text.substring(startIndex, i + 1)
                    }
                }
            }
        }
        return null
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

    private fun formatBitrate(kbps: Int?): String {
        if (kbps == null || kbps <= 0) return ""
        return if (kbps >= 1000) {
            val mbps = kbps / 1000.0
            String.format(java.util.Locale.US, " · %.1f Mbps", mbps)
        } else {
            " · ${kbps} kbps"
        }
    }

    private suspend fun extractRumble(
        inputUrl: String,
        label: String,
        episodeQuality: String?,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val videoId = Regex("""rumble\.com/embed/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(inputUrl)?.groupValues?.getOrNull(1)
            ?: return false

        val embedUrl = "https://rumble.com/embed/$videoId/"
        val html = try {
            app.get(embedUrl, headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to mainUrl)).text
        } catch (_: Exception) {
            return false
        }

        val added = linkedSetOf<String>()
        suspend fun emitLink(
            mediaUrl: String,
            linkType: ExtractorLinkType,
            qualityHint: String?,
            displaySuffix: String? = null,
            explicitQuality: Int? = null
        ) {
            val clean = mediaUrl.replace("\\/", "/").replace("\\u0026", "&").trim()
            if (clean.isBlank() || !added.add(clean)) return
            val baseName = sourceLabel(label, clean)
            val fullName = if (displaySuffix.isNullOrBlank()) baseName else "$baseName ($displaySuffix)"
            callback(
                newExtractorLink(name, fullName, clean, linkType) {
                    referer = "https://rumble.com/"
                    this.quality = explicitQuality ?: parseQualityInt(qualityHint ?: episodeQuality)
                    this.headers = mapOf(
                        "User-Agent" to BROWSER_UA,
                        "Origin" to "https://rumble.com",
                    )
                }
            )
        }

        val uaKeyIdx = html.indexOf("\"ua\":")
        if (uaKeyIdx >= 0) {
            val braceIdx = html.indexOf('{', uaKeyIdx + 5)
            val uaJson = extractBalancedJsonObject(html, braceIdx)
            if (uaJson != null) {
                val uaNode = runCatching { ObjectMapper().readTree(uaJson) }.getOrNull()

                // Rumble's modern player serves per-quality HLS chunklists under ua.tar.
                // Emitting each quality explicitly lets CloudStream users pick 1080p/720p/480p
                // directly instead of stalling on the top 1440p (2K) variant.
                val tarNode = uaNode?.get("tar")
                if (tarNode != null && tarNode.isObject) {
                    val variants = mutableListOf<Triple<Int, String, Int?>>()
                    val tarFields = tarNode.fields()
                    while (tarFields.hasNext()) {
                        val (qKey, qNode) = tarFields.next()
                        val chunklistUrl = qNode?.get("url")?.takeUnless { it.isNull }?.asText() ?: continue
                        val qNum = qKey.toIntOrNull() ?: qNode.get("meta")?.get("h")?.asInt() ?: continue
                        val bitrate = qNode.get("meta")?.get("bitrate")?.takeUnless { it.isNull }?.asInt()
                        variants += Triple(qNum, chunklistUrl, bitrate)
                    }
                    // Emit smooth HD/SD variants cleanly; cap 1440p/2K so users can still select it explicitly.
                    variants.sortedByDescending { it.first }.forEach { (qNum, chunklistUrl, bitrate) ->
                        val suffix = "HLS ${qNum}p${formatBitrate(bitrate)}"
                        emitLink(
                            mediaUrl = chunklistUrl,
                            linkType = ExtractorLinkType.M3U8,
                            qualityHint = "${qNum}p",
                            displaySuffix = suffix,
                            explicitQuality = parseQualityInt("${qNum}p")
                        )
                    }
                }

                // Keep adaptive HLS master playlist labeled clearly (defaulting priority to 1080p so
                // Auto ABR can adapt down smoothly when needed without being buried as Unknown).
                val hlsUrl = uaNode?.get("hls")?.get("auto")?.get("url")?.takeUnless { it.isNull }?.asText()
                if (!hlsUrl.isNullOrBlank()) {
                    emitLink(
                        mediaUrl = hlsUrl,
                        linkType = ExtractorLinkType.M3U8,
                        qualityHint = episodeQuality,
                        displaySuffix = "HLS Auto",
                        explicitQuality = parseQualityInt("1080p")
                    )
                }

                val mp4Fields = uaNode?.get("mp4")?.fields()
                if (mp4Fields != null) {
                    while (mp4Fields.hasNext()) {
                        val (qKey, qNode) = mp4Fields.next()
                        val mp4Url = qNode?.get("url")?.takeUnless { it.isNull }?.asText()
                        if (!mp4Url.isNullOrBlank()) {
                            emitLink(mp4Url, ExtractorLinkType.VIDEO, "${qKey}p", "MP4 ${qKey}p")
                        }
                    }
                }
            }
        }

        if (added.isEmpty()) {
            val normalized = html.replace("\\/", "/").replace("\\u0026", "&")
            val hlsMatches = Regex(
                """https?://rumble\.com/hls-vod/[^\s"'<>\\]+/playlist\.m3u8(?:\?[^\s"'<>\\]*)?""",
                RegexOption.IGNORE_CASE
            ).findAll(normalized).map { it.value }.distinct().toList()
            for (hlsUrl in hlsMatches) {
                emitLink(hlsUrl, ExtractorLinkType.M3U8, episodeQuality, "HLS Auto")
            }
        }

        if (added.isEmpty()) {
            val normalized = html.replace("\\/", "/").replace("\\u0026", "&")
            val mp4Matches = Regex(
                """https?://[^\s"'<>\\]+?\.mp4(?:\?[^\s"'<>\\]*)?""",
                RegexOption.IGNORE_CASE
            ).findAll(normalized).map { it.value }.distinct().toList()
            for (mp4Url in mp4Matches) {
                val q = Regex("""(144|240|360|480|720|1080|1440|2160)p""").find(mp4Url)?.value
                emitLink(mp4Url, ExtractorLinkType.VIDEO, q, if (q != null) "MP4 $q" else "MP4")
            }
        }

        return added.isNotEmpty()
    }

    private suspend fun extractBitChute(
        inputUrl: String,
        label: String,
        episodeQuality: String?,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val added = linkedSetOf<String>()
        suspend fun emitMedia(mediaUrl: String) {
            val clean = mediaUrl.replace("\\/", "/").replace("&amp;", "&").trim()
            if (clean.isBlank() || !added.add(clean)) return
            val isHls = clean.substringBefore('?').lowercase().endsWith(".m3u8")
            val suffix = if (isHls) "HLS" else "MP4"
            callback(
                newExtractorLink(
                    name,
                    "${sourceLabel(label, clean)} ($suffix)",
                    clean,
                    if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    referer = "https://www.bitchute.com/"
                    this.quality = parseQualityInt(episodeQuality)
                    this.headers = mapOf(
                        "User-Agent" to BROWSER_UA,
                        "Origin" to "https://www.bitchute.com",
                    )
                }
            )
        }

        // Prefer BitChute's canonical media API first to avoid picking preview/unrelated URLs from HTML.
        val videoId = Regex("""bitchute\.com/(?:embed|video)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(inputUrl)?.groupValues?.getOrNull(1)
        if (!videoId.isNullOrBlank()) {
            val apiText = try {
                app.post(
                    "https://api.bitchute.com/api/beta/video/media",
                    headers = mapOf(
                        "User-Agent" to BROWSER_UA,
                        "Origin" to "https://www.bitchute.com",
                        "Referer" to "https://www.bitchute.com/",
                    ),
                    requestBody = """{"video_id":"$videoId"}"""
                        .toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())
                ).text
            } catch (_: Exception) {
                ""
            }
            if (apiText.isNotBlank()) {
                val mediaUrl = runCatching {
                    ObjectMapper().readTree(apiText).get("media_url")?.takeUnless { it.isNull }?.asText()
                }.getOrNull()
                if (!mediaUrl.isNullOrBlank()) emitMedia(mediaUrl)
            }
        }

        if (added.isEmpty()) {
            val html = try {
                app.get(inputUrl, headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to mainUrl)).text
            } catch (_: Exception) {
                ""
            }
            if (html.isNotBlank()) {
                val normalized = html.replace("\\/", "/").replace("&amp;", "&")
                val matches = Regex(
                    """https?://[^\s"'<>\\]+?\.(?:mp4|m3u8)(?:\?[^\s"'<>\\]*)?""",
                    RegexOption.IGNORE_CASE
                ).findAll(normalized).map { it.value.trimEnd(',', ';', ')', ']') }.distinct().toList()
                for (mediaUrl in matches) {
                    emitMedia(mediaUrl)
                }
            }
        }

        return added.isNotEmpty()
    }

    private fun extractOdyseeLbryUri(inputUrl: String): String? {
        val decoded = runCatching { java.net.URLDecoder.decode(inputUrl, "UTF-8") }.getOrDefault(inputUrl)
        val path = decoded.substringBefore('?').substringBefore('#')
        val match = Regex("""odysee\.com/(?:\$/embed/)?(@[^/]+/[^/]+)""", RegexOption.IGNORE_CASE).find(path)
            ?: return null
        val slug = match.groupValues[1].replace(":", "#")
        return "lbry://$slug"
    }

    private suspend fun extractOdysee(
        inputUrl: String,
        label: String,
        episodeQuality: String?,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val added = linkedSetOf<String>()
        suspend fun emitOdysee(mediaUrl: String, type: ExtractorLinkType, suffix: String, qualityHint: String? = null) {
            val safeUrl = encodeNonAsciiUrl(mediaUrl.trim())
            if (safeUrl.isBlank() || !added.add(safeUrl)) return
            callback(
                newExtractorLink(name, "${sourceLabel(label, safeUrl)} ($suffix)", safeUrl, type) {
                    referer = "https://odysee.com/"
                    this.quality = parseQualityInt(qualityHint ?: episodeQuality)
                    this.headers = mapOf(
                        "User-Agent" to BROWSER_UA,
                        "Origin" to "https://odysee.com",
                    )
                }
            )
        }

        // Prefer Odysee's public metadata API (v6 streams avoid frequent HTTP 429 on legacy v3/free URLs).
        val lbryUri = extractOdyseeLbryUri(inputUrl)
        if (!lbryUri.isNullOrBlank()) {
            val apiResp = try {
                val payload = ObjectMapper().writeValueAsString(
                    mapOf("method" to "get", "params" to mapOf("uri" to lbryUri))
                )
                app.post(
                    "https://api.na-backend.odysee.com/api/v1/proxy",
                    headers = mapOf(
                        "User-Agent" to BROWSER_UA,
                        "Origin" to "https://odysee.com",
                        "Referer" to "https://odysee.com/",
                    ),
                    requestBody = payload.toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())
                ).text
            } catch (_: Exception) {
                ""
            }
            if (apiResp.isNotBlank()) {
                val streamUrl = runCatching {
                    ObjectMapper().readTree(apiResp).get("result")?.get("streaming_url")?.takeUnless { it.isNull }?.asText()
                }.getOrNull()
                if (!streamUrl.isNullOrBlank()) {
                    // Check if adaptive HLS master playlist has been transcoded for this stream.
                    val baseWithoutExt = streamUrl.substringBefore('?').substringBeforeLast('.')
                    val hlsCandidate = "$baseWithoutExt/master.m3u8"
                    val hlsAvailable = runCatching {
                        val r = app.get(
                            hlsCandidate,
                            headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to "https://odysee.com/")
                        )
                        r.code in 200..299 && r.text.trimStart().startsWith("#EXTM3U")
                    }.getOrDefault(false)
                    if (hlsAvailable) {
                        emitOdysee(hlsCandidate, ExtractorLinkType.M3U8, "HLS Auto", "1080p")
                    }
                    emitOdysee(streamUrl, ExtractorLinkType.VIDEO, "MP4")
                }
            }
        }

        if (added.isEmpty()) {
            val html = try {
                app.get(inputUrl, headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to mainUrl)).text
            } catch (_: Exception) {
                return false
            }

            val normalized = html.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
            val candidates = linkedSetOf<String>()

            Regex("\"contentUrl\"\\s*:\\s*\"([^\"]+)\"")
                .findAll(normalized)
                .forEach { match ->
                    val v = match.groupValues[1].trim()
                    if (v.startsWith("http://", true) || v.startsWith("https://", true)) {
                        candidates += v
                    }
                }

            if (candidates.isEmpty()) {
                Regex("""https?://player\.odycdn\.com/(?:api/v\d+|v\d+)/streams/[^\s"'<>\\]+""", RegexOption.IGNORE_CASE)
                    .findAll(normalized)
                    .forEach { candidates += it.value.trimEnd(',', ';', ')', ']') }
            }

            if (candidates.isEmpty()) {
                Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
                    .findAll(normalized)
                    .forEach { candidates += it.value.trimEnd(',', ';', ')', ']') }
            }

            for (rawMedia in candidates) {
                val path = rawMedia.substringBefore('?').lowercase()
                val isHls = path.endsWith(".m3u8")
                emitOdysee(
                    rawMedia,
                    if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                    if (isHls) "HLS" else "MP4"
                )
            }
        }
        return added.isNotEmpty()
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
            app.get(embedUrl, headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to mainUrl)).text
        } catch (_: Exception) {
            return false
        }

        val dataOptionsRaw = Regex("data-options=\"([^\"]+)\"")
            .find(html)?.groupValues?.getOrNull(1)
            ?: return false
        val decoded = Parser.unescapeEntities(dataOptionsRaw, false)
        val mapper = ObjectMapper()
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
                newExtractorLink(name, "${sourceLabel(label, clean)} ($suffix)", clean, type) {
                    referer = "https://ok.ru/"
                    this.quality = parseQualityInt(qualityHint ?: episodeQuality)
                    this.headers = mapOf(
                        "Origin" to "https://ok.ru",
                        "User-Agent" to BROWSER_UA,
                    )
                }
            )
        }

        // Prefer adaptive HLS over DASH/progressive MP4 for smoother ExoPlayer playback.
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

    private suspend fun extractMux(
        inputUrl: String,
        label: String,
        episodeQuality: String?,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val playbackId = Regex("""player\.mux\.com/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(inputUrl)?.groupValues?.getOrNull(1)
            ?: return false
        // Omit redundant_streams=true: it bloats the master manifest from 13 lines to 85 lines
        // with 9 duplicate audio groups pointing to a single US-Ashburn origin.
        val m3u8Url = "https://stream.mux.com/$playbackId.m3u8"
        callback(
            newExtractorLink(name, "${sourceLabel(label, m3u8Url)} (HLS Adaptive)", m3u8Url, ExtractorLinkType.M3U8) {
                referer = "https://player.mux.com/"
                this.quality = parseQualityInt(episodeQuality ?: "1080p")
                this.headers = mapOf(
                    "User-Agent" to BROWSER_UA,
                    "Origin" to "https://player.mux.com",
                )
            }
        )
        return true
    }

    private suspend fun extractDailymotion(
        inputUrl: String,
        label: String,
        episodeQuality: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val videoId = Regex("""dai\.ly/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(inputUrl)?.groupValues?.getOrNull(1)
            ?: Regex("""dailymotion\.com/(?:embed/)?video/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
                .find(inputUrl)?.groupValues?.getOrNull(1)
            ?: return loadExtractor(inputUrl, mainUrl, subtitleCallback, callback)

        val normalizedUrl = "https://www.dailymotion.com/video/$videoId"
        val extracted = try {
            loadExtractor(normalizedUrl, mainUrl, subtitleCallback, callback)
        } catch (_: Exception) {
            false
        }
        if (extracted) return true

        val metaResp = try {
            app.get(
                "https://www.dailymotion.com/player/metadata/video/$videoId",
                headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to mainUrl)
            )
        } catch (_: Exception) {
            return false
        }
        val metaNode = runCatching { ObjectMapper().readTree(metaResp.text) }.getOrNull() ?: return false
        val autoUrls = metaNode.get("qualities")?.get("auto")
            ?.takeIf { it.isArray }
            ?.mapNotNull { it.get("url")?.takeUnless { u -> u.isNull }?.asText() }
            ?: emptyList()

        var found = false
        for (m3u8Url in autoUrls) {
            // Skip manifest URLs that actively reject direct playback (e.g. HTTP 403 / E005).
            val probeCode = runCatching {
                app.get(
                    m3u8Url,
                    headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to "https://www.dailymotion.com/")
                ).code
            }.getOrDefault(0)
            if (probeCode in 200..299) {
                callback(
                    newExtractorLink(name, "${sourceLabel(label, m3u8Url)} (HLS Auto)", m3u8Url, ExtractorLinkType.M3U8) {
                        referer = "https://www.dailymotion.com/"
                        this.quality = parseQualityInt(episodeQuality)
                        this.headers = mapOf("User-Agent" to BROWSER_UA)
                    }
                )
                found = true
            }
        }
        return found
    }

    private suspend fun extractMediaFromEmbed(
        embedUrl: String,
        label: String,
        episodeQuality: String?,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val page = try {
            app.get(embedUrl, headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to mainUrl)).text
        } catch (_: Exception) {
            return false
        }

        val normalized = page
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")

        val mediaRegex = Regex(
            """https?://[^\s"'<>\\]+?\.(?:m3u8|mpd|mp4|m4v)(?:\?[^\s"'<>\\]*)?""",
            RegexOption.IGNORE_CASE
        )
        val links = mediaRegex.findAll(normalized)
            .map { it.value.trimEnd(',', ';', ')', ']') }
            .distinct()
            .toList()

        links.forEach { mediaUrl ->
            val path = mediaUrl.substringBefore('?').lowercase()
            val type = when {
                path.endsWith(".m3u8") -> ExtractorLinkType.M3U8
                path.endsWith(".mpd") -> ExtractorLinkType.DASH
                else -> ExtractorLinkType.VIDEO
            }
            val qualityInUrl = Regex(
                """(144|240|360|480|720|1080|1440|2160)p""",
                RegexOption.IGNORE_CASE
            ).find(mediaUrl)?.value
            callback(
                newExtractorLink(name, sourceLabel(label, mediaUrl), mediaUrl, type) {
                    referer = embedUrl
                    this.quality = parseQualityInt(qualityInUrl ?: episodeQuality)
                    this.headers = if ("okcdn.ru" in mediaUrl || "ok.ru" in embedUrl) {
                        mapOf("Origin" to "https://ok.ru", "User-Agent" to BROWSER_UA)
                    } else {
                        mapOf("User-Agent" to BROWSER_UA)
                    }
                }
            )
        }

        return links.isNotEmpty()
    }

    private fun extractUrlsFromSource(value: String): List<String> {
        val normalized = value
            .replace("\\\\/", "/")
            .replace("\\\\u0026", "&")
            .replace("&amp;", "&")
            .replace("&#x2F;", "/")
            .replace("&quot;", "\"")
            .trim()

        val urls = linkedSetOf<String>()

        // Rumble <script> embeds contain the video ID in Rumble("play", {"video":"..."})
        // rather than an iframe src attribute. Return early so we don't also pick up
        // the JS loader URL (rumble.com/embedJS/...).
        val rumbleIds = Regex(
            """Rumble\s*\(\s*["']play["']\s*,\s*\{[^}]*["']video["']\s*:\s*["']([A-Za-z0-9]+)["']""",
            RegexOption.IGNORE_CASE
        ).findAll(normalized).map { it.groupValues[1] }.distinct().toList()
        if (rumbleIds.isNotEmpty()) {
            return rumbleIds.map { "https://rumble.com/embed/$it/" }
        }

        val directUrl = normalized.trim().trim('"', '\'')
        if (directUrl.startsWith("https://", true) || directUrl.startsWith("http://", true)) {
            urls += directUrl.trimEnd(',', ';', ')', ']', '}')
        }

        // The API sometimes stores a complete iframe element in the "url" field.
        val attributeRegex = Regex(
            """(?is)\b(?:src|data-src|data-url|data-embed|href)\s*=\s*["']([^"']+)["']"""
        )
        attributeRegex.findAll(normalized).forEach { match ->
            val candidate = match.groupValues[1].trim()
                .replace("&amp;", "&")
                .replace("\\\\u0026", "&")
            if (candidate.startsWith("https://", true) || candidate.startsWith("http://", true)) {
                urls += candidate
            }
        }

        // Also accept unquoted embed attributes used by some players.
        val unquotedRegex = Regex(
            """(?is)\b(?:src|data-src|data-url|data-embed)\s*=\s*(https?://[^\s>]+)"""
        )
        unquotedRegex.findAll(normalized).forEach { match ->
            urls += match.groupValues[1].trimEnd('"', '\'', '>', '/', ';')
        }

        return urls.toList()
    }

    private fun readVideoSources(node: JsonNode?): List<VideoSource> {
        if (node == null || node.isNull) return emptyList()
        val root = if (node.isTextual) {
            runCatching { ObjectMapper().readTree(node.asText()) }.getOrNull() ?: return emptyList()
        } else node

        val found = linkedMapOf<String, VideoSource>()

        fun addCandidate(raw: String, label: String) {
            extractUrlsFromSource(raw).forEach { candidate ->
                found[candidate] = VideoSource(sourceLabel(label, candidate), candidate)
            }
        }

        fun visit(current: JsonNode, hint: String = "Server") {
            when {
                current.isArray -> current.forEach { visit(it, hint) }
                current.isObject -> {
                    val label = sequenceOf("name", "server", "provider", "title", "label", "source")
                        .mapNotNull { key -> current.get(key)?.takeIf { it.isTextual }?.asText() }
                        .firstOrNull { it.isNotBlank() } ?: hint

                    val urlKeys = listOf("url", "embed_url", "video_url", "link", "src", "iframe", "data-src", "data-url", "data-embed")
                    urlKeys.forEach { key ->
                        val value = current.get(key)
                        if (value != null && value.isTextual) {
                            addCandidate(value.asText().trim(), label)
                        }
                    }
                    val fields = current.fields()
                    while (fields.hasNext()) {
                        val entry = fields.next()
                        if (entry.key !in urlKeys && entry.value.isContainerNode) {
                            visit(entry.value, label)
                        }
                    }
                }
                current.isTextual -> addCandidate(current.asText().trim(), hint)
            }
        }

        visit(root)
        return found.values.toList()
    }
}