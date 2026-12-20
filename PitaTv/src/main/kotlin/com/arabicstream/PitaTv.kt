package com.arabicstream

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
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.Normalizer

private const val SITE_URL = "https://pitadz14.github.io/PITA_Tv"
private const val SITE_ORIGIN = "https://pitadz14.github.io"
private const val DEFAULT_PROXY_BASE = "https://pita-proxy.khaled26101992.workers.dev/"
private const val DEFAULT_ICON = "$SITE_URL/icons/icon-512x512.png"
private const val CACHE_TTL_MS = 5 * 60 * 1000L
private const val BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

private val GROUP_LABELS = mapOf(
    "algerian" to "جزائرية",
    "moroccan" to "مغربية",
    "egyptian" to "مصرية",
    "palestinian" to "فلسطينية",
    "tunisian" to "تونسية",
    "french" to "فرنسية",
    "saudi" to "سعودية",
    "iraqi" to "عراقية",
    "news" to "أخبار",
    "sports" to "رياضة",
    "sports_fr" to "رياضة فرنسية",
    "sports_other" to "رياضة أخرى",
    "islamic" to "إسلامية",
    "docs" to "وثائقية",
    "movies" to "أفلام ومسلسلات",
    "kids" to "أطفال",
)

private data class PitaServer(
    val name: String,
    val url: String,
    val type: String,
)

private data class PitaChannel(
    val id: String,
    val name: String,
    val title: String,
    val groups: List<String>,
    val logo: String?,
    val servers: List<PitaServer>,
)

class PitaTv : MainAPI() {
    override var mainUrl = SITE_URL
    override var name = "PITA DZ TV"
    override val supportedTypes = setOf(TvType.Live)
    override var lang = "ar"
    override val hasMainPage = true

    override val mainPage = listOf(
        mainPage("matches", "جدول مباريات اليوم"),
        mainPage("sports", "رياضة"),
        mainPage("sports_fr", "رياضة فرنسية"),
        mainPage("algerian", "قنوات جزائرية"),
        mainPage("moroccan", "قنوات مغربية"),
        mainPage("tunisian", "قنوات تونسية"),
        mainPage("egyptian", "قنوات مصرية"),
        mainPage("saudi", "قنوات سعودية"),
        mainPage("palestinian", "قنوات فلسطينية"),
        mainPage("iraqi", "قنوات عراقية"),
        mainPage("news", "أخبار"),
        mainPage("movies", "أفلام ومسلسلات"),
        mainPage("docs", "وثائقية"),
        mainPage("kids", "أطفال"),
        mainPage("islamic", "إسلامية"),
        mainPage("french", "قنوات فرنسية"),
        mainPage("all", "كل القنوات"),
    )

    private val mapper = ObjectMapper()

    @Volatile
    private var cachedProxyBase: String = DEFAULT_PROXY_BASE

    @Volatile
    private var cachedChannels: List<PitaChannel> = emptyList()

    @Volatile
    private var cachedAtMs: Long = 0L

    private fun JsonNode.optText(key: String): String? =
        get(key)?.takeUnless { it.isNull }?.asText()?.trim()?.takeIf { it.isNotEmpty() }

    private fun normalizeText(value: String): String {
        val decomposed = Normalizer.normalize(value.lowercase(), Normalizer.Form.NFD)
        return decomposed
            .replace(Regex("[\\u0300-\\u036f\\u064b-\\u065f\\u0670\\u0640]"), "")
            .replace(Regex("[إأآٱ]"), "ا")
            .replace("ة", "ه")
            .replace("ى", "ي")
            .trim()
    }

    private fun siteHeaders(): Map<String, String> = mapOf(
        "User-Agent" to BROWSER_UA,
        "Referer" to "$SITE_URL/",
        "Origin" to SITE_ORIGIN,
    )

    private fun isPlayableServerUrl(url: String): Boolean {
        val u = url.trim()
        if (u.isEmpty()) return false
        val lower = u.lowercase()
        // Exclude Turnstile-gated elahmad embeds and known defunct embed hosts.
        if (lower.contains("elahmad.ru") || lower.contains("watch-elahmad")) return false
        if (lower.contains("matchora.") || lower.contains("syria-player.info")) return false
        return lower.startsWith("{proxy}") ||
            lower.contains("workers.dev/") ||
            lower.startsWith("watch.html?id=") ||
            lower.contains(".m3u8") ||
            (lower.startsWith("http") && lower.endsWith(".ts"))
    }

