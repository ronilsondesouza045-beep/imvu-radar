package br.com.imvuradar.app.core

import br.com.imvuradar.app.App
import br.com.imvuradar.app.BuildConfig
import br.com.imvuradar.app.Config
import br.com.imvuradar.app.Notifications
import br.com.imvuradar.app.SecureStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Orquestrador enxuto:
 *  - ONDE: localiza o nick nas salas publicas/listadas (REST)
 *  - PRIVADA: rastreio via IMQ (sala atual, nome, privacidade e roster)
 *
 * Sem scanner global, sem vigia, sem caca por sala, sem forcar entrada.
 */
object Tracker {

    val api = ImvuApi()
    val imq = ImqClient { evt ->
        if (evt.optString("type") == "presence") handlePresence(evt)
        emit(evt)
    }
    val index: RoomIndex by lazy { RoomIndex(App.ctx) }

    private val pool = Executors.newCachedThreadPool()
    private val probeGen = AtomicInteger(0)
    private val store: SecureStore by lazy { SecureStore(App.ctx) }

    @Volatile var listener: ((JSONObject) -> Unit)? = null
    @Volatile var started = false
    @Volatile var lastEventAt = 0L
    @Volatile var reconnecting = false

    private var credentials: Pair<String, String>? = null

    @Volatile private var botUser: String = Config.DEFAULT_USER

    @Volatile private var targetCid: String? = null
    @Volatile private var targetNick: String = ""
    @Volatile private var targetProfile: JSONObject? = null
    @Volatile private var currentRoom: String? = null
    @Volatile private var currentName: String = ""
    @Volatile private var currentPrivacy: String = ""
    @Volatile private var currentDetectedBy: String = ""
    @Volatile private var settingRoom: String? = null
    @Volatile private var lastWhere: JSONObject? = null
    @Volatile private var lastPublic: JSONObject? = null
    private var roomSeq = 0

    private val roster = LinkedHashMap<String, String>()
    private val rosterLock = Any()

    private val notifyLock = Any()
    private var lastNotifyKey = ""
    private var lastNotifyAt = 0L

    private val speakLock = Any()
    private var lastPublicSpoken = ""
    private var lastPublicSpokenAt = 0L

    fun emit(evt: JSONObject) {
        lastEventAt = System.currentTimeMillis()
        try { listener?.invoke(evt) } catch (_: Exception) { }
    }

    private fun personJson(p: Person?): JSONObject {
        if (p == null) return JSONObject()
        return JSONObject()
            .put("cid", p.cid)
            .put("username", p.username)
            .put("display_name", p.displayName)
            .put("avatar", p.avatar)
            .put("render", p.render)
            .put("is_vip", p.isVip)
            .put("is_ap", p.isAp)
            .put("online", p.online)
    }

    private fun peopleJson(list: List<Person>): JSONArray {
        val arr = JSONArray()
        list.forEach { arr.put(personJson(it)) }
        return arr
    }

    // ---------------- ciclo de vida ----------------
    fun start() {
        if (started) return
        started = true
        api.onRoster = { rid, cids -> index.updateRoom(rid, cids) }
        credentials = store.credentials()
        pool.submit {
            var tries = 0
            while (true) {
                var cr = credentials
                if (cr == null) cr = store.credentials()
                val use = cr ?: Pair(Config.DEFAULT_USER, Config.DEFAULT_PASS)
                credentials = use
                if (api.login(use.first, use.second)) {
                    reconnecting = false
                    botUser = use.first
                    emit(JSONObject().put("type", "ready").put("imq", true))
                    imq.connect(api.cid, api.sessionId, use.first)
                    targetCid?.let { imq.setTarget(it) }
                    return@submit
                }
                reconnecting = true
                emit(JSONObject().put("type", "login_error").put("message", api.lastError))
                tries++
                Thread.sleep((if (tries > 5) 30_000 else 8_000).toLong())
            }
        }
        pool.submit {
            while (true) {
                Thread.sleep(15_000)
                try { imq.ping() } catch (_: Exception) { }
            }
        }
    }

