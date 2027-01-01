package io.github.windyx0.yamusiclsposed.anticensor

import android.app.Application
import android.util.Log
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.Reader
import java.io.StringReader
import java.nio.ByteBuffer
import java.security.Key
import java.util.Collections
import java.util.WeakHashMap
import java.util.regex.Pattern
import javax.crypto.Cipher

object AntiCensorHooks {
    private const val TAG = "YaMusicLsposed"
    private const val JSON_BUFFER_LIMIT = 0x800000 // 8 MB

    private val TRACK_ID_PATTERN = Pattern.compile("[?&]trackId=(\\d+)")
    private val ARTIST_EMPTY_PATH = Pattern.compile("artists/[0-9]+/(tracks|blocks/artist-albums|direct-albums|safe-direct-albums)")
    private val LYRICS_PATH_PATTERN = Pattern.compile("^tracks/([0-9]+)(?::[0-9]+)?/lyrics$")

    val lastUrl = ThreadLocal<String>()
    private val pendingBody = ThreadLocal<String>()
    private val passthroughCiphers = Collections.synchronizedMap(WeakHashMap<Cipher, Boolean>())

    @Volatile private var started = false

    fun install(classLoader: ClassLoader) {
        try {
            hookFileInfo(classLoader)
        } catch (t: Throwable) {
            Log.e(TAG, "AntiCensor: hookFileInfo failed: ${t.message}")
        }
        try {
            hookErrorRescue(classLoader)
        } catch (t: Throwable) {
            Log.e(TAG, "AntiCensor: hookErrorRescue failed: ${t.message}")
        }
        try {
            hookJsonReader(classLoader)
        } catch (t: Throwable) {
            Log.e(TAG, "AntiCensor: hookJsonReader failed: ${t.message}")
        }
        try {
            hookCacheInsertFix(classLoader)
        } catch (t: Throwable) {
            Log.e(TAG, "AntiCensor: hookCacheInsertFix failed: ${t.message}")
        }
        try {
            hookCipherPassthrough()
        } catch (t: Throwable) {
            Log.e(TAG, "AntiCensor: hookCipherPassthrough failed: ${t.message}")
        }
        try {
            hookS3AuthStrip(classLoader)
        } catch (t: Throwable) {
            Log.e(TAG, "AntiCensor: hookS3AuthStrip failed: ${t.message}")
        }
        try {
            hookCleartextLoopback(classLoader)
        } catch (t: Throwable) {
            Log.e(TAG, "AntiCensor: hookCleartextLoopback failed: ${t.message}")
        }
    }

    fun onApplicationCreate(app: Application) {
        synchronized(this) {
            if (started) return
            started = true
        }
        AntiCensorConfig.init(app)
        AntiCensorLyricsFallback.init(app)
        AntiCensorLikes.start(app)
        AntiCensorCatalog.start(app)
        if (AntiCensorConfig.enabled) {
            AntiCensorCacheCleaner.cleanOnStartup(app)
        }
    }

