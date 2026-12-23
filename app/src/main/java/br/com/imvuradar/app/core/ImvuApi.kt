package br.com.imvuradar.app.core

import br.com.imvuradar.app.Config
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class Person(
    val cid: String,
    val username: String,
    val displayName: String,
    val avatar: String,
    val render: String,
    val isVip: Boolean = false,
    val isAp: Boolean = false,
    val online: Boolean = false,
    val portrait: String = "",
    val gender: String = ""
)

/**
 * Nome de exibicao do IMVU as vezes vem vazio ou so com caracteres invisiveis
 * (espaco inseparavel, zero-width, preenchimento Braille U+2800, fillers
 * Hangul, marcas bidi/formatacao). Nesses casos usa o username.
 */
internal fun visibleName(raw: String?, fallback: String): String {
    val s = raw.orEmpty()
    val temAlgoVisivel = s.any { ch ->
        val tipo = Character.getType(ch)
        if (ch.isWhitespace() || tipo == Character.FORMAT.toInt() || tipo == Character.SPACE_SEPARATOR.toInt()) return@any false
        ch != '\u2800' && ch != '\u3164' && ch != '\uFFA0' && ch != '\u115F' && ch != '\u1160' &&
            ch.code !in 0xFE00..0xFE0F && ch.code !in 0xE0100..0xE01EF
    }
    return if (temAlgoVisivel) s.trim() else fallback
}

/** dados do chat de uma sala (fila IMQ das mensagens + mount + URLs resolvidas) */
data class ChatInfo(
    val imqQueue: String,
    val messagesMount: String,
    val realtimeId: String,
    val participantsQueue: String,
    val participantsUrl: String = "",
    val name: String = "",
    val owner: String = "",
    val privacy: String = ""
)

/** sala atual de um amigo, ja com o no da sala denormalizado na lista do IMVU */
data class RoomHint(
    val rid: String,
    val name: String,
    val privacy: String,
    val occupancy: Int
)

/** sala de uma lista/diretorio publico (nome, privacidade e ocupacao denormalizados) */
data class RoomEntry(
    val rid: String,
    val name: String,
    val privacy: String,
    val occupancy: Int,
    val capacity: Int,
    val owner: String,
    val image: String,
    val render: String
)

/**
 * Cliente da API do IMVU (api.imvu.com) - porta do motor validado em Python.
 * Login -> sauce + cid + session_id; listas oficiais; roster; entrar/sair de sala.
 */
class ImvuApi {

    // pool com folga: a varredura paralela de salas nao pode enfileirar atras do resto
    private val dispatcher = Dispatcher().apply {
        maxRequests = 96
        maxRequestsPerHost = 24
    }

    val http: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(dispatcher)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // varredura de salas: timeouts curtos p/ nao segurar a fila em rede lenta/IPv6
    private val fastHttp: OkHttpClient = http.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private val cookies = ConcurrentHashMap<String, String>()

    @Volatile var sauce: String = ""
    @Volatile var cid: String = ""
    @Volatile var sessionId: String = ""
    @Volatile var displayName: String = ""
    @Volatile var lastError: String = ""
    @Volatile var loggedIn: Boolean = false
    @Volatile var lastStatus: Int = 0
    @Volatile var lastChatStatus: Int = 0
    @Volatile var rateLimitedUntil: Long = 0L

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val _rosterCache = ConcurrentHashMap<String, Pair<Long, List<Person>>>()
    private val _userCache = ConcurrentHashMap<String, Pair<Long, String>>()
    private val _roomNames = ConcurrentHashMap<String, String>()
    @Volatile private var _friendsCache: Pair<Long, Set<String>>? = null

    fun cacheRoomName(rid: String, name: String) {
        if (rid.isNotEmpty() && name.isNotEmpty()) _roomNames[rid] = name
    }

    private fun cookieHeader(): String =
        cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

    private fun applyCookies(resp: okhttp3.Response) {
        val hs = resp.headers.values("Set-Cookie")
        for (h in hs) {
            val first = h.substringBefore(";")
            val idx = first.indexOf('=')
            if (idx > 0) cookies[first.substring(0, idx).trim()] = first.substring(idx + 1).trim()
        }
    }

    fun raw(
        path: String,
        method: String = "GET",
        body: String? = null,
        withSauce: Boolean = false,
        fast: Boolean = false
    ): Pair<Int, String>? {
        // respeita o Retry-After de um 429 recente: nao manda nada ate a janela passar
        if (System.currentTimeMillis() < rateLimitedUntil) {
            lastStatus = 429
            return 429 to ""
        }
        return try {
            val b = Request.Builder().url(if (path.startsWith("http")) path else Config.API + path)
            b.header("User-Agent", Config.UA)
            b.header("Accept", "application/json")
            if (cookies.isNotEmpty()) b.header("Cookie", cookieHeader())
            // igual ao client do site: logado, manda o sauce em todas as requisicoes
            if (sauce.isNotEmpty() && (withSauce || loggedIn)) {
                b.header("x-imvu-sauce", sauce)
                b.header("x-imvu-application", "next_desktop/1")
            }
            when (method) {
                "POST" -> b.post((body ?: "{}").toRequestBody(jsonType))
                "DELETE" -> b.delete()
                "PUT" -> b.put((body ?: "{}").toRequestBody(jsonType))
                else -> b.get()
            }
            (if (fast) fastHttp else http).newCall(b.build()).execute().use { resp ->
                applyCookies(resp)
                lastStatus = resp.code
                val text = resp.body?.string() ?: ""
                if (resp.code == 429) {
                    val ra = resp.header("Retry-After")?.trim()?.toLongOrNull() ?: 0L
                    if (ra > 0) rateLimitedUntil = maxOf(rateLimitedUntil, System.currentTimeMillis() + ra * 1000L)
                    android.util.Log.w(
                        "IMVURadar",
                        "429 em $path | retry-after=${resp.header("Retry-After")} | ${text.take(140).replace(Regex("\\s+"), " ")}"
                    )
                }
                resp.code to text
            }
        } catch (e: Exception) {
            lastStatus = 0
            lastError = e.message ?: "erro de rede"
            null
        }
    }

