package io.github.windyx0.yamusiclsposed.anticensor

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.regex.Pattern

object AntiCensorJsonPatcher {
    private const val TAG = "YaMusicLsposed"
    private val ALBUM_WITH_TRACKS_PATTERN = Pattern.compile("^albums/([0-9]+)/with-tracks$")
    private val TRACK_LYRICS_PATTERN = Pattern.compile("^tracks/([0-9]+)(?::[0-9]+)?/lyrics$")

    fun interesting(body: String): Boolean {
        return body.length > 2 && (
            body.contains("\"durationMs\"") ||
                body.contains("\"albums\"") ||
                body.contains("\"trackCount\"") ||
                body.contains("\"volumes\"") ||
                body.contains("not-found") ||
                (body.contains("\"downloadUrl\"") && body.contains("\"lyricId\""))
            )
    }

    fun patch(body: String, url: String?): String? {
        if (!AntiCensorConfig.enabled) return null
        val meta = AntiCensorCatalog.getMeta()
        val value = try {
            JSONTokener(body).nextValue()
        } catch (_: Throwable) {
            return null
        }
        if (value !is JSONObject && value !is JSONArray) return null

        val path = AntiCensorArtistPatcher.pathOf(url)
        if (path != null && value is JSONObject) {
            val lm = TRACK_LYRICS_PATTERN.matcher(path)
            if (lm.matches()) {
                val trackId = lm.group(1) ?: return null
                val lyr = AntiCensorCatalog.lyricsOf(trackId)
                if (lyr != null) {
                    value.remove("error")
                    if (!value.has("invocationInfo")) {
                        value.put(
                            "invocationInfo",
                            JSONObject()
                                .put("hostname", "fkc")
                                .put("req-id", "fkc")
                                .put("exec-duration-millis", 0)
                        )
                    }
                    val target = value.optJSONObject("result") ?: JSONObject().also {
                        value.put("result", it)
                    }
                    target.put("downloadUrl", lyr.url)
                    target.put("lyricId", AntiCensorHooks.syntheticLyricId(trackId))
                    target.put("externalLyricId", trackId)
                    target.put("writers", JSONArray())
                    target.put(
                        "major",
                        JSONObject()
                            .put("id", 560)
                            .put("name", "F_ckCensor")
                            .put("prettyName", "F_ckCensor")
                    )
                    Log.i(TAG, "AntiCensor: replaced lyrics for track $trackId -> ${lyr.url}")
                    return value.toString()
                }
            }
        }

        val changed = intArrayOf(0)
        val twinBudget = intArrayOf(4)
        try {
            if (AntiCensorArtistPatcher.route(url, value, meta)) {
                changed[0]++
            }
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensorJsonPatcher artist route error: ${e.message}")
        }

        if (path == "collection/sync" && value is JSONObject) {
            try {
                val inner = value.optJSONObject("result") ?: value
                if (AntiCensorLikes.mergeSync(inner)) {
                    changed[0]++
                }
            } catch (e: Throwable) {
                Log.e(TAG, "AntiCensorJsonPatcher likes mergeSync error: ${e.message}")
            }
        }

        if (path != null && path.startsWith("search")) {
            try {
                if (AntiCensorSearch.merge(url, value, meta)) {
                    changed[0]++
                }
            } catch (e: Throwable) {
                Log.e(TAG, "AntiCensorJsonPatcher search merge error: ${e.message}")
            }
        }

        if (path != null && value is JSONObject) {
            val m = ALBUM_WITH_TRACKS_PATTERN.matcher(path)
            if (m.matches()) {
                val albumId = m.group(1)
                if (albumId != null) {
                    val inner = value.optJSONObject("result") ?: value
                    if (inner.has("error") && meta.albums.containsKey(albumId)) {
                        if (!inner.has("id") || inner.isNull("id")) {
                            inner.put("id", albumId.toLongOrNull() ?: albumId)
                        }
                        reviveAlbum(inner, albumId, meta)
                        changed[0]++
                    }
                    val richHint = when {
                        url?.contains("richTracks=true") == true -> true
                        url?.contains("richTracks=false") == true -> false
                        else -> null
                    }
                    if (applyAlbumVolumes(inner, albumId, meta, richHint)) {
                        changed[0]++
                    }
                }
            }
        }

        walk(value, 0, meta, changed, twinBudget)
        return if (changed[0] > 0) value.toString() else null
    }

