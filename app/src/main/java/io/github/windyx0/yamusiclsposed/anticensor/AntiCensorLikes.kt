package io.github.windyx0.yamusiclsposed.anticensor

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.IdentityHashMap
import java.util.Locale
import java.util.TimeZone
import java.util.regex.Pattern

object AntiCensorLikes {
    private const val TAG = "YaMusicLsposed"
    private const val FILE_NAME = "fkc_likes.json"

    private val ACTION_PATH_PATTERN = Pattern.compile("users/([0-9]+)/likes/tracks/(?:actions/)?(add|add-multiple|remove)$")
    private val SINGLE_REMOVE_PATTERN = Pattern.compile("users/([0-9]+)/likes/tracks/([0-9:]+)/remove$")
    private val PARAM_PATTERN = Pattern.compile("(?:^|[?&])(?:track-ids?|trackIds)=([^&#]+)")
    private val BODY_KEY_PATTERN = Pattern.compile("(?:^|&)(?:track-ids?|trackIds)=([^&]+)")

    private var file: File? = null
    private var likes = JSONObject()
    @Volatile var revision: Int = 1

    @Synchronized
    fun start(context: Context) {
        val f = File(context.filesDir, FILE_NAME)
        file = f
        if (f.isFile && f.length() > 0L) {
            try {
                likes = JSONObject(f.readText(Charsets.UTF_8))
            } catch (e: Throwable) {
                Log.e(TAG, "AntiCensorLikes: failed to load likes: ${e.message}")
                likes = JSONObject()
            }
        }
    }

    fun onRequest(url: String, requestObj: Any?, httpCode: Int): String? {
        val path = AntiCensorArtistPatcher.pathOf(url) ?: return null
        val uid: String
        val op: String
        val entries = ArrayList<String>()

        val actionMatcher = ACTION_PATH_PATTERN.matcher(path)
        val removeMatcher = SINGLE_REMOVE_PATTERN.matcher(path)
        when {
            actionMatcher.matches() -> {
                uid = actionMatcher.group(1) ?: return null
                val action = actionMatcher.group(2) ?: return null
                op = if (action == "remove") "remove" else "add"
            }
            removeMatcher.matches() -> {
                uid = removeMatcher.group(1) ?: return null
                val pathId = decode(removeMatcher.group(2) ?: "")
                if (pathId.isNotEmpty()) entries.add(pathId)
                op = "remove"
            }
            else -> return null
        }

        // Extract IDs from query string
        val qm = PARAM_PATTERN.matcher(url)
        while (qm.find()) {
            addIds(entries, decode(qm.group(1) ?: ""))
        }

        // Extract IDs from OkHttp Request body reflectively
        if (requestObj != null) {
            extractIdsFromRequest(requestObj, entries)
        }

        val customEntries = entries.filter { AntiCensorConfig.isCustomId(it.substringBefore(':')) }
        if (customEntries.isEmpty()) return null

        val meta = AntiCensorCatalog.getMeta()
        for (entry in customEntries) {
            val parts = entry.split(':')
            val id = parts[0]
            val albumId = if (parts.size > 1 && parts[1].isNotEmpty()) {
                parts[1]
            } else {
                meta.trackAlbums[id] ?: ""
            }
            apply(uid, op, id, albumId)
        }

        return if (httpCode !in 200..299) {
            val rev = synchronized(this) { ++revision }
            JSONObject()
                .put(
                    "invocationInfo",
                    JSONObject()
                        .put("hostname", "fkc")
                        .put("req-id", "fkc")
                        .put("exec-duration-millis", 0)
                )
                .put("result", JSONObject().put("revision", rev))
                .put("revision", rev)
                .toString()
        } else {
            null
        }
    }

    fun mergeSync(body: JSONObject): Boolean {
        val values = body.optJSONObject("values") ?: return false
        val likedTracks = values.optJSONObject("likedTracks") ?: return false

        val info = likedTracks.optJSONObject("info")
        if (info != null) {
            synchronized(this) {
                revision = maxOf(revision, info.optInt("revision", 0))
            }
        }

        val likedArr = likedTracks.optJSONObject("values")?.optJSONArray("liked") ?: return false
        val existing = HashSet<String>()
        for (i in 0 until likedArr.length()) {
            val item = likedArr.optJSONObject(i) ?: continue
            val tId = item.opt("trackId")?.toString() ?: continue
            existing.add(tId)
        }

        val toAdd = ArrayList<JSONObject>()
        synchronized(this) {
            val keys = likes.keys()
            while (keys.hasNext()) {
                val uid = keys.next()
                val arr = likes.optJSONArray(uid) ?: continue
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val id = item.optString("id", "")
                    if (id.isEmpty() || existing.contains(id)) continue
                    existing.add(id)
                    val out = JSONObject()
                        .put("trackId", id)
                        .put("timestamp", item.optString("timestamp", nowUtc()))
                    val albumId = item.optString("albumId", "")
                    if (albumId.isNotEmpty()) {
                        out.put("albumId", albumId)
                    }
                    toAdd.add(out)
                }
            }
        }
        if (toAdd.isEmpty()) return false

