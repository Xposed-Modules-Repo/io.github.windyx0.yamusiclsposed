package io.github.windyx0.yamusiclsposed.anticensor

import android.util.Log
import io.github.windyx0.yamusiclsposed.MainHook
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Collections
import java.util.LinkedHashMap

object AntiCensorApiClient {
    private const val TAG = "YaMusicLsposed"
    private const val API_BASE = "https://api.music.yandex.net/"

    private val trackCache = boundedCache(4000)
    private val albumCache = boundedCache(1000)
    private val artistCache = boundedCache(1000)

    fun fetchTracks(ids: Collection<String>): Map<String, JSONObject> {
        return fetchBatched("tracks", "track-ids", ids, 100, trackCache)
    }

    fun fetchAlbums(ids: Collection<String>): Map<String, JSONObject> {
        return fetchBatched("albums", "album-ids", ids, 50, albumCache)
    }

    fun fetchArtists(ids: Collection<String>): Map<String, JSONObject> {
        return fetchBatched("artists", "artist-ids", ids, 50, artistCache)
    }

    private fun boundedCache(maxSize: Int): MutableMap<String, JSONObject> {
        return Collections.synchronizedMap(object : LinkedHashMap<String, JSONObject>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject>?): Boolean {
                return size > maxSize
            }
        })
    }

    private fun fetchBatched(
        endpoint: String,
        paramName: String,
        ids: Collection<String>,
        chunkSize: Int,
        cache: MutableMap<String, JSONObject>
    ): Map<String, JSONObject> {
        val result = LinkedHashMap<String, JSONObject>()
        val missing = LinkedHashSet<String>()
        for (raw in ids) {
            val id = raw.substringBefore(':').trim()
            if (id.isEmpty()) continue
            val cached = cache[id]
            if (cached != null) {
                result[id] = safeCopy(cached)
            } else {
                missing.add(id)
            }
        }
        if (missing.isEmpty()) return result

        val missingList = missing.toList()
        var idx = 0
        while (idx < missingList.size) {
            val end = minOf(idx + chunkSize, missingList.size)
            val batch = missingList.subList(idx, end)
            idx = end

            val arr = request(endpoint, paramName, batch.joinToString(",")) ?: continue
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.opt("id")?.toString()?.substringBefore(':') ?: continue
                if (id.isEmpty()) continue
                cache[id] = safeCopy(obj)
                result[id] = safeCopy(obj)
            }
        }
        return result
    }

    private fun request(endpoint: String, paramName: String, value: String): JSONArray? {
        val token = MainHook.cachedToken?.takeIf { it.isNotBlank() }
        if (token != null) {
            val (code, arr) = executeRequest(endpoint, paramName, value, token)
            if (arr != null) return arr
            if (code == 401 || code == 403) {
                return executeRequest(endpoint, paramName, value, null).second
            }
            return null
        }
        return executeRequest(endpoint, paramName, value, null).second
    }

    private fun executeRequest(
        endpoint: String,
        paramName: String,
        value: String,
        token: String?
    ): Pair<Int, JSONArray?> {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL("$API_BASE$endpoint").openConnection() as HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (!token.isNullOrBlank()) {
                conn.setRequestProperty("Authorization", "OAuth $token")
            }

            val body = "$paramName=${URLEncoder.encode(value, "UTF-8")}".toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(body) }

            val code = conn.responseCode
            if (code !in 200..299) {
                return Pair(code, null)
            }
            val resp = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var n: Int
                while (input.read(buf).also { n = it } != -1) {
                    out.write(buf, 0, n)
                }
                out.toString("UTF-8")
            }
            val trimmed = resp.trim()
            val arr = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> JSONObject(trimmed).optJSONArray("result")
                else -> null
            }
            Pair(code, arr)
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensorApiClient $endpoint error: ${e.message}")
            Pair(-1, null)
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun safeCopy(obj: JSONObject): JSONObject = JSONObject(obj.toString())
}
