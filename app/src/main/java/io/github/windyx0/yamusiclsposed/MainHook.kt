package io.github.windyx0.yamusiclsposed

import android.accounts.AccountManager
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadata
import android.net.Uri
import android.os.Environment
import android.util.Base64
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.mpatric.mp3agic.ID3v24Tag
import com.mpatric.mp3agic.Mp3File
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.windyx0.yamusiclsposed.anticensor.AntiCensorCatalog
import io.github.windyx0.yamusiclsposed.anticensor.AntiCensorConfig
import io.github.windyx0.yamusiclsposed.anticensor.AntiCensorHooks
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.regex.Pattern
import kotlin.concurrent.thread

data class Config(
    val quality: Int,
    val cover: Boolean,
    val coverSize: String,
    val folderType: String,
    val customFolder: String,
    val manualToken: String,
    val updateChannel: String = "release",
    val audioFormat: String = "MP3", // "MP3", "FLAC", "M4A"
    val antiCensorEnabled: Boolean = true,
    val antiCensorMarkTitle: Boolean = true,
    val antiCensorDownload: Boolean = true
)

fun saveConfig(activity: Activity, config: Config) {
    val prefs = activity.getSharedPreferences("YaMusicDL_Prefs", Context.MODE_PRIVATE)
    prefs.edit()
        .putInt("quality", config.quality)
        .putBoolean("download_cover", config.cover)
        .putString("cover_size", config.coverSize)
        .putString("folder_type", config.folderType)
        .putString("custom_folder", config.customFolder)
        .putString("token", config.manualToken)
        .putString("update_channel", config.updateChannel)
        .putString("audio_format", config.audioFormat)
        .putBoolean("anti_censor_enabled", config.antiCensorEnabled)
        .putBoolean("anti_censor_mark_title", config.antiCensorMarkTitle)
        .putBoolean("anti_censor_download", config.antiCensorDownload)
        .commit()

    AntiCensorConfig.update(
        enabled = config.antiCensorEnabled,
        markTitle = config.antiCensorMarkTitle,
        download = config.antiCensorDownload
    )

    if (config.manualToken.isNotBlank()) {
        MainHook.onTokenFound(config.manualToken, "Manual Config", activity)
    } else {
        MainHook.cachedToken = null
        try {
            File(activity.filesDir, "yamusic_lsposed_token.txt").delete()
            File(activity.applicationInfo.dataDir, "yamusic_lsposed_token.txt").delete()
        } catch (e: Throwable) {}
        thread {
            MainHook.findToken(activity)
        }
    }
}

fun loadConfig(activity: Activity): Config {
    val prefs = activity.getSharedPreferences("YaMusicDL_Prefs", Context.MODE_PRIVATE)
    return Config(
        quality = prefs.getInt("quality", 320),
        cover = prefs.getBoolean("download_cover", true),
        coverSize = prefs.getString("cover_size", "1000x1000") ?: "1000x1000",
        folderType = prefs.getString("folder_type", "Music") ?: "Music",
        customFolder = prefs.getString("custom_folder", "") ?: "",
        manualToken = prefs.getString("token", "") ?: "",
        updateChannel = prefs.getString("update_channel", "release") ?: "release",
        audioFormat = prefs.getString("audio_format", "MP3") ?: "MP3",
        antiCensorEnabled = prefs.getBoolean("anti_censor_enabled", true),
        antiCensorMarkTitle = prefs.getBoolean("anti_censor_mark_title", true),
        antiCensorDownload = prefs.getBoolean("anti_censor_download", true)
    )
}

fun findToken(context: Context): String? = MainHook.findToken(context)

fun getDownloadPath(config: Config): String {
    return when (config.folderType) {
        "Downloads" -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath + "/YaMusicDL"
        "Custom" -> config.customFolder.ifEmpty { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC).absolutePath + "/YaMusicDL" }
        else -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC).absolutePath + "/YaMusicDL"
    }
}

class MainHook : IXposedHookLoadPackage, IXposedHookZygoteInit {

