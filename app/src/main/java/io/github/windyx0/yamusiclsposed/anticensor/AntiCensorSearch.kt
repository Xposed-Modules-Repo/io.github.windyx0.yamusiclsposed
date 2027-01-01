package io.github.windyx0.yamusiclsposed.anticensor

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

object AntiCensorSearch {
    private const val TAG = "YaMusicLsposed"

    data class SearchEntry(
        val id: String,
        val dto: JSONObject,
        val key: String,
        val titleNorm: String
    )

    data class SearchIndex(
        val tracks: List<SearchEntry>,
        val albums: List<SearchEntry>,
        val artists: List<SearchEntry>
    )

    @Volatile private var currentFuture: CompletableFuture<SearchIndex>? = null
    @Volatile private var indexedMeta: MetaData? = null

    fun norm(text: String?): String {
        if (text.isNullOrBlank()) return ""
        return text.lowercase()
            .replace('ё', 'е')
            .replace(Regex("[^0-9a-zа-я]+"), " ")
            .trim()
    }

    @Synchronized
    fun rebuildAsync(): CompletableFuture<SearchIndex> {
        val meta = AntiCensorCatalog.getMeta()
        val existing = currentFuture
        if (existing != null && indexedMeta === meta) {
            return existing
        }
        val future = CompletableFuture<SearchIndex>()
        currentFuture = future
        indexedMeta = meta

        val t = Thread({
            try {
                future.complete(build(meta))
            } catch (e: Throwable) {
                Log.e(TAG, "AntiCensorSearch: index build failed: ${e.message}")
                future.complete(SearchIndex(emptyList(), emptyList(), emptyList()))
            }
        }, "fkc-search-index")
        t.isDaemon = true
        t.start()
        return future
    }

    private fun build(meta: MetaData): SearchIndex {
        val trackIds = LinkedHashSet<String>()
        for (album in meta.albums.values) {
            val volumes = album.optJSONArray("volumes") ?: continue
            AntiCensorCatalog.forEachVolumeId(volumes) { id ->
                trackIds.add(id)
            }
        }
        for (ins in meta.insertions.values) {
            for (item in ins.tracks) {
                trackIds.add(item.releaseId)
            }
        }
        for ((id, trackObj) in meta.tracks) {
            if (trackObj.has("title")) {
                trackIds.add(id)
            }
        }

        val realTrackIds = trackIds.filter { !AntiCensorConfig.isCustomId(it) }
        val fetchedTracks = if (realTrackIds.isNotEmpty()) {
            AntiCensorApiClient.fetchTracks(realTrackIds)
        } else {
            emptyMap()
        }

        val trackEntries = ArrayList<SearchEntry>()
        for (id in trackIds) {
            val isCustom = AntiCensorConfig.isCustomId(id)
            val dto: JSONObject
            val wasGone: Boolean
            if (isCustom) {
                dto = AntiCensorJsonPatcher.customTrackDto(id, meta) ?: continue
                wasGone = true
            } else {
                val raw = fetchedTracks[id] ?: continue
                wasGone = !raw.optBoolean("available", true) || raw.has("error")
                dto = JSONObject(raw.toString())
                AntiCensorJsonPatcher.applyTrackObject(dto, meta)
            }
            val renamed = meta.tracks[id]?.has("title") == true
            if (!isCustom && !wasGone && !renamed) continue

            val title = dto.optString("title", "")
            val cleanTitle = title.removeSuffix(" *").trim()
            val artistsText = artistsOf(dto.optJSONArray("artists"))
            trackEntries.add(
                SearchEntry(
                    id = id,
                    dto = dto,
                    key = norm("$cleanTitle $artistsText"),
                    titleNorm = norm(cleanTitle)
                )
            )
        }

        val albumEntries = ArrayList<SearchEntry>()
        if (meta.albums.isNotEmpty()) {
            val fetchedAlbums = AntiCensorApiClient.fetchAlbums(meta.albums.keys)
            for (albumId in meta.albums.keys) {
                val raw = fetchedAlbums[albumId] ?: continue
                val wasGone = raw.has("error") || !raw.optBoolean("available", true)
                if (!wasGone) continue
                val dto = JSONObject(raw.toString())
                AntiCensorJsonPatcher.applyAlbumObject(dto, meta)
                val title = dto.optString("title", "")
                val artistsText = artistsOf(dto.optJSONArray("artists"))
                albumEntries.add(
                    SearchEntry(
                        id = albumId,
                        dto = dto,
                        key = norm("$title $artistsText"),
                        titleNorm = norm(title)
                    )
                )
            }
        }

        val artistEntries = ArrayList<SearchEntry>()
        val numericArtistIds = meta.insertions.keys.filter { it.matches(Regex("[0-9]+")) }
        if (numericArtistIds.isNotEmpty()) {
            val fetchedArtists = AntiCensorApiClient.fetchArtists(numericArtistIds)
            for (artistId in numericArtistIds) {
                val raw = fetchedArtists[artistId] ?: continue
                val name = raw.optString("name", "").trim()
                if (name.isEmpty()) continue
                val counts = raw.optJSONObject("counts")
                val hasContent = counts != null && (
                    counts.optInt("tracks", 0) > 0 ||
                        counts.optInt("directAlbums", 0) > 0 ||
                        counts.optInt("alsoTracks", 0) > 0
                    )
                if (hasContent) continue

                val dto = JSONObject(raw.toString())
                val override = meta.artists[artistId]
                if (override != null) {
                    AntiCensorJsonPatcher.assignWithoutMeta(dto, override)
                }
                val ins = meta.insertionsOf(artistId)
                val nextCounts = if (counts != null) JSONObject(counts.toString()) else JSONObject()
                nextCounts.put("tracks", ins.tracks.size)
                nextCounts.put("directAlbums", ins.albums.size)
                dto.put("counts", nextCounts)

                val finalName = dto.optString("name", name)
                artistEntries.add(
                    SearchEntry(
                        id = artistId,
                        dto = dto,
                        key = norm(finalName),
                        titleNorm = norm(finalName)
                    )
                )
            }
        }

        Log.i(
            TAG,
            "AntiCensorSearch: indexed ${trackEntries.size} tracks, ${albumEntries.size} albums, ${artistEntries.size} artists"
        )
        return SearchIndex(trackEntries, albumEntries, artistEntries)
    }

