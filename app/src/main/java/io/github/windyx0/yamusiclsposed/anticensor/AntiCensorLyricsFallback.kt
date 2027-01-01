package io.github.windyx0.yamusiclsposed.anticensor

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import kotlin.math.abs
import kotlin.math.max

object AntiCensorLyricsFallback {
    private const val TAG = "YaMusicLsposed"
    private const val CACHE_DIR_NAME = "fkc_lyrics_cache"
    private const val NEGATIVE_TTL_MS = 600_000L
    private const val MAX_META_ENTRIES = 3000
    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val PARENS_PATTERN = Pattern.compile("\\s*[\\(\\[][^\\)\\]]*[\\)\\]]")
    private val VERSION_SUFFIX_PATTERN = Pattern.compile(
        "\\s*\\((?:приличная версия|explicit|clean|remaster[^)]*|feat\\.?[^)]*|ft\\.?[^)]*|radio edit|album version|original mix)\\)",
        Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
    )
    private val BR_PATTERN = Pattern.compile("<br\\s*/?>\\r?\\n?", Pattern.CASE_INSENSITIVE)
    private val P_SEP_PATTERN = Pattern.compile("</p>\\s*<p[^>]*>", Pattern.CASE_INSENSITIVE)
    private val HTML_TAG_PATTERN = Pattern.compile("<[^>]+>")
    private val NUMERIC_ENTITY_PATTERN = Pattern.compile("&#(x?[0-9a-fA-F]+);")
    private val EMBED_JSON_PATTERN = Pattern.compile("document\\.write\\(JSON\\.parse\\('(.*)'\\)\\)", Pattern.DOTALL)
    private val EMBED_BODY_PATTERN = Pattern.compile(
        "<div\\s+class=\"rg_embed_body\"[^>]*>(.*?)</div>\\s*<div\\s+class=\"rg_embed_footer\"",
        Pattern.DOTALL or Pattern.CASE_INSENSITIVE
    )
    private val LYRICS_CONTAINER_PATTERN = Pattern.compile(
        "<div[^>]*data-lyrics-container=\"true\"[^>]*>(.*?)</div>",
        Pattern.DOTALL or Pattern.CASE_INSENSITIVE
    )
    private val LRC_TAG_PATTERN = Pattern.compile("^\\[(\\d{1,2}:\\d{2}(?:\\.\\d{1,3})?)\\]")

    data class TrackMeta(
        val title: String,
        val artists: List<String>,
        val durationMs: Long
    )

    data class FallbackLyricsResult(
        val downloadUrl: String,
        val isSynced: Boolean,
        val source: String
    )

    private data class RawLyrics(
        val text: String,
        val isSynced: Boolean,
        val source: String
    )

    private data class GeniusCandidate(
        val id: Long,
        val url: String,
        val score: Int
    )

    @Volatile private var cacheDir: File? = null
    private val trackMetaCache = ConcurrentHashMap<String, TrackMeta>()
    private val memoryCache = ConcurrentHashMap<String, RawLyrics>()
    private val negativeCache = ConcurrentHashMap<String, Long>()

    fun init(context: Context) {
        cacheDir = File(context.cacheDir, CACHE_DIR_NAME)
    }

