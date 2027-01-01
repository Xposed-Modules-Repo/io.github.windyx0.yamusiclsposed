package io.github.windyx0.yamusiclsposed.anticensor

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Locale
import java.util.TimeZone

object AntiCensorArtistPatcher {
    private const val API_PREFIX = "https://api.music.yandex.net/"

    private data class AlbumPageState(val page: Int, val lastDateMs: Long?)

    private val albumPages = Collections.synchronizedMap(HashMap<String, AlbumPageState>())

    fun pathOf(url: String?): String? {
        if (url.isNullOrEmpty()) return null
        var cleaned = url.substringBefore('?').substringBefore('#')
        val prefixIdx = cleaned.indexOf(API_PREFIX)
        if (prefixIdx >= 0) {
            cleaned = cleaned.substring(prefixIdx + API_PREFIX.length)
        } else {
            val schemeIdx = cleaned.indexOf("://")
            if (schemeIdx >= 0) {
                val slashIdx = cleaned.indexOf('/', schemeIdx + 3)
                cleaned = if (slashIdx >= 0) cleaned.substring(slashIdx + 1) else ""
            }
        }
        return cleaned.trimStart('/')
    }

    fun route(url: String?, root: Any, meta: MetaData): Boolean {
        val path = pathOf(url) ?: return false
        if (!path.startsWith("artists/")) return false
        val parts = path.split('/')
        if (parts.size < 3) return false
        val artistId = parts[1]
        if (!artistId.matches(Regex("[0-9]+"))) return false

        val insertions = meta.insertionsOf(artistId)
        if (insertions.tracks.isEmpty() && insertions.albums.isEmpty()) return false

        val body = resultOf(root) ?: return false
        return when (val section = parts[2]) {
            "tracks" -> insertTracks(artistId, body, meta)
            "track-ids" -> insertTrackIds(artistId, body, meta)
            "direct-albums", "safe-direct-albums" -> insertAlbums(artistId, body, url, meta)
            "blocks" -> {
                if (parts.size > 3 && parts[3] == "artist-albums") {
                    patchAlbumBlock(artistId, body, meta)
                } else {
                    false
                }
            }
            "skeletons" -> {
                val addedTracks = ensureTracksBlock(artistId, body, meta)
                val addedAlbums = ensureAlbumsBlock(artistId, body, meta)
                addedTracks || addedAlbums
            }
            else -> {
                if (section.isEmpty()) false else false
            }
        }
    }

    private fun resultOf(root: Any): JSONObject? {
        if (root !is JSONObject) return null
        return root.optJSONObject("result") ?: root
    }

    private fun trackInsertions(artistId: String, meta: MetaData): List<ArtistInsertion> {
        val ins = meta.insertionsOf(artistId).tracks
        if (ins.isEmpty()) return emptyList()
        val popularArr = meta.artists[artistId]?.optJSONObject("__fckCensor")?.optJSONArray("popular")
            ?: return ins
        val rankMap = HashMap<String, Int>(popularArr.length())
        for (i in 0 until popularArr.length()) {
            val id = popularArr.opt(i)?.toString() ?: continue
            if (!rankMap.containsKey(id)) rankMap[id] = i
        }
        val fallbackRank = rankMap.size + 1
        return ins.withIndex()
            .sortedWith(compareBy({ rankMap[it.value.releaseId] ?: fallbackRank }, { it.index }))
            .map { it.value }
    }