    private fun hookFileInfo(classLoader: ClassLoader) {
        val responseClass = XposedHelpers.findClass("retrofit2.Response", classLoader)
        var hooked = 0
        for (ctor in responseClass.declaredConstructors) {
            if (ctor.parameterTypes.size == 3) {
                XposedBridge.hookMethod(ctor, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!AntiCensorConfig.enabled) return
                        val body = param.args[1] ?: return
                        val rawResp = param.args[0]?.toString() ?: return
                        if (!rawResp.contains("file-info")) return
                        try {
                            val trackId = trackIdOf(rawResp) ?: return
                            val replacementUrl = AntiCensorCatalog.urlFor(trackId) ?: return
                            val patched = AntiCensorFileInfoPatcher.patch(body, replacementUrl)
                            if (patched > 0) {
                                Log.i(TAG, "AntiCensor: replaced track $trackId -> $replacementUrl")
                            }
                        } catch (t: Throwable) {
                            Log.e(TAG, "AntiCensor: file-info patch error: ${t.message}")
                        }
                    }
                })
                hooked++
            }
        }
        Log.i(TAG, "AntiCensor: hookFileInfo installed ($hooked)")
    }

    private fun hookErrorRescue(classLoader: ClassLoader) {
        val retrofitResponse = XposedHelpers.findClass("retrofit2.Response", classLoader)
        val okHttpResponseClass = retrofitResponse.declaredConstructors
            .firstOrNull { it.parameterTypes.size == 3 }
            ?.parameterTypes
            ?.getOrNull(0)
            ?: throw IllegalStateException("OkHttp Response class not found")

        var hooked = 0
        for (ctor in okHttpResponseClass.declaredConstructors) {
            val codeIdx = ctor.parameterTypes.indexOfFirst { it == Int::class.javaPrimitiveType }
            if (codeIdx < 0) continue

            XposedBridge.hookMethod(ctor, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val code = param.args[codeIdx] as? Int ?: return
                    var reqObj: Any? = null
                    var urlStr: String? = null
                    var rawWithUrl: String? = null

                    for (arg in param.args) {
                        if (arg == null || arg is String || arg is Number) continue
                        val s = arg.toString()
                        if (s.startsWith("Request{") && s.contains("url=")) {
                            reqObj = arg
                            val afterUrl = s.substring(s.indexOf("url=") + 4)
                            val commaIdx = afterUrl.indexOf(',')
                            val braceIdx = afterUrl.indexOf('}')
                            val endIdx = when {
                                commaIdx > 0 && braceIdx > 0 -> minOf(commaIdx, braceIdx)
                                commaIdx > 0 -> commaIdx
                                braceIdx > 0 -> braceIdx
                                else -> afterUrl.length
                            }
                            urlStr = afterUrl.substring(0, endIdx)
                            lastUrl.set(urlStr)
                            rawWithUrl = s
                            break
                        }
                    }

                    if (!AntiCensorConfig.enabled) return

                    if (urlStr != null && urlStr.contains("/lyrics/") &&
                        (urlStr.contains("s3.spb.sprinthost.ru") ||
                            urlStr.contains("raw.githubusercontent.com") ||
                            urlStr.contains("127.0.0.1"))
                    ) {
                        Log.i(TAG, "AntiCensor: external lyrics HTTP $code -> $urlStr")
                    }

                    if (urlStr != null && urlStr.contains("/likes/tracks/")) {
                        try {
                            val likeBody = AntiCensorLikes.onRequest(urlStr, reqObj, code)
                            if (likeBody != null) {
                                param.args[codeIdx] = 200
                                pendingBody.set(likeBody)
                                return
                            }
                        } catch (t: Throwable) {
                            Log.e(TAG, "AntiCensor: likes rescue error: ${t.message}")
                        }
                    }

                    if (code in 200..299) return

                    if (rawWithUrl == null) {
                        for (arg in param.args) {
                            if (arg == null || arg is String || arg is Number) continue
                            val s = arg.toString()
                            if (s.contains("url=")) {
                                rawWithUrl = s
                                break
                            }
                        }
                    }
                    if (rawWithUrl == null) return

                    val rescued = rescueBody(rawWithUrl, code) ?: return
                    param.args[codeIdx] = 200
                    pendingBody.set(rescued)
                }
            })
            hooked++
        }
        Log.i(TAG, "AntiCensor: hookErrorRescue installed ($hooked)")
    }

    private fun hookJsonReader(classLoader: ClassLoader) {
        val jsonReaderClass = XposedHelpers.findClass("com.google.gson.stream.JsonReader", classLoader)
        val ctor = XposedHelpers.findConstructorExact(jsonReaderClass, Reader::class.java)
        XposedBridge.hookMethod(ctor, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                var reader = param.args[0] as? Reader ?: return
                if (reader is StringReader) return
                if (reader.javaClass.name.startsWith("com.google.gson.")) return

                val url = lastUrl.get()
                val rescued = pendingBody.get()?.also { pendingBody.remove() }
                if (!AntiCensorConfig.enabled && rescued == null) return

                if (rescued != null) {
                    try {
                        reader.close()
                    } catch (_: IOException) {
                    }
                    reader = StringReader(rescued)
                }

                val sb = StringBuilder()
                val buf = CharArray(16 * 1024)
                try {
                    while (true) {
                        val n = reader.read(buf)
                        if (n <= 0) break
                        sb.append(buf, 0, n)
                        if (sb.length > JSON_BUFFER_LIMIT) {
                            param.args[0] = PrefixedReader(sb.toString(), reader)
                            return
                        }
                    }
                } catch (e: IOException) {
                    param.args[0] = PrefixedReader(sb.toString(), FailingReader(e))
                    return
                }

                var text = sb.toString()
                if (text.trim().isEmpty()) {
                    val emptyScaffold = emptyFor(url)
                    if (emptyScaffold == null) {
                        param.args[0] = StringReader(text)
                        return
                    }
                    text = emptyScaffold
                }

                val shouldInspect = AntiCensorJsonPatcher.interesting(text) || (
                    url != null && (
                        url.contains("/artists/") ||
                            url.contains("collection/sync") ||
                            url.contains("/search") ||
                            url.contains("/albums/") ||
                            url.contains("/lyrics")
                        )
                    )

                val patched = if (shouldInspect) {
                    try {
                        AntiCensorJsonPatcher.patch(text, url)
                    } catch (t: Throwable) {
                        Log.e(TAG, "AntiCensor: JSON patch failed: ${t.message}")
                        null
                    }
                } else {
                    null
                }

                param.args[0] = StringReader(patched ?: text)
            }
        })
        Log.i(TAG, "AntiCensor: hookJsonReader installed")
    }

    private fun hookCacheInsertFix(classLoader: ClassLoader) {
        val sqliteProgram = XposedHelpers.findClassIfExists(
            "io.requery.android.database.sqlite.SQLiteProgram",
            classLoader
        ) ?: run {
            Log.i(TAG, "AntiCensor: SQLiteProgram not found, skipping CacheInsertFix")
            return
        }

        val prefixFrom = "INSERT OR ABORT INTO `tracks_cache`"
        val prefixTo = "INSERT OR REPLACE INTO `tracks_cache`"
        var hooked = 0

        for (ctor in sqliteProgram.declaredConstructors) {
            val strIdx = ctor.parameterTypes.indexOfFirst { it == String::class.java }
            if (strIdx < 0) continue
            XposedBridge.hookMethod(ctor, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val sql = param.args[strIdx] as? String ?: return
                    if (sql.startsWith(prefixFrom)) {
                        param.args[strIdx] = prefixTo + sql.substring(prefixFrom.length)
                    }
                }
            })
            hooked++
        }
        Log.i(TAG, "AntiCensor: hookCacheInsertFix installed ($hooked)")
    }

    private fun hookCipherPassthrough() {
        val initHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val keyObj = param.args.getOrNull(1) as? Key ?: return
                val cipher = param.thisObject as? Cipher ?: return
                val encoded = keyObj.encoded
                if (encoded != null && (
                        encoded.contentEquals(AntiCensorConfig.MAGIC_KEY_HEX_BYTES) ||
                            encoded.contentEquals(AntiCensorConfig.MAGIC_KEY_RAW_BYTES)
                        )
                ) {
                    passthroughCiphers[cipher] = true
                } else if (passthroughCiphers.isNotEmpty()) {
                    passthroughCiphers.remove(cipher)
                }
            }
        }

        val dataHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (passthroughCiphers.isEmpty()) return
                val cipher = param.thisObject as? Cipher ?: return
                if (!passthroughCiphers.containsKey(cipher)) return
                param.result = copyCipherArgs(param.args)
            }
        }

        for (method in Cipher::class.java.declaredMethods) {
            when (method.name) {
                "init" -> if (method.parameterTypes.size >= 2) {
                    XposedBridge.hookMethod(method, initHook)
                }
                "update", "doFinal" -> if (method.parameterTypes.isNotEmpty()) {
                    XposedBridge.hookMethod(method, dataHook)
                }
            }
        }
        Log.i(TAG, "AntiCensor: hookCipherPassthrough installed")
    }

    private fun hookS3AuthStrip(classLoader: ClassLoader) {
        val retrofitResponse = XposedHelpers.findClass("retrofit2.Response", classLoader)
        val okHttpResponseClass = retrofitResponse.declaredConstructors
            .firstOrNull { it.parameterTypes.size == 3 }
            ?.parameterTypes
            ?.getOrNull(0)
            ?: throw IllegalStateException("OkHttp Response class not found")

        val responseCtor = okHttpResponseClass.declaredConstructors
            .filter { it.parameterTypes.size >= 5 }
            .maxByOrNull { it.parameterTypes.size }
            ?: okHttpResponseClass.declaredConstructors.maxByOrNull { it.parameterTypes.size }
            ?: throw IllegalStateException("OkHttp Response constructor not found")

        val okHttpRequestClass = responseCtor.parameterTypes.getOrNull(0)
            ?: throw IllegalStateException("OkHttp Request class not found")

        var hooked = 0
        for (ctor in okHttpRequestClass.declaredConstructors) {
            val params = ctor.parameterTypes
            if (params.size < 3) continue

            var headersIdx = -1
            var namesAndValuesField: java.lang.reflect.Field? = null
            for (i in params.indices) {
                val p = params[i]
                if (p.isPrimitive || p == String::class.java || Map::class.java.isAssignableFrom(p)) continue
                val field = p.declaredFields.firstOrNull { it.type == Array<String>::class.java }
                if (field != null) {
                    headersIdx = i
                    field.isAccessible = true
                    namesAndValuesField = field
                    break
                }
            }
            if (headersIdx < 0 || namesAndValuesField == null) continue

            val headersClass = params[headersIdx]
            val headersCtor = headersClass.declaredConstructors.firstOrNull {
                it.parameterTypes.size == 1 && it.parameterTypes[0] == Array<String>::class.java
            }?.apply { isAccessible = true }
            val capturedHeadersIdx = headersIdx
            val capturedField = namesAndValuesField

            XposedBridge.hookMethod(ctor, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!AntiCensorConfig.enabled) return
                    var urlStr: String? = null
                    val arg0 = param.args.getOrNull(0)?.toString()
                    if (arg0 != null && arg0.contains("://")) {
                        urlStr = arg0
                    } else {
                        for (arg in param.args) {
                            val s = arg?.toString() ?: continue
                            if (s.contains("://")) {
                                urlStr = s
                                break
                            }
                        }
                    }
                    if (urlStr == null) return
                    if (!urlStr.contains("s3.spb.sprinthost.ru") &&
                        !urlStr.contains("raw.githubusercontent.com") &&
                        !urlStr.contains("127.0.0.1")
                    ) {
                        return
                    }

                    val headersObj = param.args.getOrNull(capturedHeadersIdx) ?: return
                    val arr = try {
                        capturedField.get(headersObj) as? Array<*> ?: return
                    } catch (_: Throwable) {
                        return
                    }

                    var hasAuth = false
                    var i = 0
                    while (i + 1 < arr.size) {
                        val key = arr[i] as? String
                        if (key != null && key.equals("Authorization", ignoreCase = true)) {
                            hasAuth = true
                            break
                        }
                        i += 2
                    }
                    if (!hasAuth) return

                    val kept = ArrayList<String>(arr.size)
                    i = 0
                    while (i + 1 < arr.size) {
                        val key = arr[i] as? String
                        val value = arr[i + 1] as? String
                        if (key != null && value != null && !key.equals("Authorization", ignoreCase = true)) {
                            kept.add(key)
                            kept.add(value)
                        }
                        i += 2
                    }
                    val filtered = kept.toTypedArray()
                    try {
                        if (headersCtor != null) {
                            param.args[capturedHeadersIdx] = headersCtor.newInstance(filtered)
                        } else {
                            capturedField.set(headersObj, filtered)
                        }
                        Log.i(TAG, "AntiCensor: stripped Authorization for $urlStr")
                    } catch (t: Throwable) {
                        Log.e(TAG, "AntiCensor: failed to strip Authorization: ${t.message}")
                    }
                }
            })
            hooked++
        }
        Log.i(TAG, "AntiCensor: hookS3AuthStrip installed ($hooked)")
    }

    private fun hookCleartextLoopback(classLoader: ClassLoader) {
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (param.args.size == 1) {
                    val host = param.args[0] as? String
                    if (host == "127.0.0.1" || host == "localhost") {
                        param.result = true
                    }
                }
            }
        }
        var hooked = 0
        val targets = listOfNotNull(
            XposedHelpers.findClassIfExists("android.security.NetworkSecurityPolicy", null),
            XposedHelpers.findClassIfExists("android.security.net.config.ConfigNetworkSecurityPolicy", null),
            XposedHelpers.findClassIfExists("android.security.net.config.ConfigNetworkSecurityPolicy", classLoader)
        ).distinct()
        for (cls in targets) {
            try {
                val results = XposedBridge.hookAllMethods(cls, "isCleartextTrafficPermitted", hook)
                hooked += results.size
            } catch (_: Throwable) {
            }
        }
        Log.i(TAG, "AntiCensor: hookCleartextLoopback installed ($hooked)")
    }

    internal fun syntheticLyricId(trackId: String): Int {
        val parsed = trackId.toLongOrNull() ?: return 1
        val mod = (parsed % 1_000_000_000L).toInt()
        return if (mod > 0) mod else 1
    }

    private fun copyCipherArgs(args: Array<Any?>): Any {
        val first = args[0]
        if (first is ByteBuffer) {
            val out = args[1] as ByteBuffer
            val n = first.remaining()
            out.put(first)
            return n
        }
        val input = first as ByteArray
        val inOffset = if (args.size > 1) args[1] as Int else 0
        val inLen = if (args.size > 2) args[2] as Int else input.size
        if (args.size <= 3) {
            return input.copyOfRange(inOffset, inOffset + inLen)
        }
        val output = args[3] as ByteArray
        val outOffset = if (args.size > 4) args[4] as Int else 0
        System.arraycopy(input, inOffset, output, outOffset, inLen)
        return inLen
    }

    private fun rescueBody(rawWithUrl: String, code: Int): String? {
        if (rawWithUrl.contains("file-info")) {
            val trackId = trackIdOf(rawWithUrl) ?: return null
            val replacementUrl = AntiCensorCatalog.urlFor(trackId) ?: return null
            Log.i(TAG, "AntiCensor: rescuing track $trackId after HTTP $code")
            return buildSyntheticFileInfo(trackId, replacementUrl)
        }
        val cleaned = if (rawWithUrl.contains("url=")) {
            rawWithUrl.substringAfter("url=").substringBefore(',').substringBefore('}')
        } else {
            rawWithUrl
        }
        val path = AntiCensorArtistPatcher.pathOf(cleaned)
        if (path != null) {
            val lm = LYRICS_PATH_PATTERN.matcher(path)
            if (lm.matches()) {
                val trackId = lm.group(1) ?: return null
                val lyr = AntiCensorCatalog.lyricsOf(trackId)
                if (lyr != null) {
                    Log.i(TAG, "AntiCensor: rescuing lyrics for track $trackId after HTTP $code -> ${lyr.url}")
                    return buildSyntheticLyrics(trackId, lyr.url, "F_ckCensor")
                }
                val format = queryParam(cleaned, "format") ?: "LRC"
                val durationMs = queryParam(cleaned, "durationMs")?.toLongOrNull() ?: 0L
                val fb = AntiCensorLyricsFallback.resolve(trackId, format, durationMs)
                if (fb != null) {
                    Log.i(TAG, "AntiCensor: rescuing lyrics for track $trackId via ${fb.source} -> ${fb.downloadUrl}")
                    return buildSyntheticLyrics(trackId, fb.downloadUrl, fb.source)
                }
            }
        }
        return emptyFor(rawWithUrl)
    }

    private fun queryParam(url: String, key: String): String? {
        val qIdx = url.indexOf('?')
        if (qIdx < 0 || qIdx + 1 >= url.length) return null
        val query = url.substring(qIdx + 1).substringBefore('#')
        for (pair in query.split('&')) {
            val eqIdx = pair.indexOf('=')
            val k = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            if (k == key) {
                return if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
            }
        }
        return null
    }

    private fun buildSyntheticLyrics(trackId: String, downloadUrl: String, sourceName: String = "F_ckCensor"): String {
        val payload = JSONObject()
            .put("downloadUrl", downloadUrl)
            .put("lyricId", syntheticLyricId(trackId))
            .put("externalLyricId", trackId)
            .put("writers", JSONArray())
            .put(
                "major",
                JSONObject()
                    .put("id", 560)
                    .put("name", sourceName)
                    .put("prettyName", sourceName)
            )
        return JSONObject()
            .put(
                "invocationInfo",
                JSONObject()
                    .put("hostname", "fkc")
                    .put("req-id", "fkc")
                    .put("exec-duration-millis", 0)
            )
            .put("result", payload)
            .toString()
    }

    private fun buildSyntheticFileInfo(trackId: String, replacementUrl: String): String {
        val info = JSONObject()
            .put("trackId", trackId)
            .put("realId", trackId)
            .put("quality", "nq")
            .put("codec", "mp3")
            .put("bitrate", 320)
            .put("transport", "encraw")
            .put("key", AntiCensorConfig.MAGIC_KEY)
            .put("url", replacementUrl)
            .put("urls", JSONArray().put(replacementUrl))
            .put("gain", false)

        val root = JSONObject(info.toString())
        root.put(
            "invocationInfo",
            JSONObject()
                .put("hostname", "fkc")
                .put("req-id", "fkc")
                .put("exec-duration-millis", 0)
        )
        root.put(
            "result",
            JSONObject()
                .put("downloadInfo", info)
                .put("fileInfo", info)
        )
        root.put("downloadInfo", info)
        root.put("fileInfo", info)
        return root.toString()
    }

    private fun emptyFor(rawUrl: String?): String? {
        if (rawUrl.isNullOrEmpty()) return null
        val cleaned = if (rawUrl.contains("url=")) {
            rawUrl.substringAfter("url=").substringBefore(',').substringBefore('}')
        } else {
            rawUrl
        }
        val path = AntiCensorArtistPatcher.pathOf(cleaned) ?: return null
        if (!ARTIST_EMPTY_PATH.matcher(path).matches()) return null

        val parts = path.split('/')
        val artistId = parts.getOrNull(1) ?: return null
        val ins = AntiCensorCatalog.getMeta().insertionsOf(artistId)
        return when {
            path.endsWith("/tracks") && ins.tracks.isNotEmpty() ->
                "{\"pager\":{\"page\":0,\"perPage\":0,\"total\":0},\"tracks\":[]}"
            path.endsWith("/artist-albums") && ins.albums.isNotEmpty() ->
                "{\"items\":[]}"
            path.endsWith("direct-albums") && ins.albums.isNotEmpty() ->
                "{\"albums\":[],\"pager\":{\"page\":0,\"perPage\":20,\"total\":0}}"
            else -> null
        }
    }

    private fun trackIdOf(raw: String?): String? {
        if (raw == null) return null
        val m = TRACK_ID_PATTERN.matcher(raw)
        return if (m.find()) m.group(1) else null
    }

    private class PrefixedReader(
        private val prefix: String,
        private val rest: Reader
    ) : Reader() {
        private var pos = 0

        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            if (pos < prefix.length) {
                val count = minOf(len, prefix.length - pos)
                prefix.toCharArray(cbuf, off, pos, pos + count)
                pos += count
                return count
            }
            return rest.read(cbuf, off, len)
        }

        override fun close() {
            rest.close()
        }
    }

    private class FailingReader(private val error: IOException) : Reader() {
        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            throw error
        }

        override fun close() {
        }
    }
}
