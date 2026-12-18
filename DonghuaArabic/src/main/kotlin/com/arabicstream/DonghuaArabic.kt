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

private const val SUPABASE_URL = "https://bufmsnhskftbrjvagftv.supabase.co"
private const val PAGE_SIZE = 12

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
                val scriptUrls = try {
                    app.get(mainUrl).document.select("script[src]").mapNotNull { element ->
                        val src = element.attr("src").trim()
                        if (src.isBlank()) null
                        else runCatching { java.net.URI(mainUrl).resolve(src).toString() }.getOrNull()
                    }.distinct()
                } catch (_: Exception) {
                    emptyList()
                }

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

    private suspend fun animeRows(params: Map<String, String>): List<AnimeItem> {
        return try {
            val response = app.get("$SUPABASE_URL/rest/v1/anime", headers = apiHeaders(), params = params)
            val rows = parseAnimeItems(response.text)
            if (rows.isEmpty()) {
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

        val results = animeRows(params).mapNotNull { it.toSearchResponse() }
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

            val lower = url.substringBefore('?').lowercase()
            val directType = when {
                lower.endsWith(".m3u8") -> ExtractorLinkType.M3U8
                lower.endsWith(".mpd") -> ExtractorLinkType.DASH
                lower.endsWith(".mp4") || lower.endsWith(".m4v") -> ExtractorLinkType.VIDEO
                else -> null
            }

            if (directType != null) {
                val quality = getQualityFromName(episode.quality)
                callback(
                    newExtractorLink(name, source.label, url, directType) {
                        referer = when {
                            "bitchute.com" in url -> "https://www.bitchute.com/"
                            "okcdn.ru" in url || "ok.ru" in url -> "https://ok.ru/"
                            else -> mainUrl
                        }
                        this.quality = quality
                    }
                )
                found = true
            } else {
                // Try the provider-specific CloudStream extractor first.
                val extracted = try {
                    loadExtractor(url, mainUrl, subtitleCallback, callback)
                } catch (_: Exception) {
                    false
                }

                // If no extractor recognized the URL, inspect the page for media URLs.
                val pageExtracted = if (extracted) false else extractMediaFromEmbed(
                    url,
                    source.label,
                    episode.quality,
                    callback
                )

                found = found || extracted || pageExtracted

                // Never hide a valid episode source just because its host could not
                // be resolved to a direct media URL. Expose the original server as
                // a selectable fallback; playback still depends on host support.
                if (!extracted && !pageExtracted) {
                    callback(
                        newExtractorLink(name, source.label, url, ExtractorLinkType.VIDEO) {
                            referer = when {
                                "bitchute.com" in url -> "https://www.bitchute.com/"
                                "ok.ru" in url || "okcdn.ru" in url -> "https://ok.ru/"
                                "odysee.com" in url -> "https://odysee.com/"
                                else -> mainUrl
                            }
                            this.quality = getQualityFromName(episode.quality)
                        }
                    )
                    found = true
                }
            }
        }
        if (!found) {
            val preview = sources.joinToString(" | ") { source ->
                "${source.label}: ${source.url.take(180)}"
            }
            throw IllegalStateException("DonghuaArabic v12: episode ${episodeId} returned ${sources.size} source(s), but none produced a selectable link. Sources: ${preview}")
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
            "dailymotion.com" in host || "dmcdn.net" in host -> "Dailymotion"
            host.isNotBlank() -> host
            else -> "Server"
        }
    }

    private suspend fun extractMediaFromEmbed(
        embedUrl: String,
        label: String,
        episodeQuality: String?,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val page = try {
            app.get(embedUrl, headers = mapOf("Referer" to mainUrl)).text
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
                    this.quality = getQualityFromName(qualityInUrl ?: episodeQuality)
                    if ("okcdn.ru" in mediaUrl || "ok.ru" in embedUrl) {
                        headers = mapOf("Origin" to "https://ok.ru")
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
                        } else if (entry.key !in urlKeys && entry.value.isTextual) {
                            addCandidate(entry.value.asText().trim(), label)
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