    private fun insertTracks(artistId: String, body: JSONObject, meta: MetaData): Boolean {
        val pager = body.optJSONObject("pager")
        if (pager != null && pager.optInt("page", 0) > 0) return false

        var tracks = body.optJSONArray("tracks")
        if (tracks == null) {
            if (pager == null) return false
            tracks = JSONArray()
            body.put("tracks", tracks)
        }

        val missing = trackInsertions(artistId, meta).filter { !containsId(tracks, it.releaseId) }
        if (missing.isEmpty()) return false

        val realIds = missing.map { it.releaseId }.filter { !AntiCensorConfig.isCustomId(it) }
        val fetched = if (realIds.isNotEmpty()) AntiCensorApiClient.fetchTracks(realIds) else emptyMap()

        val list = toList(tracks)
        var added = 0
        for (item in missing) {
            val dto = if (AntiCensorConfig.isCustomId(item.releaseId)) {
                AntiCensorJsonPatcher.customTrackDto(item.releaseId, meta)
            } else {
                fetched[item.releaseId]?.let { JSONObject(it.toString()) }
            }
            if (dto != null) {
                insertAt(list, dto, item.index)
                added++
            }
        }
        if (added == 0) return false

        val outArr = JSONArray()
        for (item in list) outArr.put(item)
        body.put("tracks", outArr)

        if (pager != null) {
            pager.put("total", pager.optInt("total", 0) + added)
            val perPage = pager.optInt("perPage", 0)
            if (perPage < list.size) {
                pager.put("perPage", list.size)
            }
        }
        return true
    }

    private fun insertTrackIds(artistId: String, body: JSONObject, meta: MetaData): Boolean {
        val key = when {
            body.optJSONArray("trackIds") != null -> "trackIds"
            body.optJSONArray("ids") != null -> "ids"
            else -> return false
        }
        val arr = body.optJSONArray(key) ?: return false
        val asNumber = arr.length() > 0 && arr.opt(0) is Number
        val list = toList(arr)
        var changed = false

        for (item in trackInsertions(artistId, meta)) {
            val id = item.releaseId
            if (list.any { AntiCensorJsonPatcher.idOf(it) == id }) continue
            val value: Any = if (asNumber) id.toLongOrNull() ?: id else id
            insertAt(list, value, item.index)
            changed = true
        }
        if (!changed) return false

        val outArr = JSONArray()
        for (item in list) outArr.put(item)
        body.put(key, outArr)
        return true
    }

    private fun insertAlbums(artistId: String, body: JSONObject, url: String?, meta: MetaData): Boolean {
        val albums = body.optJSONArray("albums") ?: return false
        val pager = body.optJSONObject("pager")
        val page = pager?.optInt("page", 0) ?: 0
        val size = maxOf(pager?.optInt("perPage", albums.length()) ?: albums.length(), 1)
        val total = pager?.optInt("total", 0) ?: 0
        val isLast = pager == null || albums.length() < size || ((page + 1).toLong() * size.toLong()) >= total.toLong()
        val byYear = url == null || url.contains("sort-by=year")

        val list = toList(albums)
        val prevState = albumPages[artistId]
        val prevDate = when {
            page == 0 -> Long.MAX_VALUE
            prevState != null && prevState.page == page - 1 -> prevState.lastDateMs
            else -> null
        }
        val dates = list.mapNotNull { albumDateMs(it as? JSONObject) }
        val lastDate = dates.lastOrNull()
        albumPages[artistId] = AlbumPageState(page, lastDate)

        val allMissing = meta.insertionsOf(artistId).albums.filter { !containsId(albums, it.releaseId) }
        if (allMissing.isEmpty()) return false

        val fixed = if (page == 0) allMissing.filter { it.index != null } else emptyList()
        val dated = allMissing.filter { it.index == null }
        val idsToFetch = (fixed + dated).map { it.releaseId }
        val fetched = AntiCensorApiClient.fetchAlbums(idsToFetch)

        var changed = false
        for (ins in fixed) {
            val raw = fetched[ins.releaseId] ?: continue
            val dto = JSONObject(raw.toString())
            AntiCensorJsonPatcher.applyAlbumObject(dto, meta)
            if (dto.has("error")) continue
            insertAt(list, dto, ins.index)
            changed = true
        }
        for (ins in dated) {
            val raw = fetched[ins.releaseId] ?: continue
            val dto = JSONObject(raw.toString())
            AntiCensorJsonPatcher.applyAlbumObject(dto, meta)
            if (dto.has("error")) continue
            val d = albumDateMs(dto)
            if (!byYear) {
                if (page == 0) {
                    list.add(dto)
                    changed = true
                }
                continue
            }
            val fits = prevDate != null && if (d == null) {
                isLast
            } else {
                d < prevDate && (lastDate == null || d >= lastDate || isLast)
            }
            if (fits) {
                insertByDate(list, dto, d)
                changed = true
            }
        }

        if (changed) {
            val outArr = JSONArray()
            for (item in list) outArr.put(item)
            body.put("albums", outArr)
        }
        if (pager != null && allMissing.isNotEmpty()) {
            pager.put("total", pager.optInt("total", 0) + allMissing.size)
            changed = true
        }
        return changed
    }

