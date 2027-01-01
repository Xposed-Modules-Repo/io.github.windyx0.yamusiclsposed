package io.github.windyx0.yamusiclsposed.anticensor

import android.util.Log
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import java.util.regex.Pattern

object AntiCensorFileInfoPatcher {
    private const val TAG = "YaMusicLsposed"
    private val HEX_32 = Pattern.compile("[0-9a-fA-F]{32}")

    val CODECS = setOf(
        "mp3", "aac", "he-aac", "flac",
        "aac-mp4", "he-aac-mp4", "flac-mp4",
        "opus", "ogg"
    )

    private val BITRATES = setOf(0, 64, 128, 192, 256, 320)

    fun patch(root: Any, replacementUrl: String): Int {
        val found = ArrayList<Any>()
        val visited = IdentityHashMap<Any, Boolean>()
        find(root, 0, found, visited)
        var count = 0
        for (obj in found) {
            if (rewrite(obj, replacementUrl)) {
                count++
            }
        }
        return count
    }

    private fun find(
        obj: Any?,
        depth: Int,
        found: MutableList<Any>,
        visited: IdentityHashMap<Any, Boolean>
    ) {
        if (obj == null || depth > 4) return
        if (visited.put(obj, true) != null) return

        val cls = obj.javaClass
        if (cls.isPrimitive || cls.isArray) return
        if (obj is String || obj is Number || obj is Boolean) return

        val name = cls.name
        if (name.startsWith("java.") || name.startsWith("android.") || name.startsWith("kotlin.")) {
            if (obj is List<*>) {
                for (item in obj) {
                    find(item, depth + 1, found, visited)
                }
            }
            return
        }

        if (looksLikeFileInfo(obj)) {
            found.add(obj)
            return
        }

        for (field in collectFields(cls)) {
            try {
                val value = field.get(obj)
                find(value, depth + 1, found, visited)
            } catch (_: Throwable) {
            }
        }
    }

    private fun looksLikeFileInfo(obj: Any): Boolean {
        var hasUrlList = false
        var hasCodec = false
        for (field in collectFields(obj.javaClass)) {
            try {
                val value = field.get(obj)
                if (value is List<*> && isUrlList(value)) {
                    hasUrlList = true
                } else if (value is String && CODECS.contains(value)) {
                    hasCodec = true
                }
            } catch (_: Throwable) {
            }
            if (hasUrlList && hasCodec) return true
        }
        return false
    }

    private fun isUrlList(list: List<*>): Boolean {
        if (list.isEmpty()) return false
        for (item in list) {
            if (item !is String || !item.startsWith("http")) return false
        }
        return true
    }

    private fun rewrite(obj: Any, replacementUrl: String): Boolean {
        var patched = false
        for (field in collectFields(obj.javaClass)) {
            try {
                val value = field.get(obj)
                when {
                    value is List<*> && isUrlList(value) -> {
                        field.set(obj, ArrayList(listOf(replacementUrl)))
                        patched = true
                    }
                    value is String -> {
                        when {
                            value.startsWith("http") -> field.set(obj, replacementUrl)
                            CODECS.contains(value) -> field.set(obj, "mp3")
                            value.isEmpty() || HEX_32.matcher(value).matches() -> {
                                field.set(obj, AntiCensorConfig.MAGIC_KEY)
                            }
                        }
                    }
                    value is Int && field.type == java.lang.Integer::class.java && BITRATES.contains(value) -> {
                        field.set(obj, 320)
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "AntiCensorFileInfoPatcher: cannot rewrite field ${field.name}: ${e.message}")
            }
        }
        return patched
    }

    private fun collectFields(cls: Class<*>): List<Field> {
        val result = ArrayList<Field>()
        var current: Class<*>? = cls
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (!Modifier.isStatic(field.modifiers)) {
                    try {
                        field.isAccessible = true
                        result.add(field)
                    } catch (_: Throwable) {
                    }
                }
            }
            current = current.superclass
        }
        return result
    }
}