    private fun walk(node: Any?, depth: Int, meta: MetaData, changed: IntArray, twinBudget: IntArray) {
        if (node == null || depth > 14) return
        if (node is JSONArray) {
            for (i in 0 until node.length()) {
                walk(node.opt(i), depth + 1, meta, changed, twinBudget)
            }
            return
        }
        if (node !is JSONObject) return

        var isAlbumWithVolumes = false
        if (node.has("id") && !node.isNull("id")) {
            try {
                when {
                    isTrackDto(node) -> if (applyTrack(node, meta, twinBudget)) changed[0]++
                    isAlbumDto(node) || isGoneAlbum(node, meta) -> {
                        if (applyAlbum(node, meta)) changed[0]++
                        if (isAlbumDto(node) && node.optJSONArray("volumes") != null) {
                            isAlbumWithVolumes = true
                        }
                    }
                    isArtistDto(node) -> if (applyArtist(node, meta)) changed[0]++
                }
            } catch (e: Throwable) {
                Log.e(TAG, "AntiCensorJsonPatcher walk error: ${e.message}")
            }
        }

        val keys = node.keys()
        while (keys.hasNext()) {
            val child = node.opt(keys.next())
            if (child is JSONObject || child is JSONArray) {
                walk(child, depth + 1, meta, changed, twinBudget)
            }
        }

        if (isAlbumWithVolumes) {
            try {
                if (unblockAlbumIfHasReplacedTrack(node)) changed[0]++
            } catch (e: Throwable) {
                Log.e(TAG, "AntiCensorJsonPatcher album unblock error: ${e.message}")
            }
        }
    }

    fun applyTrackObject(track: JSONObject, meta: MetaData) {
        try {
            applyTrack(track, meta, intArrayOf(0))
        } catch (_: Throwable) {
        }
    }

    fun applyAlbumObject(album: JSONObject, meta: MetaData) {
        try {
            applyAlbum(album, meta)
        } catch (_: Throwable) {
        }
    }

    private fun unblockAlbumIfHasReplacedTrack(album: JSONObject): Boolean {
        val volumes = album.optJSONArray("volumes") ?: return false
        var hasReplaced = false
        var totalTracks = 0
        for (i in 0 until volumes.length()) {
            val vol = volumes.optJSONArray(i) ?: continue
            totalTracks += vol.length()
            for (j in 0 until vol.length()) {
                val t = vol.optJSONObject(j) ?: continue
                if (t.optBoolean("available", false) && AntiCensorCatalog.urlFor(idOf(t)) != null) {
                    hasReplaced = true
                }
            }
        }
        if (!hasReplaced) return false

        val needsUnblock = !album.optBoolean("available", true) ||
            !album.optBoolean("availableForPremiumUsers", true) ||
            !album.optBoolean("availableForMobile", true) ||
            album.has("error") ||
            album.optInt("trackCount", 0) == 0 ||
            hasBlockingModalDisclaimer(album)
        if (!needsUnblock) return false

        album.put("available", true)
        album.put("availableForPremiumUsers", true)
        album.put("availableForMobile", true)
        album.remove("error")
        stripBlockingDisclaimers(album)
        if (album.optInt("trackCount", 0) == 0 && totalTracks > 0) {
            album.put("trackCount", totalTracks)
        }
        return true
    }