    fun getJson(path: String, fast: Boolean = false): JSONObject? {
        val r = raw(path, fast = fast) ?: return null
        if (r.first !in 200..299) return null
        return try { JSONObject(r.second) } catch (e: Exception) { null }
    }

    private fun firstNode(env: JSONObject): JSONObject? {
        val den = env.optJSONObject("denormalized") ?: return null
        val keys = den.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val node = den.optJSONObject(k) ?: continue
            if (node.has("data")) return node
        }
        return null
    }

    // ---------------- login ----------------
    fun login(user: String, pass: String): Boolean {
        lastError = ""
        val waitMs = rateLimitedUntil - System.currentTimeMillis()
        if (waitMs > 0) {
            lastError = "login em espera (rate limit ${(waitMs / 1000).coerceAtLeast(1)}s)"
            android.util.Log.w("IMVURadar", "login: aguardando rate limit (${waitMs / 1000}s)")
            return false
        }
        android.util.Log.i("IMVURadar", "login: tentando (user=${user.take(2)}***)")
        val payload = JSONObject()
            .put("gdpr_cookie_acceptance", true)
            .put("username", user)
            .put("password", pass)
            .put("remember_device", true)
        val res = raw("/login", "POST", payload.toString())
        if (res == null) {
            android.util.Log.e("IMVURadar", "login: excecao de rede: $lastError")
            lastError = "falha de rede: " + (lastError ?: "?")
            return false
        }
        val (code, text) = res
        android.util.Log.i("IMVURadar", "login: HTTP $code (${text.length} bytes)")
        if (code !in 200..299) {
            lastError = "login recusado (HTTP $code)"
            return false
        }
        val env = try { JSONObject(text) } catch (e: Exception) { null }
        if (env == null || env.optString("status") != "success") {
            lastError = "login negado"
            android.util.Log.e("IMVURadar", "login: resposta nao-success")
            return false
        }
        val data = firstNode(env)?.optJSONObject("data")
        if (data == null) {
            lastError = "resposta sem sauce"
            android.util.Log.e("IMVURadar", "login: sem no de dados")
            return false
        }
        sauce = data.optString("sauce")
        val me = getJson("/login/me")
        if (me == null) {
            lastError = "sessao (/login/me) falhou"
            android.util.Log.e("IMVURadar", "login: /login/me nulo")
            return false
        }
        val mnode = firstNode(me)
        cid = mnode?.optJSONObject("relations")?.optString("quick_chat_profile").orEmpty()
        sessionId = mnode?.optJSONObject("data")?.optString("session_id").orEmpty()
        if (cid.isEmpty() || sessionId.isEmpty()) {
            lastError = "sessao invalida (cid/session)"
            android.util.Log.e("IMVURadar", "login: cid/session vazio")
            return false
        }
        loggedIn = true
        android.util.Log.i("IMVURadar", "login OK (cid $cid, sauce ${sauce.length} chars)")
        return true
    }

    /** GET autenticado devolvendo bytes (renders do IMVU exigem sessao) */
    fun authGetBytes(url: String): ByteArray? {
        return try {
            val b = Request.Builder().url(url)
            b.header("User-Agent", Config.UA)
            b.header("Origin", "https://www.imvu.com")
            b.header("Referer", "https://www.imvu.com/")
            if (cookies.isNotEmpty()) b.header("Cookie", cookieHeader())
            http.newCall(b.build()).execute().use { resp -> resp.body?.bytes() }
        } catch (e: Exception) {
            null
        }
    }

    // ---------------- usuarios ----------------
    /**
     * A busca do IMVU e fuzzy ("irOni" pode devolver "Guest_Ironi" antes do alvo).
     * Prioriza o username exato (ignorando caixa) e usa o primeiro como fallback,
     * igual ao resolve do backend do site.
     */
    fun resolve(nick: String): Person? {
        val env = getJson("/user?username=" + java.net.URLEncoder.encode(nick, "UTF-8")) ?: return null
        val den = env.optJSONObject("denormalized") ?: return null
        val wanted = nick.trim().lowercase()
        var fallback: Person? = null
        val keys = den.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!k.contains("/user/user-")) continue
            val d = den.optJSONObject(k)?.optJSONObject("data") ?: continue
            val uname = d.optString("username", nick).ifBlank { nick }
            val p = Person(
                cid = k.substringAfterLast("user-"),
                username = uname,
                displayName = visibleName(d.optString("display_name", ""), uname),
                avatar = d.optString("thumbnail_url", d.optString("avatar_image", "")),
                render = d.optString("avatar_image", ""),
                isVip = d.optBoolean("is_vip"),
                isAp = d.optBoolean("is_ap"),
                online = d.optBoolean("online"),
                portrait = d.optString("avatar_portrait_image", ""),
                gender = d.optString("gender", "")
            )
            if (p.username.lowercase() == wanted) return p
            if (fallback == null) fallback = p
        }
        return fallback
    }

    /**
     * Sala atual do cid pela relation `current_room` do no /user/user-<cid>.
     * Uma unica requisicao: e o caminho instantaneo do site para sala publica.
     */
    fun currentRoom(cid: String, fast: Boolean = false): String {
        if (cid.isBlank()) return ""
        val env = getJson("/user/user-$cid", fast) ?: return ""
        val den = env.optJSONObject("denormalized") ?: return ""
        val keys = den.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!k.endsWith("/user/user-$cid") && !k.endsWith("user-$cid")) continue
            val rel = den.optJSONObject(k)?.optJSONObject("relations") ?: continue
            val url = rel.optString("current_room", "")
            if (url.isEmpty()) continue
            val m = Regex("room-(\\d+-\\d+)", RegexOption.IGNORE_CASE).find(url)
                ?: Regex("(\\d+-\\d+)\\s*$").find(url.trim())
            if (m != null) return m.groupValues[1]
        }
        return ""
    }

    /** cids dos amigos de um usuario qualquer (Tier 3 do site: sala atual dos amigos) */
    fun friendCidsOf(cid: String, limit: Int = 40, fast: Boolean = false): List<String> {
        if (cid.isBlank()) return emptyList()
        val env = getJson("/user/user-$cid/friends?limit=$limit", fast) ?: return emptyList()
        val den = env.optJSONObject("denormalized") ?: return emptyList()
        val out = LinkedHashSet<String>()
        val keys = den.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val rel = den.optJSONObject(k)?.optJSONObject("relations") ?: continue
            if (!rel.has("viewer_friend") && !rel.has("friend")) continue
            val id = k.substringAfterLast("user-").trim()
            if (id.isNotEmpty() && id.all { it.isDigit() } && id != cid) out.add(id)
        }
        return out.toList()
    }

    fun online(cid: String): Boolean {
        val env = getJson("/presence/presence-$cid") ?: return false
        val n = firstNode(env) ?: return false
        return n.optJSONObject("data")?.optBoolean("online") ?: false
    }

    /** perfil de um cid (nome, display, genero, avatar) */
    fun resolveCid(cid: String, fast: Boolean = false): Person? {
        if (cid.isBlank()) return null
        val env = getJson("/user/user-$cid", fast) ?: return null
        val den = env.optJSONObject("denormalized") ?: return null
        val keys = den.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!k.endsWith("/user/user-$cid") && !k.endsWith("user-$cid")) continue
            val d = den.optJSONObject(k)?.optJSONObject("data") ?: continue
            val uname = d.optString("username", cid).ifBlank { cid }
            return Person(
                cid = cid,
                username = uname,
                displayName = visibleName(d.optString("display_name", ""), uname),
                avatar = d.optString("thumbnail_url", d.optString("avatar_image", "")),
                render = d.optString("avatar_image", ""),
                isVip = d.optBoolean("is_vip"),
                isAp = d.optBoolean("is_ap"),
                online = d.optBoolean("online"),
                portrait = d.optString("avatar_portrait_image", ""),
                gender = d.optString("gender", "")
            )
        }
        return null
    }

    /**
     * URL da wishlist de um usuario (relations.wishlist do no /user/user-<cid>).
     * Fallback: /user/user-<cid>/wishlist.
     */
    fun userWishlistUrl(cid: String, fast: Boolean = false): String {
        val fallback = "${Config.API}/user/user-$cid/wishlist"
        if (cid.isBlank()) return fallback
        val env = getJson("/user/user-$cid", fast) ?: return fallback
        val den = env.optJSONObject("denormalized") ?: return fallback
        val keys = den.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!k.endsWith("/user/user-$cid") && !k.endsWith("user-$cid")) continue
            val rel = den.optJSONObject(k)?.optJSONObject("relations") ?: continue
            val url = rel.optString("wishlist", "")
            if (url.isNotBlank()) return url
        }
        return fallback
    }

    /** cid -> username, com cache. Usado pelo roster do IMQ. */
    fun usernameOf(cid: String): String {
        val now = System.currentTimeMillis()
        _userCache[cid]?.let { if (now - it.first < 900_000) return it.second }
        val env = getJson("/user/user-$cid")
        val name = env?.let {
            firstNode(it)?.optJSONObject("data")?.optString("username")
        }?.takeIf { !it.isNullOrBlank() } ?: cid
        _userCache[cid] = now to name
        return name
    }

    // ---------------- salas ----------------
    fun roomListRooms(listId: String, fast: Boolean = false): List<String> {
        val env = getJson("/room_list/room_list-$cid-$listId/rooms", fast) ?: return emptyList()
        val den = env.optJSONObject("denormalized") ?: return emptyList()
        val out = mutableListOf<String>()
        val keys = den.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!k.endsWith("/rooms")) continue
            val items = den.optJSONObject(k)?.optJSONObject("data")?.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) {
                val itemUrl = items.getString(i)
                val rid = itemUrl.substringAfterLast('/').removePrefix("room-")
                out.add(rid)
                // aproveita o nome que vem denormalizado na lista (quando vier)
                val d = den.optJSONObject(itemUrl)?.optJSONObject("data")
                val name = d?.optString("name") ?: ""
                if (name.isNotEmpty()) _roomNames[rid] = name
            }
        }
        return out
    }

    // ---------------- diretorio publico (modelo do backend do site) ----------------

    private fun normUrl(u: String): String = if (u.startsWith("//")) "https:$u" else u

    private fun roomIdOf(url: String): String? {
        val m = Regex("room-(\\d+-\\d+)").find(url) ?: Regex("(\\d+-\\d+)\\s*$").find(url.trim())
        return m?.groupValues?.get(1)
    }

    /** no com data.items: em lista normal termina em /rooms; em pagina com query a chave e o id do envelope */
    private fun itemsOf(env: JSONObject): JSONArray {
        val den = env.optJSONObject("denormalized") ?: return JSONArray()
        val id = env.optString("id", "")
        if (id.isNotEmpty()) {
            val arr = den.optJSONObject(id)?.optJSONObject("data")?.optJSONArray("items")
            if (arr != null) return arr
        }
        val keys = den.keys()
        while (keys.hasNext()) {
            val arr = den.optJSONObject(keys.next())?.optJSONObject("data")?.optJSONArray("items")
            if (arr != null) return arr
        }
        return JSONArray()
    }

    private fun entryFromData(rid: String, d: JSONObject): RoomEntry {
        val name = d.optString("name", "")
        if (name.isNotEmpty()) _roomNames[rid] = name
        val image = normUrl(d.optString("image_url", ""))
        val render = normUrl(d.optString("themed_image_url", "").ifBlank { d.optString("image_url", "") })
        return RoomEntry(
            rid = rid,
            name = name,
            privacy = d.optString("privacy", ""),
            occupancy = d.optInt("occupancy", 0),
            capacity = d.optInt("capacity", 0),
            owner = d.optString("owner_avatarname", ""),
            image = image,
            render = render
        )
    }

    /** converte um envelope de room_list (normal ou paginado) em entradas de sala */
    fun roomEntriesFromEnvelope(env: JSONObject): List<RoomEntry> {
        val den = env.optJSONObject("denormalized") ?: return emptyList()
        val out = ArrayList<RoomEntry>()
        val seen = HashSet<String>()
        val items = itemsOf(env)
        for (i in 0 until items.length()) {
            val item = items.optString(i, "")
            if (item.isEmpty()) continue
            val itemNode = den.optJSONObject(item)
            val ref = itemNode?.optJSONObject("relations")?.optString("ref", "")?.ifBlank { item } ?: item
            val rid = roomIdOf(ref) ?: continue
            if (!seen.add(rid)) continue
            val d = den.optJSONObject(ref)?.optJSONObject("data") ?: itemNode?.optJSONObject("data") ?: JSONObject()
            out.add(entryFromData(rid, d))
        }
        if (out.isEmpty()) {
            // fallback: alguns envelopes trazem os nos /room/room-<rid> direto
            val keys = den.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (!k.contains("/room/room-")) continue
                val rid = roomIdOf(k) ?: continue
                val d = den.optJSONObject(k)?.optJSONObject("data") ?: continue
                if (d.optString("name", "").isEmpty()) continue
                if (!seen.add(rid)) continue
                out.add(entryFromData(rid, d))
            }
        }
        return out
    }

    /** entradas (com metadados) de uma lista oficial: recent/explore/feature/friends */
    fun roomListEntries(listId: String, fast: Boolean = false): List<RoomEntry> {
        val env = getJson("/room_list/room_list-$cid-$listId/rooms", fast) ?: return emptyList()
        return roomEntriesFromEnvelope(env)
    }

    /** uma pagina do diretorio de salas de chat (explore/rooms paginado) */
    fun exploreRoomsPage(startIndex: Int, limit: Int = 100, fast: Boolean = true): List<RoomEntry>? {
        val path = "/room_list/room_list-$cid-explore/rooms?room_type=chat&start_index=$startIndex&limit=$limit"
        val env = getJson(path, fast) ?: return null
        return roomEntriesFromEnvelope(env)
    }

    /** callback disparado a cada roster lido (o Tracker usa pra alimentar o indice) */
    var onRoster: ((String, List<String>) -> Unit)? = null

    fun roster(rid: String, ttl: Int = 0, fast: Boolean = false): List<Person> {
        val c = if (ttl > 0) _rosterCache.get(rid) else null
        if (c != null && (System.currentTimeMillis() - c.first) < 12_000) {
            onRoster?.invoke(rid, c.second.map { it.cid })
            return c.second
        }
        val people = mutableListOf<Person>()
        val j = getJson("/chat/chat-$rid/participants", fast)
        if (j != null) {
            val den = j.optJSONObject("denormalized")
            if (den != null) {
                val keys = den.keys()
                var items = JSONArray()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k.endsWith("/participants")) {
                        items = den.optJSONObject(k)?.optJSONObject("data")?.optJSONArray("items") ?: JSONArray()
                    }
                }
                for (i in 0 until items.length()) {
                    val itemUrl = items.getString(i)
                    val node = den.optJSONObject(itemUrl) ?: continue
                    val ref = node.optJSONObject("relations")?.optString("ref").orEmpty()
                    val d = den.optJSONObject(ref)?.optJSONObject("data") ?: continue
                    val uname = d.optString("username", "?").ifBlank { "?" }
                    people.add(
                        Person(
                            cid = ref.substringAfterLast("user-"),
                            username = uname,
                            displayName = visibleName(d.optString("display_name", ""), uname),
                            avatar = d.optString("thumbnail_url", d.optString("avatar_image", "")),
                            render = d.optString("avatar_image", ""),
                            isVip = d.optBoolean("is_vip"),
                            isAp = d.optBoolean("is_ap"),
                            online = d.optBoolean("online"),
                            portrait = d.optString("avatar_portrait_image", ""),
                            gender = d.optString("gender", "")
                        )
                    )
                }
            }
        }
        _rosterCache[rid] = (System.currentTimeMillis() to people)
        onRoster?.invoke(rid, people.map { it.cid })
        return people
    }

    fun roomMeta(rid: String, fast: Boolean = false): JSONObject? {
        if (System.currentTimeMillis() < rateLimitedUntil) return null
        val r = raw("/room/room-$rid", fast = fast)
        if (r == null) return null
        if (r.first == 429) return null
        if (r.first !in 200..299) {
            // 403 ROOM_NODE-047 = conteudo restrito (sala VIP / pessoal): so a conta dono enxerga
            var err = ""
            var msg = ""
            try {
                val j = JSONObject(r.second)
                err = j.optString("error")
                msg = j.optString("message")
            } catch (_: Exception) { }
            return JSONObject()
                .put("roomId", rid)
                .put("restricted", true)
                .put("error", err)
                .put("message", msg)
                .put("name", "")
        }
        val env = try { JSONObject(r.second) } catch (e: Exception) { return null }
        val den = env.optJSONObject("denormalized") ?: return null
        val keys = den.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val d = den.optJSONObject(k)?.optJSONObject("data") ?: continue
            if (d.has("name")) return d
        }
        return null
    }

    fun roomJson(rid: String, fast: Boolean = false): JSONObject {
        val m = roomMeta(rid, fast) ?: return JSONObject()
        val out = JSONObject()
        out.put("roomId", rid)
        out.put("restricted", m.optBoolean("restricted", false))
        out.put("error", m.optString("error", ""))
        out.put("message", m.optString("message", ""))
        out.put("name", m.optString("name", rid))
        out.put("privacy", m.optString("privacy", "?"))
        out.put("occupancy", m.optInt("occupancy", 0))
        out.put("capacity", m.optInt("capacity", 0))
        out.put("owner", m.optString("owner_avatarname", ""))
        var render = m.optString("rendered_image", "")
        if (render.startsWith("//")) render = "https:" + render
        out.put("render", render)
        var cover = m.optString("image_url", "")
        if (cover.startsWith("//")) cover = "https:" + cover
        out.put("cover", cover)
        return out
    }

    /** nome + privacidade. Sala privada de terceiro vem 403 -> apelido ou fallback. */
    fun roomLabel(rid: String): Pair<String, String> {
        val m = roomJson(rid)
        val n = rid.substringAfterLast('-', "0")
        val cached = _roomNames[rid] ?: ""
        if (m.optString("roomId").isEmpty()) {
            // sem metadados (rede/rate limit): nao inventa "privada"
            return Pair(cached.ifBlank { rid }, "PUBLICA")
        }
        if (m.optBoolean("restricted")) {
            val name = cached.ifBlank {
                if (n == "1") "My Room" else "Sala privada $n"
            }
            return Pair(name, "PRIVADA")
        }
        val name = m.optString("name", "").ifBlank { cached.ifBlank { rid } }
        val privacy = if (m.optString("privacy") == "private") "PRIVADA" else "PUBLICA"
        return Pair(name, privacy)
    }

    fun enterRoom(rid: String): Int {
        val body = JSONObject().put("id", "${Config.API}/user/user-$cid").toString()
        val r = raw("/chat/chat-$rid/participants", "POST", body, withSauce = true) ?: return 0
        return r.first
    }

    private fun errorText(body: String): String {
        return try {
            val j = JSONObject(body)
            j.optString("message", "").ifBlank { j.optString("error", "") }
        } catch (_: Exception) {
            body.take(120).replace(Regex("\\s+"), " ").trim()
        }
    }

    /**
     * Le um recurso de chat (relacao `chat` da sala ou /chat/chat-<rid>) e monta o
     * ChatInfo: fila IMQ das mensagens, mount, id do payload, URL/queue de participantes
     * e dados da sala (nome/dono/privacidade) quando presentes.
     */
    private fun fetchChatInfo(url: String, rid: String, fallback: ChatInfo? = null): ChatInfo? {
        val r = raw(url, withSauce = true) ?: return null
        lastChatStatus = r.first
        if (r.first !in 200..299) return null
        val env = try { JSONObject(r.second) } catch (_: Exception) { return null }
        val den = env.optJSONObject("denormalized") ?: return null
        var chatNode: JSONObject? = null
        var participantsQueue = ""
        var participantsUrl = ""
        val keys = den.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val node = den.optJSONObject(k) ?: continue
            val d = node.optJSONObject("data") ?: continue
            if (d.optString("imq_queue", "").isNotEmpty() && chatNode == null) chatNode = node
            val upd = node.optJSONObject("updates")
            if (k.endsWith("/participants") && upd != null && upd.optString("mount", "") == "edge:participants") {
                participantsQueue = upd.optString("queue", "")
            }
            if (d.has("items") && node.optJSONObject("relations")?.optString("ref", "") == null && k.endsWith("/participants")) {
                if (participantsUrl.isEmpty()) participantsUrl = k
            }
        }
        val node = chatNode ?: return null
        val d = node.optJSONObject("data") ?: return null
        val queue = d.optString("imq_queue", "")
        if (queue.isEmpty()) return null
        val rel = node.optJSONObject("relations") ?: JSONObject()
        val relParticipants = rel.optString("participants", "").ifBlank { participantsUrl }
            .ifBlank { "${Config.API}/chat/chat-$rid/participants" }
        return ChatInfo(
            imqQueue = queue,
            messagesMount = d.optString("imq_messages_mount", "").ifBlank { "messages" },
            realtimeId = queue.substringAfterLast('/'),
            participantsQueue = participantsQueue.ifBlank { "inv:/chat/chat-$rid" },
            participantsUrl = relParticipants,
            name = fallback?.name ?: "",
            owner = fallback?.owner ?: "",
            privacy = fallback?.privacy ?: ""
        )
    }

    /**
     * Resolve o chat da sala como o @imvu/client: GET /room/room-<rid> -> relations.chat
     * -> GET do chat. Se a sala nao expuser a relation, tenta /chat/chat-<rid> direto.
     * Devolve (ChatInfo?, motivo do erro quando null).
     */
    fun resolveChat(rid: String): Pair<ChatInfo?, String> {
        var roomName = ""
        var roomOwner = ""
        var roomPrivacy = ""
        var chatUrl = ""
        var roomHttp = 0
        var roomErr = ""
        val rr = raw("/room/room-$rid", withSauce = true)
        if (rr == null) return Pair(null, "falha de rede ao ler a sala")
        roomHttp = rr.first
        if (rr.first in 200..299) {
            try {
                val env = JSONObject(rr.second)
                val den = env.optJSONObject("denormalized")
                if (den != null) {
                    val keys = den.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val node = den.optJSONObject(k) ?: continue
                        val d = node.optJSONObject("data") ?: continue
                        val rel = node.optJSONObject("relations")
                        if (rel != null && rel.optString("chat", "").isNotEmpty()) {
                            chatUrl = rel.optString("chat", "")
                            roomName = d.optString("name", "")
                            roomOwner = d.optString("owner_avatarname", "")
                            roomPrivacy = d.optString("privacy", "")
                            if (d.optBoolean("supports_audience", false)) {
                                return Pair(null, "Essa sala é do tipo live (audiência) e não tem chat clássico para o bot entrar.")
                            }
                            break
                        }
                    }
                }
            } catch (_: Exception) {
            }
        } else {
            roomErr = errorText(rr.second)
        }
        val placeholder = ChatInfo("", "", "", "", name = roomName, owner = roomOwner, privacy = roomPrivacy)
        if (chatUrl.isNotEmpty()) {
            val byRel = fetchChatInfo(chatUrl, rid, placeholder)
            if (byRel != null) return Pair(byRel, "")
        }
        val direct = fetchChatInfo("${Config.API}/chat/chat-$rid", rid, placeholder)
        if (direct != null) return Pair(direct, "")
        if (roomHttp !in 200..299) {
            val detail = if (roomErr.isNotBlank()) ": $roomErr" else ""
            return Pair(null, "Sala não encontrada ou sem acesso (HTTP $roomHttp)$detail")
        }
        val cs = lastChatStatus
        if (cs != 0 && cs !in 200..299) {
            return if (cs == 429) Pair(null, "O IMVU limitou as requisições (HTTP 429); aguarde um pouco e tente de novo.")
            else Pair(null, "Não consegui ler o chat da sala (HTTP $cs).")
        }
        return Pair(null, "A sala $rid não tem chat clássico acessível para o bot (pode ser sala restrita ou ao vivo).")
    }

    /** compatibilidade: so o ChatInfo, sem o motivo do erro */
    fun chatInfo(rid: String, fast: Boolean = false): ChatInfo? = resolveChat(rid).first

    /** entra no chat pela URL de participantes do recurso chat; devolve (http, participantUrl, erro) */
    fun enterChatUrl(participantsUrl: String): Triple<Int, String, String> {
        if (participantsUrl.isBlank()) return Triple(0, "", "URL de participantes vazia")
        val body = JSONObject().put("id", "${Config.API}/user/user-$cid").toString()
        val r = raw(participantsUrl, "POST", body, withSauce = true) ?: return Triple(0, "", "falha de rede")
        var pid = ""
        var msg = ""
        try {
            val j = JSONObject(r.second)
            pid = j.optString("id", "")
            msg = j.optString("message", j.optString("error", ""))
        } catch (_: Exception) {
        }
        return Triple(r.first, pid, msg)
    }

    /** entra no chat como a conta logada; devolve (http, participantUrl, mensagem de erro) */
    fun enterChat(rid: String): Triple<Int, String, String> =
        enterChatUrl("${Config.API}/chat/chat-$rid/participants")

    /** renova a presenca no chat (POST {} no participantUrl) */
    fun participantKeepAlive(url: String): Int {
        if (url.isBlank()) return 0
        return raw(url, "POST", "{}", withSauce = true)?.first ?: 0
    }

    /** sai do chat (DELETE no participantUrl) */
    fun participantLeave(url: String): Int {
        if (url.isBlank()) return 0
        return raw(url, "DELETE", null, withSauce = true)?.first ?: 0
    }

    fun leaveRoom(rid: String): Int {
        val r = raw("/chat/chat-$rid/participants/user-$cid", "DELETE", null, withSauce = true) ?: return 0
        return r.first
    }

    fun peopleInLists(listIds: List<String>, limit: Int = 300): List<Person> {
        val seen = LinkedHashMap<String, Person>()
        for (lid in listIds) {
            for (rid in roomListRooms(lid)) {
                for (p in roster(rid)) seen.putIfAbsent(p.cid, p)
                if (seen.size >= limit) return seen.values.toList()
            }
        }
        return seen.values.toList()
    }

    /** acha em qual sala o cid esta, varrendo as listas oficiais do IMVU */
    fun findRoomFor(targetCid: String, listIds: List<String> = listOf("friends", "explore", "recent", "feature")): Pair<String, List<Person>>? {
        for (lid in listIds) {
            for (rid in roomListRooms(lid)) {
                val people = roster(rid)
                if (people.any { it.cid == targetCid }) return Pair(rid, people)
            }
        }
        return null
    }

    /** procura o cid nas salas PROPRIAS dele (ele nao e amigo da conta, logo nao aparece nas listas) */
    fun findInOwnRooms(targetCid: String, maxn: Int = 120): Pair<String, List<Person>>? {
        for (n in 1..maxn) {
            val rid = "${targetCid}-$n"
            val meta = roomMeta(rid) ?: continue
            val people = roster(rid)
            if (people.any { it.cid == targetCid }) return Pair(rid, people)
        }
        return null
    }

    /**
     * MINHAS SALAS: so funciona com a PROPRIA conta (as relations default_room /
     * recent_rooms de outra pessoa sao 403). Mostra quem esta na sua sala pessoal.
     */
    fun myRooms(): List<Pair<String, List<Person>>> {
        val j = getJson("/user/user-$cid") ?: return emptyList()
        val rel = HashMap<String, String>()
        val den = j.optJSONObject("denormalized")
        if (den != null) {
            val nk = den.keys()
            while (nk.hasNext()) {
                val v = den.optJSONObject(nk.next()) ?: continue
                val r = v.optJSONObject("relations") ?: continue
                val rk = r.keys()
                while (rk.hasNext()) {
                    val k = rk.next()
                    rel[k] = r.optString(k)
                }
            }
        }
        val ids = LinkedHashSet<String>()
        for (k in listOf("default_room", "photo_booth_room")) {
            val u = rel[k]
            if (u != null && u.contains("/room/room-")) ids.add(u.substringAfterLast("/room/room-"))
        }
        val recent = rel["recent_rooms"]
        if (recent != null) {
            val rr = getJson(recent.replace(Config.API, ""))
            val d2 = rr?.optJSONObject("denormalized")
            if (d2 != null) {
                val nk2 = d2.keys()
                while (nk2.hasNext()) {
                    val v = d2.optJSONObject(nk2.next()) ?: continue
                    val items = v.optJSONObject("data")?.optJSONArray("items") ?: continue
                    for (i in 0 until items.length()) {
                        val rid = items.getString(i).substringAfterLast("/room/room-")
                        if (rid.isNotEmpty()) ids.add(rid)
                    }
                }
            }
        }
        val out = mutableListOf<Pair<String, List<Person>>>()
        for (rid in ids.take(12)) {
            val people = roster(rid)
            if (people.isNotEmpty()) out.add(Pair(rid, people))
        }
        return out
    }

    /**acha em quais salas o cid esta - TODAS (a pessoa pode estar em varias ao mesmo tempo) */
    /**
     * Varre <cid>-1..<cid>-maxn e devolve as salas OCUPADAS do dono.
     * O no da sala e publico (nao precisa de login) e o ROSTER de uma sala
     * privada tambem e legivel com sessao - por isso da pra caçar em sala privada.
     */
    fun roomsOfOwner(
        cid: String,
        maxn: Int = 400,
        onlyOccupied: Boolean = true,
        onProgress: ((String) -> Unit)? = null
    ): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        for (n in 1..maxn) {
            val rid = "$cid-$n"
            val meta = roomMeta(rid) ?: continue
            val occ = meta.optInt("occupancy", 0)
            if (onlyOccupied && occ <= 0) continue
            meta.put("roomId", rid)
            out.add(meta)
            onProgress?.invoke("sala $rid: ${meta.optString("name")} ($occ)")
        }
        return out
    }

    /** procura o alvo em TODAS as salas (privadas inclusive) de um dono */
    fun findInOwnerRooms(
        targetCid: String,
        ownerCid: String,
        maxn: Int = 400,
        onProgress: ((String) -> Unit)? = null
    ): List<Triple<String, JSONObject, List<Person>>> {
        val hits = mutableListOf<Triple<String, JSONObject, List<Person>>>()
        for (m in roomsOfOwner(ownerCid, maxn, true, onProgress)) {
            val rid = m.optString("roomId")
            val people = roster(rid)
            if (people.any { it.cid == targetCid }) {
                hits.add(Triple(rid, m, people))
                onProgress?.invoke("ACHEI $targetCid em $rid")
            }
        }
        return hits
    }

    fun findAllRoomsFor(
        targetCid: String,
        listIds: List<String> = listOf("friends", "explore", "recent", "feature"),
        onHit: ((String, List<Person>) -> Unit)? = null,
        deadlineMs: Long = 0,
        onRoom: ((String) -> Unit)? = null,
        stopOnFirst: Boolean = false
    ): List<Pair<String, List<Person>>> {
        val out = mutableListOf<Pair<String, List<Person>>>()
        val seen = mutableSetOf<String>()
        for (lid in listIds) {
            for (rid in roomListRooms(lid)) {
                if (deadlineMs > 0 && System.currentTimeMillis() > deadlineMs) return out
                if (!seen.add(rid)) continue
                // assina a sala mesmo sem roster legivel: o IMQ pode provar
                // a presenca do alvo (sala privada/VIP) pelo edge:participants
                onRoom?.invoke(rid)
                val people = roster(rid)
                if (people.any { it.cid == targetCid }) {
                    out.add(Pair(rid, people))
                    onHit?.invoke(rid, people)
                    if (stopOnFirst) return out
                }
            }
        }
        return out
    }

    /** TODAS as salas proprias onde o cid esta */
    fun findAllInOwnRooms(targetCid: String, maxn: Int = 120): List<Pair<String, List<Person>>> {
        val out = mutableListOf<Pair<String, List<Person>>>()
        if (targetCid.isBlank()) return out
        for (n in 1..maxn) {
            // respeita o rate limit: para na hora se o IMVU bloquear (429)
            if (lastStatus == 429 || System.currentTimeMillis() < rateLimitedUntil) break
            val rid = "${targetCid}-$n"
            val meta = roomMeta(rid) ?: continue
            if (lastStatus == 429 || System.currentTimeMillis() < rateLimitedUntil) break
            val people = roster(rid)
            if (lastStatus == 429 || System.currentTimeMillis() < rateLimitedUntil) break
            if (people.any { it.cid == targetCid }) out.add(Pair(rid, people))
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                break
            }
        }
        return out
    }

    /**
     * SYNC INICIAL (HTTP): a lista "friends" do IMVU ja contem a sala ATUAL de
     * cada amigo, com o no da sala denormalizado (nome, privacidade, ocupacao).
     * Uma unica requisicao devolve o estado do momento - sem esperar WebSocket.
     */
    fun friendsRoomHints(): List<RoomHint> {
        if (cid.isEmpty()) return emptyList()
        val env = getJson("/room_list/room_list-$cid-friends/rooms") ?: return emptyList()
        val den = env.optJSONObject("denormalized") ?: return emptyList()
        var items = JSONArray()
        val keys = den.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!k.endsWith("/rooms")) continue
            items = den.optJSONObject(k)?.optJSONObject("data")?.optJSONArray("items") ?: JSONArray()
        }
        val out = ArrayList<RoomHint>()
        for (i in 0 until items.length()) {
            val itemUrl = items.optString(i, "")
            val rid = itemUrl.substringAfterLast('/').removePrefix("room-")
            if (rid.isEmpty()) continue
            val ref = den.optJSONObject(itemUrl)
                ?.optJSONObject("relations")?.optString("ref").orEmpty()
            val rd = den.optJSONObject(ref)?.optJSONObject("data")
            val name = rd?.optString("name", "").orEmpty()
            val privacy = rd?.optString("privacy", "").orEmpty()
            val occ = rd?.optInt("occupancy", 0) ?: 0
            if (name.isNotEmpty()) _roomNames[rid] = name
            out.add(RoomHint(rid, name, privacy, occ))
        }
        return out
    }

    /** cids dos amigos da conta do bot (cache 5 min) */
    fun friendCids(): Set<String> {
        val now = System.currentTimeMillis()
        _friendsCache?.let { if (now - it.first < 300_000) return it.second }
        val out = HashSet<String>()
        val j = getJson("/user/user-$cid/friends?limit=200")
        val den = j?.optJSONObject("denormalized")
        if (den != null) {
            val keys = den.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = den.optJSONObject(k) ?: continue
                if (v.optJSONObject("relations")?.has("viewer_friend") == true) {
                    val c = k.substringAfterLast("user-").trim()
                    if (c.isNotEmpty()) out.add(c)
                }
            }
        }
        _friendsCache = now to out
        return out
    }

    /**
     * SYNC INICIAL para o caso de o alvo ser a propria conta do bot:
     * varre default_room / photo_booth_room / recent_rooms (todos legiveis
     * pela propria sessao) e devolve a sala onde o cid esta AGORA.
     */
    fun selfCurrentRoom(): Pair<String, List<Person>>? {
        if (cid.isEmpty()) return null
        val j = getJson("/user/user-$cid") ?: return null
        val rel = HashMap<String, String>()
        val den = j.optJSONObject("denormalized")
        if (den != null) {
            val nk = den.keys()
            while (nk.hasNext()) {
                val v = den.optJSONObject(nk.next()) ?: continue
                val r = v.optJSONObject("relations") ?: continue
                val rk = r.keys()
                while (rk.hasNext()) {
                    val k = rk.next()
                    rel[k] = r.optString(k)
                }
            }
        }
        val ids = LinkedHashSet<String>()
        for (k in listOf("default_room", "photo_booth_room")) {
            val u = rel[k] ?: continue
            if (u.contains("/room/room-")) ids.add(u.substringAfterLast("/room/room-"))
        }
        val recent = rel["recent_rooms"]
        if (recent != null) {
            val rr = getJson(recent.replace(Config.API, ""))
            val d2 = rr?.optJSONObject("denormalized")
                if (d2 != null) {
                    val nk2 = d2.keys()
                    while (nk2.hasNext()) {
                        val v = d2.optJSONObject(nk2.next()) ?: continue
                        val items = v.optJSONObject("data")?.optJSONArray("items") ?: continue
                        for (i in 0 until items.length()) {
                            val s = items.optString(i, "")
                            val rid = when {
                                s.contains("/rooms/room-") ->
                                    s.substringAfterLast('/').removePrefix("room-")
                                s.contains("/room/room-") ->
                                    s.substringAfterLast("/room/room-")
                                else -> ""
                            }
                            if (rid.isNotEmpty()) ids.add(rid)
                        }
                    }
                }
        }
        for (rid in ids.take(12)) {
            val people = roster(rid)
            if (people.any { it.cid == cid }) return Pair(rid, people)
        }
        return null
    }

    /**
     * Fonte externa opcional: salas privadas que o indice do catvu ja catalogou
     * para o nick. Nao substitui o IMQ - serve de dica quando o alvo ja esta
     * dentro da sala no momento em que o rastreio comeca.
     */
    fun catvuRooms(nick: String): List<String> {
        if (nick.isBlank()) return emptyList()
        return try {
            val u = "https://catvu.live/api/private-room/find?username=" +
                java.net.URLEncoder.encode(nick, "UTF-8")
            val req = Request.Builder().url(u)
                .header("User-Agent", Config.UA)
                .header("Accept", "application/json")
                .get()
                .build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return emptyList()
                val j = JSONObject(r.body?.string() ?: "{}")
                val arr = j.optJSONArray("rooms") ?: return emptyList()
                val out = ArrayList<String>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val rid = o.optString("roomId", o.optString("room_id", ""))
                    if (rid.isNotEmpty()) out.add(rid)
                }
                out
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** busca profunda: 1 salto a partir das pessoas que estao nas salas conhecidas (TODAS as salas achadas) */
    fun deepScan(
        targetCid: String,
        peopleLimit: Int = 25,
        roomsPer: Int = 25,
        progress: ((String) -> Unit)? = null,
        extraCids: List<String> = emptyList()
    ): List<Pair<String, List<Person>>> {
        val out = mutableListOf<Pair<String, List<Person>>>()
        val cands = peopleInLists(listOf("friends", "explore", "recent", "feature"), peopleLimit).toMutableList()
        val cidSet = cands.map { it.cid }.toMutableSet()
        for (c in extraCids) if (cidSet.add(c)) cands.add(Person(c, c, c, "", ""))
        progress?.invoke("pessoas candidatas: ${cands.size}")
        var done = 0
        for (person in cands) {
            if (person.cid == targetCid) continue
            for (n in 1..roomsPer) {
                val rid = "${person.cid}-$n"
                val meta = roomMeta(rid) ?: continue
                val people = roster(rid)
                if (people.any { it.cid == targetCid }) {
                    out.add(Pair(rid, people))
                    progress?.invoke("achei em $rid (total ${out.size})")
                }
            }
            done++
            if (done % 5 == 0) progress?.invoke("varridas $done/${cands.size} pessoas")
        }
        progress?.invoke("terminou: $done pessoas, ${out.size} sala(s) com o alvo")
        return out
    }
}