    private fun patchAlbumBlock(artistId: String, body: JSONObject, meta: MetaData): Boolean {
        val items = body.optJSONArray("items") ?: return false
        var changed = false

        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val data = item.optJSONObject("data") ?: continue
            val album = data.optJSONObject("album") ?: continue
            val albumId = AntiCensorJsonPatcher.idOf(album)
            val spoof = AntiCensorJsonPatcher.albumSpoof(albumId, meta) ?: continue

            spoof.optString("title", "").takeIf { it.isNotEmpty() }?.let {
                album.put("title", it)
                changed = true
            }
            spoof.optString("coverUri", "").takeIf { it.isNotEmpty() }?.let { uri ->
                val cover = album.optJSONObject("cover") ?: JSONObject()
                cover.put("uri", uri)
                album.put("cover", cover)
                changed = true
            }
            spoof.optJSONArray("artists")?.takeIf { it.length() > 0 }?.let {
                data.put("artists", JSONArray(it.toString()))
                changed = true
            }
            spoof.optString("releaseDate", "").takeIf { it.isNotEmpty() }?.let {
                data.put("releaseDate", it)
                changed = true
            }
        }

        val existingIds = HashSet<String>()
        for (i in 0 until items.length()) {
            val album = items.optJSONObject(i)?.optJSONObject("data")?.optJSONObject("album") ?: continue
            existingIds.add(AntiCensorJsonPatcher.idOf(album))
        }

        val missing = meta.insertionsOf(artistId).albums.filter { !existingIds.contains(it.releaseId) }
        if (missing.isEmpty()) return changed

        val fetched = AntiCensorApiClient.fetchAlbums(missing.map { it.releaseId })
        val list = toList(items)
        for (ins in missing) {
            val raw = fetched[ins.releaseId] ?: continue
            val dto = JSONObject(raw.toString())
            AntiCensorJsonPatcher.applyAlbumObject(dto, meta)
            if (dto.has("error")) continue
            val albumItem = buildAlbumBlockItem(dto)
            if (ins.index != null) {
                insertAt(list, albumItem, ins.index)
            } else {
                insertByDateItem(list, albumItem, albumDateMs(dto))
            }
            changed = true
        }

