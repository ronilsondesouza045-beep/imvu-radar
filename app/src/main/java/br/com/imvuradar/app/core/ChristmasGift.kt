package br.com.imvuradar.app.core

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import br.com.imvuradar.app.App
import br.com.imvuradar.app.Config
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Presente de Natal (aba Presente / Natal 2027) - mesma mecanica do site,
 * rodando 100% no APK com a conta do bot (tropinha2), sem servidor:
 *
 *  - resolve o nick exato no IMVU (aceita Guest_ com/sem prefixo e display name)
 *  - le a wishlist da conta (relations.wishlist -> pagina start_index/limit)
 *  - elegiveis: itens compraveis de ate 600 creditos (preco com desconto)
 *  - confere o saldo REAL do bot (wallet.credits, nao promo_credits) e 2FA
 *  - envia 1 presente via POST /user/user-<botCid>/gifts (type=1, product_id, txn_id)
 *  - 1 resgate por nick a cada 24h (controle local persistente; pending/sent/unknown bloqueiam)
 *  - devolve erros traduzidos (sem saldo, 429, 2FA, e-mail nao verificado, etc.)
 */
object ChristmasGift {

    private const val TAG = "IMVURadar"
    private const val PREFS = "christmas_prefs"
    private const val KEY_CLAIMS = "claims"
    const val MAX_CREDITS = 600
    private const val DAY_MS = 24 * 60 * 60 * 1000L
    private const val KEEP_MS = 30 * DAY_MS
    private const val WISHLIST_LIMIT = 100

    private val ACTIVE_STATUS = setOf("pending", "sent", "unknown")

    @Volatile var listener: ((JSONObject) -> Unit)? = null