    fun setCredentials(user: String, pass: String) {
        store.saveCredentials(user, pass)
        credentials = Pair(user, pass)
        pool.submit {
            if (api.login(user, pass)) {
                botUser = user
                emit(JSONObject().put("type", "ready").put("imq", true))
                imq.connect(api.cid, api.sessionId, user)
                targetCid?.let { imq.setTarget(it) }
            } else {
                emit(JSONObject().put("type", "login_error").put("message", api.lastError))
            }
        }
    }

    fun hasCredentials(): Boolean = store.hasCredentials()

    // ---------------- ONDE (salas publicas/listadas) ----------------
    fun where(nick: String) {
        pool.submit {
            lastWhere = null
            val p = api.resolve(nick)
            if (p == null) {
                emit(JSONObject().put("type", "where").put("nick", nick).put("error", "nick nao encontrado"))
                return@submit
            }
            val hits = mutableListOf<Pair<String, List<Person>>>()
            val seen = mutableSetOf<String>()

            // indice local (se ja viu esse cid em algum roster)
            for (rid in index.roomsOf(p.cid)) {
                if (!seen.add(rid)) continue
                val people = api.roster(rid)
                if (people.any { it.cid == p.cid }) hits.add(Pair(rid, people))
            }
            if (hits.isNotEmpty()) emitWhere(p, hits.toList())

            // listas oficiais do IMVU
            api.findAllRoomsFor(
                p.cid,
                listOf("friends", "recent", "explore"),
                onHit = { rid, people ->
                    if (seen.add(rid)) {
                        hits.add(Pair(rid, people))
                        imq.subscribeRoom(rid)
                        emitWhere(p, hits.toList())
                    }
                },
                deadlineMs = System.currentTimeMillis() + 25_000
            )

            // salas proprias do alvo (publicas/listadas)
            val own = api.findAllInOwnRooms(p.cid, 120)
            for (h in own) {
                if (seen.add(h.first)) {
                    hits.add(h)
                    imq.subscribeRoom(h.first)
                }
            }
            emitWhere(p, hits.toList())
        }
    }

    private fun emitWhere(p: Person, hits: List<Pair<String, List<Person>>>) {
        val rooms = JSONArray()
        var first: JSONObject? = null
        for (h in hits) {
            val meta = api.roomJson(h.first)
            meta.put("people", h.second.size)
            meta.put("peopleList", peopleJson(h.second))
            meta.put("source", "listas do imvu")
            rooms.put(meta)
            if (first == null) first = meta
        }
        val data = JSONObject()
            .put("profile", personJson(p))
            .put("rooms", rooms)
            .put("room", first ?: JSONObject())
            .put("people", peopleJson(hits.firstOrNull()?.second ?: emptyList()))
        lastWhere = data
        emit(JSONObject().put("type", "where").put("nick", p.username).put("data", data))
    }

