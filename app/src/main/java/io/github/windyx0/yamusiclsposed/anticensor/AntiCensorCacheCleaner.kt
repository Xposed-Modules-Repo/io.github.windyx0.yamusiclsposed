package io.github.windyx0.yamusiclsposed.anticensor

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import java.io.File

object AntiCensorCacheCleaner {
    private const val TAG = "YaMusicLsposed"
    private const val OPEN_FLAGS_RW_WAL =
        SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING

    @Synchronized
    fun cleanOnStartup(context: Context): Int {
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

            for (name in files) {
                if (!name.startsWith("ymusic.sqlite_")) continue
                val uid = name.substring(14)
                if (!uid.matches(Regex("[0-9]+"))) continue
                enableCachedLyricsFlagsOnStartup(File(dbDir, name))
            }
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensorCacheCleaner error: ${e.message}")
        }
        return totalRemoved
    }

    private fun cleanUserDb(dbFile: File): List<String> {
        val removed = ArrayList<String>()
        var readDb: SQLiteDatabase? = null
        try {
            readDb = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY
            )
            if (!hasTable(readDb, "tracks_cache")) return removed

            val cursor = readDb.rawQuery("SELECT track_id, uri FROM tracks_cache", null)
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
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensorCacheCleaner: failed to scan ${dbFile.name}: ${e.message}")
            return emptyList()
        } finally {
            try {
                readDb?.close()
            } catch (_: Throwable) {
            }
        }

        if (removed.isEmpty()) return removed

        var writeDb: SQLiteDatabase? = null
        try {
            writeDb = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, OPEN_FLAGS_RW_WAL)
            writeDb.beginTransaction()
            try {
                for (trackId in removed) {
                    writeDb.delete("tracks_cache", "track_id = ?", arrayOf(trackId))
                }
                writeDb.setTransactionSuccessful()
            } finally {
                writeDb.endTransaction()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensorCacheCleaner: failed to clean ${dbFile.name}: ${e.message}")
        } finally {
            try {
                writeDb?.close()
            } catch (_: Throwable) {
            }
        }
        return removed
    }

    private fun cleanMirrorDb(dbFile: File, trackIds: List<String>) {
        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, OPEN_FLAGS_RW_WAL)
            if (!hasTable(db, "tracks_cache_mirror")) return
            db.beginTransaction()
            try {
                for (trackId in trackIds) {
                    db.delete("tracks_cache_mirror", "track_id = ?", arrayOf(trackId))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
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

    private fun enableCachedLyricsFlagsOnStartup(dbFile: File) {
        if (!dbFile.isFile) return
        val toUpdate = ArrayList<Pair<String, Int>>()
        var readDb: SQLiteDatabase? = null
        try {
            readDb = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY
            )
            if (!hasTable(readDb, "track")) return
            if (!hasColumn(readDb, "track", "original_id") ||
                !hasColumn(readDb, "track", "lyrics_available") ||
                !hasColumn(readDb, "track", "txt_lyrics_available") ||
                !hasColumn(readDb, "track", "sync_lyrics_available")
            ) {
                return
            }

            val cursor = readDb.rawQuery(
                "SELECT original_id, lyrics_available, txt_lyrics_available, sync_lyrics_available FROM track",
                null
            )
            try {
                while (cursor.moveToNext()) {
                    val origId = cursor.getString(0) ?: continue
                    val lyrAvail = cursor.getInt(1)
                    val txtAvail = cursor.getInt(2)
                    val syncAvail = cursor.getInt(3)
                    val lyr = AntiCensorCatalog.lyricsOf(origId)
                    if (lyr != null) {
                        val syncVal = if (lyr.isSync) 1 else 0
                        if (lyrAvail == 0 || txtAvail == 0 || syncAvail != syncVal) {
                            toUpdate.add(origId to syncVal)
                        }
                    } else if (lyrAvail == 0 && txtAvail == 0 && syncAvail == 0) {
                        toUpdate.add(origId to 1)
                    }
                }
            } finally {
                cursor.close()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensorCacheCleaner: failed to scan lyrics flags in ${dbFile.name}: ${e.message}")
            return
        } finally {
            try {
                readDb?.close()
            } catch (_: Throwable) {
            }
        }

        if (toUpdate.isEmpty()) return

        var writeDb: SQLiteDatabase? = null
        try {
            writeDb = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, OPEN_FLAGS_RW_WAL)
            writeDb.beginTransaction()
            try {
                val stmt = writeDb.compileStatement(
                    "UPDATE track SET lyrics_available = 1, txt_lyrics_available = 1, sync_lyrics_available = ? WHERE original_id = ?"
                )
                try {
                    for ((origId, syncVal) in toUpdate) {
                        stmt.clearBindings()
                        stmt.bindLong(1, syncVal.toLong())
                        stmt.bindString(2, origId)
                        stmt.executeUpdateDelete()
                    }
                } finally {
                    stmt.close()
                }
                writeDb.setTransactionSuccessful()
            } finally {
                writeDb.endTransaction()
            }
            Log.i(TAG, "AntiCensorCacheCleaner: enabled lyrics flags for ${toUpdate.size} cached tracks in ${dbFile.name}")
        } catch (e: Throwable) {
            Log.e(TAG, "AntiCensorCacheCleaner: failed to update lyrics flags in ${dbFile.name}: ${e.message}")
        } finally {
            try {
                writeDb?.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun hasColumn(db: SQLiteDatabase, tableName: String, colName: String): Boolean {
        val c = db.rawQuery("PRAGMA table_info($tableName)", null)
        return try {
            while (c.moveToNext()) {
                if (c.getString(1) == colName) return true
            }
            false
        } finally {
            c.close()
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
