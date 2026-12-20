package br.com.imvuradar.app.core

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import br.com.imvuradar.app.App
import br.com.imvuradar.app.Config
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Bot Guardiao de Sala (aba Bot), 100% dentro do APK - mesma mecanica do site:
 *
 *  - entra na sala com a conta tropinha2 (POST /chat/chat-<rid>/participants)
 *  - abre um IMQ proprio do bot e assina /chat/<canal> (mensagens) e
 *    inv:/chat/chat-<rid> (edge:participants, entradas/saidas)
 *  - conversa quando chamam pelo nome ("tropinha2" / "Guardiao") usando a
 *    NVIDIA NIM (mesmo modelo do site) com memoria curta por pessoa
 *  - comandos no chat: !vigiar, !localizar, !parar, !historico
 *  - da boas-vindas e despedida para quem entra/sai da sala
 *  - sai da sala (DELETE participantUrl) e pode entrar em outra quando quiser
 *  - fica armado em background (servico em primeiro plano) e volta sozinho
 */
object Guardian {

    private const val TAG = "IMVURadar"
    private const val PREFS = "guardian_prefs"
    private const val KEY_ARMED = "armed"
    private const val KEY_ROOM = "room_id"
    private const val KEY_ROOM_NAME = "room_name"
    private const val KEY_WATCHED = "watched"
    private const val KEY_HISTORY = "history"

    private const val TICK_MS = 5_000L
    private const val WATCH_MS = 15_000L
    private const val KEEPALIVE_MS = 40_000L
    private const val COOLDOWN_MS = 5_000L
    private const val WELCOME_COOLDOWN_MS = 60_000L
    private const val SEND_MIN_INTERVAL_MS = 1_500L
    private const val AI_MIN_INTERVAL_MS = 4_500L
    private const val AI_DOWN_MS = 45_000L
    private const val LOCATE_JOB_MS = 30 * 60_000L
    private const val HEAVY_LOCATE_EVERY_MS = 60_000L
    private const val MAX_WATCHED = 10
    private const val MAX_LOCATE_JOBS = 5
    private const val MAX_CHAT_TEXT = 400
    private const val MAX_HISTORY_ITEMS = 24

    private val ROOM_ID_RE = Regex("^\\d+-\\d+$")
    private val NICK_RE = Regex("^[\\p{L}\\p{N}_.-]{2,32}$")
    private val NAME_SPLIT_RE = Regex("\\s+")
    private val WS_RE = Regex("\\s+")
    private const val BOT_NAME = "tropinha2"

    private val FALLBACK_LINES = arrayOf(
        "Deu um branco aqui 😅, me chama de novo em instantes?",
        "Minha cabeça travou agora 😅, tenta de novo daqui a pouco?",
        "Opa, me perdi no meio da frase 😅, repete pra mim?"
    )

    private val WELCOME = mapOf(
        'm' to arrayOf(
            "👋 Bem-vindo, {name}! Chegou na hora certa, a resenha tá só começando.",
            "👋 Bem-vindo, {name}! Veio pra conversar ou só pra ver o movimento?",
            "👋 Bem-vindo, {name}! Entra, senta e finge que não viu a bagunça.",
            "👋 Bem-vindo, {name}! A energia da sala acabou de subir uns 10%."
        ),
        'f' to arrayOf(
            "👋 Bem-vinda, {name}! Chegou e a sala já ficou mais bonita.",
            "👋 Bem-vinda, {name}! A resenha só começa quando você chega.",
            "👋 Bem-vinda, {name}! Entra, senta e manda o assunto.",
            "👋 Bem-vinda, {name}! Já chegou chegando, do jeito que a sala gosta."
        ),
        'n' to arrayOf(
            "👋 Bem-vindo(a), {name}! Chegou na hora certa, a resenha tá boa.",
            "👋 Bem-vindo(a), {name}! Entra, senta e fica à vontade.",
            "👋 Bem-vindo(a), {name}! A sala tava precisando de gente nova.",
            "👋 Bem-vindo(a), {name}! Puxa uma cadeira e entra no papo."
        )
    )

    private val FAREWELL = mapOf(
        'm' to arrayOf(
            "👋 Eita, {name} saiu! A sala perdeu o pagode.",
            "👋 Falou, {name}! Volta quando a resenha estiver melhor.",
            "👋 {name} vazou! A cadeira já tá liberada.",
            "👋 Tchau, {name}! Deixa a porta aberta que a energia fica."
        ),
        'f' to arrayOf(
            "👋 Eita, {name} saiu! A sala ficou sem o brilho.",
            "👋 Falou, {name}! Volta quando quiser iluminar a sala de novo.",
            "👋 Tchau, {name}! Deixa a porta aberta que a saudade já bateu.",
            "👋 {name} saiu... a festa perdeu a melhor parte."
        ),
        'n' to arrayOf(
            "👋 Eita, {name} saiu! A sala perdeu a graça.",
            "👋 Falou, {name}! A cadeira fica reservada.",
            "👋 {name} saiu... a resenha deu uma esfriada.",
            "👋 Tchau, {name}! Foi bom enquanto durou."
        )
    )

    private data class GEvent(val type: String, val text: String, val at: Long)
    private data class Watched(val nick: String, val cid: String, var lastRoomId: String = "", var lastRoomName: String = "", var lastQuickAt: Long = 0L)
    private data class LocateJob(val nick: String, val cid: String, val startedAt: Long, val expiresAt: Long, var lastHeavyAt: Long = 0L)
    private data class HistItem(val roomId: String, val roomName: String, val privacy: String, val seenAt: Long)

    @Volatile var listener: ((JSONObject) -> Unit)? = null

    private val lock = Any()
    private val tickLock = Any()
    private val sendLock = Any()
    private val aiLock = Any()

    private var started = false
    private var prefs: SharedPreferences? = null

    @Volatile private var armed = false
    @Volatile private var roomId = ""
    @Volatile private var roomName = ""
    @Volatile private var joining = false
    @Volatile private var lastError = ""
    @Volatile private var botCid = ""

    private var botApi: ImvuApi? = null
    @Volatile private var imq: ImqClient? = null
    private var imqSession = ""

    private var joinedRoomId = ""
    private var joinedRoomName = ""
    private var participantUrl = ""
    private var chatQueue = ""
    private var chatMount = "messages"
    private var chatId = ""
    private var chatParticipantsQueue = ""

    private var lastLoginAt = 0L
    private var loginBlockedUntil = 0L
    private var joinBlockedUntil = 0L
    private var lastKeepAliveAt = 0L
    private var welcomes = 0
    private var replies = 0
    private var lastSendAt = 0L
    private var lastAiAt = 0L
    private var aiDownUntil = 0L
    private var fallbackIdx = 0

    private val events = ArrayDeque<GEvent>()
    private val knownPresent = HashSet<String>()
    private val initialPresent = HashSet<String>()
    private val welcomedAt = HashMap<String, Long>()
    private val farewellAt = HashMap<String, Long>()
    private val replyCooldown = HashMap<String, Long>()
    private val rosterNames = HashMap<String, String>()
    private val rosterGender = HashMap<String, String>()
    private val watched = LinkedHashMap<String, Watched>()
    private val locateJobs = LinkedHashMap<String, LocateJob>()
    private val histories = HashMap<String, MutableList<HistItem>>()
    private val chatHistory = HashMap<String, ArrayDeque<Pair<String, String>>>()