    // ---------------- PRIVADA (IMQ) ----------------
    fun track(nick: String) {
        pool.submit {
            val p = api.resolve(nick)
            if (p == null) {
                emit(JSONObject().put("type", "track_error").put("message", "nick nao encontrado"))
                return@submit
            }

            // cancela qualquer probe antigo ANTES de trocar o alvo (mesmo se for o mesmo nick)
            val gen = probeGen.incrementAndGet()

            synchronized(this) {
                targetCid = p.cid
                targetNick = p.username
                targetProfile = personJson(p)
                currentRoom = null
                currentName = ""
                currentPrivacy = ""
                currentDetectedBy = ""
                settingRoom = null
                roomSeq++
                lastPublic = null
                synchronized(rosterLock) { roster.clear() }
            }

            imq.setTarget(p.cid)
            emit(JSONObject().put("type", "track_start").put("target", personJson(p)))
            emit(JSONObject().put("type", "track_status").put("msg", "sync inicial (HTTP)..."))

            // publicas: comeca JA em thread propria, sem esperar o sync privado/HTTP
            PublicWatch.start(p.cid, p.username) { evt -> onPublicHit(evt) }

            // SYNC INICIAL IMEDIATO: le o estado ATUAL por HTTP, sem esperar WebSocket
            val init = initialSync(p)
            if (init != null && probeGen.get() == gen && targetCid == p.cid) {
                setCurrentRoom(init.rid, init.people, init.via)
                emit(JSONObject().put("type", "track_status").put("msg", "sync ok - tempo real ativo"))
            } else {
                emit(JSONObject().put("type", "track_status").put("msg", "sem snapshot HTTP; aguardando evento do IMQ..."))
            }

            // probe roda na MESMA conexao IMQ e em thread propria: nunca segura o pool
            startProbeLoop(p.cid, gen)

            // fonte extra: salas privadas que o indice do catvu ja conhece
            pool.submit {
                val hint = try { api.catvuRooms(p.username) } catch (_: Exception) { emptyList() }
                if (hint.isNotEmpty() && probeGen.get() == gen &&
                    targetCid == p.cid && currentRoom == null
                ) {
                    setCurrentRoom(hint.first(), via = "catvu")
                }
            }

            // A busca de sala publica roda no PublicWatch (modelo do site:
            // indice local + relation current_room + amigos do alvo + diretorios).
            // Aqui fica so o fallback privado: salas proprias do alvo.
            val hits = mutableListOf<Pair<String, List<Person>>>()
            // espera curta para o IMQ, a relation current_room e o indice publico responderem
            var waited = 0
            while (waited < 3_000 && currentRoom == null && lastPublic == null && probeGen.get() == gen) {
                try { Thread.sleep(150) } catch (_: InterruptedException) { break }
                waited += 150
            }
            if (currentRoom == null && lastPublic == null) {
                // checagem leve: as salas publicas do alvo ja sao cobertas pelo diretorio
                // do PublicWatch; aqui so as primeiras salas proprias (<cid>-1..6)
                try { hits.addAll(api.findAllInOwnRooms(p.cid, 6)) } catch (_: Exception) { }
                if (currentRoom == null && lastPublic == null && hits.isNotEmpty()) {
                    setCurrentRoom(hits.first().first, hits.first().second, "roster")
                }
            }

            for (h in hits) imq.subscribeRoom(h.first)
            if (currentRoom == null && lastPublic == null) {
                emit(JSONObject().put("type", "track_status").put("msg", "aguardando evento do IMQ..."))
            }
        }
    }

    private data class InitialRoom(val rid: String, val people: List<Person>, val via: String)

    /**
     * SYNC INICIAL imediato (sem sleep): pega a sala ATUAL do alvo por HTTP.
     *  1) alvo == conta do bot -> log local do WebView / recent_rooms (sessao dona)
     *  2) lista de amigos do IMVU -> sala atual do amigo (vem denormalizada)
     *  3) catvu -> indice externo de sala privada ocupada
     * Depois disso o IMQ assume para entrada/saida em tempo real.
     */
    private fun initialSync(p: Person): InitialRoom? {
        // 1) o alvo e a propria conta logada no bot
        if (p.cid == api.cid) {
            val local = LocalState.lastRoomId
            if (local.isNotEmpty()) {
                val people = try { api.roster(local) } catch (_: Exception) { emptyList() }
                if (people.any { it.cid == p.cid }) {
                    return InitialRoom(local, people, "local")
                }
            }
            try {
                val self = api.selfCurrentRoom()
                if (self != null) return InitialRoom(self.first, self.second, "self_recent")
            } catch (_: Exception) { }
        }

        // 2) lista de amigos: o IMVU mantem a sala atual de cada amigo
        try {
            val hints = api.friendsRoomHints()
            for (h in hints) {
                val people = try { api.roster(h.rid) } catch (_: Exception) { emptyList() }
                if (people.any { it.cid == p.cid }) {
                    return InitialRoom(h.rid, people, "friends")
                }
            }
            // sala privada: o roster pode vir 403, mas a lista ainda aponta a
            // sala. Com um unico amigo (o alvo), a sala da lista e a dele.
            if (hints.size == 1) {
                val friends = api.friendCids()
                if (friends.size == 1 && p.cid in friends) {
                    return InitialRoom(hints.first().rid, emptyList(), "friends")
                }
            }
        } catch (_: Exception) { }

        // 3) indice externo de sala privada
        try {
            val hint = api.catvuRooms(p.username)
            if (hint.isNotEmpty()) return InitialRoom(hint.first(), emptyList(), "catvu")
        } catch (_: Exception) { }

        return null
    }

