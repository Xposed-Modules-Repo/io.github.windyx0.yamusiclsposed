package io.github.windyx0.yamusiclsposed.anticensor

import android.content.Context

object AntiCensorConfig {
    const val MAGIC_KEY = "f0cc0f0cc0f0cc0f0cc0f0cc0f0cc0f0"
    const val RKN_DISCLAIMER = "65256e7f0ec8594f3459e3fa"
    const val COMPAT_VERSION = "2.0.0"

    const val CUSTOM_BASE = 600_000_000_000_000L
    const val BASE_CUSTOM_BASE = 600_001_000_000_000L
    const val CUSTOM_UPPER = 600_002_000_000_000L

    val MAGIC_KEY_HEX_BYTES: ByteArray = hexToBytes(MAGIC_KEY)
    val MAGIC_KEY_RAW_BYTES: ByteArray = MAGIC_KEY.toByteArray(Charsets.UTF_8)

    @Volatile var enabled: Boolean = true
    @Volatile var markReplacedTitles: Boolean = true
    @Volatile var useUncensoredForDownload: Boolean = true

    fun init(context: Context) {
        try {
            val prefs = context.getSharedPreferences("YaMusicDL_Prefs", Context.MODE_PRIVATE)
            enabled = prefs.getBoolean("anti_censor_enabled", true)
            markReplacedTitles = prefs.getBoolean("anti_censor_mark_title", true)
            useUncensoredForDownload = prefs.getBoolean("anti_censor_download", true)
        } catch (_: Throwable) {
        }
    }

    fun update(enabled: Boolean, markTitle: Boolean, download: Boolean) {
        this.enabled = enabled
        this.markReplacedTitles = markTitle
        this.useUncensoredForDownload = download
    }

    fun isCustomId(rawId: String?): Boolean {
        if (rawId.isNullOrBlank()) return false
        val id = rawId.substringBefore(':').toLongOrNull() ?: return false
        return id in CUSTOM_BASE until CUSTOM_UPPER
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            val idx = i * 2
            out[i] = hex.substring(idx, idx + 2).toInt(16).toByte()
        }
        return out
    }
}