    private fun stripJsComments(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        var inStr = false
        var esc = false
        while (i < raw.length) {
            val ch = raw[i]
            if (inStr) {
                out.append(ch)
                if (esc) {
                    esc = false
                } else if (ch == '\\') {
                    esc = true
                } else if (ch == '"') {
                    inStr = false
                }
                i++
                continue
            }
            if (ch == '"') {
                inStr = true
                out.append(ch)
                i++
            } else if (ch == '/' && i + 1 < raw.length && raw[i + 1] == '/') {
                i += 2
                while (i < raw.length && raw[i] != '\n') i++
            } else if (ch == '/' && i + 1 < raw.length && raw[i + 1] == '*') {
                i += 2
                while (i + 1 < raw.length && !(raw[i] == '*' && raw[i + 1] == '/')) i++
                i += 2
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }

    private fun extractTopLevelObjects(arrayBody: String): List<String> {
        val result = mutableListOf<String>()
        var depth = 0
        var start = -1
        var inStr = false
        var esc = false
        for (i in arrayBody.indices) {
            val ch = arrayBody[i]
            if (inStr) {
                if (esc) {
                    esc = false
                } else if (ch == '\\') {
                    esc = true
                } else if (ch == '"') {
                    inStr = false
                }
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '{' -> {
                    if (depth == 0) start = i
                    depth++
                }
                '}' -> {
                    depth--
                    if (depth == 0 && start >= 0) {
                        result.add(arrayBody.substring(start, i + 1))
                        start = -1
                    }
                }
            }
        }
        return result
    }

    private fun unescapeJsString(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                val next = raw[i + 1]
                when (next) {
                    '"' -> { sb.append('"'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    '/' -> { sb.append('/'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'u' -> {
                        if (i + 5 < raw.length) {
                            val code = raw.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) {
                                sb.append(code.toChar())
                                i += 6
                            } else {
                                sb.append(ch); i++
                            }
                        } else {
                            sb.append(ch); i++
                        }
                    }
                    else -> { sb.append(next); i += 2 }
                }
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun extractStringField(obj: String, key: String): String? {
        val pattern = Regex("""\b$key\s*:\s*"((?:\\.|[^"\\])*)"""")
        val raw = pattern.find(obj)?.groupValues?.getOrNull(1) ?: return null
        return unescapeJsString(raw).trim().takeIf { it.isNotEmpty() }
    }

    private fun extractStringArrayField(obj: String, key: String): List<String> {
        val pattern = Regex("""\b$key\s*:\s*\[([^\]]*)]""")
        val inner = pattern.find(obj)?.groupValues?.getOrNull(1) ?: return emptyList()
        return Regex(""""((?:\\.|[^"\\])*)"""")
            .findAll(inner)
            .map { unescapeJsString(it.groupValues[1]).trim() }
            .filter { it.isNotEmpty() }
            .toList()
    }

    private fun extractServersArray(obj: String): List<PitaServer> {
        val idx = Regex("""\bservers\s*:\s*\[""").find(obj)?.range?.last ?: return emptyList()
        var depth = 0
        var endIdx = -1
        var inStr = false
        var esc = false
        for (i in idx until obj.length) {
            val ch = obj[i]
            if (inStr) {
                if (esc) esc = false
                else if (ch == '\\') esc = true
                else if (ch == '"') inStr = false
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) {
                        endIdx = i
                        break
                    }
                }
            }
        }
        if (endIdx <= idx) return emptyList()
        val arrayInner = obj.substring(idx + 1, endIdx)
        return extractTopLevelObjects(arrayInner).mapNotNull { srvObj ->
            val rawUrl = extractStringField(srvObj, "url") ?: return@mapNotNull null
            if (!isPlayableServerUrl(rawUrl)) return@mapNotNull null
            val srvName = extractStringField(srvObj, "name") ?: "Server"
            val srvType = extractStringField(srvObj, "type")?.lowercase() ?: ""
            PitaServer(srvName, rawUrl, srvType)
        }
    }

    private fun parseChannelsJs(jsSource: String, proxyBase: String): List<PitaChannel> {
        val clean = stripJsComments(jsSource)
        val startMatch = Regex("""var\s+CHANNELS\s*=\s*\[""").find(clean) ?: return emptyList()
        val startIdx = startMatch.range.last
        var depth = 0
        var endIdx = -1
        var inStr = false
        var esc = false
        for (i in startIdx until clean.length) {
            val ch = clean[i]
            if (inStr) {
                if (esc) esc = false
                else if (ch == '\\') esc = true
                else if (ch == '"') inStr = false
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) {
                        endIdx = i
                        break
                    }
                }
            }
        }
        if (endIdx <= startIdx) return emptyList()

        val objects = extractTopLevelObjects(clean.substring(startIdx + 1, endIdx))
        val normalizedProxy = if (proxyBase.endsWith("/")) proxyBase else "$proxyBase/"
        val channels = mutableListOf<PitaChannel>()

        for ((index, obj) in objects.withIndex()) {
            val chName = extractStringField(obj, "name") ?: continue
            val chTitle = extractStringField(obj, "title") ?: chName
            val groups = extractStringArrayField(obj, "groups")
            val rawLogo = extractStringField(obj, "logo")
            val logoUrl = when {
                rawLogo.isNullOrBlank() -> null
                rawLogo.startsWith("http://", true) || rawLogo.startsWith("https://", true) -> rawLogo
                else -> "$SITE_URL/${rawLogo.trimStart('/')}"
            }

            // Extract servers array if present; otherwise fall back to top-level url field.
            val parsedServers = mutableListOf<PitaServer>()
            parsedServers.addAll(extractServersArray(obj))
            if (parsedServers.isEmpty()) {
                val topUrl = extractStringField(obj, "url")
                if (topUrl != null && isPlayableServerUrl(topUrl)) {
                    val topType = extractStringField(obj, "type")?.lowercase() ?: ""
                    parsedServers.add(PitaServer("Server 1", topUrl, topType))
                }
            }
            if (parsedServers.isEmpty()) continue

            val resolvedServers = parsedServers.map { srv ->
                val resolvedUrl = srv.url
                    .replace("{proxy}/", normalizedProxy)
                    .replace("{proxy}", normalizedProxy)
                srv.copy(url = resolvedUrl)
            }
            val safeId = "${index}_${chName.lowercase().replace(Regex("[^a-z0-9\u0600-\u06ff]+"), "-").trim('-')}"
            channels.add(
                PitaChannel(
                    id = safeId,
                    name = chName,
                    title = chTitle,
                    groups = groups,
                    logo = logoUrl,
                    servers = resolvedServers,
                )
            )
        }
        return channels
    }

    private suspend fun ensureCatalog(forceRefresh: Boolean = false): List<PitaChannel> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedChannels.isNotEmpty() && (now - cachedAtMs) < CACHE_TTL_MS) {
            return cachedChannels
        }

        // Read dynamic PROXY_BASE from app.js when available.
        val proxyBase = try {
            val appResp = app.get("$SITE_URL/app.js", headers = siteHeaders())
            if (appResp.code in 200..299) {
                Regex("""const\s+PROXY_BASE\s*=\s*['"]([^'"]+)['"]""")
                    .find(appResp.text)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.trim()
                    ?.takeIf { it.startsWith("http") }
                    ?: cachedProxyBase
            } else {
                cachedProxyBase
            }
        } catch (_: Exception) {
            cachedProxyBase
        }

        val channelsResp = app.get("$SITE_URL/channels.js", headers = siteHeaders())
        if (channelsResp.code !in 200..299) {
            if (cachedChannels.isNotEmpty()) return cachedChannels
            throw IllegalStateException("تعذر تحميل قائمة القنوات من PITA DZ TV (HTTP ${channelsResp.code})")
        }

        val parsed = parseChannelsJs(channelsResp.text, proxyBase)
        if (parsed.isEmpty()) {
            if (cachedChannels.isNotEmpty()) return cachedChannels
            throw IllegalStateException("تعذر تحليل بيانات القنوات في PITA DZ TV.")
        }

        cachedProxyBase = proxyBase
        cachedChannels = parsed
        cachedAtMs = now
        return parsed
    }

    private suspend fun fetchMatches(): List<JsonNode> {
        return try {
            val resp = app.get("$SITE_URL/matches.json", headers = siteHeaders())
            if (resp.code !in 200..299) return emptyList()
            val root = runCatching { mapper.readTree(resp.text) }.getOrNull() ?: return emptyList()
            root.get("matches")?.takeIf { it.isArray }?.toList().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun channelToSearchResponse(ch: PitaChannel): SearchResponse {
        val encodedId = URLEncoder.encode(ch.id, "UTF-8")
        val itemUrl = "$SITE_URL/#channel=$encodedId"
        return newLiveSearchResponse(ch.name, itemUrl, TvType.Live) {
            this.posterUrl = ch.logo ?: DEFAULT_ICON
        }
    }

    private fun matchToSearchResponse(match: JsonNode): SearchResponse? {
        val id = match.optText("id") ?: return null
        val home = match.optText("home") ?: return null
        val away = match.optText("away") ?: return null
        val time = match.optText("time")
        val title = buildString {
            append("⚽ ").append(home).append(" × ").append(away)
            if (!time.isNullOrBlank()) append(" (").append(time).append(")")
        }
        val itemUrl = "$SITE_URL/#match=${URLEncoder.encode(id, "UTF-8")}"
        return newLiveSearchResponse(title, itemUrl, TvType.Live) {
            this.posterUrl = DEFAULT_ICON
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        if (page > 1) return newHomePageResponse(request.name, emptyList(), hasNext = false)

        if (request.data == "matches") {
            val items = fetchMatches().mapNotNull { matchToSearchResponse(it) }
            return newHomePageResponse(request.name, items, hasNext = false)
        }

        val channels = ensureCatalog()
        val filtered = if (request.data == "all") {
            channels
        } else {
            channels.filter { request.data in it.groups }
        }
        return newHomePageResponse(
            request.name,
            filtered.map { channelToSearchResponse(it) },
            hasNext = false
        )
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        return search(query, 1)?.items
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        if (page > 1) return newSearchResponseList(emptyList(), false)
        val q = normalizeText(query)
        if (q.isBlank()) return newSearchResponseList(emptyList(), false)

        val channels = ensureCatalog()
        val matched = channels.filter { ch ->
            val groupLabels = ch.groups.mapNotNull { GROUP_LABELS[it] }
            val hay = normalizeText(
                (listOf(ch.name, ch.title) + ch.groups + groupLabels).joinToString(" ")
            )
            q in hay
        }.map { channelToSearchResponse(it) }

        return newSearchResponseList(matched, hasNext = false)
    }

    override suspend fun load(url: String): LoadResponse? {
        val channels = ensureCatalog()

        if (url.contains("#match=")) {
            val rawId = url.substringAfter("#match=").substringBefore("&")
            val matchId = runCatching { URLDecoder.decode(rawId, "UTF-8") }.getOrDefault(rawId)
            val match = fetchMatches().firstOrNull { it.optText("id") == matchId }
            val home = match?.optText("home") ?: "مباراة مباشرة"
            val away = match?.optText("away") ?: ""
            val time = match?.optText("time")
            val channelFamily = match?.optText("channel") ?: "Bein Sport"
            val title = if (away.isNotBlank()) "$home × $away" else home

            val familyNorm = normalizeText(channelFamily)
            val matchingChannels = channels.filter { ch ->
                familyNorm in normalizeText(ch.name) || familyNorm in normalizeText(ch.title)
            }.ifEmpty {
                channels.filter { "sports" in it.groups }
            }.take(12)

            val serversPayload = matchingChannels.flatMap { ch ->
                ch.servers.map { srv ->
                    mapOf(
                        "name" to "${ch.name} - ${srv.name}",
                        "url" to srv.url,
                        "type" to srv.type,
                    )
                }
            }

            val plot = buildString {
                if (!time.isNullOrBlank()) append("الموعد (بتوقيت الجزائر): ").append(time).append('\n')
                append("القناة الناقلة: ").append(channelFamily).append('\n')
                append("القنوات المتاحة: ").append(matchingChannels.size)
            }.trim()

            return newMovieLoadResponse(
                title,
                url,
                TvType.Live,
                mapper.writeValueAsString(mapOf("servers" to serversPayload))
            ) {
                this.posterUrl = DEFAULT_ICON
                this.plot = plot
                this.tags = listOf("مباشر", channelFamily)
            }
        }

        val rawId = url.substringAfter("#channel=", "").substringBefore("&")
        val chId = runCatching { URLDecoder.decode(rawId, "UTF-8") }.getOrDefault(rawId)
        val channel = channels.firstOrNull { it.id == chId }
            ?: channels.firstOrNull { it.id.substringAfter("_") == chId.substringAfter("_") }
            ?: return null

        val tags = channel.groups.mapNotNull { GROUP_LABELS[it] }.distinct()
        val plot = buildString {
            if (channel.title != channel.name) append(channel.title).append('\n')
            if (tags.isNotEmpty()) append("التصنيف: ").append(tags.joinToString("، ")).append('\n')
            append("عدد السيرفرات المباشرة: ").append(channel.servers.size)
        }.trim()

        val serversPayload = channel.servers.map { srv ->
            mapOf(
                "name" to srv.name,
                "url" to srv.url,
                "type" to srv.type,
            )
        }

        return newMovieLoadResponse(
            channel.name,
            url,
            TvType.Live,
            mapper.writeValueAsString(mapOf("servers" to serversPayload))
        ) {
            this.posterUrl = channel.logo ?: DEFAULT_ICON
            this.plot = plot
            this.tags = tags
        }
    }

    private suspend fun resolveWatchJson(watchUrl: String): Pair<String, String?>? {
        val streamId = Regex("""[?&]id=([a-zA-Z0-9_-]+)""").find(watchUrl)?.groupValues?.getOrNull(1)
            ?: return null
        return try {
            val resp = app.get(
                "$SITE_URL/streams/$streamId.json",
                headers = siteHeaders()
            )
            if (resp.code !in 200..299) return null
            val node = runCatching { mapper.readTree(resp.text) }.getOrNull() ?: return null
            val streamUrl = node.optText("stream_url") ?: return null
            val label = node.optText("channel")
            streamUrl to label
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun probeStreamType(streamUrl: String, declaredType: String): ExtractorLinkType? {
        val lowerUrl = streamUrl.lowercase()
        val defaultType = when {
            declaredType == "ts" || (lowerUrl.endsWith(".ts") && !lowerUrl.contains("m3u8")) ->
                ExtractorLinkType.VIDEO
            else -> ExtractorLinkType.M3U8
        }

        if (!lowerUrl.contains("workers.dev/")) {
            return defaultType
        }

        return try {
            val head = app.head(
                streamUrl,
                headers = siteHeaders(),
                allowRedirects = true,
                timeout = 5
            )
            if (head.code == 405 || head.code == 501) return defaultType
            if (head.code !in 200..299) return null
            val contentType = (head.headers["content-type"] ?: head.headers["Content-Type"] ?: "").lowercase()
            when {
                contentType.contains("text/html") -> null
                contentType.contains("mpegurl") || contentType.contains("m3u8") -> ExtractorLinkType.M3U8
                contentType.contains("video/") || contentType.contains("octet-stream") -> ExtractorLinkType.VIDEO
                else -> defaultType
            }
        } catch (_: Exception) {
            defaultType
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = runCatching { mapper.readTree(data.trim()) }.getOrNull()
            ?: throw IllegalStateException("PITA DZ TV: بيانات القناة غير صالحة.")
        val serversNode = payload.get("servers")?.takeIf { it.isArray && !it.isEmpty }
            ?: throw IllegalStateException("لا توجد سيرفرات بث مباشر متاحة حالياً لهذه القناة.")

        var found = false
        val seenUrls = mutableSetOf<String>()

        for (srv in serversNode) {
            var label = srv.optText("name") ?: "Server"
            var rawUrl = srv.optText("url") ?: continue
            val declaredType = srv.optText("type")?.lowercase().orEmpty()

            if (rawUrl.startsWith("watch.html?id=")) {
                val resolved = resolveWatchJson(rawUrl) ?: continue
                rawUrl = resolved.first
                if (!resolved.second.isNullOrBlank() && !label.contains(resolved.second!!, ignoreCase = true)) {
                    label = "$label (${resolved.second})"
                }
            }

            if (!rawUrl.startsWith("http://", true) && !rawUrl.startsWith("https://", true)) continue
            if (!seenUrls.add(rawUrl)) continue

            val linkType = probeStreamType(rawUrl, declaredType) ?: continue
            val headers = if (rawUrl.contains("workers.dev/", ignoreCase = true)) {
                siteHeaders()
            } else {
                mapOf("User-Agent" to BROWSER_UA)
            }

            callback(
                newExtractorLink(name, label, rawUrl, linkType) {
                    this.referer = if (rawUrl.contains("workers.dev/", ignoreCase = true)) "$SITE_URL/" else ""
                    this.quality = Qualities.Unknown.value
                    this.headers = headers
                }
            )
            found = true
        }

        if (!found) {
            throw IllegalStateException("تعذر العثور على رابط بث مباشر يعمل حالياً لهذه القناة.")
        }
        return true
    }
}
