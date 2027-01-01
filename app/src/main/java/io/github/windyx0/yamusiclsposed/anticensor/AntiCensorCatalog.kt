package io.github.windyx0.yamusiclsposed.anticensor

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import kotlin.math.abs

data class LyricsEntry(
    val url: String,
    val isSync: Boolean
)

data class ArtistInsertion(
    val releaseId: String,
    val index: Int?
)

data class ArtistInsertions(
    val tracks: List<ArtistInsertion> = emptyList(),
    val albums: List<ArtistInsertion> = emptyList()
)

class MetaData(
    val tracks: Map<String, JSONObject>,
    val albums: Map<String, JSONObject>,
    val artists: Map<String, JSONObject>,
    val insertions: Map<String, ArtistInsertions>,
    val trackAlbums: Map<String, String>
) {
    fun insertionsOf(artistId: String): ArtistInsertions {
        return insertions[artistId] ?: EMPTY_INSERTIONS
    }

    companion object {
        val EMPTY_INSERTIONS = ArtistInsertions()
        val EMPTY = MetaData(
            tracks = emptyMap(),
            albums = emptyMap(),
            artists = emptyMap(),
            insertions = emptyMap(),
            trackAlbums = emptyMap()
        )
    }
}

data class CatalogStatus(
    val trackCount: Int,
    val albumCount: Int,
    val loadedAt: Long,
    val isLoading: Boolean,
    val lastError: String?
)

object AntiCensorCatalog {
    private const val TAG = "YaMusicLsposed"
    private const val PRIMARY_URL = "https://s3.spb.sprinthost.ru/s3-1030490/list_v2.json"
    private const val FALLBACK_URL = "https://raw.githubusercontent.com/fcensor-data/FkCensorData/refs/heads/main/list_v2.json"
    private const val CACHE_FILE_NAME = "fkc_list_v2.json"
    private const val ALIAS_CACHE_FILE_NAME = "fkc_aliases.json"
    private const val SYNC_INTERVAL_MS = 600_000L

    private val CONSTRAINT_PATTERN = Pattern.compile("^(>=|<=|!=|[><=^~])?\\s*(\\d+(?:\\.\\d+)*)$")

    @Volatile private var urls: Map<String, String> = emptyMap()
    @Volatile private var meta: MetaData = MetaData.EMPTY
    @Volatile private var loadedAt: Long = 0L
    @Volatile private var isLoading: Boolean = false
    @Volatile private var lastError: String? = null
    @Volatile private var started: Boolean = false
    @Volatile private var aliasCacheFile: File? = null

    private val aliases = ConcurrentHashMap<String, String>()
    private val noTwinCache: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun urlFor(trackId: String?): String? {
        if (!AntiCensorConfig.enabled || trackId.isNullOrBlank()) return null
        val cleanId = trackId.substringBefore(':')
        return urls[cleanId] ?: aliases[cleanId]?.let { urls[it] }
    }

    fun rawUrlFor(trackId: String?): String? {
        if (trackId.isNullOrBlank()) return null
        val cleanId = trackId.substringBefore(':')
        return urls[cleanId] ?: aliases[cleanId]?.let { urls[it] }
    }

    fun lyricsOf(trackId: String?): LyricsEntry? {
        if (!AntiCensorConfig.enabled || trackId.isNullOrBlank()) return null
        val cleanId = trackId.substringBefore(':')
        val currentMeta = meta
        val trackObj = currentMeta.tracks[cleanId]
            ?: aliases[cleanId]?.let { currentMeta.tracks[it] }
            ?: return null
        val fc = trackObj.optJSONObject("__fckCensor") ?: return null
        val raw = fc.optString("lyrics", "").trim()
        if (raw.isEmpty()) return null
        val fullUrl = httpsify(raw)
        val isSync = fullUrl.substringBefore('?').lowercase().endsWith(".lrc")
        return LyricsEntry(fullUrl, isSync)
    }