    fun merge(url: String?, root: Any, meta: MetaData): Boolean {
        if (root !is JSONObject) return false
        val body = root.optJSONObject("result") ?: root
        val results = body.optJSONArray("results")

        val page = param(url, "page")
        if (page != null && page != "0") return false

        val text = param(url, "text") ?: body.optString("text", "")
        val queryNorm = norm(text)
        if (queryNorm.isEmpty()) return false
        val words = queryNorm.split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return false

        val typeParam = param(url, "type")
        val requestedTypes = HashSet<String>()
        if (!typeParam.isNullOrBlank() && typeParam != "all") {
            for (part in typeParam.split(',')) {
                val t = part.trim()
                if (t.isNotEmpty()) requestedTypes.add(t)
            }
        }
        val filterParam = param(url, "filter") ?: ""
        fun want(t: String): Boolean {
            val matchesFilter = filterParam.isEmpty() || filterParam == "top" || filterParam == t
            val matchesType = requestedTypes.isEmpty() || requestedTypes.contains(t)
            return matchesFilter && matchesType
        }
        if (!want("artist") && !want("track") && !want("album")) return false

        val index = try {
            rebuildAsync().get(10, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            return false
        }

        val comparator = compareBy<SearchEntry> { entry ->
            when {
                entry.titleNorm == queryNorm -> 0
                entry.titleNorm.startsWith(queryNorm) -> 1
                else -> 2
            }
        }

        if (results == null) {
            var changed = false
            if (want("artist")) {
                val arr = body.optJSONObject("artists")?.optJSONArray("results")
                if (arr != null && prependEntries(arr, topMatches(index.artists, words, comparator, 3), false)) {
                    changed = true
                }
            }
            if (want("track")) {
                val arr = body.optJSONObject("tracks")?.optJSONArray("results")
                if (arr != null) {
                    val asString = arr.length() > 0 && arr.optJSONObject(0)?.opt("id") is String
                    if (prependEntries(arr, topMatches(index.tracks, words, comparator, 10), asString)) {
                        changed = true
                    }
                }
            }
            if (want("album")) {
                val arr = body.optJSONObject("albums")?.optJSONArray("results")
                if (arr != null && prependEntries(arr, topMatches(index.albums, words, comparator, 5), false)) {
                    changed = true
                }
            }
            return changed
        }

        val trackIdAsString = resultsTrackIdIsString(results)
        val toInsert = ArrayList<JSONObject>()

        if (want("artist")) {
            for (entry in topMatches(index.artists, words, comparator, 3)) {
                if (!hasResult(results, "artist", entry.id)) {
                    toInsert.add(
                        JSONObject()
                            .put("type", "artist")
                            .put("artist", JSONObject(entry.dto.toString()))
                    )
                }
            }
        }
        if (want("track")) {
            for (entry in topMatches(index.tracks, words, comparator, 10)) {
                if (!hasResult(results, "track", entry.id)) {
                    val dto = JSONObject(entry.dto.toString())
                    if (trackIdAsString) {
                        dto.put("id", entry.id)
                    }
                    toInsert.add(
                        JSONObject()
                            .put("type", "track")
                            .put("track", dto)
                    )
                }
            }
        }
        if (want("album")) {
            for (entry in topMatches(index.albums, words, comparator, 5)) {
                if (!hasResult(results, "album", entry.id)) {
                    toInsert.add(
                        JSONObject()
                            .put("type", "album")
                            .put("album", JSONObject(entry.dto.toString()))
                    )
                }
            }
        }

        if (toInsert.isEmpty()) return false

        val insertPos = if (results.length() > 0 && requestedTypes.isEmpty()) 1 else 0
        val merged = ArrayList<Any?>(results.length() + toInsert.size)
        for (i in 0 until results.length()) {
            merged.add(results.opt(i))
        }
        val clampedPos = insertPos.coerceIn(0, merged.size)
        merged.addAll(clampedPos, toInsert)

        val outArr = JSONArray()
        for (item in merged) outArr.put(item)
        body.put("results", outArr)
        return true
    }

    private fun prependEntries(target: JSONArray, entries: List<SearchEntry>, idAsString: Boolean): Boolean {
        if (entries.isEmpty()) return false
        val existingIds = HashSet<String>()
        for (i in 0 until target.length()) {
            val obj = target.optJSONObject(i) ?: continue
            existingIds.add(AntiCensorJsonPatcher.idOf(obj))
        }
        val toAdd = ArrayList<JSONObject>()
        for (entry in entries) {
            if (existingIds.contains(entry.id)) continue
            val dto = JSONObject(entry.dto.toString())
            if (idAsString) dto.put("id", entry.id)
            toAdd.add(dto)
        }
        if (toAdd.isEmpty()) return false
        val existing = ArrayList<Any?>(target.length())
        for (i in 0 until target.length()) existing.add(target.opt(i))
        while (target.length() > 0) target.remove(target.length() - 1)
        for (item in toAdd) target.put(item)
        for (item in existing) target.put(item)
        return true
    }

    private fun topMatches(
        entries: List<SearchEntry>,
        words: List<String>,
        comparator: Comparator<SearchEntry>,
        limit: Int
    ): List<SearchEntry> {
        return entries
            .filter { entry -> words.all { entry.key.contains(it) } }
            .sortedWith(comparator)
            .take(limit)
    }

    private fun hasResult(results: JSONArray, type: String, id: String): Boolean {
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            if (r.optString("type", "") != type) continue
            val item = r.optJSONObject(type) ?: continue
            if (AntiCensorJsonPatcher.idOf(item) == id) return true
        }
        return false
    }

    private fun resultsTrackIdIsString(results: JSONArray): Boolean {
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            val t = r.optJSONObject("track") ?: continue
            val rawId = t.opt("id") ?: continue
            return rawId is String
        }
        return false
    }

    private fun artistsOf(artists: JSONArray?): String {
        if (artists == null) return ""
        val names = ArrayList<String>(artists.length())
        for (i in 0 until artists.length()) {
            val name = artists.optJSONObject(i)?.optString("name", "")?.trim().orEmpty()
            if (name.isNotEmpty()) names.add(name)
        }
        return names.joinToString(", ")
    }

    private fun param(url: String?, key: String): String? {
        if (url.isNullOrEmpty()) return null
        val qIdx = url.indexOf('?')
        if (qIdx < 0 || qIdx + 1 >= url.length) return null
        val query = url.substring(qIdx + 1).substringBefore('#')
        for (pair in query.split('&')) {
            val eqIdx = pair.indexOf('=')
            val k = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            if (k == key) {
                val v = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
                return try {
                    URLDecoder.decode(v, "UTF-8")
                } catch (_: Throwable) {
                    v
                }
            }
        }
        return null
    }
}
