package br.com.imvuradar.app.core

import android.util.Log
import br.com.imvuradar.app.App
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rastreio de salas publicas (hibrido com o tracker privado via IMQ).
 *
 * Roda em thread propria ao lado do Tracker.track: nao altera o fluxo privado.
 *  - varre as listas oficiais em paralelo (explore/feature/recent/friends)
 *  - confere os rosters em paralelo com timeouts curtos: a varredura dura o
 *    tempo de uma requisicao lenta, nao a soma de todas (rede/IPv6/telefone novo)
 *  - achando o alvo numa publica: emite o evento "public_room" NA HORA; os
 *    retratos dos ocupantes sao salvos em segundo plano, sem atrasar o alerta
 *  - privada/restrita fica pro tracker privado (IMQ), como antes
 *  - deep links oficiais da sala (imvu:// e web) vao no evento e na notificacao
 */
object PublicWatch {

    private const val TAG = "IMVURadar"
    private const val INTERVAL_MS = 12_000L
    private const val ROOM_CACHE_MS = 15_000L
    private const val SCAN_TIMEOUT_MS = 30_000L
    private const val PARALLEL = 10

    private val gen = AtomicInteger(0)
    private val lastRoom = HashMap<String, String>()
    private val missStreak = HashMap<String, Int>()
    @Volatile private var roomCacheAt = 0L
    @Volatile private var roomCache: List<String> = emptyList()

    // threads proprias da varredura publica (nao competem com o pool do tracker/IMQ)
    private val workers = Executors.newFixedThreadPool(PARALLEL) { r ->
        Thread(r, "radar-public-worker").apply { isDaemon = true }
    }

    fun start(targetCid: String, nick: String, onHit: (JSONObject) -> Unit) {
        val myGen = gen.incrementAndGet()
        synchronized(lastRoom) {
            lastRoom.remove(targetCid)
            missStreak.remove(targetCid)
        }
        val api = Tracker.api
        val t = Thread {
            Log.i(TAG, "[public] vigiando salas publicas para $nick (cid $targetCid)")
            while (gen.get() == myGen) {
                try {
                    if (api.loggedIn) scan(api, targetCid, nick, myGen, onHit)
                } catch (e: Exception) {
                    Log.e(TAG, "[public] erro na varredura: ${e.message}")
                }
                try {
                    // antes do login nao ha o que varrer: volta logo
                    Thread.sleep(if (api.loggedIn) INTERVAL_MS else 1_500L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        t.isDaemon = true
        t.name = "radar-public"
        t.start()
    }

    fun stop() {
        gen.incrementAndGet()
    }

    // ---------------- varredura ----------------
    private data class Hit(val rid: String, val people: List<Person>, val meta: JSONObject)

    private fun scan(
        api: ImvuApi,
        targetCid: String,
        nick: String,
        myGen: Int,
        onHit: (JSONObject) -> Unit
    ) {
        val rooms = publicRooms(api)
        if (rooms.isEmpty()) return

        // confere todos os rosters em paralelo (limitado a PARALLEL): o primeiro
        // que achar o alvo numa sala publica/nao-restrita vence. Antes era um a um.
        val ecs = ExecutorCompletionService<Pair<String, List<Person>>?>(workers)
        val found = AtomicBoolean(false)
        for (rid in rooms) {
            ecs.submit(Callable {
                if (found.get() || gen.get() != myGen) {
                    null
                } else {
                    try {
                        val people = api.roster(rid, fast = true)
                        if (people.any { it.cid == targetCid }) Pair(rid, people) else null
                    } catch (_: Exception) {
                        null
                    }
                }
            })
        }
        val deadline = System.currentTimeMillis() + SCAN_TIMEOUT_MS
        var pending = rooms.size
        var hit: Hit? = null
        while (pending > 0 && hit == null && gen.get() == myGen) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            val fut = ecs.poll(left, TimeUnit.MILLISECONDS) ?: break
            pending--
            val r = try { fut.get() } catch (_: Exception) { null } ?: continue
            val meta = try { api.roomJson(r.first, fast = true) } catch (_: Exception) { null } ?: continue
            // privada/restrita fica pro tracker privado (IMQ)
            if (meta.optString("privacy").equals("private", true)) continue
            if (meta.optBoolean("restricted", false)) continue
            hit = Hit(r.first, r.second, meta)
        }
        found.set(true)
        if (gen.get() != myGen) return

        val h = hit
        if (h == null) {
            // nao encontrou em nenhuma sala: so esquece o estado depois de 3 scans
            // seguidos, senao roster instavel re-notifica a mesma sala toda hora
            synchronized(lastRoom) {
                val faltas = (missStreak[targetCid] ?: 0) + 1
                if (faltas >= 3) {
                    missStreak[targetCid] = 0
                    lastRoom.remove(targetCid)
                } else {
                    missStreak[targetCid] = faltas
                }
            }
            return
        }

        val rid = h.rid
        val people = h.people
        val meta = h.meta

        // mesma sala do ultimo alerta: nao repete a notificacao
        val mudou = synchronized(lastRoom) {
            missStreak[targetCid] = 0
            val anterior = lastRoom[targetCid]
            lastRoom[targetCid] = rid
            anterior != rid
        }
        if (!mudou) return

        val owner = meta.optString("owner").ifBlank {
            val head = rid.substringBefore("-")
            if (head.isNotEmpty() && head.all { it.isDigit() }) api.usernameOf(head) else ""
        }
        meta.put("owner", owner)
        val links = deepLinks(rid, owner, meta.optString("name"))

        // alerta/aba/notificacao saem na hora; retratos vao pro disco em segundo plano
        val evt = JSONObject()
            .put("type", "public_room")
            .put("target", JSONObject().put("cid", targetCid).put("nick", nick))
            .put("room", meta)
            .put("people", peopleJson(people, emptyMap()))
            .put("links", links)
            .put("ts", System.currentTimeMillis())
        onHit(evt)

        workers.submit(Runnable {
            try {
                val files = saveAvatars(api, rid, people)
                logBlock(nick, meta, links, people, files)
            } catch (e: Exception) {
                Log.e(TAG, "[public] falha ao salvar retratos: ${e.message}")
            }
        })
    }

    /** ids de salas das listas oficiais em paralelo (cache curto); privacidade e checada no hit */
    private fun publicRooms(api: ImvuApi): List<String> {
        val now = System.currentTimeMillis()
        if (roomCache.isNotEmpty() && now - roomCacheAt < ROOM_CACHE_MS) return roomCache
        val lists = listOf("explore", "feature", "recent", "friends")
        val ecs = ExecutorCompletionService<List<String>>(workers)
        for (lid in lists) {
            ecs.submit(Callable {
                try {
                    api.roomListRooms(lid, fast = true)
                } catch (_: Exception) {
                    emptyList()
                }
            })
        }
        val ids = LinkedHashSet<String>()
        val deadline = System.currentTimeMillis() + SCAN_TIMEOUT_MS
        for (i in lists.indices) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            val fut = ecs.poll(left, TimeUnit.MILLISECONDS) ?: break
            try { ids.addAll(fut.get()) } catch (_: Exception) { }
        }
        if (ids.isNotEmpty()) {
            roomCache = ids.toList()
            roomCacheAt = now
            return roomCache
        }
        // se todas as listas falharam, mantem a ultima lista conhecida
        return roomCache
    }

    /** imvu://room/<dono>/<nome_com+> + link web oficial */
    fun deepLinks(rid: String, owner: String, name: String): JSONObject {
        val slug = URLEncoder.encode(name, "UTF-8") // espacos viram +
        val who = URLEncoder.encode(owner, "UTF-8")
        val imvu = if (owner.isNotBlank() && name.isNotBlank()) "imvu://room/$who/$slug" else ""
        val web = if (rid.isNotBlank()) "https://www.imvu.com/next/chat/room-$rid/" else ""
        return JSONObject()
            .put("imvu", imvu)
            .put("web", web)
            .put("owner", owner)
            .put("room_name", name)
            .put("roomId", rid)
    }

    // ---------------- avatares ----------------
    private fun saveAvatars(api: ImvuApi, rid: String, people: List<Person>): Map<String, String> {
        val dir = File(File(App.ctx.filesDir, "avatars"), safe(rid))
        try {
            if (!dir.exists()) dir.mkdirs()
        } catch (_: Exception) {
        }
        val out = HashMap<String, String>()
        for (p in people) {
            val url = p.portrait.ifBlank { p.avatar.ifBlank { p.render } }
            if (url.isBlank()) continue
            val base = safe(p.cid) + "_" + safe(p.username)
            val existente = listOf(".png", ".jpg", ".webp")
                .map { File(dir, base + it) }
                .firstOrNull { it.exists() && it.length() > 0 }
            if (existente != null) {
                out[p.cid] = existente.absolutePath
                continue
            }
            val bytes = api.authGetBytes(url) ?: continue
            if (bytes.isEmpty()) continue
            val ext = when {
                bytes.size > 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> ".jpg"
                bytes.size > 12 &&
                    bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                    bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() -> ".webp"
                else -> ".png"
            }
            val f = File(dir, base + ext)
            try {
                f.writeBytes(bytes)
                out[p.cid] = f.absolutePath
            } catch (_: Exception) {
            }
        }
        return out
    }

    private fun peopleJson(people: List<Person>, files: Map<String, String>): JSONArray {
        val arr = JSONArray()
        for (p in people) {
            arr.put(
                JSONObject()
                    .put("cid", p.cid)
                    .put("username", p.username)
                    .put("display_name", p.displayName)
                    .put("avatar", p.avatar)
                    .put("render", p.render)
                    .put("portrait", p.portrait)
                    .put("avatar_file", files[p.cid] ?: "")
            )
        }
        return arr
    }

    private fun logBlock(
        nick: String,
        meta: JSONObject,
        links: JSONObject,
        people: List<Person>,
        files: Map<String, String>
    ) {
        Log.i(TAG, "================ SALA PUBLICA ================")
        Log.i(TAG, "[PUBLIC] alvo $nick em \"${meta.optString("name")}\" (id ${meta.optString("roomId")})")
        Log.i(
            TAG,
            "  dono: ${meta.optString("owner")} | ocupacao: ${meta.optInt("occupancy")}/${meta.optInt("capacity")}" +
                " | privacidade: ${meta.optString("privacy")}"
        )
        if (links.optString("imvu").isNotEmpty()) Log.i(TAG, "  IMVU: ${links.optString("imvu")}")
        Log.i(TAG, "  WEB : ${links.optString("web")}")
        Log.i(TAG, "  ocupantes (${people.size}):")
        for (p in people) {
            Log.i(
                TAG,
                "    - ${p.displayName} [${p.username}] cid=${p.cid} -> ${files[p.cid] ?: "(sem avatar)"}"
            )
        }
        Log.i(TAG, "==============================================")
    }

    private fun safe(s: String, limit: Int = 64): String {
        val v = s.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_', '.', '-')
        return v.ifBlank { "sem_nome" }.take(limit)
    }
}