        if (changed) {
            val outArr = JSONArray()
            for (item in list) outArr.put(item)
            body.put("items", outArr)
        }
        return changed
    }

    private fun buildAlbumBlockItem(album: JSONObject): JSONObject {
        val coverUri = album.optString("coverUri", "")
            .ifEmpty { album.optJSONObject("cover")?.optString("uri", "").orEmpty() }
        val albumObj = JSONObject()
            .put("id", album.opt("id"))
            .put("title", album.optString("title", ""))
            .put("cover", JSONObject().put("uri", coverUri))
            .put(
                "contentRestrictions",
                JSONObject()
                    .put("available", true)
                    .put("disclaimers", JSONArray())
            )
        val artistsOut = JSONArray()
        val artists = album.optJSONArray("artists")
        if (artists != null) {
            for (i in 0 until artists.length()) {
                val a = artists.optJSONObject(i) ?: continue
                val copy = JSONObject()
                    .put("id", a.opt("id"))
                    .put("name", a.optString("name", ""))
                    .put("various", a.optBoolean("various", false))
                a.optJSONObject("cover")?.let { copy.put("cover", JSONObject(it.toString())) }
                artistsOut.put(copy)
            }
        }
        val dataObj = JSONObject()
            .put("album", albumObj)
            .put("artists", artistsOut)
        val releaseDate = album.optString("releaseDate", "").takeIf { it.isNotEmpty() }
            ?: album.optInt("year", 0).takeIf { it > 0 }?.let { "$it-01-01T12:00:00.000Z" }
        if (releaseDate != null) {
            dataObj.put("releaseDate", releaseDate)
        }
        return JSONObject()
            .put("type", "album_item")
            .put("data", dataObj)
    }

    private fun ensureTracksBlock(artistId: String, body: JSONObject, meta: MetaData): Boolean {
        if (meta.insertionsOf(artistId).tracks.isEmpty()) return false
        val rootBlocks = body.optJSONArray("blocks") ?: return false
        val lists = ArrayList<JSONArray>()
        val byType = HashMap<String, JSONObject>()
        scanBlocks(rootBlocks, lists, byType)
        if (byType.containsKey("ARTIST_POPULAR_TRACKS")) return false

        val block = JSONObject()
            .put("id", "artist_popular_tracks")
            .put("type", "ARTIST_POPULAR_TRACKS")
            .put(
                "data",
                JSONObject()
                    .put("title", "Популярные треки")
                    .put("showPolicy", "SHOW_AND_LOAD")
                    .put(
                        "viewAllAction",
                        JSONObject()
                            .put("deeplink", "yandexmusic://artist/$artistId/all/tracks")
                            .put("weblink", "/artist/$artistId/tracks")
                    )
                    .put(
                        "source",
                        JSONObject()
                            .put("uri", "/artists/$artistId/tracks")
                            .put("countWeb", 0)
                            .put("count", 0)
                    )
            )

        val wrapper = byType["ARTIST_POPULAR_TRACKS_AND_RELEASES"]
        if (wrapper != null) {
            val data = wrapper.optJSONObject("data") ?: JSONObject().also { wrapper.put("data", it) }
            val subBlocks = data.optJSONArray("blocks") ?: JSONArray().also { data.put("blocks", it) }
            insertInto(subBlocks, 0, block)
            return true
        }

        val targetList = lists.firstOrNull { arr ->
            hasBlockType(arr, "FAMILIAR_YOU_AND_ARTIST_PICK") || hasBlockType(arr, "ARTIST_ALBUMS")
        } ?: lists.firstOrNull() ?: return false

        val wrappedBlock = JSONObject()
            .put("id", "artist_popular_tracks_and_releases")
            .put("type", "ARTIST_POPULAR_TRACKS_AND_RELEASES")
            .put("data", JSONObject().put("blocks", JSONArray().put(block)))
        insertInto(targetList, 0, wrappedBlock)
        return true
    }

    private fun ensureAlbumsBlock(artistId: String, body: JSONObject, meta: MetaData): Boolean {
        if (meta.insertionsOf(artistId).albums.isEmpty()) return false
        val rootBlocks = body.optJSONArray("blocks") ?: return false
        val lists = ArrayList<JSONArray>()
        val byType = HashMap<String, JSONObject>()
        scanBlocks(rootBlocks, lists, byType)
        if (byType.containsKey("ARTIST_ALBUMS")) return false

        val targetList = lists.firstOrNull { arr ->
            hasBlockType(arr, "ARTIST_POPULAR_TRACKS_AND_RELEASES") || hasBlockType(arr, "FAMILIAR_YOU_AND_ARTIST_PICK")
        } ?: lists.firstOrNull() ?: return false

        val afterIdx = listOf("FAMILIAR_YOU_AND_ARTIST_PICK", "ARTIST_POPULAR_TRACKS_AND_RELEASES")
            .map { indexOfBlockType(targetList, it) }
            .firstOrNull { it >= 0 }
        val insertIdx = if (afterIdx != null) afterIdx + 1 else minOf(1, targetList.length())

        val block = JSONObject()
            .put("id", "artist_albums")
            .put("type", "ARTIST_ALBUMS")
            .put(
                "data",
                JSONObject()
                    .put("title", "Популярные альбомы")
                    .put("showPolicy", "SHOW_AND_LOAD")
                    .put(
                        "viewAllAction",
                        JSONObject()
                            .put("deeplink", "yandexmusic://artist/$artistId/all/albums")
                            .put("weblink", "/artist/$artistId/albums")
                    )
                    .put(
                        "source",
                        JSONObject()
                            .put("uri", "/artists/$artistId/blocks/artist-albums")
                            .put("countWeb", 0)
                            .put("count", 0)
                    )
            )
        insertInto(targetList, insertIdx, block)
        return true
    }

    private fun scanBlocks(
        blocks: JSONArray?,
        lists: MutableList<JSONArray>,
        byType: MutableMap<String, JSONObject>
    ) {
        if (blocks == null) return
        lists.add(blocks)
        for (i in 0 until blocks.length()) {
            val block = blocks.optJSONObject(i) ?: continue
            val type = block.optString("type", "")
            if (type.isNotEmpty() && !byType.containsKey(type)) {
                byType[type] = block
            }
            val data = block.optJSONObject("data") ?: continue
            val tabs = data.optJSONArray("tabs")
            if (tabs != null) {
                for (j in 0 until tabs.length()) {
                    val tab = tabs.optJSONObject(j) ?: continue
                    scanBlocks(tab.optJSONArray("blocks"), lists, byType)
                }
            }
            scanBlocks(data.optJSONArray("blocks"), lists, byType)
        }
    }

    private fun hasBlockType(arr: JSONArray, type: String): Boolean = indexOfBlockType(arr, type) >= 0

    private fun indexOfBlockType(arr: JSONArray, type: String): Int {
        for (i in 0 until arr.length()) {
            if (arr.optJSONObject(i)?.optString("type", "") == type) return i
        }
        return -1
    }

    private fun insertInto(arr: JSONArray, index: Int, value: Any) {
        val list = toList(arr)
        val clamped = index.coerceIn(0, list.size)
        list.add(clamped, value)
        while (arr.length() > 0) arr.remove(arr.length() - 1)
        for (item in list) arr.put(item)
    }

    private fun insertAt(list: MutableList<Any?>, item: Any, index: Int?) {
        val raw = index ?: -1
        val pos = if (raw < 0) list.size + raw + 1 else raw
        list.add(pos.coerceIn(0, list.size), item)
    }

    private fun insertByDate(list: MutableList<Any?>, item: JSONObject, dateMs: Long?) {
        val pos = if (dateMs == null) {
            list.size
        } else {
            val idx = list.indexOfFirst {
                val other = albumDateMs(it as? JSONObject)
                other != null && other < dateMs
            }
            if (idx >= 0) idx else list.size
        }
        list.add(pos, item)
    }

    private fun insertByDateItem(list: MutableList<Any?>, item: JSONObject, dateMs: Long?) {
        val pos = if (dateMs == null) {
            list.size
        } else {
            val idx = list.indexOfFirst {
                val other = albumDateMs((it as? JSONObject)?.optJSONObject("data"))
                other != null && other < dateMs
            }
            if (idx >= 0) idx else list.size
        }
        list.add(pos, item)
    }

    private fun albumDateMs(obj: JSONObject?): Long? {
        if (obj == null) return null
        val releaseDate = obj.optString("releaseDate", "")
        if (releaseDate.isNotEmpty()) {
            val parsed = parseIsoDate(releaseDate)
            if (parsed != null) return parsed
        }
        val year = obj.optInt("year", 0)
        if (year > 1900) {
            return parseIsoDate("$year-01-01")
        }
        return null
    }

    private fun parseIsoDate(raw: String): Long? {
        val datePart = raw.take(10)
        return try {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            sdf.parse(datePart)?.time
        } catch (_: Throwable) {
            null
        }
    }

    private fun containsId(arr: JSONArray, id: String): Boolean {
        for (i in 0 until arr.length()) {
            if (AntiCensorJsonPatcher.idOf(arr.opt(i)) == id) return true
        }
        return false
    }

    private fun toList(arr: JSONArray): MutableList<Any?> {
        val list = ArrayList<Any?>(arr.length())
        for (i in 0 until arr.length()) {
            list.add(arr.opt(i))
        }
        return list
    }
}
