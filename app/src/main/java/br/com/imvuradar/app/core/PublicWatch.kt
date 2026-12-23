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
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Busca de sala publica (modelo do backend do site) com VARREDURA AUTOMATICA
 * CONTINUA de todas as salas publicas, mesmo quando o alvo nao expoe
 * localizacao (current_room ausente):
 *
 *  - Tier 0: indice local (PublicIndex) nick/cid -> sala, confirmado pelo roster
 *  - Tier 1: relation `current_room` do alvo (1 request) quando o IMVU expoe
 *  - Tier 2: amigos do alvo -> sala atual de cada amigo -> roster confirma (45s)
 *  - Scanner: carrega o diretorio completo de salas de chat paginado + listas
 *    pessoais (recent/explore/feature/friends) e confere os rosters em paralelo
 *    (12 simultaneos), passada apos passada, sem parar, ate achar o alvo. Nao
 *    depende de current_room/localizacao.
 *
 * O primeiro que achar vence: evento "public_room" (notificacao, voz, aba
 * Publica) sai na hora; a sala achada fica sendo conferida a cada 10s e, se o
 * alvo mudar, a varredura automatica volta sozinha. Privada/restrita continua
 * com o tracker privado (IMQ), como antes.
 */
object PublicWatch {

    private const val TAG = "IMVURadar"
    private const val FAST_RETRY_MS = 8_000L
    private const val VERIFY_MS = 10_000L
    private const val PAUSE_AFTER_HIT_MS = 6_000L
    private const val FRIENDS_EVERY_MS = 180_000L
    private const val TARGET_FRIENDS_LIMIT = 24
    private const val FRIEND_WORKERS = 6
    private const val SCAN_WORKERS = 8
    private const val PAGE_WORKERS = 10
    private const val SCAN_CONCURRENCY = 6
    private const val SCAN_CHUNK = 18
    private const val SCAN_CHUNK_WAIT_MS = 15_000L
    @Volatile private var scanIntervalMs = 900L      // espaco entre rosters; ajusta sozinho no 429
    private var cleanChunks = 0
    private const val DIR_PAGE_SIZE = 100
    private const val DIR_MAX_PAGES = 120          // teto de 12000 salas; para na primeira pagina vazia
    private const val DIR_PAGE_BATCH = 10
    private const val DIR_TTL_MS = 20 * 60_000L
    private const val FAST_DEADLINE_MS = 12_000L
    private const val SWEEP_PER_CYCLE = 4
    private val ROOM_ID_RE = Regex("^\\d+-\\d+$")

    private val gen = AtomicInteger(0)
    private val lastRoom = HashMap<String, String>()

    // diretorio completo compartilhado entre sessoes (append-only durante a carga;
    // paginas chegam em ordem e o scanner ja comeca a varrer antes de terminar)
    private val dirLock = Any()
    private val loadLock = Any()
    private val dirRooms = ArrayList<RoomEntry>()
    private val dirSeen = HashSet<String>()
    @Volatile private var dirVersion = 0
    @Volatile private var dirComplete = false
    @Volatile private var dirLoadedAt = 0L
    private var dirLoadingGen = -1

    private data class PendingHit(val targetCid: String, val hit: Hit)
    private val pendingHit = AtomicReference<PendingHit?>(null)
    @Volatile private var backoffUntil = 0L
    private val gateLock = Any()
    private var gateNextAt = 0L
    private var consecutive429 = 0

    @Volatile private var candidatesCache: List<RoomEntry> = emptyList()
    private var sweepCursor = 0
    private var lastPruneAt = 0L

    // pools da busca publica (nao competem com o pool do tracker nem com o IMQ):
    // workers = rosters/amigos/retratos; pages = paginas do diretorio
    private val workers = Executors.newFixedThreadPool(SCAN_WORKERS) { r ->
        Thread(r, "radar-public-worker").apply { isDaemon = true }
    }
    private val pages = Executors.newFixedThreadPool(PAGE_WORKERS) { r ->
        Thread(r, "radar-public-page").apply { isDaemon = true }
    }