        val merged = ArrayList<JSONObject>(likedArr.length() + toAdd.size)
        for (i in 0 until likedArr.length()) {
            likedArr.optJSONObject(i)?.let { merged.add(it) }
        }
        merged.addAll(toAdd)
        merged.sortByDescending { parseTimestampMs(it.optString("timestamp", "")) }

        val updated = JSONArray()
        for (item in merged) updated.put(item)
        likedTracks.optJSONObject("values")?.put("liked", updated)
        return true
    }

    @Synchronized
    private fun apply(uid: String, op: String, id: String, albumId: String) {
        val current = likes.optJSONArray(uid)
        val next = JSONArray()
        if (op == "add") {
            val obj = JSONObject()
                .put("id", id)
                .put("albumId", albumId)
                .put("timestamp", nowUtc())
            next.put(obj)
        }
        if (current != null) {
            for (i in 0 until current.length()) {
                val item = current.optJSONObject(i) ?: continue
                if (item.optString("id", "") != id) {
                    next.put(item)
                }
            }
        }
        likes.put(uid, next)
        save()
    }

    private fun save() {
        val f = file ?: return
        try {
            val tmp = File(f.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(likes.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(likes.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensorLikes: failed to save likes: ${e.message}")
        }
    }

    private fun extractIdsFromRequest(requestObj: Any, out: MutableList<String>) {
        try {
            val visited = IdentityHashMap<Any, Boolean>()
            val strings = ArrayList<String>()
            collectBodyStrings(requestObj, 0, visited, strings)
            for (s in strings) {
                val m = BODY_KEY_PATTERN.matcher(s)
                while (m.find()) {
                    addIds(out, decode(m.group(1) ?: ""))
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun collectBodyStrings(
        obj: Any?,
        depth: Int,
        visited: IdentityHashMap<Any, Boolean>,
        strings: MutableList<String>
    ) {
        if (obj == null || depth > 4) return
        if (visited.put(obj, true) != null) return

        when (obj) {
            is String -> {
                if (obj.contains("track")) strings.add(obj)
                return
            }
            is ByteArray -> {
                if (obj.size in 1..16384) {
                    val s = String(obj, Charsets.UTF_8)
                    if (s.contains("track")) strings.add(s)
                }
                return
            }
            is Collection<*> -> {
                for (item in obj) collectBodyStrings(item, depth + 1, visited, strings)
                return
            }
            is Map<*, *> -> {
                for ((k, v) in obj) {
                    val ks = k?.toString() ?: ""
                    if (ks == "track-id" || ks == "track-ids" || ks == "trackIds") {
                        strings.add("$ks=${v ?: ""}")
                    }
                    collectBodyStrings(v, depth + 1, visited, strings)
                }
                return
            }
        }

        val cls = obj.javaClass
        if (cls.isPrimitive || cls.isArray) return
        val name = cls.name
        if (name.startsWith("java.") || name.startsWith("android.") || name.startsWith("kotlin.")) return

        // Try invoking OkHttp RequestBody.writeTo(BufferedSink) using okio.Buffer if available
        if (depth == 0) {
            tryWriteOkHttpBody(obj, strings)
        }

        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            for (field in c.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                try {
                    field.isAccessible = true
                    val v = field.get(obj)
                    collectBodyStrings(v, depth + 1, visited, strings)
                } catch (_: Throwable) {
                }
            }
            c = c.superclass
        }
    }

    private fun tryWriteOkHttpBody(requestObj: Any, strings: MutableList<String>) {
        try {
            val bodyMethod = requestObj.javaClass.methods.firstOrNull {
                it.name == "body" && it.parameterTypes.isEmpty()
            } ?: return
            val body = bodyMethod.invoke(requestObj) ?: return
            val cl = requestObj.javaClass.classLoader ?: return
            val bufferClass = cl.loadClass("okio.Buffer")
            val sinkClass = cl.loadClass("okio.BufferedSink")
            val buffer = bufferClass.getDeclaredConstructor().newInstance()
            val writeTo = body.javaClass.methods.firstOrNull {
                it.name == "writeTo" && it.parameterTypes.size == 1 && it.parameterTypes[0].isAssignableFrom(sinkClass)
            } ?: return
            writeTo.invoke(body, buffer)
            val readUtf8 = bufferClass.methods.firstOrNull {
                it.name == "readUtf8" && it.parameterTypes.isEmpty()
            } ?: return
            val content = readUtf8.invoke(buffer) as? String ?: return
            if (content.contains("track")) {
                strings.add(content)
            }
        } catch (_: Throwable) {
        }
    }

    private fun addIds(out: MutableList<String>, raw: String) {
        for (part in raw.split(',')) {
            val clean = part.trim()
            if (clean.isNotEmpty()) out.add(clean)
        }
    }

    private fun decode(s: String): String {
        return try {
            URLDecoder.decode(s, "UTF-8")
        } catch (_: Throwable) {
            s
        }
    }

    private fun nowUtc(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'+00:00'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }

    private fun parseTimestampMs(ts: String): Long {
        if (ts.isEmpty()) return 0L
        return try {
            val normalized = ts.replace("+00:00", "Z").substringBefore('.')
            val clean = if (normalized.endsWith("Z")) normalized else "${normalized}Z"
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            sdf.parse(clean)?.time ?: 0L
        } catch (_: Throwable) {
            0L
        }
    }
}