    private fun startProbeLoop(target: String, gen: Int) {
        val t = Thread {
            var lastLive = emptySet<String>()
            var myRoomStreak = 0
            val restricted = HashMap<String, Boolean>()
            while (probeGen.get() == gen && targetCid == target) {
                val live = probeOnce(target)
                if (probeGen.get() != gen || targetCid != target) break
                if (live.isEmpty()) {
                    if (currentRoom == null) {
                        emit(JSONObject().put("type", "track_status")
                            .put("msg", "aguardando evento do IMQ..."))
                    }
                } else {
                    myRoomStreak = if ("$target-1" in live) myRoomStreak + 1 else 0
                    evaluateLive(target, live, lastLive, myRoomStreak, restricted)
                    lastLive = live
                }
                Thread.sleep(15_000)
            }
        }
        t.isDaemon = true
        t.name = "radar-probe"
        t.start()
    }

    private fun probeOnce(target: String): Set<String> {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<List<String>>(emptyList())
        imq.probeQueues(target, 25_000) { live ->
            ref.set(live)
            latch.countDown()
        }
        latch.await(30, TimeUnit.SECONDS)
        return ref.get().toSet()
    }

    /**
     * Decide a sala do alvo sem roster privado (a API do IMVU da 403 pra terceiros):
     *  1) sala publica viva com o cid no roster -> certeza
     *  2) sala que passou a existir entre dois probes -> alguem entrou nela agora
     *  3) My Room (<cid>-1) viva em 2 probes seguidos -> heuristica forte
     *  4) uma unica sala privada viva -> certeza pratica
     * O evento edge:participants do IMQ continua sendo a fonte definitiva.
     */
    private fun evaluateLive(
        target: String,
        live: Set<String>,
        lastLive: Set<String>,
        myRoomStreak: Int,
        restricted: MutableMap<String, Boolean>
    ) {
        if (currentRoom != null) return
        val own = live.filter { it.startsWith("$target-") }
        if (own.isEmpty()) return

        // 1) roster publico diz a verdade
        if (lastLive.isEmpty()) {
            for (rid in own) {
                if (isRestricted(rid, restricted)) continue
                val people = try { api.roster(rid) } catch (_: Exception) { emptyList() }
                if (people.any { it.cid == target }) {
                    setCurrentRoom(rid, people, "roster")
                    return
                }
            }
        }

        // 2) fila que apareceu entre probes (1 -> 0) = sala recem-ocupada
        if (lastLive.isNotEmpty()) {
            val fresh = own - lastLive
            if (fresh.size == 1) {
                setCurrentRoom(fresh.first(), via = "imq_new")
                return
            }
        }

        // 3) My Room viva em dois probes seguidos
        if (myRoomStreak >= 2) {
            setCurrentRoom("$target-1", via = "myroom")
            return
        }

        // 4) unica sala privada viva
        val priv = own.filter { isRestricted(it, restricted) }
        if (priv.size == 1) {
            setCurrentRoom(priv.first(), via = "imq_probe")
        }
    }

    private fun isRestricted(rid: String, cache: MutableMap<String, Boolean>): Boolean {
        cache[rid]?.let { return it }
        val r = try { api.roomJson(rid).optBoolean("restricted", false) } catch (_: Exception) { false }
        cache[rid] = r
        return r
    }