    private fun applyTrack(track: JSONObject, meta: MetaData, twinBudget: IntArray): Boolean {
        val id = idOf(track)
        val rawSpoof = meta.tracks[id]
        val spoof = withoutMeta(rawSpoof)
        var replacementUrl = AntiCensorCatalog.urlFor(id)
        if (replacementUrl == null && twinBudget[0] > 0) {
            val blocked = !track.optBoolean("available", true) ||
                track.has("error") ||
                hasBlockingModalDisclaimer(track)
            if (blocked) {
                twinBudget[0]--
                val title = track.optString("title", "")
                val artistIds = HashSet<String>()
                val artistNames = HashSet<String>()
                val aArr = track.optJSONArray("artists")
                if (aArr != null) {
                    for (i in 0 until aArr.length()) {
                        val a = aArr.optJSONObject(i) ?: continue
                        val aid = a.opt("id")?.toString()?.substringBefore(':') ?: ""
                        if (aid.isNotEmpty()) artistIds.add(aid)
                        val name = a.optString("name", "").trim()
                        if (name.isNotEmpty()) artistNames.add(name)
                    }
                }
                val durationMs = track.optLong("durationMs", 0L)
                replacementUrl = AntiCensorCatalog.resolveBlockedTwin(id, title, artistIds, artistNames, durationMs)
            }
        }
        val hasReplacement = replacementUrl != null
        var changed = false

        if (spoof.length() > 0 || hasReplacement) {
            if (spoof.has("coverUri") && !spoof.has("ogImage")) {
                spoof.put("ogImage", spoof.opt("coverUri"))
            }
            if (assign(track, spoof)) changed = true
        }

        if (hasReplacement) {
            if (!track.optBoolean("available", true) || !track.optBoolean("availableForPremiumUsers", true) || track.has("error")) {
                track.put("available", true)
                track.put("availableForPremiumUsers", true)
                track.remove("error")
                changed = true
            }
        }

        val artists = track.optJSONArray("artists")
        if (artists != null) {
            for (i in 0 until artists.length()) {
                val a = artists.optJSONObject(i) ?: continue
                if (applyArtist(a, meta)) changed = true
            }
        }

        val trackTitleForMeta = track.optString("title", "")
        if (id.isNotEmpty() && trackTitleForMeta.isNotEmpty()) {
            val artistNames = ArrayList<String>()
            val aForMeta = track.optJSONArray("artists")
            if (aForMeta != null) {
                for (i in 0 until aForMeta.length()) {
                    val name = aForMeta.optJSONObject(i)?.optString("name", "")?.trim().orEmpty()
                    if (name.isNotEmpty()) artistNames.add(name)
                }
            }
            AntiCensorLyricsFallback.rememberTrack(
                id,
                trackTitleForMeta,
                artistNames,
                track.optLong("durationMs", 0L)
            )
        }

        val lyr = AntiCensorCatalog.lyricsOf(id)
        if (lyr != null) {
            track.put("lyricsAvailable", true)
            track.put(
                "lyricsInfo",
                JSONObject()
                    .put("hasAvailableTextLyrics", true)
                    .put("hasAvailableSyncLyrics", lyr.isSync)
            )
            changed = true
        } else {
            val info = track.optJSONObject("lyricsInfo")
            val hasAnyLyrics = track.optBoolean("lyricsAvailable", false) ||
                info?.optBoolean("hasAvailableTextLyrics", false) == true ||
                info?.optBoolean("hasAvailableSyncLyrics", false) == true
            if (!hasAnyLyrics) {
                track.put("lyricsAvailable", true)
                track.put(
                    "lyricsInfo",
                    JSONObject()
                        .put("hasAvailableTextLyrics", true)
                        .put("hasAvailableSyncLyrics", true)
                )
                changed = true
            }
        }

        var albums = track.optJSONArray("albums")
        val movedTo = meta.trackAlbums[id]
        val spoofHasAlbums = (spoof.optJSONArray("albums")?.length() ?: 0) > 0
        var shouldInheritAlbum = spoofHasAlbums

        if ((albums == null || albums.length() == 0) && movedTo != null) {
            val albumObj = JSONObject()
                .put("id", movedTo.toLongOrNull() ?: movedTo)
                .put("title", "")
                .put("available", true)
            val asObj = albumSpoof(movedTo, meta)
            if (asObj != null) {
                assign(albumObj, asObj)
            }
            val pos = trackPositionIn(movedTo, id, meta)
            if (pos != null) {
                albumObj.put("trackPosition", JSONObject().put("volume", pos[0]).put("index", pos[1]))
            }
            albums = JSONArray().put(albumObj)
            track.put("albums", albums)
            shouldInheritAlbum = true
            changed = true
        } else if (albums != null && movedTo != null && !spoofHasAlbums) {
            var alreadyInMoved = false
            for (i in 0 until albums.length()) {
                if (idOf(albums.opt(i)) == movedTo) {
                    alreadyInMoved = true
                    break
                }
            }
            if (!alreadyInMoved) {
                val albumObj = JSONObject()
                    .put("id", movedTo.toLongOrNull() ?: movedTo)
                    .put("title", "")
                    .put("available", true)
                val asObj = albumSpoof(movedTo, meta)
                if (asObj != null) assign(albumObj, asObj)
                val pos = trackPositionIn(movedTo, id, meta)
                if (pos != null) {
                    albumObj.put("trackPosition", JSONObject().put("volume", pos[0]).put("index", pos[1]))
                }
                albums = JSONArray().put(albumObj)
                track.put("albums", albums)
                shouldInheritAlbum = true
                changed = true
            }
        }

        if (albums != null) {
            for (i in 0 until albums.length()) {
                val a = albums.optJSONObject(i) ?: continue
                if (hasReplacement) {
                    if (!a.optBoolean("available", true) || !a.optBoolean("availableForPremiumUsers", true) ||
                        !a.optBoolean("availableForMobile", true) || a.has("error") || hasBlockingModalDisclaimer(a)
                    ) {
                        a.put("available", true)
                        a.put("availableForPremiumUsers", true)
                        a.put("availableForMobile", true)
                        a.remove("error")
                        stripBlockingDisclaimers(a)
                        changed = true
                    }
                }
                if (applyAlbum(a, meta)) {
                    shouldInheritAlbum = true
                    changed = true
                }
            }

            if (shouldInheritAlbum) {
                for (i in 0 until albums.length()) {
                    val a = albums.optJSONObject(i) ?: continue
                    val uri = a.optJSONObject("cover")?.optString("uri", "").orEmpty()
                        .ifEmpty { a.optString("coverUri", "") }
                        .ifEmpty { a.optString("ogImage", "") }
                    if (!spoof.has("coverUri") && !spoof.has("ogImage") && uri.isNotEmpty()) {
                        if (track.optString("coverUri", "") != uri) {
                            track.put("coverUri", uri)
                            track.put("ogImage", uri)
                            changed = true
                        }
                    }
                    val fc = fcOf(meta.albums[idOf(a)])
                    if (!spoof.has("artists") && fc?.optBoolean("replaceArtistsInAlbumVolumes", false) == true) {
                        val aArtists = a.optJSONArray("artists")
                        if (aArtists != null && aArtists.length() > 0) {
                            track.put("artists", JSONArray(aArtists.toString()))
                            changed = true
                        }
                    }
                }
            }
        }

        if (hasReplacement && AntiCensorConfig.markReplacedTitles) {
            val title = track.optString("title", "")
            val marked = markReplacementTitle(title)
            if (marked != title) {
                track.put("title", marked)
                changed = true
            }
        }

        if (hasReplacement && track.optBoolean("available", false)) {
            if (stripBlockingDisclaimers(track)) {
                changed = true
            }
        }

        return changed
    }

