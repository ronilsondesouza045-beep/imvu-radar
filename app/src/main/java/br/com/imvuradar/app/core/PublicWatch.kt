package br.com.imvuradar.app.core

import android.util.Log
import br.com.imvuradar.app.App
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Busca de sala publica no mesmo modelo do backend do site (imvu-site):
 *
 *  - Tier 0: indice local (PublicIndex) nick/cid -> sala, confirmado pelo roster
 *  - Tier 1: relation `current_room` do alvo (1 request) -> confirma sala publica
 *  - Tier 2: amigos do alvo -> sala atual de cada amigo -> roster confirma
 *  - Tier 3: candidatas publicas (listas recent/explore/feature/friends +
 *    diretorio de chat paginado) varridas em paralelo
 *  - Tier 4: diretorio completo de salas de chat (paginado, de tras pra frente,
 *    salas menos ocupadas primeiro), ate 15 rosters simultaneos
 *
 * O primeiro tier que achar vence: o evento "public_room" sai na hora
 * (notificacao, voz, aba Publica) e o alvo entra no indice local. A sala
 * achada fica sendo conferida a cada ciclo; se o alvo mudar, busca de novo.
 * Privada/restrita continua com o tracker privado (IMQ), como antes.
 */
object PublicWatch {

    private const val TAG = "IMVURadar"
    private const val INTERVAL_MS = 12_000L
    private const val HEAVY_RETRY_MS = 45_000L
    private const val CACHE_TTL_MS = 120_000L
    private const val CANDIDATE_LIMIT = 800
    private const val ALL_PUBLIC_LIMIT = 2000
    private const val TARGET_FRIENDS_LIMIT = 40
    private const val FRIEND_WORKERS = 6
    private const val SCAN_WORKERS = 15
    private const val PAGE_WORKERS = 10
    private const val SCAN_WINDOW = 40
    private const val FAST_DEADLINE_MS = 12_000L
    private const val HEAVY_DEADLINE_MS = 25_000L
    private const val SWEEP_PER_CYCLE = 4
    private const val BACKOFF_429_MS = 30_000L
    private val ROOM_ID_RE = Regex("^\\d+-\\d+$")

    private val gen = AtomicInteger(0)
    private val lastRoom = HashMap<String, String>()
    private val missStreak = HashMap<String, Int>()

    @Volatile private var candidatesAt = 0L
    @Volatile private var candidatesCache: List<RoomEntry> = emptyList()
    @Volatile private var allPublicAt = 0L
    @Volatile private var allPublicCache: List<RoomEntry> = emptyList()
    @Volatile private var backoffUntil = 0L
    private var sweepCursor = 0
    private var lastPruneAt = 0L

    // pools da busca publica (nao competem com o pool do tracker nem com o IMQ):
    // workers = rosters/amigos/retratos; pages = paginas dos diretorios (nao enfileiram atras dos rosters)
    private val workers = Executors.newFixedThreadPool(SCAN_WORKERS) { r ->
        Thread(r, "radar-public-worker").apply { isDaemon = true }
    }
    private val pages = Executors.newFixedThreadPool(PAGE_WORKERS) { r ->
        Thread(r, "radar-public-page").apply { isDaemon = true }
    }

    private data class Hit(val rid: String, val people: List<Person>, val meta: JSONObject)