    fun stopTrack() {
        probeGen.incrementAndGet()
        PublicWatch.stop()
        synchronized(this) {
            targetCid = null
            targetNick = ""
            targetProfile = null
            currentRoom = null
            currentName = ""
            currentPrivacy = ""
            currentDetectedBy = ""
            settingRoom = null
            roomSeq++
            lastPublic = null
            synchronized(rosterLock) { roster.clear() }
        }
        imq.clearTarget()
        emit(JSONObject().put("type", "track_stopped"))
    }

    // ---------------- notificacoes com snapshot do roster ----------------

    /**
     * Nicks do roster em memoria (mesma fonte que a UI consome). Placeholders
     * cid->cid ainda nao resolvidos ficam de fora. excludeCid remove do
     * snapshot a pessoa que gerou o evento.
     */
    private fun rosterNicks(excludeCid: String? = null): List<String> = synchronized(rosterLock) {
        roster.entries
            .filter { it.key != excludeCid && it.value.isNotBlank() && it.value != it.key }
            .map { it.value }
    }

    private fun joinText(nick: String, roomName: String, others: List<String>): String {
        if (others.isEmpty()) return "$nick está sozinho em $roomName"
        return "$nick entrou em $roomName\n" +
            "Está com: ${others.joinToString(", ")} (Total: ${others.size})"
    }

    private fun leaveText(nick: String, roomName: String, remaining: List<String>): String {
        if (remaining.isEmpty()) return "$nick saiu de $roomName\nSala vazia (Total: 0)"
        return "$nick saiu de $roomName\n" +
            "Restam: ${remaining.joinToString(", ")} (Total: ${remaining.size})"
    }

    /** debounce de 500ms por evento (acao+cid+sala); o texto ja vem do roster mais recente */
    private fun notifyRoomEvent(action: String, cid: String, room: String, title: String, text: String) {
        val key = "$action:$cid:$room"
        synchronized(notifyLock) {
            val now = System.currentTimeMillis()
            if (key == lastNotifyKey && now - lastNotifyAt < 500L) return
            lastNotifyKey = key
            lastNotifyAt = now
        }
        Notifications.alert(App.ctx, title, text)
    }

    // ---------------- voz (TTS nativo, instalado pelo TrackerService) ----------------

    /** o service instala aqui o TextToSpeech; null = sem voz (app sem service ativo) */
    @Volatile var speaker: ((texto: String, debounce: Boolean) -> Unit)? = null

    /** fala imediata: alvo entrou/saiu, entrada em sala publica */
    private fun falar(texto: String) {
        try { speaker?.invoke(texto, false) } catch (_: Exception) { }
    }

    /** rajada de ocupantes (delta de outras pessoas): 500ms de debounce no service */
    private fun falarDepois(texto: String) {
        try { speaker?.invoke(texto, true) } catch (_: Exception) { }
    }

    /** entrada publica: IMQ e PublicWatch podem ver a mesma sala; anuncia 1x por 60s */
    private fun falarEntradaPublica(room: String, texto: String) {
        val now = System.currentTimeMillis()
        synchronized(speakLock) {
            if (room == lastPublicSpoken && now - lastPublicSpokenAt < 60_000L) return
            lastPublicSpoken = room
            lastPublicSpokenAt = now
        }
        falar(texto)
    }