    private val exec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "natal-gift").apply { isDaemon = true }
    }
    private val lock = Any()
    private val claiming = AtomicBoolean(false)

    private var started = false
    private var prefs: SharedPreferences? = null
    private var giftApi: ImvuApi? = null
    private var loginBlockedUntil = 0L

    @Volatile private var lastClaim: JSONObject? = null

    fun start() {
        if (started) return
        synchronized(lock) {
            if (started) return
            started = true
            prefs = App.ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        }
    }

    fun status(): JSONObject {
        val busy = claiming.get()
        return JSONObject()
            .put("busy", busy)
            .put("kind", if (busy) "claim" else "")
            .put("lastClaim", lastClaim ?: JSONObject.NULL)
    }

    // ---------------- ponte com a UI ----------------

    fun wishlist(nick: String) {
        start()
        val clean = clean(nick, 64)
        if (clean.isEmpty()) {
            emit("wishlist", err("invalid_nick", friendly("invalid_nick"), clean))
            return
        }
        exec.execute {
            val res = try {
                doWishlist(clean)
            } catch (e: Exception) {
                Log.w(TAG, "[natal] wishlist: ${e.message}")
                err("wishlist_unavailable", friendly("wishlist_unavailable"), clean)
            }
            emit("wishlist", res)
        }
    }

    fun claim(nick: String, productId: String) {
        start()
        val clean = clean(nick, 64)
        val pid = clean(productId, 64)
        if (clean.isEmpty()) {
            emit("claim", err("invalid_nick", friendly("invalid_nick"), clean))
            return
        }
        if (!claiming.compareAndSet(false, true)) {
            emit("claim", err("busy", friendly("busy"), clean))
            return
        }
        exec.execute {
            val res = try {
                doClaim(clean, pid)
            } catch (e: Exception) {
                Log.w(TAG, "[natal] claim: ${e.message}")
                err("transfer_failed", friendly("transfer_failed"), clean)
            }
            claiming.set(false)
            lastClaim = res
            emit("claim", res)
        }
    }

    private fun emit(kind: String, data: JSONObject) {
        try {
            listener?.invoke(JSONObject().put("type", "natal").put("kind", kind).put("data", data))
        } catch (_: Exception) {
        }
    }

    // ---------------- wishlist ----------------

    private fun ensureLogin(): Boolean {
        val now = System.currentTimeMillis()
        val api = giftApi ?: ImvuApi().also { giftApi = it }
        if (api.loggedIn && api.sessionId.isNotEmpty()) return true
        if (now < loginBlockedUntil) return false
        val ok = try { api.login(Config.BOT_USER, Config.BOT_PASS) } catch (_: Exception) { false }
        if (ok) {
            Log.i(TAG, "[natal] bot conectado (cid ${api.cid})")
            return true
        }
        loginBlockedUntil = now + 20_000L
        Log.w(TAG, "[natal] login do bot falhou: ${api.lastError}")
        return false
    }

    private fun doWishlist(cleanNick: String): JSONObject {
        if (!ensureLogin()) return err("auth_failed", "Não consegui conectar o bot agora. Tente novamente em instantes.", cleanNick)
        val api = giftApi ?: return err("auth_failed", "Não consegui conectar o bot agora. Tente novamente em instantes.", cleanNick)
        val p = try { api.resolve(cleanNick) } catch (_: Exception) { null }
        if (p == null) {
            val st = api.lastStatus
            if (st == 0 || st >= 500) return err("lookup_failed", friendly("lookup_failed"), cleanNick)
            return err("not_found", friendly("not_found"), cleanNick)
        }
        if (!exactMatch(cleanNick, p)) return err("not_found", friendly("not_found"), cleanNick)
        val items = try { loadWishlist(api, p.cid) } catch (_: Exception) { null }
            ?: return err("wishlist_unavailable", friendly("wishlist_unavailable"), cleanNick)
        return JSONObject()
            .put("ok", true)
            .put("nick", cleanNick)
            .put("username", p.username)
            .put("displayName", p.displayName.ifBlank { p.username })
            .put("maxCredits", MAX_CREDITS)
            .put("items", items)
    }

    /** le a wishlist do cid e devolve so os itens elegiveis (compraveis, ate 600 creditos) */
    private fun loadWishlist(api: ImvuApi, cid: String): JSONArray? {
        val url = api.userWishlistUrl(cid)
        val sep = if (url.contains("?")) "&" else "?"
        val env = api.getJson("$url${sep}start_index=0&limit=$WISHLIST_LIMIT") ?: return null
        val den = env.optJSONObject("denormalized") ?: return JSONArray()
        var itemsArr: JSONArray? = null
        val keys = den.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val arr = den.optJSONObject(k)?.optJSONObject("data")?.optJSONArray("items") ?: continue
            itemsArr = arr
            break
        }
        val items = itemsArr ?: return JSONArray()
        val out = JSONArray()
        for (i in 0 until items.length()) {
            val itemUrl = items.optString(i, "")
            if (itemUrl.isEmpty()) continue
            val itemNode = den.optJSONObject(itemUrl)
            val ref = itemNode?.optJSONObject("relations")?.optString("ref", "")?.ifBlank { itemUrl } ?: itemUrl
            val d = den.optJSONObject(ref)?.optJSONObject("data")
                ?: itemNode?.optJSONObject("data")
                ?: continue
            val pid = d.optString("product_id", "").ifBlank { ref.substringAfterLast("product-", "") }.trim()
            if (pid.isEmpty()) continue
            val listPrice = if (d.has("product_price") && !d.isNull("product_price")) d.optDouble("product_price", -1.0) else -1.0
            val discount = if (d.has("discount_price") && !d.isNull("discount_price")) d.optDouble("discount_price", -1.0) else -1.0
            val priceD = if (discount >= 0) discount else listPrice
            val price = if (priceD.isFinite() && priceD > 0) Math.floor(priceD).toInt() else -1
            val purchasable = d.optBoolean("is_purchasable", false)
            if (!purchasable || price <= 0 || price > MAX_CREDITS) continue
            out.put(
                JSONObject()
                    .put("id", pid)
                    .put("name", d.optString("product_name", "Presente").take(120))
                    .put("price", price)
                    .put("image", d.optString("product_image", ""))
                    .put("page", d.optString("product_page", ""))
            )
        }
        return out
    }

    // ---------------- resgate / envio ----------------

    private fun doClaim(cleanNick: String, productId: String): JSONObject {
        if (!ensureLogin()) return err("auth_failed", "Não consegui conectar o bot agora. Tente novamente em instantes.", cleanNick)
        val api = giftApi ?: return err("auth_failed", "Não consegui conectar o bot agora. Tente novamente em instantes.", cleanNick)
        val enteredKey = keyOf(cleanNick)
        if (isBlocked(setOf(enteredKey))) return err("already_claimed", friendly("already_claimed"), cleanNick)

        val p = try { api.resolve(cleanNick) } catch (_: Exception) { null }
        if (p == null) {
            val st = api.lastStatus
            if (st == 0 || st >= 500) return err("lookup_failed", friendly("lookup_failed"), cleanNick)
            return err("not_found", friendly("not_found"), cleanNick)
        }
        if (!exactMatch(cleanNick, p)) return err("not_found", friendly("not_found"), cleanNick)

        val canonicalKey = keyOf(p.username)
        val strippedKey = keyOf(p.username.replace(Regex("^Guest_", RegexOption.IGNORE_CASE), ""))
        val displayKey = keyOf(p.displayName)
        val keys = setOf(enteredKey, canonicalKey, strippedKey, displayKey).filter { it.isNotEmpty() }.toSet()
        if (isBlocked(keys)) return err("already_claimed", friendly("already_claimed"), cleanNick)

        val items = try { loadWishlist(api, p.cid) } catch (_: Exception) { null }
            ?: return err("wishlist_unavailable", friendly("wishlist_unavailable"), cleanNick)
        if (items.length() == 0) return err("wishlist_empty", friendly("wishlist_empty"), cleanNick)

        var product: JSONObject? = null
        if (productId.isNotEmpty()) {
            for (i in 0 until items.length()) {
                val it = items.optJSONObject(i) ?: continue
                if (it.optString("id") == productId) {
                    product = it
                    break
                }
            }
        } else {
            product = items.optJSONObject(0)
        }
        if (product == null) return err("product_not_allowed", friendly("product_not_allowed"), cleanNick)

        val pid = product.optString("id")
        val price = product.optInt("price")
        val pname = product.optString("name").ifBlank { "Presente" }
        val pimage = product.optString("image")
        val displayName = p.displayName.ifBlank { p.username }

        // saldo real do bot (credits, nao promo_credits) + 2FA
        val wallet = try { fetchWallet(api) } catch (_: Exception) { null }
            ?: return err("wallet_unavailable", "Não consegui conferir o saldo do bot agora. Tente novamente em instantes.", cleanNick)
        if (wallet.optBoolean("credit_2fa_required", false)) return err("two_factor", friendly("two_factor"), cleanNick)
        val credits = wallet.optLong("credits", 0L)
        if (credits < price) return err("no_balance", friendly("no_balance"), cleanNick)

        val txn = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val claimRecord = JSONObject()
            .put("nickKey", enteredKey)
            .put("canonicalKey", canonicalKey)
            .put("username", p.username)
            .put("displayName", displayName)
            .put("amount", price)
            .put("productId", pid)
            .put("productName", pname)
            .put("transactionId", txn)
            .put("status", "pending")
            .put("createdAt", now)
            .put("updatedAt", now)
        addClaim(claimRecord)

        val body = JSONObject()
            .put("id", "${Config.API}/user/user-${p.cid}")
            .put("product_id", pid.toLongOrNull() ?: pid)
            .put("is_thank_you", false)
            .put("txn_id", txn)
            .put("type", 1)
            .put("message", "")
        val r = try {
            api.raw("/user/user-${api.cid}/gifts", "POST", body.toString(), withSauce = true)
        } catch (_: Exception) {
            null
        }
        if (r == null) {
            updateClaim(txn, "unknown")
            return err("unknown", friendly("unknown"), cleanNick).put("transactionId", txn)
        }
        val http = r.first
        val bodyJson = try { JSONObject(r.second) } catch (_: Exception) { JSONObject() }
        val statusField = bodyJson.optString("status", "").lowercase(Locale.ROOT)
        val apiErr = bodyJson.optString("api_error_code", "")
        val msg = bodyJson.optString("message", bodyJson.optString("error", ""))

        if (http in 200..299 && (statusField == "success" || (apiErr.isBlank() && statusField.isBlank()))) {
            updateClaim(txn, "sent")
            lastClaim = null
            return JSONObject()
                .put("ok", true)
                .put("nick", cleanNick)
                .put("amount", price)
                .put("productId", pid)
                .put("productName", pname)
                .put("productImage", pimage)
                .put("username", p.username)
                .put("displayName", displayName)
                .put("transactionId", txn)
                .put("message", "Presente enviado! $pname ($price créditos) foi para $displayName.")
        }

        if (http == 429) {
            updateClaim(txn, "failed")
            return err("limit", friendly("limit"), cleanNick)
        }
        if (http in 400..499 && http != 408) {
            if (http == 401) api.loggedIn = false
            val code = classifyApiError(http, apiErr, msg)
            updateClaim(txn, "failed")
            return err(code, friendly(code), cleanNick)
        }
        // 5xx / timeout: o IMVU pode ter processado; bloqueia o nick por 24h e informa o codigo
        updateClaim(txn, "unknown")
        return err("unknown", friendly("unknown"), cleanNick).put("transactionId", txn)
    }

    private fun fetchWallet(api: ImvuApi): JSONObject? {
        val env = api.getJson("/wallet/wallet-${api.cid}", true) ?: return null
        val den = env.optJSONObject("denormalized") ?: return null
        var best: JSONObject? = null
        val keys = den.keys()
        while (keys.hasNext()) {
            val d = den.optJSONObject(keys.next())?.optJSONObject("data") ?: continue
            if (d.has("credits")) {
                best = d
                break
            }
        }
        return best
    }

    private fun classifyApiError(code: Int, apiErr: String, msg: String): String {
        val t = "$apiErr $msg".lowercase(Locale.ROOT)
        return when {
            Regex("email|e-mail|verif").containsMatchIn(t) -> "email_verification"
            Regex("insufficient|not enough|sem saldo|no credits").containsMatchIn(t) -> "no_balance"
            Regex("not found|no users|unknown user|invalid user|user not found").containsMatchIn(t) -> "not_found"
            Regex("not giftable|already owned|recipient.*restricted|gift.*unavailable|user_gift-204").containsMatchIn(t) -> "gift_unavailable"
            Regex("validation|product_id|invalid.*product").containsMatchIn(t) -> "gift_invalid"
            Regex("24 hours|limit|too many|exceeded|transfer.*blocked").containsMatchIn(t) -> "limit"
            Regex("2fa|two.factor|two factor").containsMatchIn(t) -> "two_factor"
            Regex("password|login|credentials|auth").containsMatchIn(t) -> "auth_failed"
            code == 429 -> "limit"
            code == 401 -> "auth_failed"
            else -> "gift_failed"
        }
    }

    // ---------------- controle local (1 por nick a cada 24h) ----------------

    private fun claims(): JSONArray {
        val raw = prefs?.getString(KEY_CLAIMS, "").orEmpty()
        if (raw.isBlank()) return JSONArray()
        return try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
    }

    private fun saveClaims(arr: JSONArray) {
        try {
            prefs?.edit()?.putString(KEY_CLAIMS, arr.toString())?.apply()
        } catch (_: Exception) {
        }
    }

    private fun pruneLocked(arr: JSONArray, now: Long): JSONArray {
        val out = JSONArray()
        val minAt = now - KEEP_MS
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optLong("createdAt", 0L) >= minAt) out.put(o)
        }
        return out
    }

    private fun isBlocked(keys: Set<String>): Boolean {
        if (keys.isEmpty()) return false
        val now = System.currentTimeMillis()
        val cutoff = now - DAY_MS
        synchronized(lock) {
            val arr = claims()
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val st = c.optString("status", "")
                if (st !in ACTIVE_STATUS) continue
                if (c.optLong("createdAt", 0L) < cutoff) continue
                val nk = c.optString("nickKey", "")
                val ck = c.optString("canonicalKey", "")
                if (nk in keys || (ck.isNotEmpty() && ck in keys)) return true
            }
        }
        return false
    }

    private fun addClaim(claim: JSONObject) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val arr = pruneLocked(claims(), now)
            arr.put(claim)
            // cap de seguranca (mantem os mais recentes)
            val capped = if (arr.length() > 1000) {
                val n = JSONArray()
                for (i in (arr.length() - 1000) until arr.length()) n.put(arr.opt(i))
                n
            } else arr
            saveClaims(capped)
        }
    }

    private fun updateClaim(txn: String, status: String) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val arr = pruneLocked(claims(), now)
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                if (c.optString("transactionId", "") == txn) {
                    c.put("status", status)
                    c.put("updatedAt", now)
                    break
                }
            }
            saveClaims(arr)
        }
    }

    // ---------------- utilidades ----------------

    private fun clean(value: String?, max: Int = 128): String =
        (value ?: "").replace(Regex("[\\u0000-\\u001f\\u007f]"), "").trim().take(max)

    private fun keyOf(value: String): String = clean(value, 64).lowercase(Locale.ROOT)

    private fun exactMatch(entered: String, p: Person): Boolean {
        val input = keyOf(entered)
        if (input.isEmpty()) return false
        val canonical = keyOf(p.username)
        val stripped = keyOf(p.username.replace(Regex("^Guest_", RegexOption.IGNORE_CASE), ""))
        val display = keyOf(p.displayName)
        return input == canonical || input == stripped || (display.isNotEmpty() && input == display)
    }

    private fun err(code: String, message: String, nick: String = ""): JSONObject =
        JSONObject().put("ok", false).put("code", code).put("error", message).put("nick", clean(nick, 64))

    private fun friendly(code: String): String = when (code) {
        "already_claimed" -> "Você já resgatou nas últimas 24 horas. Volte amanhã."
        "no_balance" -> "O presente está temporariamente indisponível: o bot ainda não tem saldo. Tente novamente mais tarde."
        "not_found" -> "Nick não encontrado no IMVU. Confira o nick e tente de novo."
        "invalid_nick" -> "Digite um nick válido."
        "lookup_failed", "wallet_unavailable", "wishlist_unavailable" -> "Não consegui consultar a wishlist agora. Tente novamente em instantes."
        "persistence_unavailable" -> "Não consegui salvar o controle do presente agora. Tente novamente em instantes."
        "rate_limited", "busy" -> "Calma! Aguarde alguns segundos e tente de novo."
        "budget" -> "O limite de presentes de hoje foi atingido. Volte amanhã."
        "two_factor" -> "O envio está bloqueado por 2FA no bot. O dono precisa ajustar."
        "wishlist_empty" -> "Essa conta não tem nenhum presente de até $MAX_CREDITS créditos na wishlist. Adicione um item elegível e tente de novo."
        "product_not_allowed" -> "Esse presente não está na wishlist ou passa do limite de $MAX_CREDITS créditos. Escolha outro item."
        "gift_unavailable" -> "O IMVU não liberou esse presente agora. Tente outro item da wishlist ou volte mais tarde."
        "gift_invalid" -> "Esse item da wishlist não pode ser enviado agora. Tente outro presente."
        "gift_failed" -> "O IMVU recusou o envio do presente agora. Tente outro item ou volte mais tarde."
        "email_verification" -> "O destinatário precisa verificar o e-mail no IMVU antes de receber créditos. Peça para ele confirmar o e-mail e tente de novo."
        "recipient_unavailable" -> "O IMVU não está liberando o recebimento para essa conta agora. Não é o nosso app; tente mais tarde ou use outro nick."
        "limit" -> "O IMVU limitou a transferência agora. Tente novamente mais tarde."
        "auth_failed" -> "O IMVU recusou as credenciais do bot. O dono precisa conferir a senha."
        "disabled" -> "O presente está desativado no momento."
        "transfer_failed" -> "Não consegui enviar o presente agora. Tente novamente mais tarde."
        "unknown" -> "Não consegui confirmar o envio. Se o presente não aparecer, fale com o dono e informe o código."
        else -> "Não consegui enviar o presente agora. Tente novamente."
    }
}