    fun start(targetCid: String, nick: String, onHit: (JSONObject) -> Unit) {
        val myGen = gen.incrementAndGet()
        synchronized(lastRoom) {
            lastRoom.remove(targetCid)
            missStreak.remove(targetCid)
        }
        sweepCursor = 0
        val api = Tracker.api
        val t = Thread {
            Log.i(TAG, "[public] buscando sala publica de $nick (cid $targetCid)")
            var lastHeavyAt = 0L
            while (gen.get() == myGen) {
                var sleepMs = INTERVAL_MS
                try {
                    if (!api.loggedIn) {
                        Thread.sleep(1_500)
                        continue
                    }
                    val wait = backoffUntil - System.currentTimeMillis()
                    if (wait > 0) {
                        Thread.sleep(minOf(wait, 10_000L))
                        continue
                    }
                    if (gen.get() != myGen) break

                    val known = synchronized(lastRoom) { lastRoom[targetCid] }
                    if (known != null) {
                        if (stillInRoom(api, targetCid, known)) {
                            indexSweep(api, myGen)
                            Thread.sleep(INTERVAL_MS)
                            continue
                        }
                        synchronized(lastRoom) { lastRoom.remove(targetCid) }
                    }
                    if (gen.get() != myGen) break

                    var hit = tryIndex(api, targetCid, nick, myGen)
                    if (hit == null) hit = tryRelation(api, targetCid, myGen)
                    if (hit == null) hit = tryTargetFriends(api, targetCid, myGen)
                    if (hit == null && System.currentTimeMillis() - lastHeavyAt >= HEAVY_RETRY_MS) {
                        lastHeavyAt = System.currentTimeMillis()
                        hit = scanDirectories(api, targetCid, myGen)
                    }
                    if (api.lastStatus == 429) {
                        backoffUntil = System.currentTimeMillis() + BACKOFF_429_MS
                        Log.w(TAG, "[public] IMVU respondeu 429; pausando busca publica por 30s")
                    }
                    if (hit != null) {
                        if (gen.get() == myGen) {
                            emitHit(api, targetCid, nick, hit, onHit)
                            synchronized(lastRoom) {
                                lastRoom[targetCid] = hit.rid
                                missStreak[targetCid] = 0
                            }
                            indexSweep(api, myGen)
                        }
                    } else {
                        val misses = synchronized(lastRoom) {
                            val m = (missStreak[targetCid] ?: 0) + 1
                            missStreak[targetCid] = m
                            m
                        }
                        if (misses >= 3) sleepMs = 6_000L
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.e(TAG, "[public] erro na busca: ${e.message}")
                    sleepMs = 3_000L
                }
                try {
                    Thread.sleep(sleepMs)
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

    /**
     * Busca pontual usada pelos comandos do bot (!localizar / !vigiar):
     * mesma cascata do PublicWatch (indice -> current_room -> amigos -> diretorios).
     * Devolve a sala publica achada como JSON, ou null.
     */
    fun locateNow(targetCid: String, nick: String, withDirectories: Boolean = true): JSONObject? {
        val api = Tracker.api
        val myGen = gen.get()
        val hit = tryIndex(api, targetCid, nick, myGen)
            ?: tryRelation(api, targetCid, myGen)
            ?: tryTargetFriends(api, targetCid, myGen)
            ?: (if (withDirectories) scanDirectories(api, targetCid, myGen) else null)
            ?: return null
        val meta = hit.meta
        val people = JSONArray()
        val ppl = hit.people
        for (p in ppl) {
            people.put(
                JSONObject()
                    .put("cid", p.cid)
                    .put("username", p.username)
                    .put("display_name", p.displayName)
            )
        }
        return JSONObject()
            .put("roomId", hit.rid)
            .put("name", meta.optString("name").ifBlank { hit.rid })
            .put("privacy", meta.optString("privacy", "public"))
            .put("occupancy", if (ppl.isNotEmpty()) ppl.size else meta.optInt("occupancy", 0))
            .put("capacity", meta.optInt("capacity", 0))
            .put("owner", meta.optString("owner", ""))
            .put("restricted", meta.optBoolean("restricted", false))
            .put("people", people)
            .put("ts", System.currentTimeMillis())
    }

    // ---------------- tiers ----------------

    private fun isPrivateOrRestricted(meta: JSONObject): Boolean =
        meta.optBoolean("restricted", false) ||
            meta.optString("privacy").equals("private", true)

    /** Tier 0: indice local nick/cid -> sala, confirmado pelo roster */
    private fun tryIndex(api: ImvuApi, targetCid: String, nick: String, myGen: Int): Hit? {
        val entries = try { PublicIndex.lookup(targetCid, nick) } catch (_: Exception) { emptyList() }
        for (e in entries) {
            if (gen.get() != myGen) return null
            val rid = e.roomId
            if (rid == "$targetCid-1") continue
            val people = try { api.roster(rid, fast = true) } catch (_: Exception) { emptyList() }
            if (people.none { it.cid == targetCid }) continue
            val meta = try { api.roomJson(rid, fast = true) } catch (_: Exception) { null } ?: continue
            if (isPrivateOrRestricted(meta)) continue
            if (meta.optString("name").isBlank() && e.roomName.isNotBlank()) meta.put("name", e.roomName)
            return Hit(rid, people, meta)
        }
        return null
    }

    /** Tier 1: relation current_room do alvo (1 request, caminho instantaneo do site) */
    private fun tryRelation(api: ImvuApi, targetCid: String, myGen: Int): Hit? {
        val rid = try { api.currentRoom(targetCid, fast = true) } catch (_: Exception) { "" }
        if (rid.isEmpty() || rid == "$targetCid-1" || gen.get() != myGen) return null
        val meta = try { api.roomJson(rid, fast = true) } catch (_: Exception) { null } ?: return null
        if (isPrivateOrRestricted(meta)) return null
        val people = try { api.roster(rid, fast = true) } catch (_: Exception) { emptyList() }
        if (people.none { it.cid == targetCid }) return null
        return Hit(rid, people, meta)
    }

    /** Tier 2: amigos do alvo -> sala atual de cada um -> roster confirma o alvo */
    private fun tryTargetFriends(api: ImvuApi, targetCid: String, myGen: Int): Hit? {
        val friends = try {
            api.friendCidsOf(targetCid, TARGET_FRIENDS_LIMIT, fast = true)
        } catch (_: Exception) {
            emptyList()
        }
        if (friends.isEmpty()) return null
        val deadline = System.currentTimeMillis() + FAST_DEADLINE_MS
        val found = AtomicReference<Hit?>(null)
        val cursor = AtomicInteger(0)
        val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val tasks = ArrayList<Future<*>>()
        val n = minOf(FRIEND_WORKERS, friends.size)
        for (w in 0 until n) {
            tasks.add(workers.submit(Runnable {
                while (found.get() == null && gen.get() == myGen && System.currentTimeMillis() < deadline) {
                    val i = cursor.getAndIncrement()
                    if (i >= friends.size) return@Runnable
                    val fcid = friends[i]
                    val rid = try { api.currentRoom(fcid, fast = true) } catch (_: Exception) { "" }
                    if (rid.isEmpty() || rid == "$targetCid-1") continue
                    if (!seen.add(rid)) continue
                    val meta = try { api.roomJson(rid, fast = true) } catch (_: Exception) { null } ?: continue
                    if (isPrivateOrRestricted(meta)) continue
                    val people = try { api.roster(rid, fast = true) } catch (_: Exception) { emptyList() }
                    if (people.any { it.cid == targetCid }) {
                        if (found.compareAndSet(null, Hit(rid, people, meta))) return@Runnable
                    }
                }
            }))
        }
        for (t in tasks) {
            try {
                t.get(FAST_DEADLINE_MS + 2_000, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
            }
        }
        return found.get()
    }

    /** checa se o alvo ainda esta na sala conhecida (relation e mais barata; roster como reserva) */
    private fun stillInRoom(api: ImvuApi, targetCid: String, rid: String): Boolean {
        val cur = try { api.currentRoom(targetCid, fast = true) } catch (_: Exception) { "" }
        if (cur.isNotEmpty()) return cur == rid
        val people = try { api.roster(rid, fast = true) } catch (_: Exception) { emptyList() }
        return people.any { it.cid == targetCid }
    }

    // ---------------- Tiers 3/4: diretorios publicos ----------------

    private fun scanDirectories(api: ImvuApi, targetCid: String, myGen: Int): Hit? {
        val found = AtomicReference<Hit?>(null)
        val deadline = System.currentTimeMillis() + HEAVY_DEADLINE_MS

        val candidatesThread = Thread {
            try {
                val cands = publicCandidates(api, CANDIDATE_LIMIT)
                scanEntries(api, targetCid, cands, deadline, found, myGen)
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; name = "radar-public-cand" }

        val fullThread = Thread {
            try {
                val all = allPublicRooms(api, ALL_PUBLIC_LIMIT)
                // de tras pra frente: salas menos ocupadas (recentes) primeiro, como no site
                val ordered = all.filter { it.occupancy >= 1 }.asReversed()
                scanEntries(api, targetCid, ordered, deadline, found, myGen)
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; name = "radar-public-full" }

        candidatesThread.start()
        fullThread.start()
        while (System.currentTimeMillis() < deadline + 2_000) {
            if (found.get() != null) break
            if (!candidatesThread.isAlive && !fullThread.isAlive) break
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                break
            }
        }
        return if (gen.get() == myGen) found.get() else null
    }

    /**
     * Confere rosters em paralelo (SCAN_WORKERS) ate achar o alvo numa sala publica.
     * Para assim que encontra (ou no deadline / 429 / troca de alvo).
     */
    private fun scanEntries(
        api: ImvuApi,
        targetCid: String,
        rooms: List<RoomEntry>,
        deadline: Long,
        found: AtomicReference<Hit?>,
        myGen: Int
    ) {
        if (rooms.isEmpty() || found.get() != null || gen.get() != myGen) return
        val ecs = ExecutorCompletionService<Hit?>(workers)
        val stop = AtomicBoolean(false)
        var nextIdx = 0
        var inFlight = 0
        try {
            // janela deslizante: no maximo SCAN_WINDOW rosters na fila por vez
            while (found.get() == null && gen.get() == myGen && !stop.get()) {
                if (api.lastStatus == 429) break
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                while (inFlight < SCAN_WINDOW && nextIdx < rooms.size) {
                    val e = rooms[nextIdx++]
                    val rid = e.rid
                    if (!ROOM_ID_RE.matches(rid)) continue
                    inFlight++
                    ecs.submit(Callable<Hit?> {
                        if (stop.get() || found.get() != null || gen.get() != myGen) return@Callable null
                        val people = try { api.roster(rid, ttl = 2, fast = true) } catch (_: Exception) { emptyList() }
                        if (people.none { it.cid == targetCid }) return@Callable null
                        val meta = try { api.roomJson(rid, fast = true) } catch (_: Exception) { null } ?: return@Callable null
                        if (isPrivateOrRestricted(meta)) return@Callable null
                        if (meta.optString("name").isBlank() && e.name.isNotBlank()) meta.put("name", e.name)
                        Hit(rid, people, meta)
                    })
                }
                if (inFlight == 0) break
                val fut = ecs.poll(minOf(left, 500L), TimeUnit.MILLISECONDS) ?: continue
                inFlight--
                val h = try { fut.get() } catch (_: Exception) { null } ?: continue
                if (found.compareAndSet(null, h)) break
            }
        } finally {
            stop.set(true)
        }
    }

    /** candidatas publicas: listas recent/explore/feature/friends + diretorio de chat (25/pagina) */
    private fun publicCandidates(api: ImvuApi, limit: Int): List<RoomEntry> {
        val now = System.currentTimeMillis()
        if (candidatesCache.isNotEmpty() && now - candidatesAt < CACHE_TTL_MS) {
            return candidatesCache.take(limit)
        }
        val seen = LinkedHashMap<String, RoomEntry>()
        val lists = listOf("recent", "explore", "feature", "friends")
        val listTasks = lists.map { lid ->
            pages.submit(Callable<List<RoomEntry>> {
                try { api.roomListEntries(lid, fast = true) } catch (_: Exception) { emptyList() }
            })
        }
        for (f in listTasks) {
            val entries = try { f.get(15, TimeUnit.SECONDS) } catch (_: Exception) { emptyList() }
            for (e in entries) {
                if (e.rid.isEmpty() || e.privacy.equals("private", true)) continue
                if (!seen.containsKey(e.rid)) seen[e.rid] = e
            }
        }
        if (api.lastStatus == 429) return candidatesCache.take(limit)

        val pageSize = 25
        val batch = 6
        val totalPages = (limit + pageSize - 1) / pageSize
        var pageStart = 0
        var stop = false
        while (pageStart < totalPages && !stop) {
            val count = minOf(batch, totalPages - pageStart)
            val slots = arrayOfNulls<List<RoomEntry>>(count)
            val latch = CountDownLatch(count)
            for (s in 0 until count) {
                val start = (pageStart + s) * pageSize
                pages.submit(Runnable {
                    val list = try { api.exploreRoomsPage(start, pageSize, fast = true) } catch (_: Exception) { null }
                    slots[s] = list
                    latch.countDown()
                })
            }
            try { latch.await(25, TimeUnit.SECONDS) } catch (_: InterruptedException) { stop = true }
            var any = false
            var empty = false
            for (s in 0 until count) {
                val list = slots[s] ?: continue
                if (list.isEmpty()) {
                    empty = true
                    continue
                }
                any = true
                for (e in list) {
                    if (e.rid.isEmpty() || e.privacy.equals("private", true)) continue
                    if (!seen.containsKey(e.rid)) seen[e.rid] = e
                }
            }
            if (!any || empty || api.lastStatus == 429) stop = true
            pageStart += count
            if (!stop) {
                try { Thread.sleep(120) } catch (_: InterruptedException) { stop = true }
            }
        }
        if (seen.isEmpty()) return candidatesCache.take(limit)
        val sorted = seen.values.sortedByDescending { it.occupancy }
        candidatesAt = now
        candidatesCache = sorted
        return sorted.take(limit)
    }

    /** diretorio COMPLETO de salas de chat (paginas de 100, 8 de cada vez, cache 2 min) */
    private fun allPublicRooms(api: ImvuApi, maxRooms: Int): List<RoomEntry> {
        val now = System.currentTimeMillis()
        if (allPublicCache.isNotEmpty() && now - allPublicAt < CACHE_TTL_MS) {
            return allPublicCache.take(maxRooms)
        }
        val pageSize = 50
        val batch = 8
        val seen = LinkedHashMap<String, RoomEntry>()
        var start = 0
        while (start < maxRooms) {
            val remainingPages = (maxRooms - start + pageSize - 1) / pageSize
            val count = minOf(batch, remainingPages)
            if (count <= 0) break
            val slots = arrayOfNulls<List<RoomEntry>>(count)
            val latch = CountDownLatch(count)
            for (s in 0 until count) {
                val index = start + s * pageSize
                pages.submit(Runnable {
                    val list = try { api.exploreRoomsPage(index, pageSize, fast = true) } catch (_: Exception) { null }
                    slots[s] = list
                    latch.countDown()
                })
            }
            try { latch.await(30, TimeUnit.SECONDS) } catch (_: InterruptedException) { break }
            var any = false
            var empty = false
            for (s in 0 until count) {
                val list = slots[s] ?: continue
                if (list.isEmpty()) {
                    empty = true
                    continue
                }
                any = true
                for (e in list) {
                    if (e.rid.isEmpty() || e.privacy.equals("private", true)) continue
                    if (!seen.containsKey(e.rid)) seen[e.rid] = e
                }
            }
            if (!any || empty || api.lastStatus == 429) break
            start += count * pageSize
        }
        val list = seen.values.toList()
        if (list.isEmpty()) return allPublicCache.take(maxRooms)
        allPublicAt = now
        allPublicCache = list
        return list.take(maxRooms)
    }

    /**
     * Aquece o indice local enquanto o alvo esta achado: le algumas salas das
     * candidatas em cache por ciclo (nao dispara busca pesada), para o proximo
     * rastreio acertar na hora pelo Tier 0.
     */
    private fun indexSweep(api: ImvuApi, myGen: Int) {
        val now = System.currentTimeMillis()
        if (now - lastPruneAt > 3_600_000L) {
            lastPruneAt = now
            workers.submit(Runnable { try { PublicIndex.prune() } catch (_: Exception) { } })
        }
        val rooms = candidatesCache
        if (rooms.isEmpty()) return
        val n = minOf(SWEEP_PER_CYCLE, rooms.size)
        val start = sweepCursor % rooms.size
        sweepCursor = (start + n) % rooms.size
        for (i in 0 until n) {
            if (gen.get() != myGen) return
            val e = rooms[(start + i) % rooms.size]
            workers.submit(Runnable {
                try {
                    if (gen.get() != myGen) return@Runnable
                    val people = api.roster(e.rid, fast = true)
                    PublicIndex.replaceRoom(e.rid, e.name, people)
                } catch (_: Exception) {
                }
            })
        }
    }

    // ---------------- evento ----------------

    private fun emitHit(api: ImvuApi, targetCid: String, nick: String, h: Hit, onHit: (JSONObject) -> Unit) {
        val rid = h.rid
        val meta = h.meta
        val people = h.people
        val owner = meta.optString("owner").ifBlank {
            val head = rid.substringBefore("-")
            if (head.isNotEmpty() && head.all { it.isDigit() }) api.usernameOf(head) else ""
        }
        meta.put("owner", owner)
        val links = deepLinks(rid, owner, meta.optString("name"))
        val name = meta.optString("name").ifBlank { rid }
        try { PublicIndex.upsert(targetCid, nick, rid, name) } catch (_: Exception) { }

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
