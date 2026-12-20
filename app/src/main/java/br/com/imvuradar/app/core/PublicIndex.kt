package br.com.imvuradar.app.core

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import br.com.imvuradar.app.App
import java.io.File

/**
 * Indice local de salas publicas (nick/cid -> ultima sala vista), no mesmo
 * modelo do indice/cache do backend do site:
 *  - alimentado a cada hit publico e por varredura de fundo (PublicWatch)
 *  - lookup por cid/nick responde na hora; o roster confirma se ainda esta la
 *  - validade de 5 min para o lookup rapido; linhas antigas somem em 24h
 */
object PublicIndex {

    private const val DB_NAME = "radar_public_index.db"
    private const val TTL_MS = 5 * 60_000L
    private const val RETENTION_MS = 24 * 60 * 60_000L
    private val ROOM_RE = Regex("^\\d+-\\d+$")

    data class Entry(
        val cid: String,
        val nick: String,
        val roomId: String,
        val roomName: String,
        val seenAt: Long
    )

    @Volatile private var db: SQLiteDatabase? = null

    @Synchronized
    private fun db(): SQLiteDatabase? {
        val cur = db
        if (cur != null && cur.isOpen) return cur
        return try {
            val d = SQLiteDatabase.openOrCreateDatabase(File(App.ctx.filesDir, DB_NAME), null)
            d.execSQL(
                "CREATE TABLE IF NOT EXISTS public_index (" +
                    "room_id TEXT NOT NULL, cid TEXT NOT NULL, nick TEXT NOT NULL, nick_lc TEXT NOT NULL, " +
                    "room_name TEXT NOT NULL, seen_at INTEGER NOT NULL, PRIMARY KEY(room_id, cid))"
            )
            d.execSQL("CREATE INDEX IF NOT EXISTS idx_public_index_nick ON public_index(nick_lc, seen_at DESC)")
            d.execSQL("CREATE INDEX IF NOT EXISTS idx_public_index_cid ON public_index(cid, seen_at DESC)")
            db = d
            d
        } catch (_: Exception) {
            null
        }
    }

    private fun validRoom(rid: String): Boolean = ROOM_RE.matches(rid.trim())

    /** substitui o roster de uma sala no indice (quem saiu some, quem esta entra) */
    @Synchronized
    fun replaceRoom(roomId: String, roomName: String, people: List<Person>) {
        val rid = roomId.trim()
        if (!validRoom(rid)) return
        val d = db() ?: return
        try {
            val now = System.currentTimeMillis()
            val name = roomName.trim().ifBlank { rid }
            d.beginTransaction()
            try {
                d.delete("public_index", "room_id=?", arrayOf(rid))
                for (p in people) {
                    val nick = p.username.trim()
                    if (nick.isEmpty() || nick == "?" || p.cid.isEmpty()) continue
                    val cv = ContentValues().apply {
                        put("room_id", rid)
                        put("cid", p.cid)
                        put("nick", nick)
                        put("nick_lc", nick.lowercase())
                        put("room_name", name)
                        put("seen_at", now)
                    }
                    d.insertWithOnConflict("public_index", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        } catch (_: Exception) {
        }
    }

    /** grava um par nick -> sala (hit publico) */
    @Synchronized
    fun upsert(cid: String, nick: String, roomId: String, roomName: String) {
        val rid = roomId.trim()
        if (cid.isBlank() || nick.isBlank() || !validRoom(rid)) return
        val d = db() ?: return
        try {
            val cv = ContentValues().apply {
                put("room_id", rid)
                put("cid", cid.trim())
                put("nick", nick.trim())
                put("nick_lc", nick.trim().lowercase())
                put("room_name", roomName.trim().ifBlank { rid })
                put("seen_at", System.currentTimeMillis())
            }
            d.insertWithOnConflict("public_index", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        } catch (_: Exception) {
        }
    }

    /** salas mais recentes do cid (ou do nick) ainda dentro do TTL */
    @Synchronized
    fun lookup(cid: String, nick: String, ttlMs: Long = TTL_MS): List<Entry> {
        val d = db() ?: return emptyList()
        val minSeen = System.currentTimeMillis() - ttlMs
        val out = ArrayList<Entry>()
        try {
            if (cid.isNotBlank()) {
                d.rawQuery(
                    "SELECT cid, nick, room_id, room_name, seen_at FROM public_index " +
                        "WHERE cid=? AND seen_at>=? ORDER BY seen_at DESC LIMIT 3",
                    arrayOf(cid, minSeen.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        out.add(Entry(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4)))
                    }
                }
            }
            if (out.isEmpty() && nick.isNotBlank()) {
                d.rawQuery(
                    "SELECT cid, nick, room_id, room_name, seen_at FROM public_index " +
                        "WHERE nick_lc=? AND seen_at>=? ORDER BY seen_at DESC LIMIT 3",
                    arrayOf(nick.trim().lowercase(), minSeen.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        out.add(Entry(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4)))
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    @Synchronized
    fun prune() {
        val d = db() ?: return
        try {
            d.delete("public_index", "seen_at<?", arrayOf((System.currentTimeMillis() - RETENTION_MS).toString()))
        } catch (_: Exception) {
        }
    }
}