    companion object {
        var modulePath: String? = null
        var appContext: Context? = null
        var currentTitle: String? = null
        var currentArtist: String? = null
        var currentMediaId: String? = null
        var currentAlbumArtUri: String? = null
        var currentDuration: Long = 0L
        var cachedToken: String? = null
        var cachedUserId: String? = null
        var cachedPlaylistId: String? = null
        var cachedAlbumId: String? = null

        @Volatile var isTrackDownloading = false
        @Volatile var trackDownloadState = 0
        @Volatile var trackDownloadProgress = 0f
        @Volatile var trackDownloadText = ""

        @Volatile var isPlaylistDownloading = false
        @Volatile var cancelPlaylistDownload = false
        @Volatile var playlistDownloadState = 0
        @Volatile var playlistDownloadProgress = 0f
        @Volatile var playlistDownloadText = ""

        val trackProgressListeners = java.util.Collections.synchronizedList(mutableListOf<(Int, Float, String) -> Unit>())
        val playlistProgressListeners = java.util.Collections.synchronizedList(mutableListOf<(Int, Float, String) -> Unit>())

        fun notifyTrackProgress(state: Int, progress: Float, text: String = "") {
            trackDownloadState = state
            trackDownloadProgress = progress
            val displayText = if (text.isNotEmpty()) text else if (state == 1) "Загрузка ${progress.toInt()}%" else ""
            trackDownloadText = displayText
            isTrackDownloading = (state == 1)

            val listeners = synchronized(trackProgressListeners) { trackProgressListeners.toList() }
            for (listener in listeners) {
                try {
                    listener(state, progress, displayText)
                } catch (e: Throwable) {}
            }
        }

        fun notifyPlaylistProgress(state: Int, progress: Float, text: String) {
            playlistDownloadState = state
            playlistDownloadProgress = progress
            playlistDownloadText = text
            isPlaylistDownloading = (state == 1)

            val listeners = synchronized(playlistProgressListeners) { playlistProgressListeners.toList() }
            for (listener in listeners) {
                try {
                    listener(state, progress, text)
                } catch (e: Throwable) {}
            }
        }

        fun isValidToken(str: String?): Boolean {
            if (str.isNullOrBlank()) return false
            val s = str.trim()
            if (s.length < 20) return false
            if (s.contains(" ") || s.contains("\n") || s.contains("\r") || s.contains("\t")) return false
            if (s.startsWith("y0_") || s.startsWith("y1_") || s.startsWith("y0-") || 
                s.startsWith("AQAAAA") || s.startsWith("AgAAAA")) {
                return true
            }
            if (s.length >= 25 && Pattern.compile("^[a-zA-Z0-9_-]+$").matcher(s).matches()) {
                if (!s.contains(".") && (s.contains("_") || s.length >= 32)) {
                    return true
                }
            }
            return false
        }

        private const val DESKTOP_SIGN_KEY = "kzqU4XhfCaY6B6JTHODeq5"
        private const val DESKTOP_CLIENT = "YandexMusicDesktopAppWindows/5.95.0"
        private val ALL_STREAM_CODECS = listOf("flac", "flac-mp4", "aac-mp4", "he-aac-mp4", "aac", "he-aac", "mp3")

        data class DirectStreamResult(val url: String, val codec: String)

        fun fetchStreamUrlDirectly(
            trackId: String,
            token: String,
            quality: String,
            codecs: List<String>
        ): DirectStreamResult? {
            return try {
                val timestamp = (System.currentTimeMillis() / 1000).toInt()
                val transport = "raw"
                val codecsStr = codecs.joinToString("")
                val message = "$timestamp$trackId$quality$codecsStr$transport"

                val mac = javax.crypto.Mac.getInstance("HmacSHA256")
                mac.init(javax.crypto.spec.SecretKeySpec(DESKTOP_SIGN_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256"))
                val signBytes = mac.doFinal(message.toByteArray(Charsets.UTF_8))
                val rawSign = android.util.Base64.encodeToString(signBytes, android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING).trimEnd('=')

                val query = "ts=$timestamp&trackId=$trackId&quality=$quality&codecs=${codecs.joinToString(",")}&transports=$transport&sign=${java.net.URLEncoder.encode(rawSign, "UTF-8")}"
                val url = java.net.URL("https://api.music.yandex.net/get-file-info?$query")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.setRequestProperty("Authorization", "OAuth $token")
                conn.setRequestProperty("X-Yandex-Music-Client", DESKTOP_CLIENT)
                conn.setRequestProperty("User-Agent", "Mozilla/5.0")

                if (conn.responseCode in 200..299) {
                    val json = org.json.JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                    val dlInfo = json.optJSONObject("result")?.optJSONObject("downloadInfo")
                    val streamUrl = dlInfo?.optString("url", "") ?: ""
                    val codec = dlInfo?.optString("codec", "mp3") ?: "mp3"
                    if (streamUrl.isNotEmpty()) {
                        DirectStreamResult(streamUrl, codec)
                    } else null
                } else null
            } catch (e: Throwable) {
                android.util.Log.e("YaMusicLsposed", "fetchStreamUrlDirectly error: ${e.message}")
                null
            }
        }

        fun sanitizeFileName(name: String): String {
            return name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        }

        fun exchangeXTokenIfNeeded(token: String?): String? {
            if (token.isNullOrBlank()) return null
            val clean = token.trim()
            try {
                val url = java.net.URL("https://oauth.mobile.yandex.net/1/token")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                
                val postData = "client_id=" + java.net.URLEncoder.encode("23cabbbdc6cd418abb4b39c32c41195d", "UTF-8") +
                               "&client_secret=" + java.net.URLEncoder.encode("53bc75238f0c4d08a118e51fe9203300", "UTF-8") +
                               "&grant_type=x-token" +
                               "&access_token=" + java.net.URLEncoder.encode(clean, "UTF-8")
                
                conn.outputStream.use { it.write(postData.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code in 200..299) {
                    val response = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = org.json.JSONObject(response)
                    val newTok = json.optString("access_token", "").trim()
                    if (newTok.isNotEmpty()) {
                        android.util.Log.e("YaMusicLsposed", "Successfully exchanged x-token for YMusic access_token!")
                        return newTok
                    }
                }
            } catch (e: Throwable) {
                android.util.Log.e("YaMusicLsposed", "exchangeXTokenIfNeeded error: ${e.message}")
            }
            return clean
        }

        fun onTokenFound(token: String, source: String, context: Context? = null) {
            val clean = token.trim()
            if (!isValidToken(clean)) return
            android.util.Log.e("YaMusicLsposed", "Token captured via $source: ${clean.take(8)}... (len=${clean.length})")
            
            thread {
                val effectiveToken = exchangeXTokenIfNeeded(clean) ?: clean
                cachedToken = effectiveToken
                
                val ctx = context ?: appContext
                if (ctx != null) {
                    try {
                        ctx.getSharedPreferences("YaMusicDL_Prefs", Context.MODE_PRIVATE)
                            .edit()
                            .putString("token", effectiveToken)
                            .commit()
                    } catch (e: Throwable) {}

                    try {
                        File(ctx.filesDir, "yamusic_lsposed_token.txt").writeText(effectiveToken)
                    } catch (e: Throwable) {}

                    try {
                        File(ctx.applicationInfo.dataDir, "yamusic_lsposed_token.txt").writeText(effectiveToken)
                    } catch (e: Throwable) {}
                }
            }
        }

        
        fun getMetaLogFile(context: Context? = null): File {
            val targetDir = File("/data/data/io.github.windyx0.yamusiclsposed/files")
            try {
                if (!targetDir.exists()) {
                    targetDir.mkdirs()
                }
                if (targetDir.exists()) {
                    val f = File(targetDir, "YaMusicLsposed_Meta.txt")
                    if (!f.exists()) f.createNewFile()
                    if (f.canWrite()) return f
                }
            } catch (ignored: Throwable) {}

            val fallbackDir = context?.filesDir ?: File("/data/data/ru.yandex.music/files")
            try {
                if (!fallbackDir.exists()) fallbackDir.mkdirs()
            } catch (ignored: Throwable) {}
            return File(fallbackDir, "YaMusicLsposed_Meta.txt")
        }

        fun cleanupPublicMetaLog() {
            try {
                val paths = listOf(
                    "/sdcard/Download/YaMusicLsposed_Meta.txt",
                    "/sdcard/Download/YandexMusicLsposed_Meta.txt",
                    "/storage/emulated/0/Download/YaMusicLsposed_Meta.txt",
                    "/storage/emulated/0/Download/YandexMusicLsposed_Meta.txt"
                )
                for (p in paths) {
                    val f = File(p)
                    if (f.exists()) {
                        f.delete()
                    }
                }
            } catch (ignored: Throwable) {}
        }

        fun inspectUrl(urlStr: String) {
            if (urlStr.isEmpty()) return
            try {
                val logFile = getMetaLogFile(appContext)
                logFile.appendText("OAuth Request URL: $urlStr\n")
            } catch (e: Throwable) {}

            val mPlaylist = Pattern.compile("/users/([^/]+)/playlists/([^/?]+)").matcher(urlStr)
            if (mPlaylist.find()) {
                val extractedUserId = mPlaylist.group(1)
                val extractedPlaylistId = mPlaylist.group(2)
                if (extractedPlaylistId != "favorites" && !urlStr.contains("tracks")) {
                    cachedUserId = extractedUserId
                    cachedPlaylistId = extractedPlaylistId
                    cachedAlbumId = null
                }
            }

            val mAlbum = Pattern.compile("/albums/([^/?]+)").matcher(urlStr)
            if (mAlbum.find()) {
                val extractedAlbumId = mAlbum.group(1)
                if (!urlStr.contains("tracks")) {
                    cachedAlbumId = extractedAlbumId
                    cachedUserId = null
                    cachedPlaylistId = null
                }
            }

            if (cachedUserId != null || cachedAlbumId != null) {
                appContext?.let { ctx ->
                    try {
                        val f = File(ctx.filesDir, "yamusic_current_playlist.txt")
                        f.writeText("${cachedUserId ?: ""}\n${cachedPlaylistId ?: ""}\n${cachedAlbumId ?: ""}")
                    } catch (e: Throwable) {}
                }
            }
        }

        fun checkHeaderKeyValue(key: String?, value: String?, context: Context?) {
            if (key == null || value == null) return
            if (key.equals("Authorization", ignoreCase = true)) {
                if (value.startsWith("OAuth ", ignoreCase = true)) {
                    val token = value.substring(6).trim()
                    if (isValidToken(token)) {
                        onTokenFound(token, "Authorization: OAuth", context)
                    }
                } else if (value.startsWith("Bearer ", ignoreCase = true)) {
                    val token = value.substring(7).trim()
                    if (isValidToken(token)) {
                        onTokenFound(token, "Authorization: Bearer", context)
                    }
                }
            } else if (key.equals("X-OAuth-Token", ignoreCase = true) || key.equals("OAuth-Token", ignoreCase = true)) {
                val token = value.trim()
                if (isValidToken(token)) {
                    onTokenFound(token, key, context)
                }
            }
        }

        fun checkHeaderLine(line: String?, context: Context?) {
            if (line == null) return
            if (line.startsWith("Authorization:", ignoreCase = true)) {
                val value = line.substring(14).trim()
                if (value.startsWith("OAuth ", ignoreCase = true)) {
                    val token = value.substring(6).trim()
                    if (isValidToken(token)) {
                        onTokenFound(token, "Authorization Line (OAuth)", context)
                    }
                } else if (value.startsWith("Bearer ", ignoreCase = true)) {
                    val token = value.substring(7).trim()
                    if (isValidToken(token)) {
                        onTokenFound(token, "Authorization Line (Bearer)", context)
                    }
                }
            }
        }

        fun inspectOkHttpRequest(req: Any, context: Context?) {
            try {
                val authHeader = XposedHelpers.callMethod(req, "header", "Authorization") as? String
                if (!authHeader.isNullOrEmpty()) {
                    if (authHeader.startsWith("OAuth ", ignoreCase = true)) {
                        val token = authHeader.substring(6).trim()
                        if (isValidToken(token)) {
                            onTokenFound(token, "OkHttp Request Authorization", context)
                        }
                    } else if (authHeader.startsWith("Bearer ", ignoreCase = true)) {
                        val token = authHeader.substring(7).trim()
                        if (isValidToken(token)) {
                            onTokenFound(token, "OkHttp Request Bearer", context)
                        }
                    }
                }
                val urlObj = XposedHelpers.callMethod(req, "url")
                val urlStr = urlObj?.toString() ?: ""
                if (urlStr.isNotEmpty()) {
                    inspectUrl(urlStr)
                }
            } catch (e: Throwable) {}
        }

        fun findTokenFromAccountManager(context: Context): String? {
            try {
                val am = AccountManager.get(context)
                val allAccounts = am.accounts
                for (acc in allAccounts) {
                    val type = acc.type.lowercase()
                    if (type.contains("yandex") || type.contains("passport")) {
                        val tokenTypes = arrayOf("oauth", "Passport", "music", "ru.yandex.music", "login", "web", "default", "")
                        for (tt in tokenTypes) {
                            try {
                                val tok = am.peekAuthToken(acc, tt)?.trim()
                                if (isValidToken(tok)) {
                                    return tok
                                }
                            } catch (e: Throwable) {}
                        }

                        try {
                            val pass = am.getPassword(acc)?.trim()
                            if (isValidToken(pass)) {
                                return pass
                            }
                        } catch (e: Throwable) {}

                        val userKeys = arrayOf("oauth_token", "token", "access_token", "passport_token", "auth_token", "oauth")
                        for (uk in userKeys) {
                            try {
                                val ud = am.getUserData(acc, uk)?.trim()
                                if (isValidToken(ud)) {
                                    return ud
                                }
                            } catch (e: Throwable) {}
                        }
                    }
                }
            } catch (e: Throwable) {
                android.util.Log.e("YaMusicLsposed", "AccountManager lookup error: ${e.message}")
            }
            return null
        }

        fun findTokenFromStorage(context: Context): String? {
            try {
                val prefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
                if (prefsDir.exists() && prefsDir.isDirectory) {
                    for (f in prefsDir.listFiles() ?: emptyArray()) {
                        if (f.name.endsWith(".xml")) {
                            val prefName = f.name.removeSuffix(".xml")
                            if (prefName == "YaMusicDL_Prefs") continue
                            try {
                                val sp = context.getSharedPreferences(prefName, Context.MODE_PRIVATE)
                                for ((_, value) in sp.all) {
                                    val s = value?.toString()?.trim() ?: continue
                                    if (isValidToken(s)) {
                                        return s
                                    }
                                }
                            } catch (e: Throwable) {}
                        }
                    }
                }

                val targetDirs = mutableListOf<File>()
                val dataDir = File(context.applicationInfo.dataDir)
                targetDirs.add(File(dataDir, "shared_prefs"))
                targetDirs.add(File(dataDir, "files/datastore"))
                targetDirs.add(File(dataDir, "databases"))
                targetDirs.add(File(dataDir, "files"))
                targetDirs.add(File(dataDir, "no_backup"))

                try {
                    val deContext = context.createDeviceProtectedStorageContext()
                    val deDir = File(deContext.applicationInfo.dataDir)
                    targetDirs.add(File(deDir, "shared_prefs"))
                    targetDirs.add(File(deDir, "files/datastore"))
                    targetDirs.add(File(deDir, "databases"))
                    targetDirs.add(File(deDir, "files"))
                } catch (e: Throwable) {}

                val tokenPatterns = listOf(
                    Pattern.compile("(y0_[a-zA-Z0-9_-]{20,})"),
                    Pattern.compile("(A[Qg]AAAA[a-zA-Z0-9_-]{20,})"),
                    Pattern.compile("OAuth\\s+([a-zA-Z0-9_.-]{20,})"),
                    Pattern.compile("\"(?:access_token|oauth_token|token|passport_token)\"\\s*:\\s*\"([a-zA-Z0-9_.-]{20,})\"")
                )

                for (dir in targetDirs) {
                    if (!dir.exists() || !dir.isDirectory) continue
                    val files = dir.listFiles() ?: continue
                    for (file in files) {
                        if (!file.isFile || file.length() == 0L || file.length() > 3 * 1024 * 1024) continue
                        val name = file.name.lowercase()
                        if (name.endsWith(".apk") || name.endsWith(".dex") || name.endsWith(".so") || name.endsWith(".mp3")) continue
                        if (name == "yamusicdl_prefs.xml") continue

                        try {
                            val bytes = file.readBytes()
                            val text = String(bytes, Charsets.ISO_8859_1)
                            for (pattern in tokenPatterns) {
                                val m = pattern.matcher(text)
                                if (m.find()) {
                                    val candidate = m.group(1).trim()
                                    if (isValidToken(candidate)) {
                                        return candidate
                                    }
                                }
                            }
                        } catch (e: Throwable) {}
                    }
                }
            } catch (e: Throwable) {
                android.util.Log.e("YaMusicLsposed", "Storage search error: ${e.message}")
            }
            return null
        }

        fun findToken(context: Context): String? {
            try {
                val prefs = context.getSharedPreferences("YaMusicDL_Prefs", Context.MODE_PRIVATE)
                val savedToken = prefs.getString("token", "")?.trim()
                if (!savedToken.isNullOrEmpty() && isValidToken(savedToken)) {
                    cachedToken = savedToken
                    return savedToken
                }
            } catch (e: Throwable) {}

            if (!cachedToken.isNullOrEmpty() && isValidToken(cachedToken)) {
                return cachedToken
            }

            try {
                val file = File(context.filesDir, "yamusic_lsposed_token.txt")
                if (file.exists()) {
                    val t = file.readText().trim()
                    if (isValidToken(t)) {
                        cachedToken = t
                        return t
                    }
                }
            } catch (e: Throwable) {}

            try {
                val file = File(context.applicationInfo.dataDir, "yamusic_lsposed_token.txt")
                if (file.exists()) {
                    val t = file.readText().trim()
                    if (isValidToken(t)) {
                        cachedToken = t
                        return t
                    }
                }
            } catch (e: Throwable) {}

            val amToken = findTokenFromAccountManager(context)
            if (!amToken.isNullOrEmpty()) {
                onTokenFound(amToken, "AccountManager", context)
                return amToken
            }

            val storageToken = findTokenFromStorage(context)
            if (!storageToken.isNullOrEmpty()) {
                onTokenFound(storageToken, "App Storage", context)
                return storageToken
            }

            if (context is Activity) {
                try {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    if (clipboard != null && clipboard.hasPrimaryClip()) {
                        val clipText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim() ?: ""
                        if (isValidToken(clipText)) {
                            onTokenFound(clipText, "Clipboard", context)
                            return clipText
                        }
                    }
                } catch (e: Throwable) {}
            }

            return null
        }

        fun injectModuleAssets(context: Context?) {
            if (context == null) return
            try {
                val path = modulePath ?: try {
                    context.packageManager.getPackageInfo("io.github.windyx0.yamusiclsposed", 0).applicationInfo.publicSourceDir
                } catch (e: Throwable) { null }

                if (!path.isNullOrEmpty()) {
                    val assets = context.resources.assets
                    val addAssetPathMethod = assets.javaClass.getMethod("addAssetPath", String::class.java)
                    addAssetPathMethod.isAccessible = true
                    addAssetPathMethod.invoke(assets, path)
                    android.util.Log.e("YaMusicLsposed", "Successfully injected module asset path: $path")
                }
            } catch (t: Throwable) {
                android.util.Log.e("YaMusicLsposed", "injectModuleAssets warning", t)
            }
        }
    }

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        modulePath = startupParam.modulePath
        android.util.Log.e("YaMusicLsposed", "initZygote: modulePath = $modulePath")
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "ru.yandex.music") return
        cleanupPublicMetaLog()

        android.util.Log.e("YaMusicLsposed", "Successfully hooked into Yandex Music! Process: ${lpparam.processName}")
        hookResourcesForMissingComposeStrings(lpparam)
        hookApplicationContext(lpparam)
        hookMediaSession(lpparam)
        hookNetworkForToken(lpparam)
        hookUI(lpparam)
        if (lpparam.processName == "ru.yandex.music") {
            AntiCensorHooks.install(lpparam.classLoader)
        }
    }

    private fun hookResourcesForMissingComposeStrings(lpparam: XC_LoadPackage.LoadPackageParam) {
        val composeStringFallback = mapOf(
            0x7f08003d to "Selected",
            0x7f080037 to "Not selected",
            0x7f080039 to "On",
            0x7f080038 to "Off",
            0x7f080033 to "In progress",
            0x7f080034 to "Indeterminate",
            0x7f080041 to "Switch",
            0x7f080042 to "Tab",
            0x7f080030 to "Dialog",
            0x7f08000c to "Close",
            0x7f08000d to "Close",
            0x7f08000e to "Collapsed",
            0x7f080032 to "Expanded",
            0x7f08002e to "Error",
            0x7f08002f to "Popup",
            0x7f080031 to "Menu",
            0x7f080036 to "Navigation",
            0x7f08003e to "Dismiss",
            0x7f080040 to "Suggestions",
            0x7f080043 to "%d%%",
            0x7f080050 to "Tooltip",
            0x7f080051 to "Tooltip",
            0x7f080052 to "Tooltip",
            0x7f080053 to "Tooltip"
        )

        val hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.hasThrowable()) {
                    val id = param.args.getOrNull(0) as? Int ?: return
                    val fallback = composeStringFallback[id]
                    if (fallback != null) {
                        param.result = fallback
                    } else if ((id ushr 16) == 0x7f08 || (id in 0x7f080000..0x7f0800ff)) {
                        param.result = ""
                    }
                }
            }
        }

        try {
            XposedBridge.hookAllMethods(android.content.res.Resources::class.java, "getText", hook)
            XposedBridge.hookAllMethods(android.content.res.Resources::class.java, "getString", hook)
        } catch (t: Throwable) {
            android.util.Log.e("YaMusicLsposed", "Failed to hook Resources.getText/getString", t)
        }

        for (clsName in arrayOf("android.content.res.MiuiResources", "android.content.res.MiuiResourcesImpl")) {
            try {
                val cls = XposedHelpers.findClassIfExists(clsName, lpparam.classLoader)
                    ?: XposedHelpers.findClassIfExists(clsName, null)
                if (cls != null) {
                    XposedBridge.hookAllMethods(cls, "getText", hook)
                    XposedBridge.hookAllMethods(cls, "getString", hook)
                    android.util.Log.e("YaMusicLsposed", "Hooked $clsName successfully")
                }
            } catch (t: Throwable) {}
        }
    }

    private fun hookApplicationContext(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            XposedHelpers.findAndHookMethod(
                "android.app.Application",
                lpparam.classLoader,
                "onCreate",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val app = param.thisObject as? Application ?: return
                        appContext = app
                        if (lpparam.processName == "ru.yandex.music") {
                            AntiCensorHooks.onApplicationCreate(app)
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val app = param.thisObject as? Application ?: return
                        appContext = app
                        injectModuleAssets(app)
                        thread {
                            try {
                                findToken(app)
                            } catch (e: Throwable) {}
                        }
                    }
                }
            )
        } catch (t: Throwable) {}
    }

    private fun hookMediaSession(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            XposedHelpers.findAndHookMethod(
                "android.media.session.MediaSession",
                lpparam.classLoader,
                "setMetadata",
                MediaMetadata::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val metadata = param.args[0] as? MediaMetadata ?: return
                        val newTitle = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
                        val newArtist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
                        val newId = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
                        val newArtUri = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
                        val newDuration = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION)
                        
                        if (newId != null && newTitle != null) {
                            currentTitle = newTitle
                            currentArtist = newArtist
                            currentMediaId = newId
                            currentAlbumArtUri = newArtUri
                            currentDuration = newDuration

                            appContext?.let { ctx ->
                                try {
                                    val f = File(ctx.filesDir, "yamusic_current_media.txt")
                                    f.writeText("$newId\n$newTitle\n${newArtist ?: ""}\n${newArtUri ?: ""}\n$newDuration")
                                } catch (e: Throwable) {}
                            }
                            try {
                                val keys = metadata.keySet()
                                  for (key in keys) {
                                      val value = metadata.getString(key) ?: metadata.getLong(key).toString()
                                      android.util.Log.e("YaMusicLsposed", "Metadata $key = $value")
                                      try {
                                          val logFile = getMetaLogFile(appContext)
                                          logFile.appendText("Metadata $key = $value\n")
                                      } catch (e: Throwable) {}
                                  }
                                val desc = metadata.description
                                android.util.Log.e("YaMusicLsposed", "Description mediaId = ${desc.mediaId}, mediaUri = ${desc.mediaUri}")
                                  try {
                                      val logFile = getMetaLogFile(appContext)
                                      logFile.appendText("Description mediaId = ${desc.mediaId}, mediaUri = ${desc.mediaUri}\n")
                                  } catch (e: Throwable) {}
                            } catch (e: Throwable) {}
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            android.util.Log.e("YaMusicLsposed", "Error hooking MediaSession: ${t.message}")
        }
    }

    private fun hookUI(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            XposedHelpers.findAndHookMethod(
                Activity::class.java.name,
                lpparam.classLoader,
                "onResume",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val activity = param.thisObject as Activity
                        if (activity.packageName != "ru.yandex.music") return
                        appContext = activity.applicationContext

                        if (cachedToken == null) {
                            thread {
                                try {
                                    findToken(activity)
                                } catch (e: Throwable) {}
                            }
                        }
                        
                        // Parse playlist/album ID from Intent extras
                        try {
                            val intent = activity.intent
                            if (intent != null && intent.extras != null) {
                                val extras = intent.extras!!
                                
                                // Try playlist ID
                                val playlistArg = extras.get("extra.playlist.id.arg")?.toString() ?: ""
                                if (playlistArg.startsWith("UserIdAndKind")) {
                                    val m = java.util.regex.Pattern.compile("userId=([^,]+), kind=([^)]+)").matcher(playlistArg)
                                    if (m.find()) {
                                        cachedUserId = m.group(1).trim()
                                        cachedPlaylistId = m.group(2).trim()
                                        cachedAlbumId = null
                                    }
                                }
                                
                                // Try album ID from AlbumActivityParams in extra.activityParams
                                val activityParams = extras.get("extra.activityParams")?.toString() ?: ""
                                if (activityParams.contains("AlbumActivityParams") || activityParams.contains("albumId=")) {
                                    val albumMatch = java.util.regex.Pattern.compile("albumId=(\\d+)").matcher(activityParams)
                                    if (albumMatch.find()) {
                                        cachedAlbumId = albumMatch.group(1).trim()
                                        cachedUserId = null
                                        cachedPlaylistId = null
                                    }
                                }

                                if (cachedUserId != null || cachedAlbumId != null) {
                                    try {
                                        val f = File(activity.filesDir, "yamusic_current_playlist.txt")
                                        f.writeText("${cachedUserId ?: ""}\n${cachedPlaylistId ?: ""}\n${cachedAlbumId ?: ""}")
                                    } catch (e: Throwable) {}
                                }
                            }
                        } catch (e: Throwable) {}

                        val rootView = activity.window.decorView.findViewById<ViewGroup>(android.R.id.content)
                        if (rootView.findViewWithTag<android.view.View>("YaMusicDownloadButton") != null) {
                            if (isTrackDownloading || trackDownloadState != 0) {
                                notifyTrackProgress(trackDownloadState, trackDownloadProgress, trackDownloadText)
                            }
                            if (isPlaylistDownloading || playlistDownloadState != 0) {
                                notifyPlaylistProgress(playlistDownloadState, playlistDownloadProgress, playlistDownloadText)
                            }
                            return
                        }
                        
                    
                        val density = activity.resources.displayMetrics.density
                        val sizePx = (40 * density).toInt()

                        val downloadBtn = LinearLayout(activity)
                        downloadBtn.apply {
                            tag = "YaMusicDownloadButton"
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            alpha = 0f
                            translationX = (60 * density)
                            
                            val normalBg = android.graphics.drawable.GradientDrawable().apply {
                                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                                cornerRadius = (sizePx / 2f)
                                setColor(android.graphics.Color.parseColor("#ffe600"))
                                setStroke((3 * density).toInt(), android.graphics.Color.parseColor("#ffe600"))
                            }
                            background = normalBg

                            val btnDrawable = object : android.graphics.drawable.Drawable() {
                                var animState: Int = 0 // 0=Arrow, 1=Loading, 2=Done
                                var downloadProgress: Float = 0f
                                
                                private val paintFill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                    color = android.graphics.Color.BLACK; style = android.graphics.Paint.Style.FILL
                                }
                                private val paintStroke = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                    color = android.graphics.Color.BLACK; style = android.graphics.Paint.Style.STROKE
                                    strokeWidth = 2f; strokeCap = android.graphics.Paint.Cap.ROUND; strokeJoin = android.graphics.Paint.Join.ROUND
                                }
                                private val paintTrack = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                    color = android.graphics.Color.argb(40, 0, 0, 0)
                                    style = android.graphics.Paint.Style.STROKE
                                    strokeWidth = 2f; strokeCap = android.graphics.Paint.Cap.ROUND
                                }
                                
                                private val arrowPath = android.graphics.Path()
                                private val checkPath = android.graphics.Path()
                                
                                init {
                                    try {
                                        val pathClass = try { Class.forName("androidx.core.graphics.PathParser") } catch (e: Throwable) { Class.forName("android.util.PathParser") }
                                        val createPathMethod = pathClass.getMethod("createPathFromPathData", String::class.java)
                                        arrowPath.set(createPathMethod.invoke(null, "M10.8333 12.7791C10.9784 12.5958 11.1318 12.409 11.2927 12.22C12.5317 10.7655 14.2728 9.12663 16.2619 8.02154L17.0714 9.47847C15.3105 10.4567 13.7183 11.9428 12.5614 13.3008C11.9853 13.9771 11.5301 14.6065 11.2243 15.1042C11.0708 15.3541 10.9624 15.5587 10.8953 15.711C10.8712 15.7658 10.8559 15.806 10.8464 15.8333H18.3333V17.5H9.99997H1.66666V15.8333H9.15355C9.14404 15.806 9.12879 15.7658 9.10466 15.711C9.03759 15.5587 8.92917 15.3541 8.77565 15.1042C8.46983 14.6065 8.01465 13.9771 7.43853 13.3008C6.2817 11.9428 4.68945 10.4567 2.92861 9.47847L3.73802 8.02154C5.72719 9.12663 7.46827 10.7655 8.70727 12.22C8.8682 12.409 9.02154 12.5958 9.16664 12.7791V2.5H10.8333V12.7791Z") as android.graphics.Path)
                                        checkPath.set(createPathMethod.invoke(null, "M20 6L9 17L4 12") as android.graphics.Path)
                                    } catch (e: Throwable) {
                                        arrowPath.moveTo(10f, 17f); arrowPath.lineTo(4f, 11f); arrowPath.lineTo(16f, 11f); arrowPath.close()
                                        checkPath.moveTo(4f, 12f); checkPath.lineTo(9f, 17f); checkPath.lineTo(20f, 6f)
                                    }
                                }
                                override fun draw(canvas: android.graphics.Canvas) {
                                    val b = bounds
                                    val scale = Math.min(b.width() / 24f, b.height() / 24f)
                                    canvas.save()
                                    canvas.translate(b.left.toFloat(), b.top.toFloat())
                                    canvas.scale(scale, scale)
                                    if (animState == 0) {
                                        canvas.save()
                                        canvas.translate(2f, 2f)
                                        canvas.drawPath(arrowPath, paintFill)
                                        canvas.restore()
                                    } else if (animState == 1) {
                                        canvas.drawArc(android.graphics.RectF(3f, 3f, 21f, 21f), 0f, 360f, false, paintTrack)
                                        val sweep = if (downloadProgress > 0f) 360f * (downloadProgress / 100f) else 0f
                                        canvas.drawArc(android.graphics.RectF(3f, 3f, 21f, 21f), -90f, sweep, false, paintStroke)
                                    } else if (animState == 2) {
                                        canvas.drawPath(checkPath, paintStroke)
                                    }
                                    canvas.restore()
                                }
                                override fun setAlpha(alpha: Int) {}
                                override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
                                override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
                            }
                            
                            val iconView = android.widget.ImageView(activity).apply {
                                setImageDrawable(btnDrawable)
                                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
                                setPadding((10 * density).toInt(), (10 * density).toInt(), (10 * density).toInt(), (10 * density).toInt())
                                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                            }
                            addView(iconView)
                            
                            val progressText = TextView(activity).apply {
                                text = ""
                                setTextColor(android.graphics.Color.BLACK)
                                textSize = 14f
                                visibility = android.view.View.GONE
                                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                    marginEnd = (16 * density).toInt()
                                    marginStart = (4 * density).toInt()
                                }
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.END
                            }
                            addView(progressText)

                            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, sizePx).apply {
                                gravity = Gravity.TOP or Gravity.END
                                topMargin = (110 * density).toInt()
                                marginEnd = (16 * density).toInt()
                            }
                            
                            setOnTouchListener { v, event ->
                                when (event.action) {
                                    android.view.MotionEvent.ACTION_DOWN -> {
                                        normalBg.setColor(android.graphics.Color.parseColor("#ebd300"))
                                        normalBg.setStroke((3 * density).toInt(), android.graphics.Color.parseColor("#ffe600"))
                                        v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(100).start()
                                    }
                                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                                        normalBg.setColor(android.graphics.Color.parseColor("#ffe600"))
                                        normalBg.setStroke((3 * density).toInt(), android.graphics.Color.parseColor("#ffe600"))
                                        v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(150).start()
                                    }
                                }
                                false
                            }

                            setOnLongClickListener {
                                showSettingsOverlay(activity)
                                true
                            }
                            
                            if (isTrackDownloading || trackDownloadState == 1) {
                                btnDrawable.animState = trackDownloadState
                                btnDrawable.downloadProgress = trackDownloadProgress
                                progressText.visibility = android.view.View.VISIBLE
                                progressText.text = if (trackDownloadText.isNotEmpty()) trackDownloadText else "Загрузка ${trackDownloadProgress.toInt()}%"
                                btnDrawable.invalidateSelf()
                            } else if (trackDownloadState == 2) {
                                btnDrawable.animState = 2
                                btnDrawable.downloadProgress = 100f
                                progressText.visibility = android.view.View.VISIBLE
                                progressText.text = if (trackDownloadText.isNotEmpty()) trackDownloadText else "Готово!"
                                btnDrawable.invalidateSelf()
                            }

                            val trackListener: (Int, Float, String) -> Unit = { state, progress, text ->
                                activity.runOnUiThread {
                                    if (state == 1 || (state != 1 && text.isNotEmpty())) {
                                        if (progressText.visibility != android.view.View.VISIBLE) {
                                            android.transition.TransitionManager.beginDelayedTransition(downloadBtn, android.transition.AutoTransition().apply { duration = 200 })
                                            progressText.visibility = android.view.View.VISIBLE
                                        }
                                    } else if (state == 0 && text.isEmpty() && progressText.visibility != android.view.View.GONE) {
                                        android.transition.TransitionManager.beginDelayedTransition(downloadBtn, android.transition.AutoTransition().apply { duration = 200 })
                                        progressText.visibility = android.view.View.GONE
                                    }
                                    btnDrawable.animState = state
                                    btnDrawable.downloadProgress = progress
                                    if (state == 1 || state == 2) {
                                        val disp = if (text.isNotEmpty()) text else if (state == 2) "Готово!" else "Загрузка ${progress.toInt()}%"
                                        if (progressText.text != disp) {
                                            progressText.text = disp
                                        }
                                    }
                                    btnDrawable.invalidateSelf()
                                }
                            }
                            trackProgressListeners.add(trackListener)
                            addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
                                override fun onViewAttachedToWindow(v: android.view.View) {}
                                override fun onViewDetachedFromWindow(v: android.view.View) {
                                    trackProgressListeners.remove(trackListener)
                                }
                            })

                            setOnClickListener {
                                if (btnDrawable.animState == 1 || isTrackDownloading) {
                                    return@setOnClickListener
                                }
                                startDownloadProcess(activity)
                            }
                        }

                        rootView.addView(downloadBtn)
                        // Slide-in + fade entrance animation for download button
                        downloadBtn.animate()
                            .alpha(1f)
                            .translationX(0f)
                            .setDuration(400)
                            .setInterpolator(android.view.animation.OvershootInterpolator(1.2f))
                            .start()

                        val playlistBtn = LinearLayout(activity)
                        playlistBtn.apply {
                            tag = "YaMusicDownloadPlaylistButton"
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            alpha = 0f
                            translationX = (60 * density)
                            
                            val normalBg = android.graphics.drawable.GradientDrawable().apply {
                                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                                cornerRadius = (sizePx / 2f)
                                setColor(android.graphics.Color.parseColor("#ffe600"))
                                setStroke((3 * density).toInt(), android.graphics.Color.parseColor("#ffe600"))
                            }
                            background = normalBg
                            
                            val btnDrawable = object : android.graphics.drawable.Drawable() {
                                var animState: Int = 0 // 0=Icon, 1=Loading, 2=Done
                                var downloadProgress: Float = 0f
                                
                                private val paintStroke = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                    color = android.graphics.Color.BLACK; style = android.graphics.Paint.Style.STROKE
                                    strokeWidth = 2f; strokeCap = android.graphics.Paint.Cap.ROUND; strokeJoin = android.graphics.Paint.Join.ROUND
                                }
                                private val paintTrack = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                    color = android.graphics.Color.argb(40, 0, 0, 0)
                                    style = android.graphics.Paint.Style.STROKE
                                    strokeWidth = 2f; strokeCap = android.graphics.Paint.Cap.ROUND
                                }
                                
                                private val iconPath = android.graphics.Path()
                                private val checkPath = android.graphics.Path()
                                
                                init {
                                    try {
                                        val pathClass = try { Class.forName("androidx.core.graphics.PathParser") } catch (e: Throwable) { Class.forName("android.util.PathParser") }
                                        val createPathMethod = pathClass.getMethod("createPathFromPathData", String::class.java)
                                        // Playlist download icon: 3 lines and a small down arrow
                                        iconPath.set(createPathMethod.invoke(null, "M4 6H20M4 10H20M4 14H14M16 14V20M13 17L16 20L19 17") as android.graphics.Path)
                                        checkPath.set(createPathMethod.invoke(null, "M20 6L9 17L4 12") as android.graphics.Path)
                                    } catch (e: Throwable) {
                                        iconPath.moveTo(4f, 6f); iconPath.lineTo(20f, 6f)
                                        iconPath.moveTo(4f, 10f); iconPath.lineTo(20f, 10f)
                                        iconPath.moveTo(4f, 14f); iconPath.lineTo(14f, 14f)
                                        iconPath.moveTo(16f, 14f); iconPath.lineTo(16f, 20f)
                                        iconPath.moveTo(13f, 17f); iconPath.lineTo(16f, 20f); iconPath.lineTo(19f, 17f)
                                        checkPath.moveTo(4f, 12f); checkPath.lineTo(9f, 17f); checkPath.lineTo(20f, 6f)
                                    }
                                }
                                override fun draw(canvas: android.graphics.Canvas) {
                                    val b = bounds
                                    val scale = Math.min(b.width() / 24f, b.height() / 24f)
                                    canvas.save()
                                    canvas.translate(b.left.toFloat(), b.top.toFloat())
                                    canvas.scale(scale, scale)
                                    if (animState == 0) {
                                        canvas.save()
                                        canvas.translate(0f, 0f)
                                        canvas.drawPath(iconPath, paintStroke)
                                        canvas.restore()
                                    } else if (animState == 1) {
                                        canvas.drawArc(android.graphics.RectF(3f, 3f, 21f, 21f), 0f, 360f, false, paintTrack)
                                        val sweep = if (downloadProgress > 0f) 360f * (downloadProgress / 100f) else 0f
                                        canvas.drawArc(android.graphics.RectF(3f, 3f, 21f, 21f), -90f, sweep, false, paintStroke)
                                    } else if (animState == 2) {
                                        canvas.drawPath(checkPath, paintStroke)
                                    }
                                    canvas.restore()
                                }
                                override fun setAlpha(alpha: Int) {}
                                override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
                                override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
                            }
                            
                            val iconView = android.widget.ImageView(activity).apply {
                                setImageDrawable(btnDrawable)
                                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
                                setPadding((10 * density).toInt(), (10 * density).toInt(), (10 * density).toInt(), (10 * density).toInt())
                                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                            }
                            addView(iconView)
                            
                            val progressText = TextView(activity).apply {
                                text = ""
                                setTextColor(android.graphics.Color.BLACK)
                                textSize = 14f
                                visibility = android.view.View.GONE
                                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                    marginEnd = (16 * density).toInt()
                                    marginStart = (4 * density).toInt()
                                }
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.END
                                maxWidth = (200 * density).toInt()
                            }
                            addView(progressText)

                            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, sizePx).apply {
                                gravity = Gravity.TOP or Gravity.END
                                topMargin = (160 * density).toInt()
                                marginEnd = (16 * density).toInt()
                            }
                            
                            setOnTouchListener { v, event ->
                                when (event.action) {
                                    android.view.MotionEvent.ACTION_DOWN -> {
                                        normalBg.setColor(android.graphics.Color.parseColor("#ebd300"))
                                        normalBg.setStroke((3 * density).toInt(), android.graphics.Color.parseColor("#ffe600"))
                                        v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(100).start()
                                    }
                                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                                        normalBg.setColor(android.graphics.Color.parseColor("#ffe600"))
                                        normalBg.setStroke((3 * density).toInt(), android.graphics.Color.parseColor("#ffe600"))
                                        v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(150).start()
                                    }
                                }
                                false
                            }

                            if (isPlaylistDownloading || playlistDownloadState == 1) {
                                btnDrawable.animState = playlistDownloadState
                                btnDrawable.downloadProgress = playlistDownloadProgress
                                progressText.visibility = android.view.View.VISIBLE
                                progressText.text = if (playlistDownloadText.isNotEmpty()) playlistDownloadText else "Загрузка..."
                                btnDrawable.invalidateSelf()
                            } else if (playlistDownloadState == 2) {
                                btnDrawable.animState = 2
                                btnDrawable.downloadProgress = 100f
                                progressText.visibility = android.view.View.VISIBLE
                                progressText.text = if (playlistDownloadText.isNotEmpty()) playlistDownloadText else "Готово!"
                                btnDrawable.invalidateSelf()
                            }

                            val playlistListener: (Int, Float, String) -> Unit = { state, progress, text ->
                                activity.runOnUiThread {
                                    if (state == 1 || (state != 1 && text.isNotEmpty())) {
                                        if (progressText.visibility != android.view.View.VISIBLE) {
                                            android.transition.TransitionManager.beginDelayedTransition(playlistBtn, android.transition.AutoTransition().apply { duration = 200 })
                                            progressText.visibility = android.view.View.VISIBLE
                                        }
                                    } else if (state == 0 && text.isEmpty() && progressText.visibility != android.view.View.GONE) {
                                        android.transition.TransitionManager.beginDelayedTransition(playlistBtn, android.transition.AutoTransition().apply { duration = 200 })
                                        progressText.visibility = android.view.View.GONE
                                    }

                                    if (text.isNotEmpty() && progressText.text != text) {
                                        progressText.text = text
                                    }
                                    btnDrawable.animState = state
                                    btnDrawable.downloadProgress = progress
                                    btnDrawable.invalidateSelf()

                                    if (state == 0 || state == 2) {
                                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                            if (!isPlaylistDownloading) {
                                                playlistDownloadState = 0
                                                playlistDownloadProgress = 0f
                                                playlistDownloadText = ""
                                                android.transition.TransitionManager.beginDelayedTransition(playlistBtn, android.transition.AutoTransition().apply { duration = 200 })
                                                progressText.visibility = android.view.View.GONE
                                                btnDrawable.animState = 0
                                                btnDrawable.downloadProgress = 0f
                                                btnDrawable.invalidateSelf()
                                            }
                                        }, 2000)
                                    }
                                }
                            }
                            playlistProgressListeners.add(playlistListener)
                            addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
                                override fun onViewAttachedToWindow(v: android.view.View) {}
                                override fun onViewDetachedFromWindow(v: android.view.View) {
                                    playlistProgressListeners.remove(playlistListener)
                                }
                            })

                            setOnLongClickListener {
                                showDownloadsOverlay(activity)
                                true
                            }

                            setOnClickListener {
                                if (isPlaylistDownloading) {
                                    cancelPlaylistDownload = true
                                    progressText.text = "Остановка..."
                                    return@setOnClickListener
                                }

                                if (cachedUserId == null && cachedPlaylistId == null && cachedAlbumId == null) {
                                    try {
                                        val f = File(activity.filesDir, "yamusic_current_playlist.txt")
                                        if (f.exists()) {
                                            val lines = f.readLines()
                                            val u = lines.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() }
                                            val p = lines.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                                            val a = lines.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
                                            if (a != null) {
                                                cachedAlbumId = a
                                            } else if (u != null && p != null) {
                                                cachedUserId = u
                                                cachedPlaylistId = p
                                            }
                                        }
                                    } catch (e: Throwable) {}
                                }

                                val uId = cachedUserId
                                val pId = cachedPlaylistId
                                val aId = cachedAlbumId
                                if ((uId == null || pId == null) && aId == null) {
                                    Toast.makeText(activity, "Сначала откройте страницу плейлиста или альбома!", Toast.LENGTH_SHORT).show()
                                    return@setOnClickListener
                                }
                                
                                val token = findToken(activity)
                                if (token.isNullOrEmpty()) {
                                    Toast.makeText(activity, "Токен не найден! Пожалуйста, прослушайте любой трек или войдите в аккаунт.", Toast.LENGTH_LONG).show()
                                    return@setOnClickListener
                                }

                                val config = loadConfig(activity)
                                val baseDownloadFolder = getDownloadPath(config)
                                val coverSize = config.coverSize

                                isPlaylistDownloading = true
                                cancelPlaylistDownload = false
                                notifyPlaylistProgress(1, 0f, "Запуск...")

                                downloadPlaylistOrAlbum(
                                    activity, uId, pId, aId, config.quality, baseDownloadFolder, token, coverSize
                                )
                            }
                        }
                        rootView.addView(playlistBtn)
                        // Slide-in + fade entrance animation for playlist button (delayed)
                        playlistBtn.animate()
                            .alpha(1f)
                            .translationX(0f)
                            .setStartDelay(150)
                            .setDuration(400)
                            .setInterpolator(android.view.animation.OvershootInterpolator(1.2f))
                            .start()
                    }
                }
            )
        } catch (t: Throwable) {
            android.util.Log.e("YaMusicLsposed", "Error hooking UI: ${t.message}")
        }
    }

    private fun showSettingsOverlay(activity: Activity) {
        injectModuleAssets(activity)
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        
        val decorView = activity.window.decorView
        val bitmap = try {
            val bmp = android.graphics.Bitmap.createBitmap(decorView.width, decorView.height, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            decorView.draw(canvas)
            bmp
        } catch (e: Exception) { null }
        
        val dialog = object : android.app.Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen) {
            private var isClosing = false
            override fun onBackPressed() {
                if (isClosing) return
                isClosing = true
                val view = findViewById<ViewGroup>(android.R.id.content)?.getChildAt(0)
                if (view != null) {
                    view.animate().alpha(0f).setDuration(250).withEndAction { dismiss() }.start()
                } else {
                    dismiss()
                }
            }
        }

        val composeView = androidx.compose.ui.platform.ComposeView(activity).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setupComposeEnvironment(activity)
        }

        fun closeOverlay() {
            dialog.onBackPressed()
        }
        
        composeView.setContent {
            YaMusicSettingsScreen(
                config = loadConfig(activity),
                backgroundBitmap = bitmap,
                onClose = { closeOverlay() },
                onSave = { newConfig ->
                    saveConfig(activity, newConfig)
                    Toast.makeText(activity, "Настройки сохранены!", Toast.LENGTH_SHORT).show()
                    closeOverlay()
                },
                activity = activity
            )
        }
        
        dialog.setContentView(composeView)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        
        composeView.alpha = 0f
        dialog.show()
        composeView.animate().alpha(1f).setDuration(250).start()
    }

    private fun showDownloadsOverlay(activity: Activity) {
        injectModuleAssets(activity)
        val decorView = activity.window.decorView
        val bitmap = try {
            val bmp = android.graphics.Bitmap.createBitmap(decorView.width, decorView.height, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            decorView.draw(canvas)
            bmp
        } catch (e: Exception) { null }

        val dialog = object : android.app.Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen) {
            private var isClosing = false
            override fun onBackPressed() {
                if (isClosing) return
                isClosing = true
                val view = findViewById<ViewGroup>(android.R.id.content)?.getChildAt(0)
                if (view != null) {
                    view.animate().alpha(0f).setDuration(250).withEndAction { dismiss() }.start()
                } else {
                    dismiss()
                }
            }
        }

        val composeView = androidx.compose.ui.platform.ComposeView(activity).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setupComposeEnvironment(activity)
        }

        fun closeOverlay() {
            dialog.onBackPressed()
        }
        
        composeView.setContent {
            YaMusicDownloadsScreen(
                backgroundBitmap = bitmap,
                onClose = { closeOverlay() }
            )
        }
        
        dialog.setContentView(composeView)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        
        composeView.alpha = 0f
        dialog.show()
        composeView.animate().alpha(1f).setDuration(250).start()
    }
    private fun hookNetworkForToken(lpparam: XC_LoadPackage.LoadPackageParam) {
        // 1. OkHttp Request$Builder.build()
        try {
            val reqBuilderClass = XposedHelpers.findClass("okhttp3.Request\$Builder", lpparam.classLoader)
            XposedHelpers.findAndHookMethod(reqBuilderClass, "build", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val req = param.result ?: return
                    inspectOkHttpRequest(req, appContext)
                }
            })
        } catch (t: Throwable) {}

        // 2. OkHttp RealInterceptorChain.proceed(Request) and Interceptor$Chain.proceed(Request)
        try {
            val chainClass = XposedHelpers.findClass("okhttp3.internal.http.RealInterceptorChain", lpparam.classLoader)
            XposedBridge.hookAllMethods(chainClass, "proceed", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val req = param.args.firstOrNull() ?: return
                    inspectOkHttpRequest(req, appContext)
                }
            })
        } catch (t: Throwable) {}

        try {
            val chainInterface = XposedHelpers.findClass("okhttp3.Interceptor\$Chain", lpparam.classLoader)
            XposedBridge.hookAllMethods(chainInterface, "proceed", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val req = param.args.firstOrNull() ?: return
                    inspectOkHttpRequest(req, appContext)
                }
            })
        } catch (t: Throwable) {}

        // 3. OkHttp Request$Builder header / addHeader
        try {
            val reqBuilderClass = XposedHelpers.findClass("okhttp3.Request\$Builder", lpparam.classLoader)
            val builderHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val k = param.args.getOrNull(0) as? String
                    val v = param.args.getOrNull(1) as? String
                    checkHeaderKeyValue(k, v, appContext)
                }
            }
            XposedBridge.hookAllMethods(reqBuilderClass, "header", builderHook)
            XposedBridge.hookAllMethods(reqBuilderClass, "addHeader", builderHook)
        } catch (t: Throwable) {}

        // 4. OkHttp Headers$Builder add / set
        try {
            val headersBuilderClass = XposedHelpers.findClass("okhttp3.Headers\$Builder", lpparam.classLoader)
            val hbHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val arg0 = param.args.getOrNull(0) as? String ?: return
                    if (param.args.size > 1) {
                        val arg1 = param.args.getOrNull(1) as? String
                        checkHeaderKeyValue(arg0, arg1, appContext)
                    } else {
                        checkHeaderLine(arg0, appContext)
                    }
                }
            }
            XposedBridge.hookAllMethods(headersBuilderClass, "add", hbHook)
            XposedBridge.hookAllMethods(headersBuilderClass, "set", hbHook)
        } catch (t: Throwable) {}

        // 5. HttpURLConnection setRequestProperty / addRequestProperty
        try {
            val httpConnHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val k = param.args.getOrNull(0) as? String
                    val v = param.args.getOrNull(1) as? String
                    checkHeaderKeyValue(k, v, appContext)
                    try {
                        val url = (param.thisObject as? HttpURLConnection)?.url?.toString() ?: ""
                        if (url.isNotEmpty()) inspectUrl(url)
                    } catch (e: Throwable) {}
                }
            }
            XposedHelpers.findAndHookMethod(HttpURLConnection::class.java, "setRequestProperty", String::class.java, String::class.java, httpConnHook)
            XposedHelpers.findAndHookMethod(HttpURLConnection::class.java, "addRequestProperty", String::class.java, String::class.java, httpConnHook)
        } catch (t: Throwable) {}

        // 6. Cronet UrlRequest$Builder / ExperimentalUrlRequest$Builder
        for (cronetClassName in arrayOf("org.chromium.net.UrlRequest\$Builder", "org.chromium.net.ExperimentalUrlRequest\$Builder")) {
            try {
                val cronetClass = XposedHelpers.findClass(cronetClassName, lpparam.classLoader)
                XposedBridge.hookAllMethods(cronetClass, "addHeader", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val k = param.args.getOrNull(0) as? String
                        val v = param.args.getOrNull(1) as? String
                        checkHeaderKeyValue(k, v, appContext)
                    }
                })
            } catch (t: Throwable) {}
        }

        // 7. Common Yandex Auth / Passport SDK constructors
        val authClasses = listOf(
            "com.yandex.authsdk.YandexAuthToken",
            "com.yandex.passport.api.PassportToken",
            "com.yandex.passport.internal.entities.Token",
            "ru.yandex.music.data.auth.PassportToken"
        )
        for (clsName in authClasses) {
            try {
                val cls = XposedHelpers.findClass(clsName, lpparam.classLoader)
                XposedBridge.hookAllConstructors(cls, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        for (arg in param.args) {
                            val s = arg?.toString()?.trim() ?: continue
                            if (isValidToken(s)) {
                                onTokenFound(s, "Constructor $clsName", appContext)
                            }
                        }
                    }
                })
            } catch (t: Throwable) {}
        }
    }

    private fun startDownloadProcess(activity: Activity) {
        if (currentMediaId == null) {
            try {
                val f = File(activity.filesDir, "yamusic_current_media.txt")
                if (f.exists()) {
                    val lines = f.readLines()
                    if (lines.isNotEmpty() && lines[0].isNotBlank()) {
                        currentMediaId = lines[0]
                        if (lines.size > 1 && currentTitle == null) currentTitle = lines[1]
                        if (lines.size > 2 && currentArtist == null) currentArtist = lines[2]
                        if (lines.size > 3 && currentAlbumArtUri == null) currentAlbumArtUri = lines[3]
                        if (lines.size > 4 && currentDuration == 0L) currentDuration = lines[4].toLongOrNull() ?: 0L
                    }
                }
            } catch (e: Throwable) {}
        }

        val title = (currentTitle ?: "Unknown Title").removeSuffix(" *").trim()
        val artist = currentArtist ?: "Unknown Artist"
        val rawMediaId = currentMediaId

        if (rawMediaId == null) {
            Toast.makeText(activity, "Не найден ID! Включите трек.", Toast.LENGTH_SHORT).show()
            return
        }

        val config = loadConfig(activity)
        val downloadFolder = getDownloadPath(config)
        val targetQuality = config.quality
        val shouldDownloadCover = config.cover
        val coverSize = config.coverSize

        thread {
            var token = findToken(activity)
            if (token.isNullOrEmpty()) {
                activity.runOnUiThread {
                    Toast.makeText(activity, "Необходим токен авторизации! Включите любой трек или введите его в настройках.", Toast.LENGTH_LONG).show()
                    notifyTrackProgress(0, 0f, "")
                }
                return@thread
            }
            val exchanged = exchangeXTokenIfNeeded(token) ?: token
            if (exchanged != token) {
                token = exchanged
                cachedToken = exchanged
                try {
                    activity.getSharedPreferences("YaMusicDL_Prefs", Context.MODE_PRIVATE)
                        .edit().putString("token", exchanged).commit()
                    File(activity.filesDir, "yamusic_lsposed_token.txt").writeText(exchanged)
                } catch (e: Throwable) {}
            }

            notifyTrackProgress(1, 0f, "Загрузка...")
            try {
                var resolvedMediaId: String? = null
                var downloadInfoUrlStr: String? = null
                var coverUrl: String? = null
                if (shouldDownloadCover && currentAlbumArtUri != null) {
                    coverUrl = currentAlbumArtUri?.replace(Regex("\\d+x\\d+"), coverSize)
                }

                // 1. Direct ID from active playback takes highest priority!
                val directCandidate = rawMediaId?.substringBefore(":")
                if (directCandidate != null && directCandidate.length >= 6 && directCandidate.all { it.isDigit() }) {
                    resolvedMediaId = directCandidate
                }

                // 2. Extract Album ID from Cover Art URI and find track by duration
                if (resolvedMediaId == null && currentAlbumArtUri != null) {
                    try {
                        val matcher = java.util.regex.Pattern.compile("\\.a\\.(\\d+)-").matcher(currentAlbumArtUri!!)
                        if (matcher.find()) {
                            val albumId = matcher.group(1)
                            val albumUrl = java.net.URL("https://api.music.yandex.net/albums/$albumId/with-tracks")
                            val albumConn = albumUrl.openConnection() as java.net.HttpURLConnection
                            albumConn.setRequestProperty("Authorization", "OAuth $token")
                            
                            val albumResponse = albumConn.inputStream.bufferedReader().use(java.io.BufferedReader::readText)
                            val root = org.json.JSONObject(albumResponse)
                            val result = root.optJSONObject("result")
                            if (result != null) {
                                val volumes = result.optJSONArray("volumes")
                                if (volumes != null) {
                                    var bestDiff = Long.MAX_VALUE
                                    for (i in 0 until volumes.length()) {
                                        val volume = volumes.optJSONArray(i) ?: continue
                                        for (j in 0 until volume.length()) {
                                            val trackObj = volume.optJSONObject(j) ?: continue
                                            val tId = trackObj.optString("id")
                                            val tDuration = trackObj.optLong("durationMs", 0L)
                                            
                                            val diff = Math.abs(tDuration - currentDuration)
                                            if (diff < 3000 && diff < bestDiff) {
                                                bestDiff = diff
                                                resolvedMediaId = tId
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        android.util.Log.e("YaMusicLsposed", "Album API error: ${e.message}")
                    }
                }
                
                // 3. Search API by artist & title
                if (resolvedMediaId == null) {
                    val searchQuery = java.net.URLEncoder.encode("$artist $title", "UTF-8")
                    val searchUrl = java.net.URL("https://api.music.yandex.net/search?text=$searchQuery&type=track&page=0")
                    val searchConn = searchUrl.openConnection() as java.net.HttpURLConnection
                    searchConn.setRequestProperty("Authorization", "OAuth $token")
                    
                    try {
                        val searchResponse = searchConn.inputStream.bufferedReader().use(java.io.BufferedReader::readText)
                        val json = org.json.JSONObject(searchResponse)
                        if (json.has("result") && json.getJSONObject("result").has("tracks")) {
                            val tracks = json.getJSONObject("result").getJSONObject("tracks").getJSONArray("results")
                            
                            var bestMatchTrack: org.json.JSONObject? = null
                            var bestMatchScore = -100
                            
                            for (i in 0 until tracks.length()) {
                                val track = tracks.getJSONObject(i)
                                val tTitle = track.optString("title", "")
                                var tArtist = ""
                                if (track.has("artists")) {
                                    val arr = track.getJSONArray("artists")
                                    val list = mutableListOf<String>()
                                    for (j in 0 until arr.length()) list.add(arr.getJSONObject(j).optString("name", ""))
                                    tArtist = list.joinToString(", ")
                                }
                                
                                var score = 0
                                if (tTitle.equals(title, ignoreCase = true)) score += 20
                                else if (tTitle.contains(title, ignoreCase = true) || title.contains(tTitle, ignoreCase = true)) score += 10
                                
                                if (tArtist.equals(artist, ignoreCase = true)) score += 20
                                else if (tArtist.contains(artist, ignoreCase = true) || artist.contains(tArtist, ignoreCase = true)) score += 10
                                
                                val trackDur = track.optLong("durationMs", 0L)
                                if (currentDuration > 0L && Math.abs(trackDur - currentDuration) < 2500L) {
                                    score += 50
                                }
                                
                                if (score > bestMatchScore) {
                                    bestMatchScore = score
                                    bestMatchTrack = track
                                }
                            }
                            
                            if (bestMatchTrack != null) {
                                resolvedMediaId = bestMatchTrack.getString("id")
                                if (coverUrl == null && shouldDownloadCover && bestMatchTrack.has("coverUri")) {
                                    coverUrl = "https://" + bestMatchTrack.getString("coverUri").replace("%%", coverSize)
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        android.util.Log.e("YaMusicLsposed", "JSON parse error - ${e.message}")
                    }
                }

                // 4. Only if not playing and not resolved, check clipboard
                if (resolvedMediaId == null) {
                    try {
                        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        if (clipboard.hasPrimaryClip()) {
                            val text = clipboard.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
                            if (text.contains("music.yandex.ru/album/") && text.contains("/track/")) {
                                val matcher = java.util.regex.Pattern.compile("track/(\\d+)").matcher(text)
                                if (matcher.find()) {
                                    resolvedMediaId = matcher.group(1)
                                    activity.runOnUiThread { Toast.makeText(activity, "Загрузка по ссылке из буфера!", Toast.LENGTH_SHORT).show() }
                                }
                            }
                        }
                    } catch (e: Throwable) {}
                }

                if (resolvedMediaId == null) {
                    notifyTrackProgress(0, 0f, "")
                    return@thread
                }

                val uncensoredUrl = if (config.antiCensorEnabled && config.antiCensorDownload) {
                    AntiCensorCatalog.urlFor(resolvedMediaId)
                } else null

                if (uncensoredUrl != null) {
                    var finalTitle = title.removeSuffix(" *").trim()
                    var finalArtist = artist
                    var finalCoverUrl = coverUrl
                    try {
                        val trackUrl = URL("https://api.music.yandex.net/tracks/$resolvedMediaId")
                        val trackConn = trackUrl.openConnection() as HttpURLConnection
                        trackConn.connectTimeout = 5000
                        trackConn.readTimeout = 5000
                        if (token.isNotEmpty()) {
                            trackConn.setRequestProperty("Authorization", "OAuth $token")
                        }
                        if (trackConn.responseCode in 200..299) {
                            val trackResponse = trackConn.inputStream.bufferedReader().use(BufferedReader::readText)
                            val trackJson = org.json.JSONObject(trackResponse)
                            val trackArray = trackJson.optJSONArray("result")
                            if (trackArray != null && trackArray.length() > 0) {
                                val track = trackArray.getJSONObject(0)
                                val tTitle = track.optString("title", finalTitle).removeSuffix(" *").trim()
                                val tVersion = track.optString("version", "")
                                if (tTitle.isNotEmpty()) {
                                    finalTitle = if (tVersion.isNotEmpty()) "$tTitle ($tVersion)" else tTitle
                                }
                                val arr = track.optJSONArray("artists")
                                if (arr != null && arr.length() > 0) {
                                    val list = mutableListOf<String>()
                                    for (j in 0 until arr.length()) {
                                        val n = arr.optJSONObject(j)?.optString("name", "") ?: ""
                                        if (n.isNotEmpty()) list.add(n)
                                    }
                                    if (list.isNotEmpty()) finalArtist = list.joinToString(", ")
                                }
                                val albums = track.optJSONArray("albums")
                                if (albums != null && albums.length() > 0 && shouldDownloadCover) {
                                    val coverUri = albums.getJSONObject(0).optString("coverUri", "")
                                    if (coverUri.isNotEmpty()) {
                                        finalCoverUrl = "https://" + coverUri.replace("%%", coverSize)
                                    }
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        android.util.Log.e("YaMusicLsposed", "Failed to fetch track info for uncensored: ${e.message}")
                    }
                    try {
                        val meta = AntiCensorCatalog.getMeta()
                        val metaObj = meta.tracks[resolvedMediaId]
                        if (metaObj != null) {
                            val mt = metaObj.optString("title", "").removeSuffix(" *").trim()
                            if (mt.isNotEmpty()) finalTitle = mt
                            val mArtists = metaObj.optJSONArray("artists")
                            if (mArtists != null && mArtists.length() > 0) {
                                val list = mutableListOf<String>()
                                for (j in 0 until mArtists.length()) {
                                    val n = mArtists.optJSONObject(j)?.optString("name", "") ?: ""
                                    if (n.isNotEmpty()) list.add(n)
                                }
                                if (list.isNotEmpty()) finalArtist = list.joinToString(", ")
                            }
                            if (shouldDownloadCover && finalCoverUrl.isNullOrEmpty()) {
                                val mCover = metaObj.optString("coverUri", "")
                                if (mCover.isNotEmpty()) {
                                    finalCoverUrl = (if (mCover.startsWith("http")) mCover else "https://$mCover").replace("%%", coverSize)
                                }
                            }
                        }
                        if (shouldDownloadCover && finalCoverUrl.isNullOrEmpty()) {
                            val albumId = meta.trackAlbums[resolvedMediaId]
                            val aCover = albumId?.let { meta.albums[it]?.optString("coverUri", "") } ?: ""
                            if (aCover.isNotEmpty()) {
                                finalCoverUrl = (if (aCover.startsWith("http")) aCover else "https://$aCover").replace("%%", coverSize)
                            }
                        }
                    } catch (_: Throwable) {}

                    initNotification(activity)
                    val savedSuccess = downloadAndTagFile(
                        activity = activity,
                        audioUrl = uncensoredUrl,
                        coverUrl = finalCoverUrl,
                        artist = finalArtist,
                        title = finalTitle,
                        downloadFolder = downloadFolder,
                        targetExtension = "mp3"
                    ) { progress ->
                        notifyTrackProgress(1, progress, "Загрузка ${progress.toInt()}%")
                        updateNotification("Скачивание трека", "$finalArtist - $finalTitle", 100, progress.toInt(), false)
                    }
                    cancelNotification()
                    if (savedSuccess) {
                        notifyTrackProgress(2, 100f, "Готово!")
                        Thread.sleep(1000)
                        notifyTrackProgress(0, 0f, "")
                    } else {
                        notifyTrackProgress(0, 0f, "Ошибка сохранения!")
                        activity.runOnUiThread {
                            Toast.makeText(activity, "Не удалось сохранить файл! Проверьте папку.", Toast.LENGTH_LONG).show()
                        }
                    }
                    return@thread
                }
                
                if (downloadInfoUrlStr == null) {
                    val infoUrl = URL("https://api.music.yandex.net/tracks/$resolvedMediaId/download-info")
                    val infoConn = infoUrl.openConnection() as HttpURLConnection
                    infoConn.setRequestProperty("Authorization", "OAuth $token")
                    val infoResponse = infoConn.inputStream.bufferedReader().use(BufferedReader::readText)
                    
                    try {
                        val infoJson = org.json.JSONObject(infoResponse)
                        val resultArr = infoJson.optJSONArray("result")
                        if (resultArr != null) {
                            var bestUrl: String? = null
                            var bestBitrate = 0
                            for (i in 0 until resultArr.length()) {
                                val item = resultArr.getJSONObject(i)
                                val url = item.optString("downloadInfoUrl", "")
                                val br = item.optInt("bitrateInKbps", 0)
                                if (url.isNotEmpty()) {
                                    if (br == targetQuality) {
                                        bestUrl = url
                                        break
                                    }
                                    if (br > bestBitrate) {
                                        bestBitrate = br
                                        bestUrl = url
                                    }
                                }
                            }
                            downloadInfoUrlStr = bestUrl
                        }
                    } catch (e: Throwable) {
                        android.util.Log.e("YaMusicLsposed", "JSON download-info parse error: ${e.message}")
                    }
                }



                if (downloadInfoUrlStr == null) {
                    notifyTrackProgress(0, 0f, "")
                    return@thread
                }

                val dlInfoConn = URL(downloadInfoUrlStr).openConnection() as HttpURLConnection
                dlInfoConn.setRequestProperty("Authorization", "OAuth $token")
                val dlInfoResponse = dlInfoConn.inputStream.bufferedReader().use(BufferedReader::readText)
                
                val hostMatcher = Pattern.compile("<host>(.*?)</host>").matcher(dlInfoResponse)
                val pathMatcher = Pattern.compile("<path>(.*?)</path>").matcher(dlInfoResponse)
                val tsMatcher = Pattern.compile("<ts>(.*?)</ts>").matcher(dlInfoResponse)
                val sMatcher = Pattern.compile("<s>(.*?)</s>").matcher(dlInfoResponse)
                
                if (hostMatcher.find() && pathMatcher.find() && tsMatcher.find() && sMatcher.find()) {
                    val host = hostMatcher.group(1)
                    val path = pathMatcher.group(1)
                    val ts = tsMatcher.group(1)
                    val s = sMatcher.group(1)
                    
                    val signStr = "XGRlBW9FXlekgbPrRHuALE$path${s}"
                    val md = MessageDigest.getInstance("MD5")
                    val digest = md.digest(signStr.toByteArray())
                    val sign = digest.joinToString("") { "%02x".format(it) }
                    
                    val finalDownloadUrl = "https://$host/get-mp3/$sign/$ts$path"
                    
                    var finalTitle = title
                    var finalArtist = artist
                    var finalCoverUrl = coverUrl
                    try {
                        val trackUrl = URL("https://api.music.yandex.net/tracks/$resolvedMediaId")
                        val trackConn = trackUrl.openConnection() as HttpURLConnection
                        if (token.isNotEmpty()) {
                            trackConn.setRequestProperty("Authorization", "OAuth $token")
                        }
                        val trackResponse = trackConn.inputStream.bufferedReader().use(BufferedReader::readText)
                        val trackJson = org.json.JSONObject(trackResponse)
                        if (trackJson.has("result")) {
                            val trackArray = trackJson.getJSONArray("result")
                            if (trackArray.length() > 0) {
                                val track = trackArray.getJSONObject(0)
                                val tTitle = track.optString("title", title).removeSuffix(" *").trim()
                                val tVersion = track.optString("version", "")
                                finalTitle = (if (tVersion.isNotEmpty()) "$tTitle ($tVersion)" else tTitle).removeSuffix(" *").trim()
                                
                                if (track.has("artists")) {
                                    val arr = track.getJSONArray("artists")
                                    val list = mutableListOf<String>()
                                    for (j in 0 until arr.length()) list.add(arr.getJSONObject(j).optString("name", ""))
                                    finalArtist = list.joinToString(", ")
                                }
                                
                                val albums = track.optJSONArray("albums")
                                if (albums != null && albums.length() > 0 && shouldDownloadCover) {
                                    val coverUri = albums.getJSONObject(0).optString("coverUri", "")
                                    if (coverUri.isNotEmpty()) {
                                        finalCoverUrl = "https://" + coverUri.replace("%%", coverSize)
                                    }
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        android.util.Log.e("YaMusicLsposed", "Failed to fetch track info: ${e.message}")
                    }
                    var streamDownloadUrl: String? = null
                    var targetExt = "mp3"

                    if (config.audioFormat.equals("FLAC", ignoreCase = true)) {
                        val direct = fetchStreamUrlDirectly(resolvedMediaId, token, "lossless", ALL_STREAM_CODECS)
                        if (direct != null) {
                            streamDownloadUrl = direct.url
                            targetExt = if (direct.codec.contains("flac")) "flac" else if (direct.codec.contains("mp4") || direct.codec.contains("aac")) "m4a" else "mp3"
                        }
                    } else if (config.audioFormat.equals("M4A", ignoreCase = true)) {
                        val direct = fetchStreamUrlDirectly(resolvedMediaId, token, "hq", listOf("aac-mp4", "aac"))
                        if (direct != null) {
                            streamDownloadUrl = direct.url
                            targetExt = "m4a"
                        }
                    } else if (config.audioFormat.equals("MP3", ignoreCase = true)) {
                        val targetQualityStr = if (targetQuality == 320) "hq" else "standard"
                        val direct = fetchStreamUrlDirectly(resolvedMediaId, token, targetQualityStr, listOf("mp3"))
                        if (direct != null) {
                            streamDownloadUrl = direct.url
                            targetExt = "mp3"
                        }
                    }

                    val effectiveUrl = streamDownloadUrl ?: finalDownloadUrl

                    initNotification(activity)
                    val savedSuccess = downloadAndTagFile(
                        activity = activity,
                        audioUrl = effectiveUrl,
                        coverUrl = finalCoverUrl,
                        artist = finalArtist,
                        title = finalTitle,
                        downloadFolder = downloadFolder,
                        targetExtension = targetExt
                    ) { progress ->
                        notifyTrackProgress(1, progress, "Загрузка ${progress.toInt()}%")
                        updateNotification("Скачивание трека", "$finalArtist - $finalTitle", 100, progress.toInt(), false)
                    }
                    
                    cancelNotification()
                    if (savedSuccess) {
                        notifyTrackProgress(2, 100f, "Готово!")
                        Thread.sleep(1000)
                        notifyTrackProgress(0, 0f, "")
                    } else {
                        notifyTrackProgress(0, 0f, "Ошибка сохранения!")
                        activity.runOnUiThread {
                            Toast.makeText(activity, "Не удалось сохранить файл! Проверьте папку.", Toast.LENGTH_LONG).show()
                        }
                    }
                } else {
                    cancelNotification()
                    android.util.Log.e("YaMusicLsposed", "XML parse error")
                }
            } catch (e: Throwable) {
                cancelNotification()
                android.util.Log.e("YaMusicLsposed", "Download error - ${e.stackTraceToString()}")
            }
        }
    }

    private fun downloadAndTagFile(
        activity: Activity,
        audioUrl: String,
        coverUrl: String?,
        artist: String,
        title: String,
        downloadFolder: String,
        trackIndex: Int = 0,
        totalTracks: Int = 1,
        cancelCheck: (() -> Boolean)? = null,
        targetExtension: String = "mp3",
        onProgress: (Float) -> Unit
    ): Boolean {
        val cleanArtist = sanitizeFileName(artist).ifEmpty { "Unknown Artist" }
        val cleanTitle = sanitizeFileName(title).ifEmpty { "Unknown Title" }
        val fileName = "$cleanArtist - $cleanTitle.$targetExtension"
        val outDir = File(downloadFolder)
        if (!outDir.exists()) outDir.mkdirs()
        val outFile = File(outDir, fileName)
        val tempId = "${System.currentTimeMillis()}_${(1000..9999).random()}"
        val tempFile = File(activity.cacheDir, "temp_${tempId}.$targetExtension")
        
        try {
            val audioConn = URL(audioUrl).openConnection() as HttpURLConnection
            val contentLength = audioConn.contentLength
            audioConn.inputStream.use { input ->
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(32768)
                    var bytesRead: Int
                    var totalRead = 0L
                    var lastReportTime = System.currentTimeMillis()
                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        if (cancelCheck?.invoke() == true) {
                            throw RuntimeException("Cancelled")
                        }
                        output.write(buffer, 0, bytesRead)
                        totalRead += bytesRead
                        val now = System.currentTimeMillis()
                        if (contentLength > 0 && (now - lastReportTime > 200 || totalRead.toLong() == contentLength.toLong())) {
                            lastReportTime = now
                            val p = (totalRead.toFloat() / contentLength) * 100f
                            onProgress(p)
                        }
                    }
                }
            }
            
            var coverBytes: ByteArray? = null
            if (coverUrl != null) {
                try {
                    val coverConn = URL(coverUrl).openConnection() as HttpURLConnection
                    coverConn.connectTimeout = 5000
                    coverConn.readTimeout = 5000
                    if (coverConn.responseCode in 200..299) {
                        coverBytes = coverConn.inputStream.readBytes()
                    }
                } catch (e: Throwable) {
                    android.util.Log.e("YaMusicLsposed", "Failed to download cover - ${e.message}")
                }
            }

            if (targetExtension == "flac") {
                try {
                    val rawBytes = tempFile.readBytes()
                    val pureFlac = YaMusicCacheDecryptor.extractFlacFromMp4(rawBytes) ?: rawBytes
                    val taggedFlac = if (pureFlac.size >= 4 && pureFlac[0] == 0x66.toByte() && pureFlac[1] == 0x4C.toByte()) {
                        YaMusicCacheDecryptor.tagFlacFile(pureFlac, title, artist, coverBytes)
                    } else {
                        YaMusicCacheDecryptor.tagM4aFile(rawBytes, title, artist, coverBytes)
                    }
                    outFile.writeBytes(taggedFlac)
                } catch (e: Throwable) {
                    tempFile.copyTo(outFile, overwrite = true)
                }
            } else if (targetExtension == "m4a") {
                try {
                    val rawBytes = tempFile.readBytes()
                    val taggedM4a = YaMusicCacheDecryptor.tagM4aFile(rawBytes, title, artist, coverBytes)
                    outFile.writeBytes(taggedM4a)
                } catch (e: Throwable) {
                    tempFile.copyTo(outFile, overwrite = true)
                }
            } else if (targetExtension == "mp3") {
                try {
                    val mp3file = Mp3File(tempFile.absolutePath)
                    val id3v2Tag = if (mp3file.hasId3v2Tag()) mp3file.id3v2Tag else com.mpatric.mp3agic.ID3v23Tag()
                    id3v2Tag.artist = artist
                    id3v2Tag.title = title
                    
                    if (coverBytes != null && coverBytes.isNotEmpty()) {
                        val isPng = coverBytes.size > 8 && coverBytes[0] == 0x89.toByte() && coverBytes[1] == 0x50.toByte()
                        id3v2Tag.setAlbumImage(coverBytes, if (isPng) "image/png" else "image/jpeg")
                    }
                    
                    val id3v1Tag = if (mp3file.hasId3v1Tag()) mp3file.id3v1Tag else com.mpatric.mp3agic.ID3v1Tag()
                    id3v1Tag.artist = artist.take(30)
                    id3v1Tag.title = title.take(30)
                    mp3file.id3v1Tag = id3v1Tag
                    
                    mp3file.id3v2Tag = id3v2Tag
                    val taggedTempFile = File(activity.cacheDir, "tagged_${tempId}.mp3")
                    mp3file.save(taggedTempFile.absolutePath)
                    
                    taggedTempFile.copyTo(outFile, overwrite = true)
                    taggedTempFile.delete()
                } catch (tagError: Throwable) {
                    android.util.Log.e("YaMusicLsposed", "Tagging error, saving raw mp3: ${tagError.message}")
                    tempFile.copyTo(outFile, overwrite = true)
                }
            } else {
                tempFile.copyTo(outFile, overwrite = true)
            }
            tempFile.delete()
            
            try {
                android.media.MediaScannerConnection.scanFile(activity, arrayOf(outFile.absolutePath), null, null)
                val mediaScanIntent = Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE).apply { data = Uri.fromFile(outFile) }
                activity.sendBroadcast(mediaScanIntent)
            } catch (e: Throwable) {}

            val baseTime = System.currentTimeMillis()
            val timeOffset = (totalTracks - trackIndex) * 1000L
            outFile.setLastModified(baseTime + timeOffset)

            return outFile.exists() && outFile.length() > 0
        } catch (e: Throwable) {
            android.util.Log.e("YaMusicLsposed", "Download error - ${e.stackTraceToString()}")
            tempFile.delete()
            return false
        }
    }

    private fun downloadTrackById(
        activity: Activity,
        trackId: String,
        title: String,
        artist: String,
        coverUrl: String?,
        targetQuality: Int,
        downloadFolder: String,
        token: String,
        trackIndex: Int = 0,
        totalTracks: Int = 1,
        cancelCheck: (() -> Boolean)? = null,
        audioFormat: String = "MP3",
        onStateChange: (Int, Float) -> Unit,
        onSuccess: () -> Unit,
        onError: (() -> Unit)? = null
    ) {
        kotlin.concurrent.thread {
            var attempts = 0
            val maxAttempts = 2
            while (attempts < maxAttempts) {
                attempts++
                try {
                    if (cancelCheck?.invoke() == true) { onError?.invoke(); return@thread }

                    val cleanTitle = title.removeSuffix(" *").trim()
                    val uncensoredUrl = if (AntiCensorConfig.enabled && AntiCensorConfig.useUncensoredForDownload) {
                        AntiCensorCatalog.urlFor(trackId)
                    } else null
                    if (uncensoredUrl != null) {
                        val ok = downloadAndTagFile(
                            activity = activity,
                            audioUrl = uncensoredUrl,
                            coverUrl = coverUrl,
                            artist = artist,
                            title = cleanTitle,
                            downloadFolder = downloadFolder,
                            trackIndex = trackIndex,
                            totalTracks = totalTracks,
                            cancelCheck = cancelCheck,
                            targetExtension = "mp3"
                        ) { progress ->
                            onStateChange(1, progress)
                        }
                        if (ok) {
                            onStateChange(2, 100f)
                            onSuccess()
                            return@thread
                        } else if (attempts >= maxAttempts) {
                            onError?.invoke()
                            return@thread
                        } else {
                            try { Thread.sleep(400) } catch (_: Throwable) {}
                            continue
                        }
                    }

                    var directDownloadUrl: String? = null
                    var targetExt = "mp3"

                    if (audioFormat.equals("FLAC", ignoreCase = true)) {
                        val direct = fetchStreamUrlDirectly(trackId, token, "lossless", ALL_STREAM_CODECS)
                        if (direct != null) {
                            directDownloadUrl = direct.url
                            targetExt = if (direct.codec.contains("flac")) "flac" else if (direct.codec.contains("mp4") || direct.codec.contains("aac")) "m4a" else "mp3"
                        }
                    } else if (audioFormat.equals("M4A", ignoreCase = true)) {
                        val direct = fetchStreamUrlDirectly(trackId, token, "hq", listOf("aac-mp4", "aac"))
                        if (direct != null) {
                            directDownloadUrl = direct.url
                            targetExt = "m4a"
                        }
                    } else if (audioFormat.equals("MP3", ignoreCase = true)) {
                        val targetQualityStr = if (targetQuality == 320) "hq" else "standard"
                        val direct = fetchStreamUrlDirectly(trackId, token, targetQualityStr, listOf("mp3"))
                        if (direct != null) {
                            directDownloadUrl = direct.url
                            targetExt = "mp3"
                        }
                    }

                    if (directDownloadUrl != null) {
                        val ok = downloadAndTagFile(
                            activity = activity,
                            audioUrl = directDownloadUrl,
                            coverUrl = coverUrl,
                            artist = artist,
                            title = title,
                            downloadFolder = downloadFolder,
                            trackIndex = trackIndex,
                            totalTracks = totalTracks,
                            cancelCheck = cancelCheck,
                            targetExtension = targetExt
                        ) { progress ->
                            onStateChange(1, progress)
                        }
                        if (ok) {
                            onStateChange(2, 100f)
                            onSuccess()
                            return@thread
                        } else {
                            if (attempts >= maxAttempts) {
                                onError?.invoke()
                                return@thread
                            }
                        }
                    }

                    var downloadInfoUrlStr: String? = null
                    val infoUrl = java.net.URL("https://api.music.yandex.net/tracks/$trackId/download-info")
                    val infoConn = infoUrl.openConnection() as java.net.HttpURLConnection
                    infoConn.connectTimeout = 15000
                    infoConn.readTimeout = 15000
                    infoConn.setRequestProperty("Authorization", "OAuth $token")
                    val infoResponse = infoConn.inputStream.bufferedReader().use(java.io.BufferedReader::readText)
                    
                    try {
                        val infoJson = org.json.JSONObject(infoResponse)
                        val resultArr = infoJson.optJSONArray("result")
                        if (resultArr != null) {
                            var bestUrl: String? = null
                            var bestBitrate = 0
                            for (i in 0 until resultArr.length()) {
                                val item = resultArr.getJSONObject(i)
                                val url = item.optString("downloadInfoUrl", "")
                                val br = item.optInt("bitrateInKbps", 0)
                                if (url.isNotEmpty()) {
                                    if (br == targetQuality) {
                                        bestUrl = url
                                        break
                                    }
                                    if (br > bestBitrate) {
                                        bestBitrate = br
                                        bestUrl = url
                                    }
                                }
                            }
                            downloadInfoUrlStr = bestUrl
                        }
                    } catch (e: Throwable) {
                        android.util.Log.e("YaMusicLsposed", "JSON download-info parse error: ${e.message}")
                    }
                    
                    if (downloadInfoUrlStr == null) {
                        android.util.Log.e("YaMusicLsposed", "Track $trackId ($title) unavailable, skipping")
                        onError?.invoke()
                        return@thread
                    }

                    val dlInfoConn = java.net.URL(downloadInfoUrlStr).openConnection() as java.net.HttpURLConnection
                    dlInfoConn.connectTimeout = 15000
                    dlInfoConn.readTimeout = 15000
                    dlInfoConn.setRequestProperty("Authorization", "OAuth $token")
                    val dlInfoResponse = dlInfoConn.inputStream.bufferedReader().use(java.io.BufferedReader::readText)
                    
                    val hostMatcher = java.util.regex.Pattern.compile("<host>(.*?)</host>").matcher(dlInfoResponse)
                    val pathMatcher = java.util.regex.Pattern.compile("<path>(.*?)</path>").matcher(dlInfoResponse)
                    val tsMatcher = java.util.regex.Pattern.compile("<ts>(.*?)</ts>").matcher(dlInfoResponse)
                    val sMatcher = java.util.regex.Pattern.compile("<s>(.*?)</s>").matcher(dlInfoResponse)
                    
                    if (hostMatcher.find() && pathMatcher.find() && tsMatcher.find() && sMatcher.find()) {
                        val host = hostMatcher.group(1)
                        val path = pathMatcher.group(1)
                        val ts = tsMatcher.group(1)
                        val s = sMatcher.group(1)
                        
                        val signStr = "XGRlBW9FXlekgbPrRHuALE$path${s}"
                        val md = java.security.MessageDigest.getInstance("MD5")
                        val digest = md.digest(signStr.toByteArray())
                        val sign = digest.joinToString("") { "%02x".format(it) }
                        
                        val finalDownloadUrl = "https://$host/get-mp3/$sign/$ts$path"
                        
                        val ok = downloadAndTagFile(
                            activity = activity,
                            audioUrl = finalDownloadUrl,
                            coverUrl = coverUrl,
                            artist = artist,
                            title = title,
                            downloadFolder = downloadFolder,
                            trackIndex = trackIndex,
                            totalTracks = totalTracks,
                            cancelCheck = cancelCheck,
                            targetExtension = "mp3"
                        ) { progress ->
                            onStateChange(1, progress)
                        }
                        if (ok) {
                            onStateChange(2, 100f)
                            onSuccess()
                            return@thread
                        } else {
                            if (attempts >= maxAttempts) {
                                onError?.invoke()
                                return@thread
                            }
                        }
                    } else {
                        android.util.Log.e("YaMusicLsposed", "XML parse error for track $trackId")
                        if (attempts >= maxAttempts) {
                            onError?.invoke()
                            return@thread
                        }
                    }
                } catch (e: Throwable) {
                    if (e.message != "Cancelled") {
                        android.util.Log.e("YaMusicLsposed", "Download error track $trackId (attempt $attempts): ${e.message}")
                    }
                    if (attempts >= maxAttempts || cancelCheck?.invoke() == true) {
                        onError?.invoke()
                        return@thread
                    } else {
                        try { Thread.sleep(400) } catch (te: Throwable) {}
                    }
                }
            }
        }
    }

    private fun downloadPlaylistOrAlbum(
        activity: Activity,
        userId: String?,
        playlistId: String?,
        albumId: String?,
        targetQuality: Int,
        downloadFolder: String,
        token: String,
        coverSize: String
    ) {
        kotlin.concurrent.thread {
            try {
                val config = loadConfig(activity)
                var effectiveToken = token
                val exchanged = exchangeXTokenIfNeeded(effectiveToken) ?: effectiveToken
                if (exchanged != effectiveToken) {
                    effectiveToken = exchanged
                    cachedToken = exchanged
                    try {
                        activity.getSharedPreferences("YaMusicDL_Prefs", Context.MODE_PRIVATE)
                            .edit().putString("token", exchanged).commit()
                        File(activity.filesDir, "yamusic_lsposed_token.txt").writeText(exchanged)
                    } catch (e: Throwable) {}
                }

                val isAlbum = albumId != null
                notifyPlaylistProgress(1, 0f, if (isAlbum) "Получение альбома..." else "Получение плейлиста...")
                
                val urlStr = if (isAlbum) {
                    "https://api.music.yandex.net/albums/$albumId/with-tracks"
                } else {
                    "https://api.music.yandex.net/users/$userId/playlists/$playlistId"
                }
                
                val url = java.net.URL(urlStr)
                val conn = url.openConnection() as java.net.HttpURLConnection
                if (effectiveToken.isNotEmpty()) {
                    conn.setRequestProperty("Authorization", "OAuth $effectiveToken")
                }
                
                val response = conn.inputStream.bufferedReader().use(java.io.BufferedReader::readText)
                val json = org.json.JSONObject(response)
                
                if (!json.has("result")) {
                    notifyPlaylistProgress(0, 0f, if (isAlbum) "Альбом не найден!" else "Плейлист не найден!")
                    return@thread
                }
                
                val result = json.getJSONObject("result")
                val collectionTitle = result.optString("title", if (isAlbum) "Unknown Album" else "Unknown Playlist")
                    .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                
                val targetFolder = "$downloadFolder/${if (isAlbum) "Albums" else "Playlists"}/$collectionTitle"
                
                var trackArray: org.json.JSONArray? = null
                
                if (isAlbum) {
                    if (result.has("volumes")) {
                        val volumes = result.getJSONArray("volumes")
                        trackArray = org.json.JSONArray()
                        for (i in 0 until volumes.length()) {
                            val volume = volumes.getJSONArray(i)
                            for (j in 0 until volume.length()) trackArray.put(volume.getJSONObject(j))
                        }
                    }
                } else {
                    if (result.has("tracks")) {
                         val t = result.get("tracks")
                         if (t is org.json.JSONArray) trackArray = t
                         else if (t is org.json.JSONObject && t.has("results")) trackArray = t.getJSONArray("results")
                    }
                }

                if (trackArray == null || trackArray.length() == 0) {
                    notifyPlaylistProgress(0, 0f, if (isAlbum) "Альбом пуст!" else "Плейлист пуст!")
                    return@thread
                }
                
                val seenIds = mutableSetOf<String>()
                val tracksToDownload = mutableListOf<org.json.JSONObject>()
                for (i in 0 until trackArray.length()) {
                    val item = trackArray.getJSONObject(i)
                    val track = if (item.has("track")) item.getJSONObject("track") else item
                    val isAvailable = track.optBoolean("available", true)
                    val hasError = track.has("error") && track.optString("error").isNotEmpty()
                    val tId = track.optString("id", "")
                    val hasAntiCensor = config.antiCensorEnabled && config.antiCensorDownload && AntiCensorCatalog.urlFor(tId) != null
                    if (((isAvailable && !hasError) || hasAntiCensor) && tId.isNotEmpty() && track.has("title") && seenIds.add(tId)) {
                        tracksToDownload.add(track)
                    }
                }

                if (tracksToDownload.isEmpty()) {
                    notifyPlaylistProgress(0, 0f, if (isAlbum) "Нет доступных треков в альбоме!" else "Нет доступных треков в плейлисте!")
                    return@thread
                }

                var index = 0
                val total = tracksToDownload.size
                var completedCount = 0
                var activeCount = 0
                val maxConcurrent = 4
                val lock = Object()
                
                initNotification(activity)
                notifyPlaylistProgress(1, 0f, "0/$total")
                updateNotification(if (isAlbum) "Скачивание альбома" else "Скачивание плейлиста", "0/$total", 100, 0, false)

                fun downloadNext() {
                    synchronized(lock) {
                        if (cancelPlaylistDownload) {
                            if (activeCount == 0) {
                                DownloadState.activeDownloads.clear()
                                cancelNotification()
                                notifyPlaylistProgress(0, 0f, "Отменено")
                            }
                            return
                        }

                        if (completedCount >= total) {
                            DownloadState.activeDownloads.clear()
                            cancelNotification()
                            notifyPlaylistProgress(2, 100f, "Готово!")
                            return
                        }

                        while (activeCount < maxConcurrent && index < total) {
                            val currentIndex = index
                            index++
                            
                            val track = tracksToDownload[currentIndex]
                            val tId = track.optString("id", "")
                            var tTitle = track.optString("title", "Unknown").removeSuffix(" *").trim()
                            val tVersion = track.optString("version", "")
                            if (tVersion.isNotEmpty()) {
                                tTitle = "$tTitle ($tVersion)"
                            }
                            var tArtist = "Unknown"
                            if (track.has("artists")) {
                                val arr = track.getJSONArray("artists")
                                val list = mutableListOf<String>()
                                for (j in 0 until arr.length()) list.add(arr.getJSONObject(j).optString("name", ""))
                                tArtist = list.joinToString(", ")
                            }
                            
                            var tCoverUrl: String? = null
                            val albums = track.optJSONArray("albums")
                            if (albums != null && albums.length() > 0) {
                                val coverUri = albums.getJSONObject(0).optString("coverUri", "")
                                if (coverUri.isNotEmpty()) {
                                    tCoverUrl = "https://" + coverUri.replace("%%", coverSize)
                                }
                            }

                            activeCount++
                            val activeDownload = ActiveDownload(tId, tTitle, tArtist)
                            DownloadState.activeDownloads.add(activeDownload)
                            
                            val advanceNext = {
                                DownloadState.activeDownloads.remove(activeDownload)
                                synchronized(lock) {
                                    activeCount--
                                    completedCount++
                                    val overallProgress = (completedCount.toFloat() / total) * 100f
                                    notifyPlaylistProgress(1, overallProgress, "$completedCount/$total")
                                    updateNotification(if (isAlbum) "Скачивание альбома" else "Скачивание плейлиста", "$completedCount/$total", 100, overallProgress.toInt(), false)
                                }
                                downloadNext()
                            }

                            downloadTrackById(
                                activity, tId, tTitle, tArtist, tCoverUrl, targetQuality, targetFolder, effectiveToken, currentIndex, total,
                                { cancelPlaylistDownload },
                                config.audioFormat,
                                { _, p -> activeDownload.progress = p },
                                advanceNext,
                                advanceNext
                            )
                        }
                    }
                }
                downloadNext()

            } catch (e: Exception) {
                cancelNotification()
                notifyPlaylistProgress(0, 0f, "Ошибка: ${e.message}")
            }
        }
    }
    private var notificationManager: android.app.NotificationManager? = null
    private var notificationBuilder: android.app.Notification.Builder? = null
    private val NOTIFICATION_ID = 9999

    private fun initNotification(activity: Activity) {
        if (notificationManager == null) {
            notificationManager = activity.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val channel = android.app.NotificationChannel("yamusicdl_channel", "YaMusicDL", android.app.NotificationManager.IMPORTANCE_LOW)
                notificationManager?.createNotificationChannel(channel)
            }
        }
        
        notificationBuilder = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            android.app.Notification.Builder(activity, "yamusicdl_channel")
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(activity)
        }
        
        val iconId = activity.resources.getIdentifier("ic_launcher", "mipmap", activity.packageName).takeIf { it != 0 }
            ?: activity.resources.getIdentifier("ic_launcher", "drawable", activity.packageName).takeIf { it != 0 }
            ?: android.R.drawable.stat_sys_download
            
        notificationBuilder?.setSmallIcon(iconId)
            ?.setContentTitle("Подготовка...")
            ?.setOngoing(true)
            ?.setProgress(100, 0, true)
            
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            notificationBuilder?.setForegroundServiceBehavior(android.app.Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
    }

    private fun updateNotification(title: String, text: String, max: Int, progress: Int, indeterminate: Boolean) {
        notificationBuilder?.setContentTitle(title)
            ?.setContentText(text)
            ?.setProgress(max, progress, indeterminate)
        try {
            notificationManager?.notify(NOTIFICATION_ID, notificationBuilder?.build())
        } catch (e: Exception) {}
    }

    private fun cancelNotification() {
        notificationManager?.cancel(NOTIFICATION_ID)
    }
}