    private val control: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "guardian-control").apply { isDaemon = true }
    }
    private val watchExec: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "guardian-watch").apply { isDaemon = true }
    }
    private val sender = Executors.newSingleThreadExecutor { r ->
        Thread(r, "guardian-send").apply { isDaemon = true }
    }
    private val cmdExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "guardian-cmd").apply { isDaemon = true }
    }
    private val aiExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "guardian-ai").apply { isDaemon = true }
    }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(32, TimeUnit.SECONDS)
            .callTimeout(38, TimeUnit.SECONDS)
            .build()
    }

    // ---------------- ciclo de vida ----------------

    fun start() {
        synchronized(lock) {
            if (started) return
            started = true
            prefs = App.ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            loadPrefsLocked()
        }
        control.scheduleWithFixedDelay({ safeTick() }, 800, TICK_MS, TimeUnit.MILLISECONDS)
        watchExec.scheduleWithFixedDelay({ safeWatchTick() }, 6_000, WATCH_MS, TimeUnit.MILLISECONDS)
        control.execute { safeTick() }
    }

    fun join(roomIdRaw: String) {
        start()
        val rid = roomIdRaw.trim()
        if (!ROOM_ID_RE.matches(rid)) {
            val msg = if (rid.isEmpty()) "Digite o ID da sala do IMVU (ex: 391509865-1)."
            else "ID de sala inválido. Use o formato 123456-1."
            synchronized(lock) { lastError = msg }
            pushState()
            return
        }
        synchronized(lock) {
            val changing = joinedRoomId.isNotEmpty() && joinedRoomId != rid
            armed = true
            roomId = rid
            if (changing || roomName.isEmpty()) roomName = ""
            lastError = ""
            joinBlockedUntil = 0L
            savePrefsLocked()
        }
        pushState()
        control.execute { safeTick() }
    }

    fun leave() {
        start()
        synchronized(lock) {
            armed = false
            lastError = ""
            savePrefsLocked()
        }
        pushState()
        control.execute { safeTick() }
    }

    fun status(): JSONObject {
        synchronized(lock) {
            val ev = JSONArray()
            for (e in events) {
                ev.put(JSONObject().put("type", e.type).put("text", e.text).put("at", e.at))
            }
            val w = JSONArray()
            for (x in watched.values) w.put(x.nick)
            val j = JSONArray()
            for (x in locateJobs.values) j.put(x.nick)
            val isJoined = joinedRoomId.isNotEmpty() && joinedRoomId == roomId
            return JSONObject()
                .put("armed", armed)
                .put("joined", isJoined)
                .put("connecting", joining || (armed && !isJoined))
                .put("roomId", roomId)
                .put("joinedRoomId", joinedRoomId)
                .put("roomName", if (joinedRoomName.isNotEmpty()) joinedRoomName else roomName)
                .put("bot", BOT_NAME)
                .put("cid", botCid)
                .put("welcomes", welcomes)
                .put("replies", replies)
                .put("error", lastError)
                .put("watching", w)
                .put("locating", j)
                .put("events", ev)
        }
    }

    private fun pushState() {
        val cb = listener ?: return
        try {
            cb.invoke(JSONObject().put("type", "guardian").put("data", status()))
        } catch (_: Exception) {
        }
    }

    private fun addEvent(type: String, text: String) {
        synchronized(lock) {
            events.addFirst(GEvent(type, text.take(160), System.currentTimeMillis()))
            while (events.size > 16) events.removeLast()
        }
        pushState()
    }

    private fun fail(msg: String) {
        synchronized(lock) { lastError = msg }
        pushState()
    }

    private fun loadPrefsLocked() {
        val p = prefs ?: return
        try {
            armed = p.getBoolean(KEY_ARMED, false)
            val rid = p.getString(KEY_ROOM, "").orEmpty()
            roomId = if (ROOM_ID_RE.matches(rid)) rid else ""
            roomName = p.getString(KEY_ROOM_NAME, "").orEmpty()
            if (roomId.isEmpty()) armed = false
            val wArr = p.getString(KEY_WATCHED, "").orEmpty()
            if (wArr.isNotEmpty()) {
                val arr = JSONArray(wArr)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val nick = o.optString("nick")
                    val cid = o.optString("cid")
                    if (nick.isBlank() || cid.isBlank()) continue
                    watched[norm(nick)] = Watched(
                        nick, cid, o.optString("lastRoomId", ""), o.optString("lastRoomName", "")
                    )
                }
            }
            val hStr = p.getString(KEY_HISTORY, "").orEmpty()
            if (hStr.isNotEmpty()) {
                val obj = JSONObject(hStr)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val arr = obj.optJSONArray(k) ?: continue
                    val list = ArrayList<HistItem>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val rid = o.optString("roomId")
                        if (rid.isEmpty()) continue
                        list.add(HistItem(rid, o.optString("roomName"), o.optString("privacy", "public"), o.optLong("seenAt", 0L)))
                    }
                    if (list.isNotEmpty()) histories[k] = list
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun savePrefsLocked() {
        val p = prefs ?: return
        try {
            val e = p.edit()
            e.putBoolean(KEY_ARMED, armed)
            e.putString(KEY_ROOM, roomId)
            e.putString(KEY_ROOM_NAME, roomName)
            val wArr = JSONArray()
            for (w in watched.values) {
                wArr.put(
                    JSONObject().put("nick", w.nick).put("cid", w.cid)
                        .put("lastRoomId", w.lastRoomId).put("lastRoomName", w.lastRoomName)
                )
            }
            e.putString(KEY_WATCHED, wArr.toString())
            val hObj = JSONObject()
            for ((k, list) in histories) {
                val arr = JSONArray()
                for (it in list.take(MAX_HISTORY_ITEMS)) {
                    arr.put(
                        JSONObject().put("roomId", it.roomId).put("roomName", it.roomName)
                            .put("privacy", it.privacy).put("seenAt", it.seenAt)
                    )
                }
                hObj.put(k, arr)
            }
            e.putString(KEY_HISTORY, hObj.toString())
            e.apply()
        } catch (_: Exception) {
        }
    }

    // ---------------- controle da sala (thread control) ----------------

    private fun safeTick() {
        try {
            tick()
        } catch (e: Exception) {
            Log.e(TAG, "[guardian] tick: ${e.message}")
        }
    }

    private fun tick() {
        synchronized(tickLock) {
            val wantArmed: Boolean
            val wantRoom: String
            val curJoined: String
            synchronized(lock) {
                wantArmed = armed
                wantRoom = roomId
                curJoined = joinedRoomId
            }
            if (!wantArmed || wantRoom.isEmpty()) {
                if (curJoined.isNotEmpty() || imq != null || joining) leaveCurrent("desarmado")
                return
            }
            if (curJoined.isNotEmpty() && curJoined != wantRoom) leaveCurrent("troca de sala")
            if (!ensureLogin()) return
            ensureImq()
            val joinedNow = synchronized(lock) { joinedRoomId }
            if (joinedNow != wantRoom) {
                val now = System.currentTimeMillis()
                if (joining) return
                if (now < joinBlockedUntil) return
                if (imq?.connected != true) return
                tryJoin(wantRoom)
            } else {
                val now = System.currentTimeMillis()
                if (now - lastKeepAliveAt >= KEEPALIVE_MS) {
                    lastKeepAliveAt = now
                    val url: String
                    synchronized(lock) { url = participantUrl }
                    val api = botApi
                    val code = if (api != null && url.isNotEmpty()) {
                        try { api.participantKeepAlive(url) } catch (_: Exception) { 0 }
                    } else 0
                    if (code !in 200..299) {
                        Log.w(TAG, "[guardian] keepalive falhou (HTTP $code); reentrando")
                        if (code == 401 || code == 403) {
                            val a = botApi
                            if (a != null) a.loggedIn = false
                        }
                        leaveCurrent("keepalive falhou", remoteDelete = false)
                        lastError = "Sessão do chat caiu; reentrando..."
                        joinBlockedUntil = System.currentTimeMillis() + 2_000L
                        pushState()
                    }
                }
            }
        }
    }

    private fun ensureLogin(): Boolean {
        val now = System.currentTimeMillis()
        var api = botApi
        if (api != null && api.loggedIn && api.sessionId.isNotEmpty()) return true
        if (now < loginBlockedUntil) return false
        if (api == null) {
            api = ImvuApi()
            botApi = api
        }
        synchronized(lock) { joining = true }
        pushState()
        val ok = try { api.login(Config.BOT_USER, Config.BOT_PASS) } catch (_: Exception) { false }
        if (ok) {
            botCid = api.cid
            lastLoginAt = now
            synchronized(lock) { lastError = ""; joining = false }
            addEvent("connect", "Conectado como ${Config.BOT_USER} (cid ${api.cid})")
            return true
        }
        loginBlockedUntil = now + 20_000L
        synchronized(lock) {
            lastError = "Login do bot falhou: ${api.lastError.ifBlank { "erro de rede" }}"
            joining = false
        }
        pushState()
        return false
    }

    private fun ensureImq() {
        val api = botApi ?: return
        if (api.sessionId.isEmpty()) return
        val current = imq
        if (current != null && imqSession == api.sessionId) return
        try { current?.stop() } catch (_: Exception) {
        }
        val c = ImqClient { evt -> onImqEvent(evt) }
        c.onReady = {
            Log.i(TAG, "[guardian] imq autenticado")
            control.execute { safeTick() }
        }
        imq = c
        imqSession = api.sessionId
        c.connect(api.cid, api.sessionId, Config.BOT_USER)
        pushState()
    }

    private fun tryJoin(rid: String) {
        val api = botApi ?: return
        val imqObj = imq ?: return
        synchronized(lock) { joining = true; lastError = "" }
        pushState()
        // Resolve o chat como o client do site: /room/room-<rid> -> relations.chat -> recurso chat
        val resolved = try { api.resolveChat(rid) } catch (_: Exception) { Pair(null, "falha de rede") }
        val info = resolved.first
        if (info == null) {
            val why = resolved.second.ifBlank { "Não consegui ler o chat da sala $rid." }
            val msg = "Não consegui entrar na sala $rid: $why"
            synchronized(lock) { joining = false; lastError = msg }
            joinBlockedUntil = System.currentTimeMillis() + 25_000L
            addEvent("error", msg)
            return
        }
        val targetUrl = info.participantsUrl.ifBlank { "${Config.API}/chat/chat-$rid/participants" }
        val entered = try { api.enterChatUrl(targetUrl) } catch (_: Exception) { Triple(0, "", "falha de rede") }
        val code = entered.first
        if (code !in 200..299) {
            val detail = entered.third
            if (code == 401) api.loggedIn = false
            val friendly = when {
                detail.contains("not eligible", true) ->
                    "O IMVU recusou a entrada: a conta do bot não tem a idade/verificação exigida por essa sala."
                code == 401 -> "Sessão do bot expirou; renovando login..."
                code == 429 -> "O IMVU limitou as requisições (HTTP 429); tentando de novo em 1 min."
                code == 403 -> "O IMVU recusou a entrada (HTTP 403). Use uma sala que permita o bot."
                else -> "O IMVU recusou a entrada (HTTP $code). ${detail.take(100)}".trim()
            }
            synchronized(lock) { joining = false; lastError = friendly }
            joinBlockedUntil = System.currentTimeMillis() + if (code == 429) 60_000L else 20_000L
            addEvent("error", friendly)
            return
        }
        val purl = entered.second.ifBlank { "$targetUrl/user-${api.cid}" }
        val rname = info.name.ifBlank {
            try { api.roomLabel(rid).first } catch (_: Exception) { "" }
        }.ifBlank { rid }
        val roster = try { api.roster(rid) } catch (_: Exception) { emptyList() }
        val present = HashSet<String>()
        val names = HashMap<String, String>()
        val genders = HashMap<String, String>()
        for (p in roster) {
            present.add(p.cid)
            names[p.cid] = p.displayName.ifBlank { p.username.ifBlank { p.cid } }
            if (p.gender.isNotBlank()) genders[p.cid] = p.gender
        }
        synchronized(lock) {
            joinedRoomId = rid
            joinedRoomName = rname
            roomName = rname
            participantUrl = purl
            chatQueue = info.imqQueue
            chatMount = info.messagesMount
            chatId = info.realtimeId
            chatParticipantsQueue = info.participantsQueue
            lastKeepAliveAt = System.currentTimeMillis()
            knownPresent.clear()
            knownPresent.addAll(present)
            initialPresent.clear()
            initialPresent.addAll(present)
            welcomedAt.clear()
            farewellAt.clear()
            replyCooldown.clear()
            rosterNames.clear()
            rosterNames.putAll(names)
            rosterGender.clear()
            rosterGender.putAll(genders)
            joining = false
            lastError = ""
            joinBlockedUntil = 0L
            savePrefsLocked()
        }
        imqObj.subscribeQueue(info.imqQueue)
        imqObj.subscribeQueue(info.participantsQueue)
        addEvent("connect", "🛡️ Guardião entrou na sala $rname")
        enqueueChat(
            "🛡️ Guardião ativo! Para conversar comigo, me chame pelo nome ($BOT_NAME ou Guardião) " +
                "e diga o assunto. Ex: \"$BOT_NAME, me conta uma piada\"."
        )
    }

    /** sai da sala atual (opcionalmente apagando o participante no IMVU) e fecha o IMQ do bot */
    private fun leaveCurrent(reason: String, remoteDelete: Boolean = true) {
        val api = botApi
        val rid: String
        val rname: String
        val url: String
        synchronized(lock) {
            rid = joinedRoomId
            rname = joinedRoomName.ifBlank { rid }
            url = participantUrl
        }
        if (remoteDelete && api != null && url.isNotEmpty()) {
            try { api.participantLeave(url) } catch (_: Exception) {
            }
        }
        try { imq?.stop() } catch (_: Exception) {
        }
        imq = null
        imqSession = ""
        synchronized(lock) {
            joinedRoomId = ""
            joinedRoomName = ""
            participantUrl = ""
            chatQueue = ""
            chatMount = "messages"
            chatId = ""
            chatParticipantsQueue = ""
            joining = false
            knownPresent.clear()
            initialPresent.clear()
            welcomedAt.clear()
            farewellAt.clear()
            replyCooldown.clear()
        }
        if (rid.isNotEmpty()) addEvent("leave", "🚪 Bot saiu da sala $rname") else pushState()
    }

    private fun onSendFailed(status: Int) {
        val wasJoined: Boolean
        synchronized(lock) {
            wasJoined = joinedRoomId.isNotEmpty()
            if (wasJoined) lastError = "Falha ao enviar no chat (status $status); reentrando..."
        }
        if (wasJoined) {
            leaveCurrent("falha no envio", remoteDelete = false)
            joinBlockedUntil = System.currentTimeMillis() + 3_000L
            pushState()
        }
    }

    private fun onBotRemoved() {
        val rid = synchronized(lock) { joinedRoomId }
        if (rid.isEmpty()) return
        leaveCurrent("removido", remoteDelete = false)
        synchronized(lock) {
            lastError = "O bot foi removido da sala; tentando voltar em instantes..."
            joinBlockedUntil = System.currentTimeMillis() + 60_000L
        }
        addEvent("error", "O bot foi removido da sala")
    }

    // ---------------- eventos do IMQ do bot ----------------

    private fun onImqEvent(evt: JSONObject) {
        when (evt.optString("type")) {
            "imq_ready", "ready" -> control.execute { safeTick() }
            "imq_error" -> Log.w(TAG, "[guardian] imq: ${evt.optString("message")}")
            "imq_message" -> {
                val queue = evt.optString("queue")
                val mount = evt.optString("mount")
                val cid = evt.optString("cid")
                val message = evt.optString("message")
                val cQueue: String
                val cMount: String
                val pQueue: String
                synchronized(lock) {
                    cQueue = chatQueue
                    cMount = chatMount
                    pQueue = chatParticipantsQueue
                }
                if (queue == cQueue && cQueue.isNotEmpty() && mount == cMount) {
                    handleChatLine(cid, message)
                } else if (queue == pQueue && pQueue.isNotEmpty() && mount == "edge:participants") {
                    handleParticipantsEvent(message)
                }
            }
        }
    }

    private fun handleChatLine(senderCid: String, raw: String) {
        val payload = try { JSONObject(raw) } catch (_: Exception) { return }
        if (payload.optInt("to", 0) != 0) return // whisper: ignora
        val textRaw = payload.optString("message", "")
        if (textRaw.isEmpty()) return
        val text = textRaw.replace(WS_RE, " ").trim().take(MAX_CHAT_TEXT)
        if (text.isEmpty()) return
        if (Regex("^/me(\\s|$)", RegexOption.IGNORE_CASE).containsMatchIn(text)) return
        val sender = senderCid.trim()
        val bot: String
        val rid: String
        synchronized(lock) {
            bot = botCid
            rid = joinedRoomId
        }
        if (sender.isEmpty() || sender == bot || rid.isEmpty()) return
        if (text.startsWith("!")) {
            cmdExec.execute {
                try {
                    val reply = handleCommand(rid, sender, text)
                    if (reply.isNotBlank()) enqueueChat(reply)
                } catch (e: Exception) {
                    Log.w(TAG, "[guardian] comando falhou: ${e.message}")
                }
            }
            return
        }
        if (!isAddressed(text)) return
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val last = replyCooldown[sender] ?: 0L
            if (now - last < COOLDOWN_MS) return
            replyCooldown[sender] = now
        }
        aiExec.execute {
            try {
                respondToChat(rid, sender, text)
            } catch (e: Exception) {
                Log.w(TAG, "[guardian] ia falhou: ${e.message}")
            }
        }
    }

    private fun handleParticipantsEvent(raw: String) {
        val obj = try { JSONObject(raw) } catch (_: Exception) { return }
        val action = obj.optString("action")
        if (action.isEmpty()) return
        val objs = obj.optJSONArray("objects") ?: return
        val cids = ArrayList<String>()
        for (i in 0 until objs.length()) {
            val url = objs.optString(i, "")
            val cid = Regex("/user-(\\d+)").find(url)?.groupValues?.get(1) ?: continue
            cids.add(cid)
        }
        if (cids.isEmpty()) return
        cmdExec.execute {
            for (cid in cids) {
                try { onParticipant(action, cid) } catch (_: Exception) {
                }
            }
        }
    }

    private fun onParticipant(action: String, cid: String) {
        val bot: String
        val rid: String
        val api: ImvuApi
        synchronized(lock) {
            bot = botCid
            rid = joinedRoomId
            api = botApi ?: return
        }
        if (rid.isEmpty() || cid.isEmpty()) return
        if (cid == bot) {
            if (action == "deleted" || action == "left") control.execute { onBotRemoved() }
            return
        }
        when (action) {
            "created", "joined" -> {
                var needWelcome = false
                synchronized(lock) {
                    if (!knownPresent.add(cid)) return
                    val wasInitial = initialPresent.remove(cid)
                    val now = System.currentTimeMillis()
                    val last = welcomedAt[cid] ?: 0L
                    if (!wasInitial && now - last >= WELCOME_COOLDOWN_MS) {
                        welcomedAt[cid] = now
                        needWelcome = true
                    }
                }
                if (needWelcome) {
                    val p = try { api.resolveCid(cid, fast = true) } catch (_: Exception) { null }
                    val name = p?.displayName?.ifBlank { p?.username } ?: cid
                    val gender = p?.gender ?: ""
                    synchronized(lock) {
                        if (rosterNames.size < 400) rosterNames[cid] = name
                        if (rosterGender.size < 400 && gender.isNotBlank()) rosterGender[cid] = gender
                        welcomes += 1
                    }
                    addEvent("welcome", "👋 $name entrou na sala")
                    enqueueChat(welcomeJoke(name, gender))
                }
            }
            "deleted", "left" -> {
                var needFarewell = false
                var name = cid
                var gender = ""
                synchronized(lock) {
                    if (!knownPresent.remove(cid)) return
                    initialPresent.remove(cid)
                    name = rosterNames[cid] ?: cid
                    gender = rosterGender[cid] ?: ""
                    val now = System.currentTimeMillis()
                    val last = farewellAt[cid] ?: 0L
                    if (now - last >= WELCOME_COOLDOWN_MS) {
                        farewellAt[cid] = now
                        needFarewell = true
                    }
                }
                if (needFarewell) {
                    if (name == cid) {
                        val p = try { api.resolveCid(cid, fast = true) } catch (_: Exception) { null }
                        if (p != null) {
                            name = p.displayName.ifBlank { p.username.ifBlank { cid } }
                            gender = p.gender
                        }
                    }
                    addEvent("farewell", "👋 $name saiu da sala")
                    enqueueChat(farewellJoke(name, gender))
                }
            }
        }
    }

    // ---------------- envio de mensagens no chat ----------------

    private fun enqueueChat(text: String) {
        val clean = text.replace(Regex("[\\r\\n]+"), " ").replace(WS_RE, " ").trim().take(MAX_CHAT_TEXT)
        if (clean.isEmpty()) return
        sender.execute {
            synchronized(sendLock) {
                val wait = lastSendAt + SEND_MIN_INTERVAL_MS - System.currentTimeMillis()
                if (wait > 0) {
                    try { Thread.sleep(minOf(wait, 5_000L)) } catch (_: InterruptedException) {
                    }
                }
                val q: String
                val mount: String
                val cidStr: String
                val joined: Boolean
                synchronized(lock) {
                    q = chatQueue
                    mount = chatMount
                    cidStr = chatId
                    joined = joinedRoomId.isNotEmpty()
                }
                val c = imq
                if (!joined || q.isEmpty() || c == null || !c.connected) return@execute
                val payload = try {
                    JSONObject()
                        .put("chatId", cidStr)
                        .put("message", clean)
                        .put("to", 0)
                        .put("userId", botCid.toLongOrNull() ?: botCid)
                        .toString()
                } catch (_: Exception) {
                    return@execute
                }
                lastSendAt = System.currentTimeMillis()
                c.sendQueueMessage(q, mount, payload) { status ->
                    if (status != 0) {
                        Log.w(TAG, "[guardian] envio recusado (status $status)")
                        control.execute { onSendFailed(status) }
                    }
                }
            }
        }
    }

    private fun sendReply(rid: String, text: String) {
        val cur = synchronized(lock) { joinedRoomId }
        if (cur.isEmpty() || cur != rid) return
        val clean = text.replace(WS_RE, " ").trim().take(MAX_CHAT_TEXT)
        if (clean.isEmpty()) return
        synchronized(lock) { replies += 1 }
        addEvent("reply", "💬 Respondeu: ${clean.take(120)}")
        enqueueChat(clean)
    }

    // ---------------- IA (NVIDIA NIM) ----------------

    private fun respondToChat(rid: String, cid: String, text: String) {
        val api = Tracker.api
        directDateTime(text)?.let { reply ->
            saveChatHistory(cid, text, reply)
            sendReply(rid, reply)
            return
        }
        var name = synchronized(lock) { rosterNames[cid] ?: "" }
        if (name.isEmpty()) {
            val p = try { api.resolveCid(cid, fast = true) } catch (_: Exception) { null }
            name = p?.displayName?.ifBlank { p?.username } ?: ""
            if (name.isNotEmpty()) {
                synchronized(lock) { if (rosterNames.size < 400) rosterNames[cid] = name }
            }
        }
        val roomCtx = buildRoomContext(rid)
        val radarCtx = radarContextForQuestion(text)
        val history = getChatHistory(cid)

        synchronized(aiLock) {
            val wait = lastAiAt + AI_MIN_INTERVAL_MS - System.currentTimeMillis()
            if (wait > 0) {
                try { Thread.sleep(minOf(wait, 6_000L)) } catch (_: InterruptedException) {
                }
            }
            lastAiAt = System.currentTimeMillis()
        }

        val reply = sanitizeReply(callNvidia(text, name, roomCtx, radarCtx, history))
        if (reply.isEmpty()) return
        saveChatHistory(cid, text, reply)
        sendReply(rid, reply)
    }

    private fun callNvidia(
        userText: String,
        userName: String,
        roomCtx: String,
        radarCtx: String,
        history: List<Pair<String, String>>
    ): String {
        val now = System.currentTimeMillis()
        if (now < aiDownUntil) return nextFallbackLine()
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", buildSystemPrompt(userName, roomCtx, radarCtx)))
        for ((role, content) in history) {
            messages.put(JSONObject().put("role", role).put("content", content))
        }
        messages.put(JSONObject().put("role", "user").put("content", userText))
        val first = try { nvidiaCall(messages, thinking = true, maxTokens = 1024) } catch (e: Exception) {
            Log.w(TAG, "[guardian] NVIDIA: ${e.message}")
            ""
        }
        if (first.isNotBlank()) return first
        val second = try { nvidiaCall(messages, thinking = false, maxTokens = 350) } catch (e: Exception) {
            Log.w(TAG, "[guardian] NVIDIA (sem thinking): ${e.message}")
            ""
        }
        if (second.isNotBlank()) return second
        aiDownUntil = System.currentTimeMillis() + AI_DOWN_MS
        return nextFallbackLine()
    }

    private fun nvidiaCall(messages: JSONArray, thinking: Boolean, maxTokens: Int): String {
        val body = JSONObject()
            .put("model", Config.NVIDIA_MODEL)
            .put("messages", messages)
            .put("temperature", 1)
            .put("top_p", 0.95)
            .put("max_tokens", maxTokens)
            .put("stream", false)
            .put("chat_template_kwargs", JSONObject().put("enable_thinking", thinking))
        if (thinking) body.put("reasoning_budget", 512)
        val req = Request.Builder()
            .url(Config.NVIDIA_URL)
            .header("Authorization", "Bearer ${Config.NVIDIA_API_KEY}")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string() ?: ""
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val j = JSONObject(text)
            val msg = j.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message") ?: return ""
            return msg.optString("content", "").trim()
        }
    }

    private fun buildSystemPrompt(userName: String, roomCtx: String, radarCtx: String): String {
        val sb = StringBuilder()
        sb.append(
            "Você é o Guardião, um assistente de IA super inteligente em uma sala do IMVU. " +
                "Você é amigável, engraçado e conversa sobre qualquer assunto. Você tem memória do que foi falado. " +
                "A mensagem do usuário já foi dirigida a você; responda diretamente, sem perguntar se deve responder. " +
                "Responda sempre em português do Brasil, de forma natural, direta e curta (máximo 3 frases). " +
                "Não explique seu raciocínio nem peça confirmação. Sempre que souber o nome de quem está falando, use o nome na resposta. " +
                "Nunca invente links de perfil: use exatamente os links fornecidos no contexto da sala. " +
                "Não mencione a sala ou o IMVU a menos que o usuário pergunte. " +
                "Use a data e hora atuais informadas no contexto para interpretar 'hoje', 'amanhã', 'próximo' e calcular prazos."
        )
        val locale = Locale("pt", "BR")
        val tz = TimeZone.getTimeZone("America/Sao_Paulo")
        val now = Date()
        val dateStr = SimpleDateFormat("EEEE, d 'de' MMMM 'de' yyyy", locale).apply { timeZone = tz }.format(now)
        val timeStr = SimpleDateFormat("HH:mm", locale).apply { timeZone = tz }.format(now)
        sb.append("\n\nData e hora atuais: $dateStr, $timeStr (horário de Brasília). ")
            .append("Use essa data como referência para \"hoje\", \"amanhã\", \"próximo\" e cálculos de datas.")
        if (userName.isNotBlank()) {
            sb.append("\nQuem está falando agora: $userName. Chame essa pessoa pelo nome na resposta.")
        }
        if (roomCtx.isNotBlank()) sb.append("\n\n").append(roomCtx)
        if (radarCtx.isNotBlank()) sb.append("\n\n").append(radarCtx)
        sb.append(
            "\n\nSe o usuário perguntar 'quem tá aqui' ou sobre a sala, use o contexto da sala acima. " +
                "Se perguntar sobre alguém que NÃO está na sala, responda usando o contexto do radar enviado. " +
                "Para perguntas sobre o dono ou alguém da sala, use o nome e o link exatos do contexto; nunca invente. " +
                "O link da sala é o que está no contexto: use-o quando o usuário quiser entrar. " +
                "Aja de forma natural, como se você soubesse de tudo. Nunca diga que recebeu um contexto do sistema nem cite IDs internos a menos que o usuário peça."
        )
        return sb.toString()
    }

    private fun buildRoomContext(rid: String): String {
        val api = Tracker.api
        val label = try { api.roomLabel(rid) } catch (_: Exception) { Pair("", "") }
        val meta = try { api.roomJson(rid, fast = true) } catch (_: Exception) { JSONObject() }
        val roster = try { api.roster(rid, 2) } catch (_: Exception) { emptyList() }
        val names = LinkedHashSet<String>()
        for (p in roster) {
            val n = p.displayName.ifBlank { p.username }
            if (n.isNotBlank() && p.cid != botCid) names.add(n)
            synchronized(lock) {
                if (n.isNotBlank() && rosterNames.size < 400) rosterNames[p.cid] = n
                if (p.gender.isNotBlank() && rosterGender.size < 400) rosterGender[p.cid] = p.gender
            }
        }
        if (names.isEmpty()) {
            synchronized(lock) {
                for (cid in knownPresent) {
                    if (cid == botCid) continue
                    rosterNames[cid]?.let { if (it.isNotBlank()) names.add(it) }
                }
            }
        }
        val rname = label.first.ifBlank { meta.optString("name").ifBlank { rid } }
        val owner = meta.optString("owner", "").ifBlank { label.second.ifBlank { "desconhecido" } }
        val privacy = meta.optString("privacy", "").lowercase()
        val tipo = when {
            label.second == "PRIVADA" || privacy == "private" -> "privada"
            privacy == "public" -> "pública"
            else -> ""
        }
        val count = if (roster.isNotEmpty()) roster.size else names.size
        val sb = StringBuilder("Contexto em tempo real: você é o Guardião da sala \"$rname\" do IMVU. ")
        sb.append("O dono é $owner. Pessoas agora: ")
        sb.append(if (names.isEmpty()) "ninguém além de você" else names.take(40).joinToString(", "))
        sb.append(". Total: $count. ID da sala: $rid. Link da sala: https://www.imvu.com/next/chat/room-$rid/.")
        if (tipo.isNotEmpty()) sb.append(" Tipo: sala $tipo.")
        return sb.toString()
    }

    private fun radarContextForQuestion(text: String): String {
        val n = norm(text)
        val m = Regex("\\b(?:onde\\s+(?:esta|ta)|cade|quem\\s+(?:e|ta|esta)|localiza(?:r)?|procura(?:r)?|acha(?:r)?)\\s+(?:o |a |os |as |do |da )?@?([a-z0-9_.-]{2,32})\\b")
            .find(n) ?: return ""
        val nick = m.groupValues[1]
        if (nick in STOPWORDS) return ""
        val api = Tracker.api
        val p = try { api.resolve(nick) } catch (_: Exception) { null } ?: return ""
        val found = try { PublicWatch.locateNow(p.cid, p.username, withDirectories = false) } catch (_: Exception) { null }
        if (found == null) {
            return "Contexto do radar: ${p.username} não foi localizado em sala pública agora (pode estar offline ou em sala privada)."
        }
        recordHistory(p.username, found)
        return "Contexto do radar: ${p.username} está em ${describeRoom(found)}."
    }

    private fun directDateTime(text: String): String? {
        val n = norm(text)
        val asksDate = Regex("que dia e hoje|hoje e que dia|qual (e )?a data|data de hoje").containsMatchIn(n)
        val asksTime = Regex("que horas sao|que hora e").containsMatchIn(n)
        if (!asksDate && !asksTime) return null
        val locale = Locale("pt", "BR")
        val tz = TimeZone.getTimeZone("America/Sao_Paulo")
        val now = Date()
        val date = SimpleDateFormat("EEEE, d 'de' MMMM 'de' yyyy", locale).apply { timeZone = tz }.format(now)
        val time = SimpleDateFormat("HH:mm", locale).apply { timeZone = tz }.format(now)
        return when {
            asksDate && asksTime -> "Hoje é $date, agora são $time (horário de Brasília)."
            asksDate -> "Hoje é $date."
            else -> "Agora são $time (horário de Brasília)."
        }
    }

    private fun nextFallbackLine(): String {
        val line = FALLBACK_LINES[fallbackIdx % FALLBACK_LINES.size]
        fallbackIdx += 1
        return line
    }

    private fun sanitizeReply(value: String): String {
        var text = value.replace(Regex("[\\u0000-\\u001f]+"), " ")
            .replace(WS_RE, " ")
            .trim()
            .replace(Regex("\\*\\*([^*]+)\\*\\*"), "$1")
            .replace(Regex("__([^_]+)__"), "$1")
            .replace(Regex("`([^`]+)`"), "$1")
            .replace(Regex("^guardi[aã]o:\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^[\"“”']+|[\"“”']+$"), "")
            .trim()
        if (text.length > MAX_CHAT_TEXT) text = text.take(MAX_CHAT_TEXT - 1) + "…"
        return text
    }

    private fun getChatHistory(cid: String): List<Pair<String, String>> {
        val q = chatHistory[cid] ?: return emptyList()
        return q.toList()
    }

    private fun saveChatHistory(cid: String, userText: String, reply: String) {
        val q = chatHistory.getOrPut(cid) { ArrayDeque() }
        q.addLast("user" to userText.take(500))
        q.addLast("assistant" to reply.take(MAX_CHAT_TEXT))
        while (q.size > 10) q.removeFirst()
        if (chatHistory.size > 200) {
            val oldest = chatHistory.keys.firstOrNull()
            if (oldest != null && oldest != cid) chatHistory.remove(oldest)
        }
    }

    // ---------------- comandos do bot ----------------

    private fun handleCommand(rid: String, senderCid: String, text: String): String {
        val raw = text.trim()
        if (!raw.startsWith("!")) return ""
        val m = Regex("^!\\s*([^\\s]+)?(?:\\s+([\\s\\S]*))?$").find(raw)
        val rawName = (m?.groupValues?.get(1) ?: "").trimStart('!')
        val args = (m?.groupValues?.get(2) ?: "").trim()
        val key = norm(rawName)
        val cmd = when (key) {
            "vigiar", "monitorar" -> "vigiar"
            "localizar", "localiza", "loc" -> "localizar"
            "parar", "remover" -> "parar"
            "historico", "history" -> "historico"
            "" -> ""
            else -> key
        }
        val firstArg = args.split(NAME_SPLIT_RE).firstOrNull().orEmpty()
        val nick = firstArg.trimStart('@').trim().take(64)
        addEvent("command", "⌨️ $senderCid: $raw")
        if (cmd.isEmpty()) {
            return "📜 Comandos: !vigiar [nick] · !localizar [nick] · !parar [nick] · !historico [nick]"
        }
        if (cmd != "vigiar" && cmd != "localizar" && cmd != "parar" && cmd != "historico") {
            return "❓ Comando não reconhecido. Use !vigiar, !localizar, !parar ou !historico."
        }
        if (nick.length !in 2..32 || !NICK_RE.matches(nick)) {
            return "⚠️ Uso: !$cmd [nick]"
        }
        return try {
            when (cmd) {
                "vigiar" -> cmdVigiar(nick)
                "localizar" -> cmdLocalizar(nick)
                "parar" -> cmdParar(nick)
                else -> cmdHistorico(nick)
            }
        } catch (e: Exception) {
            Log.w(TAG, "[guardian] $cmd falhou: ${e.message}")
            "❌ Deu erro ao executar o comando. Tente novamente."
        }
    }

    private fun resolveProfile(nick: String): Person? = try { Tracker.api.resolve(nick) } catch (_: Exception) { null }

    private fun cmdVigiar(nick: String): String {
        val p = resolveProfile(nick) ?: return "❌ Nick \"$nick\" não encontrado no IMVU."
        val key = norm(p.username)
        val added: String? = synchronized(lock) {
            if (watched.containsKey(key)) return "👁️ ${p.username} já está sendo monitorado."
            if (watched.size >= MAX_WATCHED) return "⚠️ Já estou monitorando muitos alvos. Use !parar em algum e tente de novo."
            watched[key] = Watched(p.username, p.cid)
            savePrefsLocked()
            null
        }
        addEvent("command", "👁️ Alvo ${p.username} ativado")
        val found = try { PublicWatch.locateNow(p.cid, p.username, withDirectories = false) } catch (_: Exception) { null }
        if (found != null) {
            val rid = found.optString("roomId")
            recordHistory(p.username, found)
            synchronized(lock) {
                watched[key]?.let { it.lastRoomId = rid; it.lastRoomName = found.optString("name") }
                savePrefsLocked()
            }
            return "👁️ Alvo ${p.username} ativado! Vou monitorar 24h.\n📍 ${p.username} está em ${describeRoom(found)}"
        }
        return "👁️ Alvo ${p.username} ativado! Vou monitorar 24h."
    }

    private fun cmdLocalizar(nick: String): String {
        val p = resolveProfile(nick) ?: return "❌ Nick \"$nick\" não encontrado no IMVU."
        val found = try { PublicWatch.locateNow(p.cid, p.username, withDirectories = false) } catch (_: Exception) { null }
        if (found != null) {
            recordHistory(p.username, found)
            return "🔎 ${p.username} está em ${describeRoom(found)}."
        }
        val key = norm(p.username)
        synchronized(lock) {
            if (locateJobs.containsKey(key)) return "🔎 Já estou procurando ${p.username}. Aviso aqui quando encontrar."
            if (locateJobs.size >= MAX_LOCATE_JOBS) {
                return "⚠️ Já estou procurando muitas pessoas nesta sala. Use !parar em alguma e tente de novo."
            }
            val now = System.currentTimeMillis()
            locateJobs[key] = LocateJob(p.username, p.cid, now, now + LOCATE_JOB_MS, 0L)
        }
        addEvent("command", "🔎 Procurando ${p.username}...")
        // primeira busca pesada (diretorios) roda em segundo plano
        watchExec.execute {
            val job = synchronized(lock) { locateJobs[key] }
            if (job != null) try { searchLocateJob(job, heavy = true) } catch (_: Exception) {
            }
        }
        return "🔎 ${p.username} não está em sala pública agora. Vou continuar procurando em todas as salas e aviso aqui quando encontrar."
    }

    private fun cmdParar(nick: String): String {
        val key = norm(nick)
        var removedWatch = false
        var removedJob = false
        var display = nick
        synchronized(lock) {
            val w = watched.remove(key)
            if (w != null) {
                removedWatch = true
                display = w.nick
            }
            val j = locateJobs.remove(key)
            if (j != null) {
                removedJob = true
                if (!removedWatch) display = j.nick
            }
            if (removedWatch || removedJob) savePrefsLocked()
        }
        return when {
            removedWatch -> "🛑 Monitoramento de $display cancelado."
            removedJob -> "🛑 Busca de $display cancelada."
            else -> "❌ $nick não está sendo monitorado nesta sala."
        }
    }

    private fun cmdHistorico(nick: String): String {
        val p = resolveProfile(nick)
        val display = p?.username ?: nick
        val key = norm(display)
        val list = synchronized(lock) { histories[key]?.toList() ?: emptyList() }
        if (list.isEmpty()) {
            return "📜 Ainda não tenho histórico de $display. Use !vigiar $display para começar a registrar."
        }
        val lines = list.take(10).mapIndexed { idx, it ->
            val hasName = it.roomName.isNotBlank() && it.roomName != it.roomId &&
                !it.roomName.startsWith("Sala privada", true) && !Regex("^Sala \\d+-\\d+$").matches(it.roomName)
            val tipo = if (it.privacy.equals("private", true) || it.privacy == "PRIVADA") "Privada" else "Pública"
            val namePart = if (hasName) "\"${it.roomName.take(60)}\" " else ""
            "${idx + 1}. $namePart(ID: ${it.roomId}) — $tipo — ${relativeTime(it.seenAt)}"
        }
        val extra = if (list.size > 10) "\n... e mais ${list.size - 10} sala(s)." else ""
        return "📜 Histórico de $display:\n" + lines.joinToString("\n") + extra
    }

    private fun describeRoom(found: JSONObject): String {
        val rid = found.optString("roomId")
        val rawName = found.optString("name")
        val hasName = rawName.isNotBlank() && rawName != rid && !rawName.startsWith("Sala privada", true) &&
            !Regex("^Sala \\d+-\\d+$").matches(rawName)
        val priv = found.optString("privacy", "").lowercase()
        val tipo = if (priv == "private" || found.optBoolean("restricted")) "Privada" else "Pública"
        val names = ArrayList<String>()
        val people = found.optJSONArray("people")
        if (people != null) {
            for (i in 0 until people.length()) {
                val o = people.optJSONObject(i) ?: continue
                val n = o.optString("username").ifBlank { o.optString("display_name") }
                if (n.isNotBlank() && !names.contains(n)) names.add(n)
            }
        }
        val sb = StringBuilder()
        if (hasName) sb.append("\"").append(rawName.take(60)).append("\" ")
        sb.append("(ID: ").append(rid).append(") — ").append(tipo)
        if (names.isNotEmpty()) {
            sb.append(" — ").append(names.size).append(" pessoa(s): ")
                .append(names.take(20).joinToString(", "))
            if (names.size > 20) sb.append(" e mais")
        } else {
            sb.append(" — ninguém visível no roster")
        }
        sb.append(" — link: https://www.imvu.com/next/chat/room-").append(rid).append("/")
        return sb.toString()
    }

    private fun recordHistory(nick: String, found: JSONObject) {
        val rid = found.optString("roomId")
        if (rid.isEmpty()) return
        val name = found.optString("name").ifBlank { rid }
        val privacy = found.optString("privacy", "public")
        val key = norm(nick)
        synchronized(lock) {
            val list = histories.getOrPut(key) { ArrayList() }
            list.removeAll { it.roomId == rid }
            list.add(0, HistItem(rid, name, privacy, System.currentTimeMillis()))
            while (list.size > MAX_HISTORY_ITEMS) list.removeAt(list.size - 1)
            if (histories.size > 200) {
                val oldest = histories.keys.firstOrNull()
                if (oldest != null && oldest != key) histories.remove(oldest)
            }
            savePrefsLocked()
        }
    }

    private fun relativeTime(ts: Long): String {
        if (ts <= 0L) return "recente"
        val diff = System.currentTimeMillis() - ts
        return when {
            diff < 60_000L -> "agora"
            diff < 3_600_000L -> "há ${diff / 60_000L} min"
            diff < 86_400_000L -> "há ${diff / 3_600_000L} h"
            else -> "há ${diff / 86_400_000L} d"
        }
    }

    // ---------------- vigilancia e buscas em segundo plano (watchExec) ----------------

    private fun safeWatchTick() {
        try {
            watchTick()
        } catch (e: Exception) {
            Log.w(TAG, "[guardian] watch: ${e.message}")
        }
    }

    private fun watchTick() {
        val api = Tracker.api
        if (!api.loggedIn) return
        val isJoined = synchronized(lock) { armed && joinedRoomId.isNotEmpty() }
        val watchList: List<Watched>
        val jobs: List<LocateJob>
        synchronized(lock) {
            watchList = watched.values.map { Watched(it.nick, it.cid, it.lastRoomId, it.lastRoomName, it.lastQuickAt) }
            jobs = locateJobs.values.toList()
        }
        for (w in watchList) {
            if (!isJoined) break
            try {
                checkWatched(api, w)
            } catch (e: Exception) {
                Log.w(TAG, "[guardian] watch ${w.nick}: ${e.message}")
            }
        }
        for (job in jobs) {
            if (!isJoined) break
            try {
                searchLocateJob(job, heavy = false)
            } catch (_: Exception) {
            }
        }
    }

    private fun checkWatched(api: ImvuApi, w: Watched) {
        val now = System.currentTimeMillis()
        var rid = try { api.currentRoom(w.cid, fast = true) } catch (_: Exception) { "" }
        var found: JSONObject? = null
        if (rid.isNotEmpty()) {
            found = roomJsonFor(api, rid, w.cid, w.nick)
        } else if (now - w.lastQuickAt >= 45_000L) {
            synchronized(lock) { watched[norm(w.nick)]?.lastQuickAt = now }
            found = try { PublicWatch.locateNow(w.cid, w.nick, withDirectories = false) } catch (_: Exception) { null }
            rid = found?.optString("roomId").orEmpty()
        }
        if (found == null || rid.isEmpty()) return
        val key = norm(w.nick)
        var changed = false
        var previous = ""
        synchronized(lock) {
            val cur = watched[key] ?: return
            if (cur.lastRoomId != rid) {
                previous = cur.lastRoomId
                cur.lastRoomId = rid
                cur.lastRoomName = found.optString("name")
                savePrefsLocked()
                changed = true
            }
        }
        if (!changed) return
        recordHistory(w.nick, found)
        val prefix = if (previous.isEmpty()) "📍" else "🚨"
        val msg = "$prefix ${w.nick} está em ${describeRoom(found)}"
        addEvent("watch", "${w.nick}: ${found.optString("name").ifBlank { rid }}")
        enqueueChat(msg)
    }

    private fun roomJsonFor(api: ImvuApi, rid: String, cid: String, nick: String): JSONObject? {
        val meta = try { api.roomJson(rid, fast = true) } catch (_: Exception) { null } ?: return null
        val people = JSONArray()
        val roster = try { api.roster(rid, 2) } catch (_: Exception) { emptyList() }
        for (p in roster) {
            people.put(
                JSONObject().put("cid", p.cid).put("username", p.username).put("display_name", p.displayName)
            )
        }
        val name = meta.optString("name").ifBlank { rid }
        return JSONObject()
            .put("roomId", rid)
            .put("name", name)
            .put("privacy", meta.optString("privacy", if (meta.optBoolean("restricted")) "private" else "public"))
            .put("restricted", meta.optBoolean("restricted", false))
            .put("occupancy", if (roster.isNotEmpty()) roster.size else meta.optInt("occupancy", 0))
            .put("people", people)
            .put("cid", cid)
            .put("nick", nick)
            .put("ts", System.currentTimeMillis())
    }

    private fun searchLocateJob(job: LocateJob, heavy: Boolean) {
        val key = norm(job.nick)
        val now = System.currentTimeMillis()
        if (now > job.expiresAt) {
            var removed = false
            synchronized(lock) { removed = locateJobs.remove(key) != null }
            if (removed) {
                addEvent("command", "⏱️ Busca de ${job.nick} expirou")
                enqueueChat("⏱️ Parei de procurar ${job.nick} após 30 min. Use !localizar ${job.nick} para tentar de novo.")
            }
            return
        }
        var canHeavy = heavy
        synchronized(lock) {
            val cur = locateJobs[key] ?: return
            if (!heavy && now - cur.lastHeavyAt < HEAVY_LOCATE_EVERY_MS) canHeavy = false
            if (canHeavy) cur.lastHeavyAt = now
        }
        val found = try { PublicWatch.locateNow(job.cid, job.nick, withDirectories = canHeavy) } catch (_: Exception) { null }
        if (found == null) return
        val removed = synchronized(lock) { locateJobs.remove(key) != null }
        recordHistory(job.nick, found)
        val msg = if (removed) "🔎 Achei ${job.nick}! Está em ${describeRoom(found)}"
        else "🔎 ${job.nick} está em ${describeRoom(found)}"
        addEvent("locate", "🔎 ${job.nick} encontrado")
        enqueueChat(msg)
    }

    // ---------------- utilidades ----------------

    private fun welcomeJoke(name: String, gender: String): String {
        val g = genderKey(gender)
        val pool = WELCOME[g] ?: WELCOME['n']!!
        val line = pool[(Math.random() * pool.size).toInt().coerceIn(0, pool.size - 1)]
        return line.replace("{name}", name.take(40).ifBlank { "pessoa" })
    }

    private fun farewellJoke(name: String, gender: String): String {
        val g = genderKey(gender)
        val pool = FAREWELL[g] ?: FAREWELL['n']!!
        val line = pool[(Math.random() * pool.size).toInt().coerceIn(0, pool.size - 1)]
        return line.replace("{name}", name.take(40).ifBlank { "pessoa" })
    }

    private fun genderKey(gender: String): Char {
        return when (gender.trim().lowercase(Locale.ROOT)) {
            "m", "male", "man", "homem", "masculino", "boy", "garoto", "cara" -> 'm'
            "f", "female", "woman", "mulher", "feminino", "girl", "garota", "mina" -> 'f'
            else -> 'n'
        }
    }

    private fun isAddressed(text: String): Boolean {
        val n = norm(text)
        val names = listOf(BOT_NAME, "guardiao", BOT_NAME.replace(Regex("\\d+$"), ""))
        for (name in names) {
            val esc = Regex.escape(norm(name))
            if (Regex("(^|[^a-z0-9_])$esc([^a-z0-9_]|$)").containsMatchIn(n)) return true
        }
        return false
    }

    private fun norm(value: String): String {
        val s = Normalizer.normalize(value, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        return s.lowercase(Locale.ROOT).trim()
    }

    private val STOPWORDS = setOf(
        "aqui", "ai", "isso", "isto", "ele", "ela", "eles", "elas", "voce", "voces", "mim", "alguem",
        "todo", "mundo", "sala", "salas", "agora", "ta", "esta", "hoje", "agora", "gente", "pessoa"
    )
}
