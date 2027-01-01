package io.github.windyx0.yamusiclsposed.anticensor

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import java.io.File

object AntiCensorCacheCleaner {
    private const val TAG = "YaMusicLsposed"

    @Synchronized
    fun clean(context: Context): Int {
        if (AntiCensorCatalog.size() == 0) return 0
        var totalRemoved = 0
        try {
            val dbDir = context.getDatabasePath("x").parentFile ?: return 0
            val files = dbDir.list() ?: return 0

            for (name in files) {
                if (!name.startsWith("userDb_")) continue
                val uid = name.substring(7)
                if (!uid.matches(Regex("[0-9]+"))) continue

                val removedIds = cleanUserDb(File(dbDir, name))
                if (removedIds.isNotEmpty()) {
                    totalRemoved += removedIds.size
                    Log.i(TAG, "AntiCensorCacheCleaner: removed ${removedIds.size} stale cached tracks from $name")
                    val mirrorFile = File(dbDir, "ymusic.sqlite_$uid")
                    if (mirrorFile.isFile) {
                        cleanMirrorDb(mirrorFile, removedIds)
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensorCacheCleaner error: ${e.message}")
        }
        return totalRemoved
    }

    private fun cleanUserDb(dbFile: File): List<String> {
        val removed = ArrayList<String>()
        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
            if (!hasTable(db, "tracks_cache")) return removed

            val cursor = db.rawQuery("SELECT track_id, uri FROM tracks_cache", null)
            try {
                while (cursor.moveToNext()) {
                    val trackId = cursor.getString(0) ?: continue
                    val replacementUrl = AntiCensorCatalog.rawUrlFor(trackId) ?: continue
                    val uri = cursor.getString(1) ?: ""
                    val alreadyPatched = uri.contains(AntiCensorConfig.MAGIC_KEY) &&
                        uri.contains("\"$replacementUrl\"")
                    if (!alreadyPatched) {
                        removed.add(trackId)
                    }
                }
            } finally {
                cursor.close()
            }

            for (trackId in removed) {
                db.delete("tracks_cache", "track_id = ?", arrayOf(trackId))
            }
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensorCacheCleaner: failed to clean ${dbFile.name}: ${e.message}")
        } finally {
            try {
                db?.close()
            } catch (_: Throwable) {
            }
        }
        return removed
    }

    private fun cleanMirrorDb(dbFile: File, trackIds: List<String>) {
        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
            if (!hasTable(db, "tracks_cache_mirror")) return
            for (trackId in trackIds) {
                db.delete("tracks_cache_mirror", "track_id = ?", arrayOf(trackId))
            }
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensorCacheCleaner: failed to clean mirror ${dbFile.name}: ${e.message}")
        } finally {
            try {
                db?.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun hasTable(db: SQLiteDatabase, tableName: String): Boolean {
        val c = db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
            arrayOf(tableName)
        )
        return try {
            c.moveToFirst()
        } finally {
            c.close()
        }
    }
}