    fun resolveBlockedTwin(
        trackId: String,
        title: String,
        artistIds: Set<String>,
        artistNames: Set<String>,
        durationMs: Long
    ): String? {
        if (!AntiCensorConfig.enabled || trackId.isBlank() || title.isBlank()) return null
        val cleanId = trackId.substringBefore(':')
        urlFor(cleanId)?.let { return it }
        if (noTwinCache.contains(cleanId) || urls.isEmpty()) return null

        val cleanTitle = title.removeSuffix(" *").trim()
        val targetTitle = AntiCensorSearch.norm(cleanTitle)
        if (targetTitle.isEmpty()) return null
        val normArtists = artistNames.map { AntiCensorSearch.norm(it) }.filter { it.isNotEmpty() }.toSet()
        if (artistIds.isEmpty() && normArtists.isEmpty()) return null

        val queries = ArrayList<String>(2)
        queries.add(cleanTitle)
        if (artistNames.isNotEmpty()) {
            val combined = "${artistNames.first().trim()} $cleanTitle".trim()
            if (combined != cleanTitle) queries.add(combined)
        }

        val currentUrls = urls
        for (query in queries) {
            val results = searchUnauth(query) ?: continue
            for (i in 0 until results.length()) {
                val cand = results.optJSONObject(i) ?: continue
                val candId = cand.opt("id")?.toString()?.substringBefore(':') ?: continue
                if (candId.isEmpty() || candId == cleanId) continue
                val replacementUrl = currentUrls[candId] ?: continue

                val candTitleNorm = AntiCensorSearch.norm(cand.optString("title", ""))
                if (candTitleNorm != targetTitle) continue

                val candArtists = cand.optJSONArray("artists") ?: continue
                var artistMatch = false
                for (j in 0 until candArtists.length()) {
                    val a = candArtists.optJSONObject(j) ?: continue
                    val aid = a.opt("id")?.toString()?.substringBefore(':') ?: ""
                    val aName = AntiCensorSearch.norm(a.optString("name", ""))
                    if ((aid.isNotEmpty() && artistIds.contains(aid)) ||
                        (aName.isNotEmpty() && normArtists.contains(aName))
                    ) {
                        artistMatch = true
                        break
                    }
                }
                if (!artistMatch) continue

                val candDur = cand.optLong("durationMs", 0L)
                if (candDur > 0L && durationMs > 0L && abs(candDur - durationMs) > 15_000L) continue

                aliases[cleanId] = candId
                saveAliasesAsync()
                Log.i(TAG, "AntiCensor: resolved blocked twin $cleanId -> $candId")
                return replacementUrl
            }
        }

        noTwinCache.add(cleanId)
        return null
    }

    private fun searchUnauth(query: String): JSONArray? {
        var conn: HttpURLConnection? = null
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = URL("https://api.music.yandex.net/search?text=$encoded&type=track&page=0")
            conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 2500
            conn.readTimeout = 3000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (conn.responseCode in 200..299) {
                val text = conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        out.write(buf, 0, n)
                    }
                    out.toString("UTF-8")
                }
                JSONObject(text).optJSONObject("result")?.optJSONObject("tracks")?.optJSONArray("results")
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

    private fun loadAliases(file: File) {
        if (!file.isFile || file.length() == 0L) return
        try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val keys = json.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = json.optString(k, "")
                if (k.isNotEmpty() && v.isNotEmpty()) {
                    aliases[k] = v
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensor: failed to load aliases: ${e.message}")
        }
    }