    private data class Hit(val rid: String, val people: List<Person>, val meta: JSONObject)

    fun start(targetCid: String, nick: String, onHit: (JSONObject) -> Unit) {
        val myGen = gen.incrementAndGet()
        synchronized(lastRoom) { lastRoom.remove(targetCid) }
        pendingHit.set(null)
        sweepCursor = 0
        val api = Tracker.api
        backoffUntil = maxOf(backoffUntil, api.rateLimitedUntil)

        // 1) scanner automatico (varre todas as salas publicas, sem depender de localizacao)
        startScanner(myGen, targetCid)
        // 2) carregador do diretorio (assincrono, paginas em ordem)
        ensureDirectoryLoader(myGen)

        // 3) loop rapido: indice, current_room, amigos (a cada 45s) e entrega do hit do scanner
        val t = Thread {
            Log.i(TAG, "[public] rastreio publico de $nick (cid $targetCid)")
            var lastFriendsAt = 0L
            var sleepMs = FAST_RETRY_MS
            while (gen.get() == myGen) {
                try {
                    if (!api.loggedIn) {
                        Thread.sleep(1_500)
                        continue
                    }
                    val wait = backoffUntil - System.currentTimeMillis()
                    if (wait > 0) {
                        Thread.sleep(minOf(wait, 5_000L))
                        continue
                    }
                    if (gen.get() != myGen) break

                    val known = synchronized(lastRoom) { lastRoom[targetCid] }
                    if (known != null) {
                        if (stillInRoom(api, targetCid, known)) {
                            indexSweep(api, myGen)
                            Thread.sleep(VERIFY_MS)
                            continue
                        }
                        if (api.lastStatus == 429) {
                            note429("verificacao")
                            continue
                        }
                        synchronized(lastRoom) { lastRoom.remove(targetCid) }
                        Log.i(TAG, "[public] alvo saiu da sala $known; retomando varredura automatica")
                    }
                    if (gen.get() != myGen) break

                    var hit: Hit? = null
                    val ph = pendingHit.getAndSet(null)
                    if (ph != null && ph.targetCid == targetCid) hit = ph.hit
                    if (hit == null) hit = tryIndex(api, targetCid, nick, myGen)
                    if (hit == null) hit = tryRelation(api, targetCid, myGen)
                    val now = System.currentTimeMillis()
                    if (hit == null && now - lastFriendsAt >= FRIENDS_EVERY_MS) {
                        lastFriendsAt = now
                        hit = tryTargetFriends(api, targetCid, myGen)
                    }
                    if (hit == null) {
                        val ph2 = pendingHit.getAndSet(null)
                        if (ph2 != null && ph2.targetCid == targetCid) hit = ph2.hit
                    }
                    if (api.lastStatus == 429) {
                        note429("busca rapida")
                    } else {
                        markScanSuccess()
                    }
                    if (hit != null && gen.get() == myGen) {
                        emitHit(api, targetCid, nick, hit, onHit)
                        synchronized(lastRoom) { lastRoom[targetCid] = hit.rid }
                        indexSweep(api, myGen)
                        sleepMs = PAUSE_AFTER_HIT_MS
                    } else {
                        sleepMs = FAST_RETRY_MS
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.e(TAG, "[public] erro na busca publica: ${e.message}")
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

    // ---------------- tiers rapidos ----------------

    private fun isPrivateOrRestricted(meta: JSONObject): Boolean =
        meta.optString("roomId").isEmpty() ||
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

    /** Tier 1: relation current_room do alvo (quando o IMVU expoe; 1 request) */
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

    // ---------------- scanner automatico de salas publicas ----------------

    private fun startScanner(myGen: Int, targetCid: String) {
        val api = Tracker.api
        val t = Thread {
            Log.i(TAG, "[public] scanner automatico iniciado (cid $targetCid)")
            var dirIdx = 0
            var seenVer = -1
            var candsForVer = -1
            var lastPassLogAt = 0L
            try {
                while (gen.get() == myGen) {
                    if (!api.loggedIn) {
                        Thread.sleep(1_500)
                        continue
                    }
                    val known = synchronized(lastRoom) { lastRoom[targetCid] }
                    if (known != null) {
                        Thread.sleep(1_200)
                        continue
                    }
                    val ph = pendingHit.get()
                    if (ph != null && ph.targetCid == targetCid) {
                        Thread.sleep(200)
                        continue
                    }
                    val wait = backoffUntil - System.currentTimeMillis()
                    if (wait > 0) {
                        Thread.sleep(minOf(wait, 5_000L))
                        continue
                    }
                    if (gen.get() != myGen) break

                    // espera o diretorio terminar de carregar: o carregador nao divide
                    // o rate limit com os rosters da varredura (e a lista ja vem ordenada)
                    val dirReady = synchronized(dirLock) { dirComplete && dirRooms.isNotEmpty() }
                    if (!dirReady) {
                        Thread.sleep(300)
                        continue
                    }

                    var ver = dirVersion
                    if (ver != seenVer) {
                        seenVer = ver
                        dirIdx = 0
                    }

                    // listas pessoais (recent/explore/feature/friends) entram misturadas
                    // no diretorio e ordenadas junto (menos ocupadas primeiro)
                    if (candsForVer != ver) {
                        candsForVer = ver
                        val cands = loadCandidateLists(api, myGen)
                        if (cands.isNotEmpty()) {
                            candidatesCache = cands
                            appendDir(cands)
                            synchronized(dirLock) {
                                dirRooms.sortBy { if (it.occupancy <= 0) 10_000 else it.occupancy }
                                dirVersion++
                            }
                            ver = dirVersion
                            seenVer = ver
                            candsForVer = ver
                            dirIdx = 0
                        }
                    }

                    val slice = dirSlice(dirIdx, SCAN_CHUNK)
                    if (slice == null) {
                        val complete: Boolean
                        val size: Int
                        synchronized(dirLock) {
                            complete = dirComplete
                            size = dirRooms.size
                        }
                        if (complete && dirIdx >= size) {
                            // passada completa: recomeca do zero (listas + diretorio)
                            Log.i(TAG, "[public] passada completa: $size salas conferidas")
                            dirIdx = 0
                            candsForVer = -1
                            Thread.sleep(600)
                        } else {
                            Thread.sleep(350)
                        }
                        continue
                    }
                    if (slice.isEmpty()) {
                        Thread.sleep(300)
                        continue
                    }
                    scanChunk(api, targetCid, slice, myGen)
                    if (api.lastStatus == 429) {
                        // nao avanca: depois do backoff re-confere o mesmo lote
                        note429("varredura")
                        continue
                    }
                    markScanSuccess(scanner = true)
                    dirIdx += slice.size
                    if (pendingHit.get()?.targetCid == targetCid) continue
                    val now = System.currentTimeMillis()
                    if (now - lastPassLogAt >= 120_000L) {
                        lastPassLogAt = now
                        val total = synchronized(dirLock) { dirRooms.size }
                        Log.i(TAG, "[public] varredura: $dirIdx/$total salas (ritmo ${scanIntervalMs}ms)")
                    }
                    Thread.sleep(40L)
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                Log.e(TAG, "[public] scanner: ${e.message}")
            }
        }
        t.isDaemon = true
        t.name = "radar-public-scan"
        t.start()
    }

    private fun dirSlice(from: Int, count: Int): List<RoomEntry>? = synchronized(dirLock) {
        if (from >= dirRooms.size) null else {
            val end = minOf(dirRooms.size, from + count)
            ArrayList(dirRooms.subList(from, end))
        }
    }

    /** lista as salas das listas oficiais do bot (recent/explore/feature/friends) */
    private fun loadCandidateLists(api: ImvuApi, myGen: Int): List<RoomEntry> {
        val lists = listOf("recent", "explore", "feature", "friends")
        val tasks = lists.map { lid ->
            pages.submit(Callable<List<RoomEntry>> {
                try { api.roomListEntries(lid, fast = true) } catch (_: Exception) { emptyList() }
            })
        }
        val seen = LinkedHashMap<String, RoomEntry>()
        for (t in tasks) {
            if (gen.get() != myGen) break
            val entries = try { t.get(12, TimeUnit.SECONDS) } catch (_: Exception) { emptyList() }
            for (e in entries) {
                if (e.rid.isEmpty() || e.privacy.equals("private", true)) continue
                if (!seen.containsKey(e.rid)) seen[e.rid] = e
            }
        }
        Log.i(TAG, "[public] listas: ${seen.size} salas (status=${api.lastStatus})")
        return seen.values.toList()
    }

    /**
     * Confere em paralelo os rosters das salas do lote (janela de SCAN_CONCURRENCY).
     * Se achar o alvo numa sala publica, publica em pendingHit pro loop principal emitir.
     */
    private fun scanChunk(api: ImvuApi, targetCid: String, rooms: List<RoomEntry>, myGen: Int) {
        if (rooms.isEmpty() || gen.get() != myGen) return
        val ph = pendingHit.get()
        if (ph != null && ph.targetCid == targetCid) return
        val h = matchRooms(api, targetCid, rooms, myGen, System.currentTimeMillis() + SCAN_CHUNK_WAIT_MS) ?: return
        if (gen.get() != myGen) return
        pendingHit.compareAndSet(null, PendingHit(targetCid, h))
    }

    /** procura o alvo nos rosters de uma lista de salas, em paralelo, ate o deadline */
    private fun matchRooms(api: ImvuApi, targetCid: String, rooms: List<RoomEntry>, myGen: Int, deadline: Long): Hit? {
        if (rooms.isEmpty() || gen.get() != myGen) return null
        val ecs = ExecutorCompletionService<Hit?>(workers)
        val stop = AtomicBoolean(false)
        val found = AtomicReference<Hit?>(null)
        var nextIdx = 0
        var inFlight = 0
        try {
            while (found.get() == null && gen.get() == myGen && !stop.get()) {
                while (inFlight < SCAN_CONCURRENCY && nextIdx < rooms.size) {
                    val e = rooms[nextIdx++]
                    val rid = e.rid
                    if (!ROOM_ID_RE.matches(rid)) continue
                    inFlight++
                    ecs.submit(Callable<Hit?> {
                        if (stop.get() || found.get() != null || gen.get() != myGen) return@Callable null
                        if (!awaitScanSlot(myGen)) return@Callable null
                        if (stop.get() || found.get() != null) return@Callable null
                        val people = try { api.roster(rid, ttl = 2, fast = true) } catch (_: Exception) { emptyList() }
                        if (people.none { it.cid == targetCid }) return@Callable null
                        val meta = try { api.roomJson(rid, fast = true) } catch (_: Exception) { null } ?: return@Callable null
                        if (isPrivateOrRestricted(meta)) return@Callable null
                        if (meta.optString("name").isBlank() && e.name.isNotBlank()) meta.put("name", e.name)
                        Hit(rid, people, meta)
                    })
                }
                if (inFlight == 0) break
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                val fut = ecs.poll(minOf(left, 400L), TimeUnit.MILLISECONDS) ?: continue
                inFlight--
                val h = try { fut.get() } catch (_: Exception) { null }
                if (api.lastStatus == 429) break
                if (h == null) continue
                if (gen.get() == myGen) {
                    found.set(h)
                    break
                }
            }
        } finally {
            stop.set(true)
        }
        return found.get()
    }

    // ---------------- diretorio completo (carregador) ----------------

    private fun ensureDirectoryLoader(myGen: Int) {
        val start = synchronized(dirLock) {
            if (dirLoadingGen == myGen) false else {
                dirLoadingGen = myGen
                true
            }
        }
        if (!start) return
        val t = Thread {
            try {
                directoryLoaderLoop(myGen)
            } finally {
                synchronized(dirLock) {
                    if (dirLoadingGen == myGen) dirLoadingGen = -1
                }
            }
        }
        t.isDaemon = true
        t.name = "radar-public-dir"
        t.start()
    }

    private fun directoryLoaderLoop(myGen: Int) {
        val api = Tracker.api
        while (gen.get() == myGen) {
            val now = System.currentTimeMillis()
            val fresh = dirLoadedAt > 0L && now - dirLoadedAt < DIR_TTL_MS && synchronized(dirLock) { dirRooms.isNotEmpty() }
            if (fresh) {
                try { Thread.sleep(5_000) } catch (_: InterruptedException) { break }
                continue
            }
            if (!api.loggedIn) {
                try { Thread.sleep(1_500) } catch (_: InterruptedException) { break }
                continue
            }
            if (!awaitBackoff(myGen)) break
            loadDirectory(api, myGen)
            if (gen.get() != myGen) break
            try { Thread.sleep(8_000) } catch (_: InterruptedException) { break }
        }
    }

    /**
     * Carrega o diretorio completo de salas de chat (paginas de 50, 8 de cada vez,
     * da pagina 0 ate a primeira pagina vazia = fim do diretorio). As paginas
     * entram em dirRooms conforme chegam, entao o scanner ja comeca a varrer antes
     * do diretorio terminar. Paginas que falharem (timeout/429) sao re-tentadas;
     * o diretorio so e marcado como completo quando nao sobrar falha.
     */
    private fun loadDirectory(api: ImvuApi, myGen: Int) {
        synchronized(loadLock) {
            if (gen.get() != myGen) return
            synchronized(dirLock) {
                dirRooms.clear()
                dirSeen.clear()
                dirComplete = false
                dirVersion++
            }
            val failed = ArrayList<Int>()
            var pagesDone = 0
            var endReached = false
            var firstPageLogged = false
            var nextPage = 0
            while (!endReached && nextPage < DIR_MAX_PAGES && gen.get() == myGen) {
                if (!awaitBackoff(myGen)) break
                val batch = ArrayList<Int>()
                var k = nextPage
                while (k < DIR_MAX_PAGES && batch.size < DIR_PAGE_BATCH) {
                    batch.add(k)
                    k++
                }
                nextPage = k
                val futures = batch.map { p ->
                    pages.submit(Callable<List<RoomEntry>?> {
                        try {
                            api.exploreRoomsPage(p * DIR_PAGE_SIZE, DIR_PAGE_SIZE, fast = true)
                        } catch (_: Exception) {
                            null
                        }
                    })
                }
                var saw429 = false
                for ((i, f) in futures.withIndex()) {
                    val p = batch[i]
                    val entries = try { f.get(20, TimeUnit.SECONDS) } catch (_: Exception) { null }
                    if (api.lastStatus == 429) saw429 = true
                    if (entries == null) {
                        failed.add(p)
                        continue
                    }
                    if (entries.isEmpty()) {
                        endReached = true
                        continue
                    }
                    if (!firstPageLogged) {
                        firstPageLogged = true
                        Log.i(TAG, "[public] explore: pagina $p devolveu ${entries.size} salas (limit=$DIR_PAGE_SIZE)")
                    }
                    appendDir(entries)
                    pagesDone++
                }
                if (saw429) note429("diretorio")
                else markScanSuccess()
                try { Thread.sleep(60) } catch (_: InterruptedException) { break }
            }
            // segunda chance para paginas que falharam (timeout passageiro / 429)
            var round = 0
            while (failed.isNotEmpty() && round < 2 && gen.get() == myGen) {
                round++
                val retry = ArrayList(failed)
                failed.clear()
                for (p in retry) {
                    if (gen.get() != myGen) break
                    if (!awaitBackoff(myGen)) break
                    val entries = try {
                        api.exploreRoomsPage(p * DIR_PAGE_SIZE, DIR_PAGE_SIZE, fast = true)
                    } catch (_: Exception) {
                        null
                    }
                    if (entries == null) {
                        failed.add(p)
                        if (api.lastStatus == 429) note429("diretorio")
                    } else if (entries.isNotEmpty()) {
                        appendDir(entries)
                        pagesDone++
                    }
                }
            }
            if (gen.get() == myGen) {
                val done = failed.isEmpty()
                val size: Int
                val comGente: Int
                synchronized(dirLock) {
                    dirComplete = done
                    if (done) {
                        // 1-2 ocupantes primeiro (onde um alvo "sumido" costuma estar);
                        // salas vazias (0) ficam para o fim da passada, sem deixar de conferir
                        dirRooms.sortBy { if (it.occupancy <= 0) 10_000 else it.occupancy }
                        dirVersion++
                    }
                    size = dirRooms.size
                    comGente = dirRooms.count { it.occupancy > 0 }
                }
                if (done) dirLoadedAt = System.currentTimeMillis()
                val tail = when {
                    endReached -> ", fim do diretorio"
                    failed.isNotEmpty() -> ", falhas=${failed.size} (re-tenta)"
                    else -> ", teto de $DIR_MAX_PAGES paginas"
                }
                Log.i(TAG, "[public] diretorio: $size salas ($comGente com gente; $pagesDone paginas$tail)")
            }
        }
    }

    private fun appendDir(entries: List<RoomEntry>) {
        if (entries.isEmpty()) return
        synchronized(dirLock) {
            for (e in entries) {
                if (e.rid.isEmpty() || e.privacy.equals("private", true)) continue
                if (dirSeen.add(e.rid)) dirRooms.add(e)
            }
        }
    }

    private fun awaitBackoff(myGen: Int): Boolean {
        while (gen.get() == myGen) {
            val wait = backoffUntil - System.currentTimeMillis()
            if (wait <= 0) return true
            try {
                Thread.sleep(minOf(wait, 5_000L).coerceAtLeast(200L))
            } catch (_: InterruptedException) {
                return false
            }
        }
        return false
    }

    /**
     * Rate limit do IMVU: pausa a busca publica com backoff crescente
     * (90s, 180s, 240s, 300s) para nao manter o bloqueio vivo.
     */
    private fun note429(source: String) {
        val n = synchronized(gateLock) {
            consecutive429 += 1
            cleanChunks = 0
            scanIntervalMs = minOf(2500L, (scanIntervalMs * 3 / 2).coerceAtLeast(scanIntervalMs + 150L))
            consecutive429
        }
        val baseDelay = when {
            n <= 1 -> 120_000L
            n == 2 -> 240_000L
            n == 3 -> 360_000L
            else -> 480_000L
        }
        // respeita o Retry-After do IMVU (ex.: 600s) quando vier maior
        val retryWait = (Tracker.api.rateLimitedUntil - System.currentTimeMillis()).coerceAtLeast(0L)
        val delay = maxOf(baseDelay, retryWait).coerceAtMost(1_200_000L)
        backoffUntil = System.currentTimeMillis() + delay
        Log.w(TAG, "[public] 429 ($source); pausando ${delay / 1000}s (seguidas=$n, ritmo=${scanIntervalMs}ms)")
    }

    private fun markScanSuccess(scanner: Boolean = false) {
        if (backoffUntil > System.currentTimeMillis()) return
        var novoRitmo = -1L
        synchronized(gateLock) {
            consecutive429 = 0
            if (scanner) {
                cleanChunks += 1
                if (cleanChunks >= 8) {
                    cleanChunks = 0
                    if (scanIntervalMs > 500L) {
                        scanIntervalMs = maxOf(500L, scanIntervalMs - 50L)
                        novoRitmo = scanIntervalMs
                    }
                }
            }
        }
        if (novoRitmo > 0) Log.i(TAG, "[public] ritmo da varredura: ${novoRitmo}ms entre rosters")
    }

    /**
     * Espaca os rosters da varredura (scanIntervalMs entre um e outro) para
     * caber no rate limit do IMVU. Chamado dentro de cada task do matchRooms.
     */
    private fun awaitScanSlot(myGen: Int): Boolean {
        val slotAt: Long
        synchronized(gateLock) {
            val now = System.currentTimeMillis()
            slotAt = maxOf(now, gateNextAt)
            gateNextAt = slotAt + scanIntervalMs
        }
        var remaining = slotAt - System.currentTimeMillis()
        while (remaining > 0) {
            if (gen.get() != myGen) return false
            try {
                Thread.sleep(minOf(remaining, 500L))
            } catch (_: InterruptedException) {
                return false
            }
            remaining = slotAt - System.currentTimeMillis()
        }
        return gen.get() == myGen
    }

    /**
     * Busca pontual usada por comandos/consultas avulsas: mesma cascata do
     * PublicWatch (indice -> current_room -> amigos -> listas + diretorio).
     * Devolve a sala publica achada como JSON, ou null.
     */
    fun locateNow(targetCid: String, nick: String, withDirectories: Boolean = true): JSONObject? {
        val api = Tracker.api
        val myGen = gen.get()
        val hit = tryIndex(api, targetCid, nick, myGen)
            ?: tryRelation(api, targetCid, myGen)
            ?: tryTargetFriends(api, targetCid, myGen)
            ?: (if (withDirectories) scanDirectoriesNow(api, targetCid, myGen) else null)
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

    private fun scanDirectoriesNow(api: ImvuApi, targetCid: String, myGen: Int): Hit? {
        val deadline = System.currentTimeMillis() + 25_000L
        val cands = loadCandidateLists(api, myGen)
        matchRooms(api, targetCid, cands, myGen, minOf(deadline, System.currentTimeMillis() + 12_000L))?.let { return it }
        val cached = synchronized(dirLock) { ArrayList(dirRooms) }
        if (cached.isNotEmpty()) {
            matchRooms(api, targetCid, cached.take(1500), myGen, minOf(deadline, System.currentTimeMillis() + 12_000L))?.let { return it }
        }
        var page = 0
        while (page < DIR_MAX_PAGES && System.currentTimeMillis() < deadline && gen.get() == myGen && api.lastStatus != 429) {
            val batch = ArrayList<Int>()
            var k = page
            while (k < DIR_MAX_PAGES && batch.size < DIR_PAGE_BATCH) {
                batch.add(k)
                k++
            }
            page = k
            val futs = batch.map { p ->
                pages.submit(Callable<List<RoomEntry>?> {
                    try {
                        api.exploreRoomsPage(p * DIR_PAGE_SIZE, DIR_PAGE_SIZE, fast = true)
                    } catch (_: Exception) {
                        null
                    }
                })
            }
            val rooms = ArrayList<RoomEntry>()
            val seen = HashSet<String>()
            var empty = false
            for (f in futs) {
                val es = try { f.get(15, TimeUnit.SECONDS) } catch (_: Exception) { null } ?: continue
                if (es.isEmpty()) {
                    empty = true
                    continue
                }
                for (e in es) {
                    if (e.rid.isNotEmpty() && !e.privacy.equals("private", true) && seen.add(e.rid)) rooms.add(e)
                }
            }
            if (rooms.isNotEmpty()) {
                matchRooms(api, targetCid, rooms, myGen, minOf(deadline, System.currentTimeMillis() + 10_000L))?.let { return it }
            }
            if (empty) break
        }
        return null
    }

    /**
     * Aquece o indice local enquanto o alvo esta achado: le algumas salas das
     * listas em cache por ciclo (nao dispara busca pesada).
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