    private fun isBlockingDisclaimer(item: Any?): Boolean {
        val s = item?.toString() ?: return false
        return s == "modal" || s.startsWith("modal:") || s.contains(AntiCensorConfig.RKN_DISCLAIMER)
    }

    private fun hasBlockingModalDisclaimer(obj: JSONObject): Boolean {
        val arr = obj.optJSONArray("disclaimers")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                if (isBlockingDisclaimer(arr.opt(i))) return true
            }
        }
        val crArr = obj.optJSONObject("contentRestrictions")?.optJSONArray("disclaimers")
        if (crArr != null) {
            for (i in 0 until crArr.length()) {
                if (isBlockingDisclaimer(crArr.opt(i))) return true
            }
        }
        return false
    }

    private fun stripBlockingDisclaimers(obj: JSONObject): Boolean {
        var changed = false
        val arr = obj.optJSONArray("disclaimers")
        if (arr != null && arr.length() > 0) {
            val out = JSONArray()
            var removed = false
            for (i in 0 until arr.length()) {
                val item = arr.opt(i) ?: continue
                if (isBlockingDisclaimer(item)) {
                    removed = true
                } else {
                    out.put(item)
                }
            }
            if (removed) {
                obj.put("disclaimers", out)
                changed = true
            }
        }
        val cr = obj.optJSONObject("contentRestrictions")
        if (cr != null) {
            if (cr.has("available") && !cr.optBoolean("available", true)) {
                cr.put("available", true)
                changed = true
            }
            val crArr = cr.optJSONArray("disclaimers")
            if (crArr != null && crArr.length() > 0) {
                val out = JSONArray()
                var removed = false
                for (i in 0 until crArr.length()) {
                    val item = crArr.opt(i) ?: continue
                    if (isBlockingDisclaimer(item)) {
                        removed = true
                    } else {
                        out.put(item)
                    }
                }
                if (removed) {
                    cr.put("disclaimers", out)
                    changed = true
                }
            }
        }
        return changed
    }

    private fun applyAlbum(album: JSONObject, meta: MetaData): Boolean {
        val id = idOf(album)
        val spoof = albumSpoof(id, meta)
        var changed = false

        if (spoof != null && album.has("error")) {
            reviveAlbum(album, id, meta)
            changed = true
        }
        if (spoof != null && assign(album, spoof)) {
            changed = true
        }

        val volumes = album.optJSONArray("volumes")
        if (volumes != null && volumes.length() == 1) {
            val vol0 = volumes.optJSONArray(0)
            if (vol0 != null && vol0.length() == 1) {
                val trackId = idOf(vol0.opt(0))
                val tSpoof = meta.tracks[trackId]
                if (tSpoof != null) {
                    for (key in arrayOf("coverUri", "title", "artists")) {
                        if (tSpoof.has(key)) {
                            album.put(key, deepCopy(tSpoof.opt(key)))
                            changed = true
                        }
                    }
                }
            }
        }
        return changed
    }

    private fun applyAlbumVolumes(
        album: JSONObject,
        albumId: String,
        meta: MetaData,
        richHint: Boolean?
    ): Boolean {
        val rawVolumes = meta.albums[albumId]?.optJSONArray("volumes") ?: return false

        val volumeIds = ArrayList<List<String>>(rawVolumes.length())
        val allIds = ArrayList<String>()
        for (i in 0 until rawVolumes.length()) {
            val vol = rawVolumes.optJSONArray(i) ?: continue
            val ids = ArrayList<String>(vol.length())
            for (j in 0 until vol.length()) {
                val tid = idOf(vol.opt(j))
                if (tid.isNotEmpty()) ids.add(tid)
            }
            volumeIds.add(ids)
            allIds.addAll(ids)
        }
        if (allIds.isEmpty()) return false

        val existingVolumes = album.optJSONArray("volumes")
        val have = HashMap<String, JSONObject>()
        var detectedRich = richHint ?: false

        if (existingVolumes != null) {
            for (i in 0 until existingVolumes.length()) {
                val vol = existingVolumes.optJSONArray(i) ?: continue
                for (j in 0 until vol.length()) {
                    val obj = vol.optJSONObject(j) ?: continue
                    if (richHint == null && obj.has("title")) detectedRich = true
                    val tid = idOf(obj)
                    if (tid.isNotEmpty()) have[tid] = obj
                }
            }
        }

        val outVolumes = JSONArray()
        if (detectedRich) {
            val missing = allIds.filter { !have.containsKey(it) }
            val missingReal = missing.filter { !AntiCensorConfig.isCustomId(it) }
            val missingCustom = missing.filter { AntiCensorConfig.isCustomId(it) }

            for (cid in missingCustom) {
                customTrackDto(cid, meta)?.let { have[cid] = it }
            }
            if (missingReal.isNotEmpty()) {
                for ((tid, dto) in AntiCensorApiClient.fetchTracks(missingReal)) {
                    have[tid] = dto
                }
            }
            if (allIds.any { !have.containsKey(it) }) return false

            for (ids in volumeIds) {
                val volArr = JSONArray()
                for (tid in ids) volArr.put(have[tid])
                outVolumes.put(volArr)
            }
        } else {
            for (ids in volumeIds) {
                val volArr = JSONArray()
                for (tid in ids) {
                    val idVal: Any = tid.toLongOrNull() ?: tid
                    volArr.put(JSONObject().put("id", idVal))
                }
                outVolumes.put(volArr)
            }
        }

        album.put("volumes", outVolumes)
        album.put("trackCount", allIds.size)
        val pager = album.optJSONObject("pager")
        if (pager != null) {
            pager.put("page", 0)
            pager.put("perPage", maxOf(pager.optInt("perPage", 0), allIds.size))
            pager.put("total", allIds.size)
        }
        return true
    }

    private fun applyArtist(artist: JSONObject, meta: MetaData): Boolean {
        val id = idOf(artist)
        val override = meta.artists[id] ?: return false
        return assignWithoutMeta(artist, override)
    }

    fun assignWithoutMeta(target: JSONObject, source: JSONObject): Boolean {
        return assign(target, withoutMeta(source))
    }

    fun albumSpoof(id: String, meta: MetaData): JSONObject? {
        val raw = meta.albums[id] ?: return null
        val a = withoutMeta(raw)
        val volumes = a.optJSONArray("volumes")
        if (volumes != null) {
            var count = 0
            for (i in 0 until volumes.length()) {
                count += volumes.optJSONArray(i)?.length() ?: 0
            }
            a.put("trackCount", count)
            a.put("type", if (count > 1) "album" else "single")
        }
        a.remove("volumes")
        val coverUri = a.optString("coverUri", "")
        if (coverUri.isNotEmpty()) {
            if (!a.has("ogImage")) a.put("ogImage", coverUri)
            if (!a.has("cover")) a.put("cover", JSONObject().put("uri", coverUri))
        }
        if (!a.has("year") && a.has("releaseDate")) {
            val yearStr = a.optString("releaseDate", "").take(4)
            yearStr.toIntOrNull()?.let { a.put("year", it) }
        } else if (!a.has("releaseDate") && a.has("year")) {
            val year = a.optInt("year", 0)
            if (year > 0) a.put("releaseDate", "$year-01-01T11:00:00.000Z")
        }
        return if (a.length() > 0) a else null
    }

    private fun reviveAlbum(album: JSONObject, id: String, meta: MetaData) {
        album.remove("error")
        if (!album.has("title")) {
            val waveTitle = album.optJSONObject("customWave")?.optString("title", "")?.takeIf { it.isNotEmpty() }
            if (waveTitle != null) album.put("title", waveTitle)
        }
        val fc = fcOf(meta.albums[id])
        val existingArtists = album.optJSONArray("artists")
        if ((existingArtists == null || existingArtists.length() == 0) && fc != null) {
            fc.optJSONArray("trackArtists")?.let {
                album.put("artists", JSONArray(it.toString()))
            }
        }
        putIfAbsent(album, "title", "Без названия")
        putIfAbsent(album, "type", "album")
        putIfAbsent(album, "metaType", "music")
        putIfAbsent(album, "availableForPremiumUsers", true)
        putIfAbsent(album, "availableForMobile", true)
        putIfAbsent(album, "availablePartially", false)
        putIfAbsent(album, "labels", JSONArray())
        putIfAbsent(album, "genre", "")
        putIfAbsent(album, "artists", JSONArray())
        putIfAbsent(album, "trackCount", 0)
        putIfAbsent(album, "likesCount", 0)
        putIfAbsent(album, "recent", false)
        putIfAbsent(album, "veryImportant", false)
        putIfAbsent(album, "bests", JSONArray())
        putIfAbsent(album, "disclaimers", JSONArray())
        putIfAbsent(album, "sortOrder", "asc")
        album.put("available", true)
    }

    fun customTrackDto(id: String, meta: MetaData): JSONObject? {
        if (AntiCensorCatalog.urlFor(id) == null) return null
        val t = meta.tracks[id] ?: JSONObject()
        val albumId = meta.trackAlbums[id]
        val al = albumId?.let { meta.albums[it] } ?: JSONObject()
        val fc = fcOf(al)
        val cover = t.optString("coverUri", "").ifEmpty { al.optString("coverUri", "") }
        val albumArtists = al.optJSONArray("artists")
            ?: fc?.optJSONArray("trackArtists")
            ?: JSONArray()
        val trackArtists = t.optJSONArray("artists") ?: albumArtists

        val albumObj = JSONObject()
            .put("id", albumId?.toLongOrNull() ?: 0L)
            .put("title", al.optString("title", ""))
            .put("type", "album")
            .put("metaType", "music")
            .put("coverUri", cover)
            .put("ogImage", cover)
            .put("artists", JSONArray(albumArtists.toString()))
            .put("labels", JSONArray())
            .put("available", true)
            .put("availableForPremiumUsers", true)
            .put("trackPosition", JSONObject().put("volume", 1).put("index", 1))

        val titleRaw = t.optString("title", "Без названия")
        val title = if (AntiCensorConfig.markReplacedTitles) markReplacementTitle(titleRaw) else titleRaw

        val lyr = AntiCensorCatalog.lyricsOf(id)
        return JSONObject()
            .put("id", id.toLongOrNull() ?: id)
            .put("realId", id)
            .put("title", title)
            .put("available", true)
            .put("availableForPremiumUsers", true)
            .put("availableFullWithoutPermission", true)
            .put("availableForOptions", JSONArray())
            .put("disclaimers", JSONArray())
            .put("storageDir", "")
            .put("durationMs", t.optLong("durationMs", 0L))
            .put("fileSize", 0)
            .put("artists", JSONArray(trackArtists.toString()))
            .put("albums", JSONArray().put(albumObj))
            .put("coverUri", cover)
            .put("ogImage", cover)
            .put("lyricsAvailable", lyr != null)
            .put(
                "lyricsInfo",
                JSONObject()
                    .put("hasAvailableTextLyrics", lyr != null)
                    .put("hasAvailableSyncLyrics", lyr?.isSync == true)
            )
            .put("type", "music")
            .put("rememberPosition", false)
            .put("trackSharingFlag", "COVER_ONLY")
            .put("trackSource", "OWN")
    }

    private fun trackPositionIn(albumId: String, trackId: String, meta: MetaData): IntArray? {
        val vols = meta.albums[albumId]?.optJSONArray("volumes") ?: return null
        for (v in 0 until vols.length()) {
            val vol = vols.optJSONArray(v) ?: continue
            for (i in 0 until vol.length()) {
                if (idOf(vol.opt(i)) == trackId) {
                    return intArrayOf(v + 1, i + 1)
                }
            }
        }
        return null
    }

    private fun isTrackDto(o: JSONObject): Boolean {
        return o.has("title") && (
            o.optJSONArray("albums") != null ||
                o.has("durationMs") ||
                o.has("trackSource") ||
                o.has("storageDir")
            )
    }

    private fun isAlbumDto(o: JSONObject): Boolean {
        return o.has("title") && (
            o.has("trackCount") ||
                o.has("volumes") ||
                o.has("albumType") ||
                o.has("metaType")
            )
    }

    fun isGoneAlbum(o: JSONObject, meta: MetaData): Boolean {
        return o.has("error") && meta.albums.containsKey(idOf(o))
    }

    private fun isArtistDto(o: JSONObject): Boolean {
        return o.has("name") && !o.has("title") && (
            o.has("various") ||
                o.has("composer") ||
                o.has("cover") ||
                o.has("genres") ||
                o.has("counts")
            )
    }

    private fun markReplacementTitle(title: String): String {
        return if (title.isNotEmpty() && !title.endsWith(" *")) "$title *" else title
    }

    private fun withoutMeta(obj: JSONObject?): JSONObject {
        if (obj == null) return JSONObject()
        val copy = JSONObject(obj.toString())
        copy.remove("__fckCensor")
        return copy
    }

    private fun fcOf(obj: JSONObject?): JSONObject? = obj?.optJSONObject("__fckCensor")

    private fun assign(target: JSONObject, source: JSONObject): Boolean {
        var changed = false
        val keys = source.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            target.put(key, deepCopy(source.opt(key)))
            changed = true
        }
        return changed
    }

    private fun putIfAbsent(target: JSONObject, key: String, value: Any) {
        if (!target.has(key) || target.isNull(key)) {
            target.put(key, value)
        }
    }

    fun idOf(obj: Any?): String {
        if (obj == null) return ""
        val raw = if (obj is JSONObject) obj.opt("id") else obj
        return raw?.toString()?.substringBefore(':') ?: ""
    }

    fun deepCopy(value: Any?): Any? {
        return when (value) {
            is JSONObject -> JSONObject(value.toString())
            is JSONArray -> JSONArray(value.toString())
            else -> value
        }
    }
}