    fun clearCache() {
        memoryCache.clear()
        negativeCache.clear()
        AntiCensorLyricsServer.clear()
        try {
            val dir = cacheDir
            if (dir != null && dir.isDirectory) {
                dir.listFiles()?.forEach { it.delete() }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensorLyricsFallback: failed to clear disk cache: ${e.message}")
        }
    }

    fun rememberTrack(trackId: String?, title: String?, artists: List<String>, durationMs: Long) {
        if (trackId.isNullOrBlank() || title.isNullOrBlank()) return
        val cleanId = trackId.substringBefore(':')
        val cleanTitle = title.removeSuffix(" *").trim()
        if (cleanId.isEmpty() || cleanTitle.isEmpty()) return
        if (trackMetaCache.size > MAX_META_ENTRIES) {
            trackMetaCache.clear()
        }
        val cleanedArtists = artists.map { it.trim() }.filter { it.isNotEmpty() }
        val existing = trackMetaCache[cleanId]
        val finalArtists = if (cleanedArtists.isNotEmpty()) cleanedArtists else (existing?.artists ?: emptyList())
        val finalDuration = if (durationMs > 0L) durationMs else (existing?.durationMs ?: 0L)
        trackMetaCache[cleanId] = TrackMeta(cleanTitle, finalArtists, finalDuration)
    }

    fun resolve(trackId: String, requestedFormat: String, hintDurationMs: Long): FallbackLyricsResult? {
        if (!AntiCensorConfig.enabled || trackId.isBlank()) return null
        val cleanId = trackId.substringBefore(':')

        var raw = memoryCache[cleanId] ?: loadFromDisk(cleanId)?.also { memoryCache[cleanId] = it }
        if (raw == null) {
            val negAt = negativeCache[cleanId]
            if (negAt != null && System.currentTimeMillis() - negAt < NEGATIVE_TTL_MS) {
                return null
            }

            val meta = resolveMeta(cleanId) ?: return null
            val cleanTitle = VERSION_SUFFIX_PATTERN.matcher(meta.title.removeSuffix(" *")).replaceAll("").trim()
            if (cleanTitle.isEmpty()) return null
            val effectiveDur = if (hintDurationMs > 0L) hintDurationMs else meta.durationMs

            var lrcLibPlain: RawLyrics? = null
            val lrcLibResult = fetchFromLrcLib(cleanTitle, meta.artists, effectiveDur)
            if (lrcLibResult != null) {
                if (lrcLibResult.isSynced) {
                    raw = lrcLibResult
                } else {
                    lrcLibPlain = lrcLibResult
                }
            }

            if (raw == null) {
                raw = fetchFromGenius(cleanTitle, meta.artists)
            }
            if (raw == null) {
                raw = lrcLibPlain
            }

            if (raw != null) {
                memoryCache[cleanId] = raw
                saveToDisk(cleanId, raw)
                negativeCache.remove(cleanId)
            } else {
                negativeCache[cleanId] = System.currentTimeMillis()
                return null
            }
        }

        val wantLrc = requestedFormat.equals("LRC", ignoreCase = true)
        val effectiveDuration = if (hintDurationMs > 0L) hintDurationMs else (trackMetaCache[cleanId]?.durationMs ?: 0L)
        val finalBody = when {
            wantLrc && !raw.isSynced -> plainToTimedLrc(raw.text, effectiveDuration)
            !wantLrc && raw.isSynced -> lrcToPlain(raw.text)
            else -> raw.text
        }
        val key = "${cleanId}_${if (wantLrc) "lrc" else "txt"}"
        val url = AntiCensorLyricsServer.register(key, finalBody) ?: return null
        Log.i(
            TAG,
            "AntiCensor: fallback lyrics ($cleanId) via ${raw.source} (synced=${raw.isSynced}, fmt=$requestedFormat, len=${finalBody.length})"
        )
        return FallbackLyricsResult(url, wantLrc || raw.isSynced, raw.source)
    }

    private fun resolveMeta(cleanId: String): TrackMeta? {
        trackMetaCache[cleanId]?.let {
            if (it.title.isNotEmpty() && it.artists.isNotEmpty()) return it
        }

        val catalogObj = AntiCensorCatalog.getMeta().tracks[cleanId]
        if (catalogObj != null) {
            val meta = parseTrackJson(catalogObj)
            if (meta != null && meta.title.isNotEmpty()) {
                rememberTrack(cleanId, meta.title, meta.artists, meta.durationMs)
                if (meta.artists.isNotEmpty()) return meta
            }
        }

        return try {
            val fetched = AntiCensorApiClient.fetchTracks(listOf(cleanId))[cleanId]
            val meta = fetched?.let { parseTrackJson(it) }
            if (meta != null && meta.title.isNotEmpty()) {
                rememberTrack(cleanId, meta.title, meta.artists, meta.durationMs)
                meta
            } else {
                trackMetaCache[cleanId]
            }
        } catch (_: Throwable) {
            trackMetaCache[cleanId]
        }
    }

    private fun parseTrackJson(obj: JSONObject): TrackMeta? {
        val title = obj.optString("title", "").removeSuffix(" *").trim()
        if (title.isEmpty()) return null
        val artists = ArrayList<String>()
        val arr = obj.optJSONArray("artists")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val name = arr.optJSONObject(i)?.optString("name", "")?.trim().orEmpty()
                if (name.isNotEmpty()) artists.add(name)
            }
        }
        val durationMs = obj.optLong("durationMs", 0L)
        return TrackMeta(title, artists, durationMs)
    }

    private fun fetchFromLrcLib(title: String, artists: List<String>, durationMs: Long): RawLyrics? {
        val primaryArtist = artists.firstOrNull().orEmpty()
        val targetTitleNorm = AntiCensorSearch.norm(title)
        val targetArtistsNorm = artists.map { AntiCensorSearch.norm(it) }.filter { it.isNotEmpty() }.toSet()
        if (targetTitleNorm.isEmpty()) return null

        if (primaryArtist.isNotEmpty() && durationMs > 0L) {
            val durSec = durationMs / 1000L
            val url = "https://lrclib.net/api/get?artist_name=${enc(primaryArtist)}&track_name=${enc(title)}&duration=$durSec"
            val body = httpGet(url, 2500, 2500, "application/json")
            if (body != null) {
                try {
                    val obj = JSONObject(body)
                    extractLrcLibLyrics(obj)?.let { return it }
                } catch (_: Throwable) {
                }
            }
        }

        val searchUrl = buildString {
            append("https://lrclib.net/api/search?track_name=").append(enc(title))
            if (primaryArtist.isNotEmpty()) {
                append("&artist_name=").append(enc(primaryArtist))
            }
        }
        val searchBody = httpGet(searchUrl, 2500, 2500, "application/json") ?: return null
        return try {
            val arr = JSONArray(searchBody)
            var plainFallback: RawLyrics? = null
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val candTitleNorm = AntiCensorSearch.norm(stripParens(item.optString("trackName", "")))
                val candArtistNorm = AntiCensorSearch.norm(stripParens(item.optString("artistName", "")))
                val titleOk = candTitleNorm == targetTitleNorm ||
                    candTitleNorm.startsWith(targetTitleNorm) ||
                    targetTitleNorm.startsWith(candTitleNorm)
                if (!titleOk) continue
                if (targetArtistsNorm.isNotEmpty()) {
                    val artistOk = targetArtistsNorm.any { a ->
                        candArtistNorm.contains(a) || a.contains(candArtistNorm)
                    }
                    if (!artistOk) continue
                }
                val itemDurMs = (item.optDouble("duration", 0.0) * 1000.0).toLong()
                if (durationMs > 0L && itemDurMs > 0L && abs(itemDurMs - durationMs) > 15_000L) continue

                val extracted = extractLrcLibLyrics(item) ?: continue
                if (extracted.isSynced) return extracted
                if (plainFallback == null) plainFallback = extracted
            }
            plainFallback
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractLrcLibLyrics(obj: JSONObject): RawLyrics? {
        val synced = obj.optString("syncedLyrics", "").trim()
        if (synced.length >= 20 && synced.contains('[')) {
            return RawLyrics(synced, true, "LRCLIB")
        }
        val plain = obj.optString("plainLyrics", "").trim()
        if (plain.length >= 20) {
            return RawLyrics(plain, false, "LRCLIB")
        }
        return null
    }

    private fun fetchFromGenius(title: String, artists: List<String>): RawLyrics? {
        val primaryArtist = artists.firstOrNull().orEmpty()
        val queries = ArrayList<String>(2)
        if (primaryArtist.isNotEmpty()) {
            queries.add("$primaryArtist $title")
        }
        queries.add(title)

        val targetTitleNorm = AntiCensorSearch.norm(stripParens(title))
        val targetArtistsNorm = artists.map { AntiCensorSearch.norm(stripParens(it)) }.filter { it.isNotEmpty() }.toSet()
        val wantRemix = title.lowercase(Locale.ROOT).contains("remix") || title.lowercase(Locale.ROOT).contains("ремикс")
        val wantTranslation = title.lowercase(Locale.ROOT).contains("translation") ||
            title.lowercase(Locale.ROOT).contains("romanized") ||
            title.lowercase(Locale.ROOT).contains("перевод")

        var best: GeniusCandidate? = null
        for (query in queries) {
            val apiUrl = "https://genius.com/api/search/multi?q=${enc(query)}"
            val body = httpGet(apiUrl, 4000, 5000, "application/json") ?: continue
            try {
                val root = JSONObject(body)
                val sections = root.optJSONObject("response")?.optJSONArray("sections") ?: continue
                for (si in 0 until sections.length()) {
                    val sec = sections.optJSONObject(si) ?: continue
                    val secType = sec.optString("type", "")
                    if (secType != "top_hit" && secType != "song") continue
                    val hits = sec.optJSONArray("hits") ?: continue
                    for (hi in 0 until hits.length()) {
                        val hit = hits.optJSONObject(hi) ?: continue
                        val res = hit.optJSONObject("result") ?: continue
                        val songId = res.optLong("id", 0L)
                        val songUrl = res.optString("url", "")
                        if (songId <= 0L || !songUrl.endsWith("-lyrics")) continue

                        val fullTitle = res.optString("full_title", "").lowercase(Locale.ROOT)
                        val primaryNameRaw = res.optJSONObject("primary_artist")?.optString("name", "").orEmpty()
                        val artistNamesRaw = res.optString("artist_names", "")
                        val primaryLow = primaryNameRaw.lowercase(Locale.ROOT)

                        if (!wantTranslation && (
                                fullTitle.contains("english translation") ||
                                    fullTitle.contains("romanized") ||
                                    fullTitle.contains("перевод") ||
                                    primaryLow.contains("genius english translations") ||
                                    primaryLow.contains("genius translations") ||
                                    primaryLow.contains("genius romanizations")
                                )
                        ) {
                            continue
                        }
                        if (!wantRemix && (fullTitle.contains("remix") || fullTitle.contains("ремикс"))) {
                            continue
                        }

                        val candTitleRaw = res.optString("title", "")
                        val candTitleNorm = AntiCensorSearch.norm(stripParens(candTitleRaw))
                        if (candTitleNorm.isEmpty() || targetTitleNorm.isEmpty()) continue

                        val titleScore = when {
                            candTitleNorm == targetTitleNorm -> 100
                            candTitleNorm.startsWith(targetTitleNorm) || targetTitleNorm.startsWith(candTitleNorm) -> 70
                            else -> 0
                        }
                        if (titleScore == 0) continue

                        val candArtistNorm = AntiCensorSearch.norm(stripParens(primaryNameRaw))
                        val candAllArtistsNorm = AntiCensorSearch.norm(stripParens(artistNamesRaw))
                        val artistOk = if (targetArtistsNorm.isEmpty()) {
                            true
                        } else {
                            targetArtistsNorm.any { ta ->
                                (candArtistNorm.isNotEmpty() && (candArtistNorm == ta || candArtistNorm.contains(ta) || ta.contains(candArtistNorm))) ||
                                    (candAllArtistsNorm.isNotEmpty() && candAllArtistsNorm.contains(ta))
                            }
                        }
                        if (!artistOk) continue

                        val totalScore = titleScore + if (candArtistNorm in targetArtistsNorm) 30 else 15
                        if (best == null || totalScore > best.score) {
                            best = GeniusCandidate(songId, songUrl, totalScore)
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            if (best != null) break
        }

        val chosen = best ?: return null
        val text = fetchGeniusEmbed(chosen.id) ?: fetchGeniusPage(chosen.url) ?: return null
        return if (text.length >= 20) RawLyrics(text, false, "Genius") else null
    }

    private fun fetchGeniusEmbed(songId: Long): String? {
        val js = httpGet("https://genius.com/songs/$songId/embed.js", 4000, 5000, "*/*") ?: return null
        val m = EMBED_JSON_PATTERN.matcher(js)
        if (!m.find()) return null
        val rawJs = m.group(1) ?: return null
        val unescaped = unescapeJsSingleQuoted(rawJs)
        val htmlStr = try {
            JSONTokener(unescaped).nextValue() as? String ?: return null
        } catch (_: Throwable) {
            return null
        }
        val bm = EMBED_BODY_PATTERN.matcher(htmlStr)
        val bodyHtml = if (bm.find()) bm.group(1) ?: htmlStr else return null
        val text = cleanGeniusHtmlToText(bodyHtml)
        return text.takeIf { it.length >= 20 }
    }

    private fun fetchGeniusPage(songUrl: String): String? {
        val pageHtml = httpGet(songUrl, 4500, 6000, "text/html,application/xhtml+xml,*/*") ?: return null
        val matcher = LYRICS_CONTAINER_PATTERN.matcher(pageHtml)
        val chunks = ArrayList<String>()
        while (matcher.find()) {
            val part = matcher.group(1) ?: continue
            val cleaned = cleanGeniusHtmlToText(part)
            if (cleaned.isNotEmpty()) chunks.add(cleaned)
        }
        if (chunks.isEmpty()) return null
        return chunks.joinToString("\n\n").trim().takeIf { it.length >= 20 }
    }

    private fun unescapeJsSingleQuoted(s: String): String {
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                val nxt = s[i + 1]
                when (nxt) {
                    '\'' -> out.append('\'')
                    '"' -> out.append('"')
                    '\\' -> out.append('\\')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    else -> {
                        out.append('\\')
                        out.append(nxt)
                    }
                }
                i += 2
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }

    private fun cleanGeniusHtmlToText(htmlStr: String): String {
        var s = htmlStr
        s = BR_PATTERN.matcher(s).replaceAll("\n")
        s = P_SEP_PATTERN.matcher(s).replaceAll("\n\n")
        s = HTML_TAG_PATTERN.matcher(s).replaceAll("")
        s = decodeHtmlEntities(s)
        s = s.replace('\u2005', ' ').replace('\u00a0', ' ').replace("\r\n", "\n").replace('\r', '\n')

        val rawLines = s.split('\n').map { it.trim() }
        val filtered = ArrayList<String>(rawLines.size)
        for (line in rawLines) {
            if (filtered.isEmpty()) {
                if (line.isEmpty()) continue
                val low = line.lowercase(Locale.ROOT)
                if (low.startsWith("[текст песни") || low.startsWith("[lyrics of") || low.endsWith(" lyrics")) {
                    continue
                }
            }
            if (line.isEmpty() && filtered.lastOrNull()?.isEmpty() == true) continue
            filtered.add(line)
        }
        while (filtered.isNotEmpty() && filtered.last().isEmpty()) {
            filtered.removeAt(filtered.lastIndex)
        }
        return filtered.joinToString("\n").trim()
    }

    private fun decodeHtmlEntities(input: String): String {
        var s = input
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace("&mdash;", "-")
            .replace("&ndash;", "-")
            .replace("&hellip;", "...")
            .replace("&laquo;", "\"")
            .replace("&raquo;", "\"")

        val m = NUMERIC_ENTITY_PATTERN.matcher(s)
        val sb = StringBuffer()
        while (m.find()) {
            val token = m.group(1) ?: continue
            val codePoint = try {
                if (token.startsWith("x") || token.startsWith("X")) {
                    token.substring(1).toInt(16)
                } else {
                    token.toInt(10)
                }
            } catch (_: Throwable) {
                -1
            }
            val replacement = if (codePoint in 1..0x10FFFF) {
                String(Character.toChars(codePoint))
            } else {
                m.group(0)
            }
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(replacement))
        }
        m.appendTail(sb)
        return sb.toString()
    }

    private fun stripParens(s: String): String {
        return PARENS_PATTERN.matcher(s).replaceAll(" ").replace(Regex("\\s+"), " ").trim()
    }

    private fun plainToTimedLrc(plainText: String, durationMs: Long): String {
        val rawLines = plainText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val entries = ArrayList<Pair<String, Double>>()
        var pendingGap = 0.0

        for (raw in rawLines) {
            val line = raw.trim()
            if (line.isEmpty()) {
                if (entries.isNotEmpty()) pendingGap = 18.0
                continue
            }
            val isHeader = line.startsWith('[') && line.endsWith(']')
            val weight = if (isHeader) 6.0 else max(8.0, line.length.toDouble())
            if (pendingGap > 0.0 && entries.isNotEmpty()) {
                val prev = entries[entries.lastIndex]
                entries[entries.lastIndex] = prev.first to (prev.second + pendingGap)
                pendingGap = 0.0
            }
            entries.add(line to weight)
        }
        if (entries.isEmpty()) return ""

        val dur = if (durationMs > 10_000L) durationMs else 180_000L
        val startMs = (dur * 0.05).toLong().coerceIn(2_000L, 12_000L)
        val endMs = (dur * 0.93).toLong().coerceAtLeast(startMs + 5_000L)
        val span = (endMs - startMs).toDouble()
        val totalWeight = entries.sumOf { it.second }.coerceAtLeast(1.0)

        val out = StringBuilder(plainText.length + entries.size * 12)
        var acc = 0.0
        for ((index, pair) in entries.withIndex()) {
            val tsMs = startMs + ((acc / totalWeight) * span).toLong()
            if (index > 0) out.append('\n')
            out.append(formatLrcTimestamp(tsMs)).append(' ').append(pair.first)
            acc += pair.second
        }
        return out.toString()
    }

    private fun formatLrcTimestamp(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val minutes = clamped / 60_000L
        val seconds = (clamped % 60_000L) / 1_000L
        val centis = (clamped % 1_000L) / 10L
        return String.format(Locale.US, "[%02d:%02d.%02d]", minutes, seconds, centis)
    }

    private fun lrcToPlain(lrc: String): String {
        val out = ArrayList<String>()
        for (raw in lrc.replace("\r\n", "\n").split('\n')) {
            var line = raw.trim()
            var tagged = false
            while (true) {
                val m = LRC_TAG_PATTERN.matcher(line)
                if (m.find()) {
                    line = line.substring(m.end()).trim()
                    tagged = true
                } else {
                    break
                }
            }
            if (!tagged && line.startsWith('[') && line.endsWith(']') && line.contains(':')) {
                continue
            }
            out.add(line)
        }
        return out.joinToString("\n").trim()
    }

    private fun loadFromDisk(cleanId: String): RawLyrics? {
        val dir = cacheDir ?: return null
        val file = File(dir, "$cleanId.json")
        if (!file.isFile || file.length() == 0L) return null
        return try {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val text = obj.optString("text", "")
            if (text.length < 20) return null
            val synced = obj.optBoolean("synced", false)
            val source = obj.optString("source", "Genius")
            RawLyrics(text, synced, source)
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveToDisk(cleanId: String, raw: RawLyrics) {
        val dir = cacheDir ?: return
        try {
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "$cleanId.json")
            val json = JSONObject()
                .put("text", raw.text)
                .put("synced", raw.isSynced)
                .put("source", raw.source)
                .toString()
            val tmp = File(dir, "$cleanId.json.tmp")
            tmp.writeText(json, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(json, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun httpGet(urlStr: String, connectTimeoutMs: Int, readTimeoutMs: Int, accept: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", MOBILE_UA)
            conn.setRequestProperty("Accept", accept)
            if (conn.responseCode in 200..299) {
                conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        out.write(buf, 0, n)
                    }
                    out.toString("UTF-8")
                }
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}