    private fun handlePresence(evt: JSONObject) {
        val target = targetCid ?: return
        val room = evt.optString("room")
        val action = evt.optString("action")
        val cid = evt.optString("cid")
        if (room.isEmpty() || action.isEmpty() || cid.isEmpty()) return

        if (cid == target) {
            when (action) {
                "updated", "created", "joined" -> {
                    if (currentRoom != room) {
                        pool.submit { setCurrentRoom(room) }
                    }
                }
                "deleted", "left" -> {
                    if (currentRoom == room) {
                        val eraPrivada = currentPrivacy == "PRIVADA"
                        val roomName = currentName.ifBlank { room }
                        // snapshot ANTES de limpar o estado: quem continua na sala
                        val remaining = rosterNicks(excludeCid = target)
                        synchronized(speakLock) {
                            lastPublicSpoken = ""
                            lastPublicSpokenAt = 0L
                        }
                        synchronized(this) {
                            roomSeq++
                            currentRoom = null
                            currentName = ""
                            currentPrivacy = ""
                            settingRoom = null
                            synchronized(rosterLock) { roster.clear() }
                        }
                        emit(JSONObject().put("type", "track_left").put("room", room))
                        if (eraPrivada) {
                            notifyRoomEvent(
                                "leave", target, room, "SAIU DA SALA",
                                leaveText(targetNick, roomName, remaining)
                            )
                            falar(Speech.alvoSaiuPrivada(targetNick))
                        }
                    }
                }
            }
            return
        }

        if (currentRoom != room) return

        when (action) {
            "updated", "created", "joined" -> {
                val novo = synchronized(rosterLock) { cid !in roster }
                if (novo) {
                    // placeholder imediato evita duplicar evento enquanto busca o nick
                    synchronized(rosterLock) { roster[cid] = cid }
                    pool.submit {
                        val nick = api.usernameOf(cid)
                        val ok = synchronized(rosterLock) {
                            if (currentRoom == room && roster.containsKey(cid)) {
                                roster[cid] = nick
                                true
                            } else false
                        }
                        if (ok) {
                            emit(
                                JSONObject().put("type", "track_join")
                                    .put("room", room).put("cid", cid).put("nick", nick)
                            )
                            emitOccupants()
                            if (nick != cid && currentPrivacy == "PRIVADA") {
                                notifyRoomEvent(
                                    "enter", cid, room, "ENTROU NA SALA",
                                    joinText(
                                        nick, currentName.ifBlank { room },
                                        rosterNicks(excludeCid = cid)
                                    )
                                )
                            }
                            if (nick != cid) {
                                val total = synchronized(rosterLock) { roster.size }
                                falarDepois(Speech.outroEntrou(nick, total))
                            }
                        }
                    }
                }
            }
            "deleted", "left" -> {
                val nick = synchronized(rosterLock) { roster.remove(cid) }
                if (nick != null && nick != cid) {
                    emit(
                        JSONObject().put("type", "track_leave")
                            .put("room", room).put("cid", cid).put("nick", nick)
                    )
                    emitOccupants()
                    if (currentPrivacy == "PRIVADA") {
                        val restantes = rosterNicks()
                        notifyRoomEvent(
                            "leave", cid, room, "SAIU DA SALA",
                            leaveText(nick, currentName.ifBlank { room }, restantes)
                        )
                        falarDepois(Speech.outroSaiuPrivada(nick, targetNick, restantes))
                    } else {
                        falarDepois(Speech.outroSaiu(nick, targetNick, rosterNicks()))
                    }
                } else if (nick != null) {
                    emitOccupants()
                    // saiu antes de resolver o nick: resolve e notifica com o roster restante
                    val roomName = currentName.ifBlank { room }
                    pool.submit {
                        val resolved = api.usernameOf(cid)
                        if (resolved != cid && currentRoom == room) {
                            val restantes = rosterNicks()
                            if (currentPrivacy == "PRIVADA") {
                                notifyRoomEvent(
                                    "leave", cid, room, "SAIU DA SALA",
                                    leaveText(resolved, roomName, restantes)
                                )
                                falarDepois(Speech.outroSaiuPrivada(resolved, targetNick, restantes))
                            } else {
                                falarDepois(Speech.outroSaiu(resolved, targetNick, restantes))
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Hit do rastreio de publicas. O privado manda: se o IMQ ja apontou uma
     * sala privada, nao dispara alerta de publica (evita falso positivo).
     */
    private fun onPublicHit(evt: JSONObject) {
        lastPublic = evt
        emit(evt)
        if (currentPrivacy == "PRIVADA") return
        val room = evt.optJSONObject("room") ?: return
        val links = evt.optJSONObject("links") ?: JSONObject()
        val rid = room.optString("roomId")
        val name = room.optString("name").ifBlank { rid }
        val web = links.optString("web")
        val imvu = links.optString("imvu")

        // snapshot do roster público (mesma lista que a aba mostra)
        val alvo = targetCid
        val people = evt.optJSONArray("people") ?: JSONArray()
        val com = mutableListOf<String>()
        for (i in 0 until people.length()) {
            val p = people.optJSONObject(i) ?: continue
            val cid = p.optString("cid")
            if (cid == alvo) continue
            val who = p.optString("username").ifBlank { p.optString("display_name") }
            if (who.isBlank() || who == "?" || who == cid) continue
            com.add(who)
        }

        val text = StringBuilder()
        if (com.isEmpty()) {
            text.append(targetNick).append(" está sozinho na sala pública \"").append(name).append("\"")
        } else {
            text.append(targetNick).append(" está na sala pública \"").append(name).append("\"")
            text.append("\nEstá com: ").append(com.joinToString(", "))
                .append(" (Total: ").append(com.size).append(")")
        }
        if (rid.isNotEmpty()) text.append("\nID: ").append(rid)
        if (web.isNotEmpty()) text.append("\n").append(web)
        if (imvu.isNotEmpty()) text.append("\n").append(imvu)
        val open = web.ifBlank { imvu }.takeIf { it.isNotBlank() }
        Notifications.alert(App.ctx, "SALA PÚBLICA", text.toString(), open)
        val total = if (people.length() > 0) people.length() else room.optInt("occupancy", 1)
        falarEntradaPublica(rid, Speech.alvoEntrouPublica(targetNick, name, total))
        // reflete a sala publica no estado do tracker (aba Privada + assinatura IMQ da sala)
        if (rid.isNotEmpty()) {
            pool.submit {
                if (currentPrivacy != "PRIVADA" && lastPublic != null) {
                    setCurrentRoom(rid, via = "public_watch")
                }
            }
        }
        emit(
            JSONObject().put("type", "log")
                .put("msg", "[PUBLIC] $targetNick -> $name (ID: $rid)")
                .put("links", links)
        )
    }

    private fun setCurrentRoom(room: String, seed: List<Person>? = null, via: String = "imq") {
        synchronized(this) {
            if (currentRoom == room && currentName.isNotEmpty()) return
            if (settingRoom == room) return
            settingRoom = room
        }
        val seq = synchronized(this) {
            roomSeq++
            currentRoom = room
            currentName = ""
            currentPrivacy = ""
            currentDetectedBy = via
            synchronized(rosterLock) {
                roster.clear()
                targetCid?.let { roster[it] = targetNick }
            }
            roomSeq
        }

        val label = api.roomLabel(room)
        if (seq != roomSeq || currentRoom != room) {
            synchronized(this) { if (settingRoom == room) settingRoom = null }
            return
        }
        currentName = label.first
        currentPrivacy = label.second

        val people = seed ?: try {
            api.roster(room)
        } catch (_: Exception) {
            emptyList<Person>()
        }
        if (seq != roomSeq || currentRoom != room) {
            synchronized(this) { if (settingRoom == room) settingRoom = null }
            return
        }
        synchronized(rosterLock) {
            for (p in people) {
                if (p.cid == targetCid) continue
                roster[p.cid] = p.username
            }
        }
        imq.subscribeRoom(room)
        emitTrackRoom()
        emitOccupants()
        // notificacao no celular somente para sala privada (a publica fica na aba Onde)
        if (currentPrivacy == "PRIVADA") {
            val outros = rosterNicks(excludeCid = targetCid)
            notifyRoomEvent(
                "enter", targetCid ?: room, room, "ENTROU NA SALA",
                joinText(targetNick, currentName.ifBlank { room }, outros)
            )
            falar(Speech.alvoEntrouPrivada(targetNick, outros))
        } else if (currentPrivacy == "PUBLICA") {
            val total = synchronized(rosterLock) { roster.size }
            falarEntradaPublica(
                room,
                Speech.alvoEntrouPublica(targetNick, currentName.ifBlank { room }, total)
            )
        }
        synchronized(this) { if (settingRoom == room) settingRoom = null }
    }

    private fun emitTrackRoom() {
        val room = currentRoom ?: return
        val occupants = JSONArray()
        synchronized(rosterLock) {
            roster.forEach { (cid, nick) ->
                occupants.put(JSONObject().put("cid", cid).put("nick", nick))
            }
        }
        emit(
            JSONObject().put("type", "track_room")
                .put("target", targetProfile ?: JSONObject())
                .put("room", room)
                .put("name", currentName)
                .put("privacy", currentPrivacy)
                .put("detectedBy", currentDetectedBy)
                .put("occupants", occupants)
                .put("total", occupants.length())
        )
    }

    private fun emitOccupants() {
        val room = currentRoom ?: return
        val occupants = JSONArray()
        synchronized(rosterLock) {
            roster.forEach { (cid, nick) ->
                occupants.put(JSONObject().put("cid", cid).put("nick", nick))
            }
        }
        emit(
            JSONObject().put("type", "track_occupants")
                .put("room", room)
                .put("occupants", occupants)
                .put("total", occupants.length())
        )
    }

    fun status(): JSONObject {
        return JSONObject()
            .put("version", BuildConfig.VERSION_NAME)
            .put("loggedIn", api.loggedIn)
            .put("imq", imq.connected)
            .put("reconnecting", reconnecting)
            .put("lastEventAt", lastEventAt)
            .put("target", targetCid ?: "")
            .put("targetNick", targetNick)
            .put("room", currentRoom ?: "")
            .put("roomName", currentName)
            .put("occupants", synchronized(rosterLock) { roster.size })
            .put("error", api.lastError)
    }

    /** reaplica o nome da sala atual quando o config do site muda */
    fun refreshRoomLabel() {
        val rid = currentRoom ?: return
        pool.submit {
            if (currentRoom != rid) return@submit
            val label = api.roomLabel(rid)
            if (currentRoom == rid) {
                currentName = label.first
                currentPrivacy = label.second
                emitTrackRoom()
            }
        }
    }

    /** versao publica do where: so salas/IDs/tipo/contagem, sem nicks */
    private fun publicWhere(d: JSONObject?): JSONObject {
        if (d == null) return JSONObject()
        val rooms = d.optJSONArray("rooms") ?: JSONArray()
        val arr = JSONArray()
        for (i in 0 until rooms.length()) {
            val r = rooms.optJSONObject(i) ?: continue
            val m = JSONObject()
            m.put("roomId", r.optString("roomId"))
            m.put("name", r.optString("name"))
            m.put("privacy", r.optString("privacy"))
            m.put("occupancy", r.optInt("occupancy"))
            m.put("capacity", r.optInt("capacity"))
            m.put("people", r.optInt("people"))
            arr.put(m)
        }
        return JSONObject().put("rooms", arr)
    }

    /** snapshot publico para o site (sem nicks de alvo/ocupantes) */
    fun snapshot(): JSONObject {
        val out = status()
        out.remove("target")
        out.remove("targetNick")
        out.put("privacy", currentPrivacy)
        out.put("name", currentName)
        out.put("roomName", currentName)
        out.put("detectedBy", currentDetectedBy)
        out.put("where", publicWhere(lastWhere))
        val pub = lastPublic
        if (pub != null) {
            val r = pub.optJSONObject("room") ?: JSONObject()
            out.put(
                "pubRoom", JSONObject()
                    .put("roomId", r.optString("roomId"))
                    .put("name", r.optString("name").ifBlank { r.optString("roomId") })
                    .put("privacy", r.optString("privacy"))
                    .put("occupancy", r.optInt("occupancy"))
                    .put("capacity", r.optInt("capacity"))
                    .put("ts", pub.optLong("ts"))
            )
        }
        return out
    }
}