    private fun saveAliasesAsync() {
        val file = aliasCacheFile ?: return
        Thread({
            try {
                val json = JSONObject()
                for ((k, v) in aliases) {
                    json.put(k, v)
                }
                val tmp = File(file.parentFile, "$ALIAS_CACHE_FILE_NAME.tmp")
                tmp.writeText(json.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(json.toString(), Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (e: Throwable) {
                Log.e(TAG, "AntiCensor: failed to save aliases: ${e.message}")
            }
        }, "fkc-save-aliases").apply {
            isDaemon = true
            start()
        }
    }

    fun getMeta(): MetaData = meta

    fun size(): Int = urls.size

    fun status(): CatalogStatus = CatalogStatus(
        trackCount = urls.size,
        albumCount = meta.albums.size,
        loadedAt = loadedAt,
        isLoading = isLoading,
        lastError = lastError
    )

    fun start(context: Context, onUpdated: () -> Unit) {
        synchronized(this) {
            if (started) return
            started = true
        }
        val appCtx = context.applicationContext ?: context
        val cacheFile = File(appCtx.cacheDir, CACHE_FILE_NAME)
        val aFile = File(appCtx.cacheDir, ALIAS_CACHE_FILE_NAME)
        aliasCacheFile = aFile
        loadAliases(aFile)

        if (cacheFile.isFile && cacheFile.length() > 0L) {
            try {
                val cachedText = cacheFile.readText(Charsets.UTF_8)
                applyJson(cachedText, "cache")
            } catch (e: Throwable) {
                Log.e(TAG, "AntiCensor: failed to read cache file: ${e.message}")
            }
        }

        val syncThread = Thread({
            while (true) {
                val ok = fetchAndApply(appCtx, cacheFile)
                if (ok) {
                    try {
                        onUpdated()
                    } catch (e: Throwable) {
                        Log.e(TAG, "AntiCensor: onUpdated error: ${e.message}")
                    }
                }
                try {
                    Thread.sleep(SYNC_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "fkc-list")
        syncThread.isDaemon = true
        syncThread.start()
    }

    fun refreshNow(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        val cacheFile = File(appCtx.cacheDir, CACHE_FILE_NAME)
        val aFile = File(appCtx.cacheDir, ALIAS_CACHE_FILE_NAME)
        aliasCacheFile = aFile
        loadAliases(aFile)
        val ok = fetchAndApply(appCtx, cacheFile)
        if (ok && AntiCensorConfig.enabled) {
            try {
                AntiCensorCacheCleaner.clean(appCtx)
            } catch (e: Throwable) {
                Log.e(TAG, "AntiCensor: cache clean after refresh failed: ${e.message}")
            }
        }
        return ok
    }

    private fun fetchAndApply(context: Context, cacheFile: File): Boolean {
        isLoading = true
        return try {
            var body = download(PRIMARY_URL)
            var sourceLabel = "S3"
            if (body == null) {
                body = download(FALLBACK_URL)
                sourceLabel = "GitHub"
            }
            if (body != null) {
                applyJson(body, sourceLabel)
                try {
                    val tmp = File(cacheFile.parentFile, "$CACHE_FILE_NAME.tmp")
                    tmp.writeText(body, Charsets.UTF_8)
                    if (!tmp.renameTo(cacheFile)) {
                        cacheFile.writeText(body, Charsets.UTF_8)
                        tmp.delete()
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "AntiCensor: failed to save cache: ${e.message}")
                }
                lastError = null
                true
            } else {
                lastError = "Не удалось загрузить базу (S3 и GitHub недоступны)"
                false
            }
        } catch (e: Throwable) {
            lastError = e.message ?: "Ошибка загрузки"
            Log.e(TAG, "AntiCensor: fetchAndApply error: ${e.message}")
            false
        } finally {
            isLoading = false
        }
    }

    private fun download(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            val freshUrl = "$urlStr${if (urlStr.contains('?')) '&' else '?'}t=${System.currentTimeMillis()}"
            conn = URL(freshUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 25_000
            conn.useCaches = false
            conn.setRequestProperty("User-Agent", "YaMusicLsposed/2.0")
            if (conn.responseCode in 200..299) {
                conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var read: Int
                    while (input.read(buf).also { read = it } != -1) {
                        out.write(buf, 0, read)
                    }
                    val text = out.toString("UTF-8")
                    if (text.contains("\"sources\"")) text else null
                }
            } else {
                Log.e(TAG, "AntiCensor: HTTP ${conn.responseCode} from $urlStr")
                null
            }
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensor: download error from $urlStr: ${e.message}")
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun applyJson(rawJson: String, sourceLabel: String) {
        val doc = JSONObject(rawJson)
        val (parsedUrls, parsedMeta) = parseListV2(doc)
        if (parsedUrls.isEmpty()) {
            throw IllegalStateException("Empty replacement catalog")
        }
        urls = parsedUrls
        meta = parsedMeta
        loadedAt = System.currentTimeMillis()
        Log.i(
            TAG,
            "AntiCensor: loaded list ($sourceLabel): ${parsedUrls.size} tracks, ${parsedMeta.albums.size} albums, ${parsedMeta.insertions.size} artists"
        )
        try {
            AntiCensorSearch.rebuildAsync()
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensor: search rebuild trigger failed: ${e.message}")
        }
    }

    fun parseListV2(doc: JSONObject): Pair<Map<String, String>, MetaData> {
        val sources = doc.optJSONArray("sources") ?: return Pair(emptyMap(), MetaData.EMPTY)

        val metaTracks = LinkedHashMap<String, JSONObject>()
        val metaAlbums = LinkedHashMap<String, JSONObject>()
        val metaArtists = LinkedHashMap<String, JSONObject>()
        val rawInsertions = LinkedHashMap<String, JSONObject>()
        var storages = ArrayList<JSONObject>()

        for (i in 0 until sources.length()) {
            val source = sources.optJSONObject(i) ?: continue
            if (!isSupported(source.opt("supportedVersions"))) continue

            mergeFirst(metaTracks, source.optJSONObject("tracks"))
            mergeFirst(metaAlbums, source.optJSONObject("albums"))
            mergeFirst(metaArtists, source.optJSONObject("artists"))
            mergeFirst(rawInsertions, source.optJSONObject("artistsInsertions"))

            val sourceStorages = source.optJSONArray("tracksStorages")
            if (sourceStorages != null && sourceStorages.length() > 0) {
                val combined = ArrayList<JSONObject>(sourceStorages.length() + storages.size)
                for (j in 0 until sourceStorages.length()) {
                    sourceStorages.optJSONObject(j)?.let { combined.add(it) }
                }
                combined.addAll(storages)
                storages = combined
            }
        }

        val resolvedUrls = LinkedHashMap<String, String>()
        for (storage in storages) {
            val template = storage.optString("urlTemplate", "").takeIf { it.isNotEmpty() }

            val tracksObj = storage.optJSONObject("tracks")
            if (tracksObj != null) {
                val keys = tracksObj.keys()
                while (keys.hasNext()) {
                    val trackId = keys.next()
                    if (resolvedUrls.containsKey(trackId)) continue
                    val value = tracksObj.opt(trackId) ?: continue
                    val isObj = value is JSONObject
                    val rawVal = if (isObj) (value as JSONObject).opt("url") else value
                    val resolvedRaw = fromTemplate(template, rawVal)
                    if (!resolvedRaw.isNullOrEmpty()) {
                        val versioned = if (isObj) withVersion(resolvedRaw, (value as JSONObject).opt("v")) else resolvedRaw
                        resolvedUrls[trackId] = httpsify(versioned)
                        if (isObj) {
                            val dur = (value as JSONObject).optLong("durationMs", -1L)
                            if (dur > 0L) setDuration(metaTracks, trackId, dur)
                        }
                    }
                }
            }

            if (template == null) continue
            val trackIds = storage.optJSONArray("trackIds") ?: continue
            for (j in 0 until trackIds.length()) {
                val item = trackIds.opt(j) ?: continue
                val trackId: String
                val versionObj: Any?
                val durationMs: Long
                if (item is JSONObject) {
                    trackId = item.opt("id")?.toString() ?: continue
                    versionObj = item.opt("v")
                    durationMs = item.optLong("durationMs", -1L)
                } else {
                    trackId = item.toString()
                    versionObj = null
                    durationMs = -1L
                }
                if (trackId.isEmpty() || resolvedUrls.containsKey(trackId)) continue
                val rawUrl = template.replace("%%", trackId)
                resolvedUrls[trackId] = httpsify(withVersion(rawUrl, versionObj))
                if (durationMs > 0L) setDuration(metaTracks, trackId, durationMs)
            }
        }

        val trackAlbums = LinkedHashMap<String, String>()
        postProcessMeta(metaTracks, metaAlbums, trackAlbums)
        val builtInsertions = buildInsertions(metaTracks, metaAlbums, rawInsertions)

        val metaData = MetaData(
            tracks = metaTracks,
            albums = metaAlbums,
            artists = metaArtists,
            insertions = builtInsertions,
            trackAlbums = trackAlbums
        )
        return Pair(resolvedUrls, metaData)
    }

    private fun postProcessMeta(
        metaTracks: MutableMap<String, JSONObject>,
        metaAlbums: MutableMap<String, JSONObject>,
        trackAlbums: MutableMap<String, String>
    ) {
        // Infer album artists from most frequent artists among its tracks when album has no artists
        for ((_, album) in metaAlbums) {
            val existingArtists = album.optJSONArray("artists")
            if (existingArtists != null && existingArtists.length() > 0) continue
            val volumes = album.optJSONArray("volumes") ?: continue

            val counts = HashMap<String, Int>()
            val byKey = HashMap<String, JSONArray>()

            forEachVolumeId(volumes) { trackId ->
                val trackObj = metaTracks[trackId] ?: return@forEachVolumeId
                val artists = trackObj.optJSONArray("artists") ?: return@forEachVolumeId
                if (artists.length() == 0) return@forEachVolumeId
                val keyBuilder = StringBuilder()
                for (i in 0 until artists.length()) {
                    if (i > 0) keyBuilder.append(',')
                    val a = artists.optJSONObject(i)
                    keyBuilder.append(a?.opt("id")?.toString() ?: "")
                }
                val key = keyBuilder.toString()
                counts[key] = (counts[key] ?: 0) + 1
                byKey[key] = artists
            }

            val bestKey = counts.entries.maxByOrNull { it.value }?.key
            if (bestKey != null) {
                val bestArtists = byKey[bestKey]
                if (bestArtists != null) {
                    val fc = album.optJSONObject("__fckCensor") ?: JSONObject().also {
                        album.put("__fckCensor", it)
                    }
                    fc.put("trackArtists", deepCopyArray(bestArtists))
                }
            }
        }

        // Map trackId -> albumId and inherit album coverUri into tracks that have metadata but no coverUri
        for ((albumId, album) in metaAlbums) {
            val volumes = album.optJSONArray("volumes") ?: continue
            val albumCover = album.optString("coverUri", "").takeIf { it.isNotEmpty() }
            forEachVolumeId(volumes) { trackId ->
                if (!trackAlbums.containsKey(trackId)) {
                    trackAlbums[trackId] = albumId
                }
                if (albumCover != null) {
                    val t = metaTracks[trackId]
                    if (t != null && t.length() > 0 && !t.has("coverUri")) {
                        t.put("coverUri", albumCover)
                    }
                }
            }
        }
    }

    private fun buildInsertions(
        metaTracks: Map<String, JSONObject>,
        metaAlbums: Map<String, JSONObject>,
        rawInsertions: Map<String, JSONObject>
    ): Map<String, ArtistInsertions> {
        val tracksMap = LinkedHashMap<String, MutableList<ArtistInsertion>>()
        val albumsMap = LinkedHashMap<String, MutableList<ArtistInsertion>>()

        for ((artistId, obj) in rawInsertions) {
            addInsertionArray(tracksMap.getOrPut(artistId) { mutableListOf() }, obj.optJSONArray("tracks"))
            addInsertionArray(albumsMap.getOrPut(artistId) { mutableListOf() }, obj.optJSONArray("albums"))
        }

        collectEntityInsertions(metaTracks, tracksMap)
        collectEntityInsertions(metaAlbums, albumsMap)

        val allArtistIds = LinkedHashSet<String>()
        allArtistIds.addAll(tracksMap.keys)
        allArtistIds.addAll(albumsMap.keys)

        val result = LinkedHashMap<String, ArtistInsertions>()
        for (artistId in allArtistIds) {
            result[artistId] = ArtistInsertions(
                tracks = dedupeInsertions(tracksMap[artistId].orEmpty()),
                albums = dedupeInsertions(albumsMap[artistId].orEmpty())
            )
        }
        return result
    }

    private fun collectEntityInsertions(
        entities: Map<String, JSONObject>,
        target: MutableMap<String, MutableList<ArtistInsertion>>
    ) {
        for ((entityId, obj) in entities) {
            val fc = obj.optJSONObject("__fckCensor") ?: continue
            if (fc.has("insertionIndex") && fc.isNull("insertionIndex")) continue
            val index: Int? = if (fc.has("insertionIndex")) {
                val raw = fc.opt("insertionIndex")
                if (raw is Number) raw.toInt() else raw?.toString()?.toIntOrNull()
            } else {
                null
            }
            val artists = obj.optJSONArray("artists")?.takeIf { it.length() > 0 }
                ?: fc.optJSONArray("trackArtists")?.takeIf { it.length() > 0 }
                ?: continue
            for (i in 0 until artists.length()) {
                val a = artists.optJSONObject(i) ?: continue
                val artistId = a.opt("id")?.toString()?.takeIf { it.isNotEmpty() } ?: continue
                target.getOrPut(artistId) { mutableListOf() }.add(ArtistInsertion(entityId, index))
            }
        }
    }

    private fun addInsertionArray(list: MutableList<ArtistInsertion>, arr: JSONArray?) {
        if (arr == null) return
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val releaseId = obj.opt("releaseId")?.toString()?.takeIf { it.isNotEmpty() } ?: continue
            val index: Int? = if (obj.has("index") && !obj.isNull("index")) {
                val raw = obj.opt("index")
                if (raw is Number) raw.toInt() else raw?.toString()?.toIntOrNull()
            } else {
                null
            }
            list.add(ArtistInsertion(releaseId, index))
        }
    }

    private fun dedupeInsertions(list: List<ArtistInsertion>): List<ArtistInsertion> {
        if (list.size <= 1) return list
        val seen = HashSet<String>()
        val out = ArrayList<ArtistInsertion>(list.size)
        for (item in list) {
            if (seen.add(item.releaseId)) out.add(item)
        }
        return out
    }

    private fun setDuration(metaTracks: MutableMap<String, JSONObject>, trackId: String, durationMs: Long) {
        val existing = metaTracks[trackId]
        val copy = if (existing != null) JSONObject(existing.toString()) else JSONObject()
        copy.put("durationMs", durationMs)
        metaTracks[trackId] = copy
    }

    private fun mergeFirst(target: MutableMap<String, JSONObject>, src: JSONObject?) {
        if (src == null) return
        val keys = src.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (target.containsKey(key)) continue
            val value = src.optJSONObject(key)
            if (value != null) {
                target[key] = JSONObject(value.toString())
            }
        }
    }

    private fun fromTemplate(template: String?, raw: Any?): String? {
        if (raw == null || raw === JSONObject.NULL) return null
        if (raw is Number) {
            return template?.replace("%%", raw.toString())
        }
        val str = raw.toString()
        if (str.isEmpty()) return null
        return if (!str.contains("://")) {
            template?.replace("%%", str)
        } else {
            str
        }
    }

    private fun withVersion(url: String, v: Any?): String {
        if (v == null || v === JSONObject.NULL) return url
        val vs = v.toString()
        if (vs.isEmpty()) return url
        val sep = if (url.contains('?')) '&' else '?'
        return "$url${sep}v=${URLEncoder.encode(vs, "UTF-8")}"
    }

    private fun httpsify(url: String): String {
        return if (url.contains("://")) url else "https://$url"
    }

    private fun isSupported(sv: Any?): Boolean {
        if (sv == null || sv === JSONObject.NULL) return true
        val constraints = mutableListOf<String>()
        if (sv is JSONArray) {
            for (i in 0 until sv.length()) {
                val c = sv.optString(i, "").trim()
                if (c.isNotEmpty()) constraints.add(c)
            }
        } else {
            for (part in sv.toString().split('&')) {
                val c = part.trim()
                if (c.isNotEmpty()) constraints.add(c)
            }
        }
        return constraints.all { satisfies(AntiCensorConfig.COMPAT_VERSION, it) }
    }

    private fun satisfies(actual: String, constraint: String): Boolean {
        val m = CONSTRAINT_PATTERN.matcher(constraint.trim())
        val op: String
        val version: String
        if (m.matches()) {
            op = m.group(1)?.takeIf { it.isNotEmpty() } ?: ">="
            version = m.group(2) ?: "0.0.0"
        } else {
            op = ">="
            version = "0.0.0"
        }
        val cmp = compareVersions(actual, version)
        return when (op) {
            ">" -> cmp > 0
            ">=" -> cmp >= 0
            "<" -> cmp < 0
            "<=" -> cmp <= 0
            "=" -> cmp == 0
            "!=" -> cmp != 0
            "^", "~" -> {
                if (cmp < 0) return false
                val parts = version.split('.').map { it.toIntOrNull() ?: 0 }
                val major = parts.getOrElse(0) { 0 }
                val minor = parts.getOrElse(1) { 0 }
                val patch = parts.getOrElse(2) { 0 }
                val upper = if (op == "^") {
                    when {
                        major > 0 || parts.size == 1 -> "${major + 1}.0.0"
                        minor > 0 || parts.size == 2 -> "0.${minor + 1}.0"
                        else -> "0.0.${patch + 1}"
                    }
                } else {
                    if (parts.size == 1) "${major + 1}.0.0" else "$major.${minor + 1}.0"
                }
                compareVersions(actual, upper) < 0
            }
            else -> false
        }
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
        val max = maxOf(pa.size, pb.size)
        for (i in 0 until max) {
            val na = pa.getOrElse(i) { 0 }
            val nb = pb.getOrElse(i) { 0 }
            if (na != nb) return if (na < nb) -1 else 1
        }
        return 0
    }

    fun forEachVolumeId(volumes: JSONArray, fn: (String) -> Unit) {
        for (i in 0 until volumes.length()) {
            val vol = volumes.optJSONArray(i) ?: continue
            for (j in 0 until vol.length()) {
                val item = vol.opt(j) ?: continue
                val id = if (item is JSONObject) item.opt("id")?.toString() else item.toString()
                if (!id.isNullOrEmpty()) fn(id.substringBefore(':'))
            }
        }
    }

    private fun deepCopyArray(arr: JSONArray): JSONArray = JSONArray(arr.toString())
}
