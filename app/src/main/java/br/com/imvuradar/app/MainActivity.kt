package br.com.imvuradar.app

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import br.com.imvuradar.app.core.ChristmasGift
import br.com.imvuradar.app.core.ImageLoader
import br.com.imvuradar.app.core.Tracker
import br.com.imvuradar.app.core.visibleName
import br.com.imvuradar.app.service.TrackerService
import br.com.imvuradar.app.update.Updater
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Interface 100% nativa (sem WebView): nao depende do Android System WebView do
 * aparelho, entao nao existe mais tela preta por WebView antigo/crashado.
 * Abas: Privada, Publica, Presente (Natal 2027) e Ajustes. Os eventos do
 * Tracker / ChristmasGift / Updater chegam por listener e atualizam as views
 * direto na UI thread.
 */
class MainActivity : AppCompatActivity() {

    private companion object {
        const val MATCH = -1
        const val WRAP = -2
        const val TAG = "IMVURadar"
    }

    // ---- paleta (mesma da interface anterior) ----
    private val cBg = 0xFF05070C.toInt()
    private val cTxt = 0xFFE9EEFB.toInt()
    private val cMut = 0xFF8B9CC2.toInt()
    private val cAcc = 0xFF7C5CFF.toInt()
    private val cAcc2 = 0xFF21D4FD.toInt()
    private val cOk = 0xFF2EE6A8.toInt()
    private val cWarn = 0xFFFFC857.toInt()
    private val cBad = 0xFFFF5F7E.toInt()
    private val cPriv = 0xFFFFB347.toInt()
    private val cGold = 0xFFD8B56D.toInt()
    private val cPanel = 0xFF101725.toInt()
    private val cPanel2 = 0xFF161E2E.toInt()
    private val cLine = 0xFF22304D.toInt()
    private val cLine2 = 0xFF3A4E7A.toInt()

    // ---- views raiz ----
    private lateinit var root: FrameLayout
    private lateinit var contentHost: FrameLayout
    private lateinit var modalOverlay: FrameLayout
    private lateinit var dotView: View
    private val navViews = HashMap<String, Pair<TextView, TextView>>()
    private val ui = Handler(Looper.getMainLooper())

    private var pendingApk: File? = null
    private var updating = false
    private var downloadInFlight = false
    private var tab = "privada"

    // ---- estado: aba Privada ----
    private var privInputText = ""
    private var trackNick = ""
    private var trackStatus = ""
    private var lastTrackTarget: JSONObject? = null
    private var lastPrivacy = ""
    private var privRoomText = ""
    private var privOccText = ""
    private val trackLog = ArrayDeque<LogRow>()

    // ---- estado: aba Publica ----
    private var lastPublic: JSONObject? = null

    // ---- estado: aba Presente ----
    private var natalInputText = ""
    private var natalWishlist: JSONObject? = null
    private var natalWishlistNick = ""
    private var natalSelected = ""
    private var natalResult: JSONObject? = null
    private var natalLoading = ""
    private var natalError = ""
    private var natalLastNick = ""
    private var natalBusy = false
    private var natalTimer: Runnable? = null
    private var natalBinding = false

    // ---- estado: aba Ajustes ----
    private var statusJson: JSONObject? = null
    private var updateData: JSONObject? = null

    // ---- views por aba (nulas quando a aba nao esta visivel) ----
    private var pv: PrivadaViews? = null
    private var pubV: PublicaViews? = null
    private var nv: NatalViews? = null
    private var av: AjustesViews? = null

    // ---- modal ----
    private var modalKind = ""
    private var updStatusView: TextView? = null
    private var updButton: TextView? = null
    private var loginMsgView: TextView? = null

    private data class LogRow(val text: String, val time: String, val cls: String)

    private data class PrivadaViews(
        val input: EditText,
        val hero: LinearLayout,
        val avatar: ImageView,
        val name: TextView,
        val cid: TextView,
        val status: TextView,
        val privRoom: TextView,
        val privOcc: TextView,
        val logBox: LinearLayout
    )

    private data class PublicaViews(val status: TextView, val roomBox: LinearLayout, val logBox: LinearLayout)

    private data class NatalViews(
        val input: EditText,
        val btn: TextView,
        val wishWrap: LinearLayout,
        val wishTitle: TextView,
        val wishMeta: TextView,
        val wishBox: LinearLayout,
        val loading: LinearLayout,
        val loadingText: TextView,
        val error: TextView,
        val success: LinearLayout,
        val successText: TextView,
        val successCode: TextView
    )

    private data class AjustesViews(val out: LinearLayout)

    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val statusPoll = object : Runnable {
        override fun run() {
            pollStatus()
            ui.postDelayed(this, 4_000L)
        }
    }

    // ---------------- ciclo de vida ----------------

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = cBg
        window.navigationBarColor = cBg
        val wic = WindowInsetsControllerCompat(window, window.decorView)
        wic.isAppearanceLightStatusBars = false
        wic.isAppearanceLightNavigationBars = false

        root = FrameLayout(this).apply { setBackgroundColor(cBg) }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // topo
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = gradient(intArrayOf(0xFF0A0F1A.toInt(), 0xFF070B13.toInt()), 0, GradientDrawable.Orientation.TOP_BOTTOM)
        }
        dotView = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(10) }
            background = oval(cOk)
        }
        top.addView(dotView)
        top.addView(label("IMVU Radar", 15f, cTxt, bold = true), wpl(1f))
        val gear = label("⚙", 18f, cTxt).apply {
            gravity = Gravity.CENTER
            background = rounded(0x14FFFFFF, 11, cLine)
            isClickable = true
            setOnClickListener { selectTab("ajustes") }
        }
        top.addView(gear, LinearLayout.LayoutParams(dp(38), dp(38)))
        column.addView(top, LinearLayout.LayoutParams(MATCH, WRAP))

        // conteudo da aba
        contentHost = FrameLayout(this)
        column.addView(contentHost, LinearLayout.LayoutParams(MATCH, 0, 1f))

        // navegacao inferior
        val navWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF080B13.toInt()) }
        navWrap.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH, 1); setBackgroundColor(cLine) })
        val navRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tabs = listOf(
            Triple("privada", "🔒", "Privada"),
            Triple("publica", "🌐", "Pública"),
            Triple("presente", "🎁", "Presente"),
            Triple("ajustes", "⚙", "Ajustes")
        )
        for ((id, icon, text) in tabs) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(2), dp(8), dp(2), dp(8))
                isClickable = true
                setOnClickListener { selectTab(id) }
            }
            val ic = label(icon, 17f, cTxt).apply { gravity = Gravity.CENTER }
            val lb = label(text, 10.5f, cMut).apply { gravity = Gravity.CENTER }
            item.addView(ic, LinearLayout.LayoutParams(WRAP, WRAP))
            item.addView(lb, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(3) })
            navRow.addView(item, LinearLayout.LayoutParams(0, WRAP, 1f))
            navViews[id] = Pair(ic, lb)
        }
        navWrap.addView(navRow, LinearLayout.LayoutParams(MATCH, WRAP))
        column.addView(navWrap, LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(column, FrameLayout.LayoutParams(MATCH, MATCH))

        modalOverlay = FrameLayout(this).apply {
            setBackgroundColor(0xE603050A.toInt())
            visibility = View.GONE
            isClickable = true
        }
        root.addView(modalOverlay, FrameLayout.LayoutParams(MATCH, MATCH))
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }

        Tracker.listener = { evt -> runOnUiThread { if (!isFinishing && !isDestroyed) handleEventSafely(evt) } }
        ChristmasGift.listener = { evt -> runOnUiThread { if (!isFinishing && !isDestroyed) handleEventSafely(evt) } }

        val saved = savedInstanceState?.getString("tab")
        selectTab(if (saved == "publica" || saved == "presente" || saved == "ajustes") saved else "privada")

        askNotifications()
        askBatteryExemption()
        Updater.check(this) { res ->
            runOnUiThread { if (!isFinishing && !isDestroyed) handleUpdateEvent(res) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("tab", tab)
    }

    override fun onResume() {
        super.onResume()
        Tracker.start()
        TrackerService.start(this)
        ui.removeCallbacks(statusPoll)
        ui.post(statusPoll)
        val apk = pendingApk
        if (apk != null && apk.exists() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls())
        ) {
            pendingApk = null
            installApk(apk)
        } else if (!downloadInFlight) {
            // voltou do instalador/configuracao sem pendencia: libera um novo toque
            updating = false
            setUpdatingUi(false)
        }
    }

    override fun onPause() {
        ui.removeCallbacks(statusPoll)
        super.onPause()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        Tracker.listener = null
        ChristmasGift.listener = null
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (::modalOverlay.isInitialized && modalOverlay.visibility == View.VISIBLE) {
            hideModal()
            return
        }
        super.onBackPressed()
    }

    // ---------------- status / topo ----------------

    private fun pollStatus() {
        val s = try { JSONObject(Tracker.status().toString()) } catch (_: Exception) { null } ?: return
        when {
            s.optBoolean("loggedIn") && s.optBoolean("imq") -> setDot("ok")
            s.optBoolean("reconnecting") || s.optBoolean("loggedIn") -> setDot("wait")
            else -> setDot("off")
        }
    }

    private fun setDot(state: String) {
        val color = when (state) {
            "off" -> cBad
            "wait" -> cWarn
            else -> cOk
        }
        dotView.background = oval(color)
    }

    private fun selectTab(id: String) {
        tab = if (id == "publica" || id == "presente" || id == "ajustes") id else "privada"
        renderTab()
    }

    private fun renderTab() {
        pv = null
        pubV = null
        nv = null
        av = null
        contentHost.removeAllViews()
        val view: View = when (tab) {
            "publica" -> buildPublica()
            "presente" -> buildPresente()
            "ajustes" -> buildAjustes()
            else -> buildPrivada()
        }
        contentHost.addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
        for ((id, pair) in navViews) {
            val on = id == tab
            pair.first.alpha = if (on) 1f else 0.72f
            pair.first.setTextColor(if (on) cTxt else cMut)
            pair.second.setTextColor(if (on) cTxt else cMut)
        }
    }

    // ---------------- eventos ----------------

    private fun handleEventSafely(e: JSONObject) {
        try {
            handleEvent(e)
        } catch (t: Throwable) {
            Log.e(TAG, "[ui] evento ${e.optString("type")}: ${t.message}")
        }
    }

    private fun handleEvent(e: JSONObject) {
        when (e.optString("type")) {
            "ready", "imq_ready" -> setDot("ok")
            "login_error" -> {
                setDot("wait")
                val msg = e.optString("message")
                if (needsCredentials(msg)) showLoginModal(msg)
            }
            "imq_error" -> setDot("wait")
            "log" -> {
                val msg = e.optString("msg")
                if (msg.isNotEmpty()) {
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    updStatusView?.text = msg
                }
            }
            "natal" -> handleNatalEvent(e)
            "track_start" -> {
                clearTrackUI()
                lastTrackTarget = e.optJSONObject("target")
                val tg = lastTrackTarget
                val n = tg?.optString("username").orEmpty()
                    .ifBlank { tg?.optString("display_name").orEmpty() }
                    .ifBlank { trackNick }
                trackStatus = "rastreando $n…"
                refreshPrivada()
            }
            "track_status" -> {
                trackStatus = e.optString("msg")
                refreshPrivada()
            }
            "track_room" -> handleTrackRoom(e)
            "track_occupants" -> {
                if (lastPrivacy == "PRIVADA") {
                    setOccupants(e.optJSONArray("occupants"), e.opt("total"))
                    refreshPrivada()
                }
            }
            "track_join" -> if (lastPrivacy == "PRIVADA") {
                val who = e.optString("nick").ifBlank { e.optString("cid") }
                addTrackLog("ENTROU NA SALA: $who", "in")
            }
            "track_leave" -> if (lastPrivacy == "PRIVADA") {
                val who = e.optString("nick").ifBlank { e.optString("cid") }
                addTrackLog("SAIU DA SALA: $who", "out")
            }
            "track_left" -> {
                if (lastPrivacy == "PRIVADA") {
                    privRoomText = "[${nowTime()}] SAIU: O alvo saiu da sala de ID ${e.optString("room")}"
                    privOccText = ""
                } else {
                    privRoomText = ""
                }
                refreshPrivada()
            }
            "track_stopped" -> {
                trackStatus = "rastreio parado"
                refreshPrivada()
            }
            "track_error" -> {
                trackStatus = e.optString("message").ifBlank { "erro no rastreio" }
                refreshPrivada()
            }
            "public_room" -> {
                lastPublic = e
                refreshPublica()
            }
            "update" -> handleUpdateEvent(e.optJSONObject("data") ?: JSONObject())
        }
    }

    private fun needsCredentials(msg: String): Boolean {
        val m = msg.lowercase(Locale.ROOT)
        if (m.contains("429") || m.contains("rede") || m.contains("timeout") || m.contains("http 5")) return false
        return m.contains("negado") || m.contains("sessao invalida") || m.contains("sessão inválida") ||
            m.contains("401") || m.contains("403") || m.contains("sem sauce")
    }

    private fun handleTrackRoom(e: JSONObject) {
        val tg = e.optJSONObject("target") ?: lastTrackTarget ?: JSONObject()
        val nick = tg.optString("username").ifBlank { visibleName(tg.optString("display_name"), "") }
            .ifBlank { trackNick }.ifBlank { "alvo" }
        val name = e.optString("name").ifBlank { e.optString("room") }
        val rid = e.optString("room")
        val priv = e.optString("privacy").ifBlank { "?" }
        lastPrivacy = priv
        if (priv == "PRIVADA") {
            privRoomText = "[${nowTime()}] ALVO AQUI: $nick está na sala \"$name\" (ID: $rid) - $priv"
            setOccupants(e.optJSONArray("occupants"), e.opt("total"))
        } else {
            privRoomText = "Alvo em sala pública — veja a aba Pública."
            privOccText = ""
        }
        val avUrl = tg.optString("avatar")
        val target = lastTrackTarget
        if (avUrl.isNotEmpty() && target != null) {
            try { target.put("avatar", avUrl) } catch (_: Exception) { }
        }
        refreshPrivada()
    }

    private fun setOccupants(list: JSONArray?, total: Any?) {
        if (lastPrivacy != "PRIVADA") return
        val names = ArrayList<String>()
        if (list != null) {
            for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                val n = o.optString("nick").ifBlank { o.optString("username") }.ifBlank { o.optString("cid") }
                if (n.isNotEmpty()) names.add(n)
            }
        }
        val t = (total as? Number)?.toInt() ?: names.size
        privOccText = "[${nowTime()}] OCUPANTES ATUAIS: ${if (names.isEmpty()) "(ninguem)" else names.joinToString(", ")} (Total: $t)"
    }

    private fun addTrackLog(text: String, cls: String) {
        trackLog.addFirst(LogRow(text, nowTime(), cls))
        while (trackLog.size > 80) trackLog.removeLast()
        refreshPrivada()
    }

    private fun clearTrackUI() {
        privRoomText = ""
        privOccText = ""
        trackLog.clear()
        lastTrackTarget = null
        lastPrivacy = ""
        lastPublic = null
        refreshPrivada()
        refreshPublica()
    }

    private fun startTracking() {
        val nick = privInputText.trim()
        if (nick.isEmpty()) {
            trackStatus = "digite o nick"
            refreshPrivada()
            return
        }
        clearTrackUI()
        trackNick = nick
        trackStatus = "iniciando rastreio…"
        refreshPrivada()
        try {
            Tracker.track(trackNick)
        } catch (_: Exception) {
            trackStatus = "bridge indisponivel"
            refreshPrivada()
        }
    }

    private fun stopTracking() {
        try { Tracker.stopTrack() } catch (_: Exception) { }
        trackStatus = "rastreio parado"
        clearTrackUI()
        refreshPrivada()
    }

    // ---------------- aba Privada ----------------

    private fun buildPrivada(): View {
        val scroll = ScrollView(this).apply { isFillViewport = false }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(24))
        }
        scroll.addView(col, FrameLayout.LayoutParams(MATCH, WRAP))

        val card = card(withAlpha(cPriv, .35f))
        card.addView(label("Rastreio em tempo real", 20f, 0xFFFFCF87.toInt(), bold = true))
        card.addView(label("IMQ: sala privada atual e ocupantes", 12.5f, cMut).apply { setPadding(0, dp(3), 0, dp(10)) })

        val input = editField("nick / avatar")
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        val initial = privInputText.ifEmpty { trackNick }
        privInputText = initial
        if (initial.isNotEmpty()) input.setText(initial)
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { privInputText = s?.toString() ?: "" }
        })
        card.addView(input, mpl(bottom = 10))

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("Iniciar", true) { startTracking() }, wpl(1f, right = 4))
        row.addView(button("Parar", false) { stopTracking() }, wpl(1f, left = 4))
        card.addView(row, mpl(bottom = 4))

        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        val avatar = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(68), dp(90)).apply { rightMargin = dp(12) }
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFF0B1220.toInt())
            clipRounded(this, 10)
        }
        hero.addView(avatar)
        val heroCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val name = label("", 18f, cTxt, bold = true)
        val cid = label("", 11.5f, cMut, mono = true).apply { setPadding(0, dp(3), 0, 0) }
        heroCol.addView(name, mpl())
        heroCol.addView(cid, mpl())
        hero.addView(heroCol, wpl(1f))
        card.addView(hero, mpl(top = 10))

        val status = label("", 12f, cMut, mono = true).apply {
            setPadding(0, dp(10), 0, 0)
            setLineSpacing(0f, 1.25f)
        }
        card.addView(status, mpl())

        val privCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(cPanel2, 14, withAlpha(cPriv, .35f))
            setPadding(dp(13), dp(12), dp(13), dp(12))
        }
        privCard.layoutParams = mpl(top = 10)
        privCard.addView(badge("SALA PRIVADA", cPriv, 10f), LinearLayout.LayoutParams(WRAP, WRAP))
        val privRoom = label("", 12.5f, cTxt, mono = true).apply {
            setPadding(0, dp(8), 0, 0)
            setLineSpacing(0f, 1.3f)
        }
        val privOcc = label("", 12.5f, cTxt, mono = true).apply {
            setPadding(0, dp(8), 0, 0)
            setLineSpacing(0f, 1.3f)
        }
        privCard.addView(privRoom, mpl())
        privCard.addView(privOcc, mpl())
        card.addView(privCard)
        col.addView(card, mpl(bottom = 12))

        col.addView(sectionTitle("Movimento da sala"), mpl(bottom = 8))
        val logBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(logBox, mpl())

        pv = PrivadaViews(input, hero, avatar, name, cid, status, privRoom, privOcc, logBox)
        refreshPrivada()
        return scroll
    }

    private fun refreshPrivada() {
        val v = pv ?: return
        if (tab != "privada") return
        v.status.text = trackStatus
        v.status.visibility = if (trackStatus.isEmpty()) View.GONE else View.VISIBLE
        val t = lastTrackTarget
        if (t != null && t.length() > 0) {
            v.hero.visibility = View.VISIBLE
            v.name.text = visibleName(t.optString("display_name"), t.optString("username"))
            v.cid.text = "@${t.optString("username")} · cid ${t.optString("cid")}"
            ImageLoader.load(v.avatar, t.optString("avatar").ifBlank { t.optString("render") }, 360)
        } else {
            v.hero.visibility = View.GONE
        }
        v.privRoom.text = privRoomText
        v.privRoom.visibility = if (privRoomText.isEmpty()) View.GONE else View.VISIBLE
        v.privOcc.text = privOccText
        v.privOcc.visibility = if (privOccText.isEmpty()) View.GONE else View.VISIBLE
        v.logBox.removeAllViews()
        for (r in trackLog) v.logBox.addView(buildLogRow(r), mpl(bottom = 7))
    }

    private fun buildLogRow(row: LogRow): View {
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cPanel2, 10)
            setPadding(dp(9), dp(8), dp(9), dp(8))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val msg = label(row.text, 12.5f, cTxt, mono = true).apply { setLineSpacing(0f, 1.25f) }
        val tm = label(row.time, 10f, cMut, mono = true).apply { setPadding(0, dp(3), 0, 0) }
        col.addView(msg, mpl())
        col.addView(tm, mpl())
        line.addView(col, wpl(1f))
        if (row.cls.isNotEmpty()) {
            val color = if (row.cls == "out") cBad else cOk
            val text = when (row.cls) {
                "in" -> "ENTROU"
                "out" -> "SAIU"
                "aqui" -> "AQUI"
                else -> row.cls.uppercase()
            }
            val b = label(text, 9.5f, color, bold = true).apply {
                setPadding(dp(6), dp(3), dp(6), dp(3))
                background = rounded(withAlpha(color, .12f), 8)
            }
            line.addView(b, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(8) })
        }
        return line
    }

    // ---------------- aba Publica ----------------

    private fun buildPublica(): View {
        val scroll = ScrollView(this).apply { isFillViewport = false }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(24))
        }
        scroll.addView(col, FrameLayout.LayoutParams(MATCH, WRAP))

        val card = card(withAlpha(cAcc2, .35f))
        card.addView(label("Sala pública", 20f, 0xFFA8ECFF.toInt(), bold = true))
        card.addView(
            label("monitor automático das salas públicas do alvo (roda junto com o rastreio)", 12.5f, cMut)
                .apply { setPadding(0, dp(3), 0, dp(8)) }
        )
        val status = label("", 12f, cMut, mono = true)
        card.addView(status, mpl(bottom = 8))
        val roomBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(roomBox, mpl(top = 4))
        col.addView(card, mpl(bottom = 12))

        col.addView(sectionTitle("Última detecção"), mpl(bottom = 8))
        val logBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(logBox, mpl())

        pubV = PublicaViews(status, roomBox, logBox)
        refreshPublica()
        return scroll
    }

    private fun refreshPublica() {
        val v = pubV ?: return
        if (tab != "publica") return
        v.status.text = if (trackNick.isNotEmpty()) "alvo monitorado: $trackNick" else "inicie o rastreio na aba Privada"
        v.roomBox.removeAllViews()
        v.logBox.removeAllViews()
        val e = lastPublic
        if (e == null) {
            v.roomBox.addView(
                label("nenhuma sala pública detectada ainda", 13f, cMut)
                    .apply { setPadding(dp(2), dp(10), dp(2), dp(10)) }
            )
            return
        }
        val r = e.optJSONObject("room") ?: JSONObject()
        val links = e.optJSONObject("links") ?: JSONObject()
        val ppl = e.optJSONArray("people") ?: JSONArray()
        val rid = r.optString("roomId")
        val rname = r.optString("name").ifBlank { rid }
        val cover = r.optString("cover").ifBlank { r.optString("render") }
        val capNum = r.optInt("capacity", 0)
        val cap = if (capNum > 0) capNum.toString() else "?"
        val occNum = r.optInt("occupancy", 0)
        val occ = if (occNum > 0) occNum.toString() else if (ppl.length() > 0) ppl.length().toString() else "?"

        if (cover.isNotEmpty()) {
            val frame = FrameLayout(this).apply {
                layoutParams = mpl(bottom = 10)
                background = rounded(0xFF0B1220.toInt(), 14)
                clipRounded(this, 14)
            }
            val img = ImageView(this).apply {
                layoutParams = FrameLayout.LayoutParams(MATCH, dp(170))
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            ImageLoader.load(img, cover, 900)
            frame.addView(img)
            val ov = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(11), dp(14), dp(11), dp(9))
                background = gradient(intArrayOf(0x00060910, 0xF5060910.toInt()), 0, GradientDrawable.Orientation.TOP_BOTTOM)
            }
            ov.addView(label(rname, 15f, cTxt, bold = true))
            ov.addView(label("[$rid] · $occ/$cap", 11.5f, cMut, mono = true).apply { setPadding(0, dp(2), 0, 0) })
            frame.addView(ov, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
            v.roomBox.addView(frame)
        } else {
            v.roomBox.addView(label("$rname [$rid]", 15f, cTxt, bold = true), mpl(bottom = 6))
        }

        val badges = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val priv = r.optString("privacy").lowercase().contains("priv")
        badges.addView(badge(if (priv) "PRIVADA" else "PUBLICA", if (priv) cPriv else cMut, 10f))
        val owner = r.optString("owner")
        if (owner.isNotEmpty()) {
            badges.addView(label("dono: $owner", 12f, cMut).apply { setPadding(dp(8), 0, 0, 0) })
        }
        val pcount = if (ppl.length() > 0) ppl.length() else r.optInt("occupancy", 0)
        badges.addView(label("pessoas: $pcount", 12f, cMut).apply { setPadding(dp(8), 0, 0, 0) })
        v.roomBox.addView(badges, mpl(bottom = 10))

        if (ppl.length() > 0) v.roomBox.addView(buildPeopleGrid(ppl), mpl(bottom = 4))

        val web = links.optString("web")
        val imvu = links.optString("imvu")
        if (web.isNotEmpty() || imvu.isNotEmpty()) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            if (web.isNotEmpty()) {
                row.addView(button("Abrir no navegador", false) { openLink(web) }, wpl(1f, top = 8, right = 4))
            }
            if (imvu.isNotEmpty()) {
                row.addView(button("Abrir no IMVU", false) { openLink(imvu) }, wpl(1f, top = 8, left = 4))
            }
            v.roomBox.addView(row)
        }

        val ts = e.optLong("ts", 0L)
        val whenStr = if (ts > 0) timeOf(ts) else nowTime()
        val target = e.optJSONObject("target")
        val who = target?.optString("nick").orEmpty()
            .ifBlank { target?.optString("cid").orEmpty() }
            .ifBlank { trackNick }
            .ifBlank { "alvo" }
        v.logBox.addView(buildLogRow(LogRow("ALVO EM SALA PÚBLICA: $who · $rname (ID $rid)", whenStr, "aqui")))
    }

    private fun buildPeopleGrid(ppl: JSONArray): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var i = 0
        while (i < ppl.length()) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 3) {
                val idx = i + c
                if (idx < ppl.length()) {
                    val tile = buildPersonTile(ppl.optJSONObject(idx))
                    row.addView(tile, LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (c < 2) rightMargin = dp(8) })
                } else {
                    row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { if (c < 2) rightMargin = dp(8) })
                }
            }
            box.addView(row, mpl(bottom = 8))
            i += 3
        }
        return box
    }

    private fun buildPersonTile(p: JSONObject?): View {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(cPanel2, 12, cLine)
            setPadding(0, 0, 0, dp(6))
            isClickable = true
            setOnClickListener { if (p != null) showPersonModal(p) }
        }
        val img = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH, dp(104))
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF0B1220.toInt())
        }
        val url = p?.optString("avatar").orEmpty().ifBlank { p?.optString("render").orEmpty() }
        ImageLoader.load(img, url, 300)
        tile.addView(img)
        val n = label(
            visibleName(p?.optString("display_name"), p?.optString("username").orEmpty()),
            11f, cTxt, bold = true
        ).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(dp(5), dp(6), dp(5), 0)
        }
        val c = label(p?.optString("username").orEmpty(), 9.5f, cMut, mono = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(dp(5), dp(2), dp(5), 0)
        }
        tile.addView(n, mpl())
        tile.addView(c, mpl())
        return tile
    }

    private fun openLink(url: String) {
        if (url.isBlank()) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
    }

    // ---------------- aba Presente (Natal 2027) ----------------

    private fun buildPresente(): View {
        val scroll = ScrollView(this).apply { isFillViewport = false }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(24))
        }
        scroll.addView(col, FrameLayout.LayoutParams(MATCH, WRAP))

        val natal = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradient(
                intArrayOf(0xFF0E2419.toInt(), 0xFF0A1A12.toInt(), 0xFF07130D.toInt()),
                20, GradientDrawable.Orientation.TL_BR, withAlpha(cGold, .35f)
            )
            clipRounded(this, 20)
        }
        val artFrame = FrameLayout(this).apply { layoutParams = mpl() }
        val art = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, dp(215))
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF08130D.toInt())
        }
        ImageLoader.loadAsset(art, "web/natal-2027.webp", 1000)
        artFrame.addView(art)
        val artBadge = badge("✦ PRESENTE DE NATAL", 0xFFE7C886.toInt(), 9.5f).apply {
            background = rounded(0xD608130D.toInt(), 99, withAlpha(cGold, .6f))
            letterSpacing = 0.06f
        }
        artFrame.addView(
            artBadge,
            FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START).apply {
                setMargins(dp(12), dp(12), 0, 0)
            }
        )
        natal.addView(artFrame)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(15), dp(14), dp(15), dp(16))
        }
        panel.addView(label("NATAL DE 2027 · IMVU", 10f, 0xFFB9A06A.toInt(), bold = true).apply { letterSpacing = 0.12f })
        panel.addView(label("Escolha seu presente", 28f, 0xFFF7EFDD.toInt(), bold = true).apply { setPadding(0, dp(5), 0, dp(6)) })
        panel.addView(label(natalLead(), 12.5f, 0xFFC8D2C5.toInt()).apply {
            setLineSpacing(0f, 1.35f)
            setPadding(0, 0, 0, dp(10))
        })

        val amount = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(withAlpha(cGold, .06f), 13, withAlpha(cGold, .35f))
            setPadding(dp(10), dp(9), dp(10), dp(9))
        }
        val coin = label("CR", 8.5f, 0xFF231A08.toInt(), bold = true).apply {
            gravity = Gravity.CENTER
            background = gradient(intArrayOf(0xFFF0D28C.toInt(), 0xFFB9914A.toInt()), 99)
        }
        amount.addView(coin, LinearLayout.LayoutParams(dp(27), dp(27)).apply { rightMargin = dp(8) })
        amount.addView(label("600", 21.5f, 0xFFF6E7C1.toInt(), bold = true), LinearLayout.LayoutParams(WRAP, WRAP).apply { rightMargin = dp(8) })
        amount.addView(label("CRÉDITOS · WISHLIST", 10.5f, 0xFFC3B083.toInt(), bold = true).apply { letterSpacing = 0.06f }, wpl(1f))
        panel.addView(amount, mpl(bottom = 10))

        val input = editField("Digite seu nick do IMVU")
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        input.filters = arrayOf(InputFilter.LengthFilter(64))
        input.imeOptions = EditorInfo.IME_ACTION_DONE
        if (natalInputText.isNotEmpty()) {
            natalBinding = true
            input.setText(natalInputText)
            natalBinding = false
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                natalInputText = s?.toString() ?: ""
                if (!natalBinding) natalOnInput()
            }
        })
        panel.addView(input, mpl(bottom = 10))

        val btn = label("Escolha um presente", 14f, 0xFF211908.toInt(), bold = true).apply {
            gravity = Gravity.CENTER
            background = gradient(intArrayOf(0xFFE6C98A.toInt(), 0xFFC19A52.toInt()), 13)
            setPadding(dp(10), dp(14), dp(10), dp(14))
            isClickable = true
            setOnClickListener { natalSubmit() }
        }
        panel.addView(btn, mpl())

        val wishWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        wishWrap.setPadding(0, dp(13), 0, 0)
        val wishHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val wishTitle = label("Wishlist", 13f, 0xFFF4EAD2.toInt(), bold = true)
        val wishMeta = label("", 10.5f, 0xFFA9B8AA.toInt()).apply {
            gravity = Gravity.END
            setLineSpacing(0f, 1.2f)
        }
        wishHead.addView(wishTitle, wpl(1f))
        wishHead.addView(wishMeta, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(8) })
        wishWrap.addView(wishHead, mpl(bottom = 8))
        val wishBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wishWrap.addView(wishBox)
        panel.addView(wishWrap, mpl())

        val loading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        loading.setPadding(0, dp(11), 0, 0)
        val spinner = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            indeterminateTintList = ColorStateList.valueOf(cGold)
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(8) }
        }
        loading.addView(spinner)
        val loadingText = label("Lendo a wishlist…", 12.5f, 0xFFC8D2C5.toInt())
        loading.addView(loadingText, wpl(1f))
        panel.addView(loading, mpl())

        val error = label("", 12.5f, 0xFFFFB3C1.toInt()).apply {
            background = rounded(withAlpha(cBad, .09f), 12, withAlpha(cBad, .4f))
            setPadding(dp(11), dp(9), dp(11), dp(9))
            visibility = View.GONE
            setLineSpacing(0f, 1.25f)
        }
        panel.addView(error, mpl(top = 10))

        val success = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(withAlpha(cOk, .10f), 12, withAlpha(cOk, .4f))
            setPadding(dp(11), dp(9), dp(11), dp(11))
            visibility = View.GONE
        }
        val successText = label("Presente enviado!", 13.5f, 0xFF9DF3D2.toInt(), bold = true)
        val successCode = label("", 11f, 0xFF9DF3D2.toInt(), mono = true).apply {
            alpha = 0.9f
            setPadding(0, dp(4), 0, 0)
        }
        success.addView(successText, mpl())
        success.addView(successCode, mpl())
        panel.addView(success, mpl(top = 10))

        panel.addView(
            label(
                "O bot só envia um item que já esteja na wishlist da conta e que custe até 600 créditos. Se não houver nenhum item elegível, o envio é bloqueado. 1 resgate por nick a cada 24h; outras pessoas na mesma rede ou navegador podem resgatar normalmente. O IMVU pode aplicar limites. Sujeito à disponibilidade de saldo.",
                11f, 0xFF93A396.toInt()
            ).apply {
                setLineSpacing(0f, 1.4f)
                setPadding(0, dp(12), 0, 0)
            }
        )
        natal.addView(panel, mpl())
        col.addView(natal, mpl(bottom = 12))

        col.addView(
            buildNatalRule("01", "Digite seu nick", "Use o nick da conta IMVU. Contas Guest_ podem digitar com ou sem o prefixo."),
            mpl(bottom = 8)
        )
        col.addView(
            buildNatalRule("02", "Escolha um presente", "A conta precisa ter um item de até 600 créditos na wishlist. O bot compra e envia."),
            mpl(bottom = 8)
        )
        col.addView(
            buildNatalRule("03", "Volte em 24h", "O mesmo nick só resgata de novo no dia seguinte. Outras contas na mesma rede podem resgatar.")
        )

        nv = NatalViews(input, btn, wishWrap, wishTitle, wishMeta, wishBox, loading, loadingText, error, success, successText, successCode)
        refreshNatal()
        return scroll
    }

    private fun natalLead(): CharSequence {
        val sb = SpannableStringBuilder("Digite seu nick e escolha ")
        val b = SpannableString("1 presente de até 600 créditos")
        b.setSpan(ForegroundColorSpan(0xFFF1DFB3.toInt()), 0, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        b.setSpan(StyleSpan(Typeface.BOLD), 0, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append(b).append(" da sua wishlist. O bot compra e envia direto para a sua conta do IMVU.")
        return sb
    }

    private fun buildNatalRule(num: String, title: String, desc: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(0x8C0E2419.toInt(), 13, withAlpha(cGold, .18f))
            setPadding(dp(11), dp(9), dp(11), dp(9))
        }
        row.addView(
            label(num, 11f, cGold, bold = true).apply { letterSpacing = 0.05f },
            LinearLayout.LayoutParams(dp(24), WRAP)
        )
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(label(title, 12.5f, 0xFFF1E7CF.toInt(), bold = true), mpl())
        col.addView(label(desc, 11.5f, 0xFFA4B3A6.toInt()).apply { setLineSpacing(0f, 1.2f) }, mpl())
        row.addView(col, wpl(1f))
        return row
    }

    private fun refreshNatal() {
        val d = nv ?: return
        if (tab != "presente") return

        d.loading.visibility = if (natalLoading.isNotEmpty()) View.VISIBLE else View.GONE
        d.loadingText.text = natalLoading.ifEmpty { "Lendo a wishlist…" }
        d.error.text = natalError
        d.error.visibility = if (natalError.isNotEmpty()) View.VISIBLE else View.GONE

        val res = natalResult
        if (res != null && res.optBoolean("ok")) {
            d.success.visibility = View.VISIBLE
            d.successText.text = res.optString("message").ifBlank { "Presente enviado!" }
            val tx = res.optString("transactionId")
            d.successCode.text = if (tx.isNotEmpty()) "Código do envio: $tx" else ""
            d.successCode.visibility = if (tx.isNotEmpty()) View.VISIBLE else View.GONE
        } else {
            d.success.visibility = View.GONE
        }

        val w = natalWishlist
        if (w == null) {
            d.wishWrap.visibility = View.GONE
            d.wishBox.removeAllViews()
        } else {
            d.wishWrap.visibility = View.VISIBLE
            val items = w.optJSONArray("items") ?: JSONArray()
            val maxCredits = w.optInt("maxCredits", 600)
            val disp = visibleName(
                w.optString("displayName"),
                w.optString("username").ifBlank { natalWishlistNick }.ifBlank { natalLastNick }
            )
            d.wishTitle.text = "Wishlist de $disp"
            d.wishMeta.text = if (items.length() > 0) {
                "${items.length()} ${if (items.length() == 1) "item" else "itens"} de até $maxCredits créditos. Escolha 1."
            } else {
                "Nenhum item de até $maxCredits créditos na wishlist."
            }
            d.wishBox.removeAllViews()
            var i = 0
            while (i < items.length()) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (c in 0 until 2) {
                    val idx = i + c
                    if (idx < items.length()) {
                        row.addView(
                            buildNatalItem(items.optJSONObject(idx)),
                            LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (c == 0) rightMargin = dp(9) }
                        )
                    } else {
                        row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { if (c == 0) rightMargin = dp(9) })
                    }
                }
                d.wishBox.addView(row, mpl(bottom = 9))
                i += 2
            }
        }

        val busy = natalBusy
        d.btn.isEnabled = !(busy || natalSelected.isEmpty())
        d.btn.text = when {
            busy -> "Enviando..."
            natalSelected.isNotEmpty() -> "Enviar presente"
            else -> "Escolha um presente"
        }
        d.btn.alpha = if (d.btn.isEnabled) 1f else 0.72f
    }

    private fun buildNatalItem(it: JSONObject?): View {
        val id = it?.optString("id").orEmpty()
        val selected = id.isNotEmpty() && id == natalSelected
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = rounded(
                if (selected) 0x24D8B56D else 0x09FFFFFF,
                12,
                if (selected) cGold else withAlpha(cGold, .18f)
            )
            isClickable = true
            setOnClickListener { natalSelect(id) }
        }
        val img = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { rightMargin = dp(9) }
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF0B1711.toInt())
            clipRounded(this, 8)
        }
        ImageLoader.load(img, it?.optString("image"), 160)
        row.addView(img)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val name = label(it?.optString("name").orEmpty().ifBlank { "Presente" }, 11.5f, 0xFFF1E9D8.toInt(), bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val price = label("${it?.optInt("price", 0) ?: 0} créditos", 10.5f, cGold, bold = true)
        col.addView(name, mpl())
        col.addView(price, mpl(top = 2))
        row.addView(col, wpl(1f))
        return row
    }

    private fun natalClean(v: String?): String = (v ?: "").replace(Regex("^@+"), "").trim().take(64)

    private fun natalOnInput() {
        val nick = natalClean(natalInputText)
        natalLastNick = nick
        natalWishlist = null
        natalWishlistNick = ""
        natalSelected = ""
        natalResult = null
        natalError = ""
        natalLoading = ""
        natalTimer?.let { ui.removeCallbacks(it) }
        natalTimer = null
        refreshNatal()
        if (nick.length >= 2) {
            val r = Runnable {
                natalTimer = null
                natalLoadWishlist(nick)
            }
            natalTimer = r
            ui.postDelayed(r, 600L)
        }
    }

    private fun natalLoadWishlist(nick: String) {
        val clean = natalClean(nick)
        if (clean.isEmpty()) return
        natalLastNick = clean
        natalError = ""
        natalResult = null
        natalLoading = "Lendo a wishlist..."
        refreshNatal()
        try {
            ChristmasGift.wishlist(clean)
        } catch (_: Exception) {
            natalLoading = ""
            natalError = "Ponte indisponível. Atualize o app."
            refreshNatal()
        }
    }

    private fun natalSubmit() {
        val nick = natalClean(natalInputText).ifEmpty { natalLastNick }
        if (nick.isEmpty()) {
            natalError = "Digite seu nick do IMVU."
            refreshNatal()
            nv?.input?.requestFocus()
            return
        }
        if (natalBusy) return
        val w = natalWishlist
        if (w == null || natalWishlistNick != nick || natalSelected.isEmpty()) {
            natalLoadWishlist(nick)
            return
        }
        natalBusy = true
        natalError = ""
        natalLoading = "Enviando seu presente..."
        refreshNatal()
        try {
            ChristmasGift.claim(nick, natalSelected)
        } catch (_: Exception) {
            natalBusy = false
            natalLoading = ""
            natalError = "Ponte indisponível. Atualize o app."
            refreshNatal()
        }
    }

    private fun natalSelect(id: String) {
        natalSelected = id
        natalError = ""
        refreshNatal()
    }

    private fun handleNatalEvent(e: JSONObject) {
        val kind = e.optString("kind")
        val d = e.optJSONObject("data") ?: JSONObject()
        if (kind == "wishlist") {
            natalLoading = ""
            val cur = natalClean(natalInputText)
            val want = natalLastNick.ifEmpty { cur }
            val evtNick = d.optString("nick")
            if (evtNick.isNotEmpty() && want.isNotEmpty() && !evtNick.equals(want, ignoreCase = true)) {
                refreshNatal()
                return
            }
            if (d.optBoolean("ok")) {
                natalWishlist = d
                natalWishlistNick = evtNick.ifEmpty { cur }
                natalSelected = d.optJSONArray("items")?.optJSONObject(0)?.optString("id").orEmpty()
                natalLastNick = natalWishlistNick
                natalError = ""
                natalResult = null
                val maxCredits = d.optInt("maxCredits", 600)
                if ((d.optJSONArray("items")?.length() ?: 0) == 0) {
                    natalError = "Essa conta não tem nenhum presente de até $maxCredits créditos na wishlist. Não dá para enviar."
                }
                refreshNatal()
            } else {
                natalWishlist = null
                natalWishlistNick = ""
                natalSelected = ""
                natalError = d.optString("error").ifEmpty {
                    natalErrText(d.optString("code"), "Não consegui ler a wishlist agora. Tente novamente em instantes.")
                }
                refreshNatal()
            }
        } else if (kind == "claim") {
            natalBusy = false
            natalLoading = ""
            if (d.optBoolean("ok")) {
                val msg = d.optString("message").ifBlank { "Presente enviado!" }
                natalWishlist = null
                natalSelected = ""
                natalWishlistNick = ""
                natalError = ""
                natalResult = JSONObject().put("ok", true).put("message", msg).put("transactionId", d.optString("transactionId"))
            } else {
                var msg = d.optString("error").ifEmpty {
                    natalErrText(d.optString("code"), "Não consegui enviar o presente agora. Tente novamente.")
                }
                if (d.optString("code") == "unknown" && d.optString("transactionId").isNotEmpty()) {
                    msg += " " + d.optString("transactionId")
                }
                natalError = msg
            }
            refreshNatal()
        }
    }

    private fun natalErrText(code: String, fallback: String): String = when (code) {
        "already_claimed" -> "Você já resgatou nas últimas 24 horas. Volte amanhã."
        "no_balance" -> "O presente está temporariamente indisponível: o bot ainda não tem saldo. Tente novamente mais tarde."
        "not_found" -> "Nick não encontrado no IMVU. Confira o nick e tente de novo."
        "invalid_nick" -> "Digite um nick válido."
        "lookup_failed" -> "Não consegui consultar a wishlist agora. Tente novamente em instantes."
        "wallet_unavailable" -> "Não consegui conferir o saldo do bot agora. Tente novamente em instantes."
        "wishlist_unavailable" -> "Não consegui consultar a wishlist agora. Tente novamente em instantes."
        "persistence_unavailable" -> "Não consegui salvar o controle do presente agora. Tente novamente em instantes."
        "busy" -> "Calma! Aguarde alguns segundos e tente de novo."
        "rate_limited" -> "Calma! Aguarde alguns segundos e tente de novo."
        "budget" -> "O limite de presentes de hoje foi atingido. Volte amanhã."
        "wishlist_empty" -> "Essa conta não tem nenhum presente de até 600 créditos na wishlist. Adicione um item elegível e tente de novo."
        "product_not_allowed" -> "Esse presente não está na wishlist ou passa do limite de 600 créditos. Escolha outro item."
        "gift_unavailable" -> "O IMVU não liberou esse presente agora. Tente outro item da wishlist ou volte mais tarde."
        "gift_invalid" -> "Esse item da wishlist não pode ser enviado agora. Tente outro presente."
        "gift_failed" -> "O IMVU recusou o envio do presente agora. Tente outro item ou volte mais tarde."
        "email_verification" -> "O destinatário precisa verificar o e-mail no IMVU antes de receber créditos. Peça para ele confirmar o e-mail e tente de novo."
        "recipient_unavailable" -> "O IMVU não está liberando o recebimento para essa conta agora. Tente mais tarde ou use outro nick."
        "limit" -> "O IMVU limitou a transferência agora. Tente novamente mais tarde."
        "two_factor" -> "O envio está bloqueado por 2FA no bot. O dono precisa ajustar."
        "auth_failed" -> "O IMVU recusou as credenciais do bot. O dono precisa conferir a senha."
        "disabled" -> "O presente está desativado no momento."
        "transfer_failed" -> "Não consegui enviar o presente agora. Tente novamente mais tarde."
        "unknown" -> "Não consegui confirmar o envio. Se o presente não aparecer, fale com o dono e informe o código."
        else -> fallback
    }

    // ---------------- aba Ajustes ----------------

    private fun buildAjustes(): View {
        val scroll = ScrollView(this).apply { isFillViewport = false }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(24))
        }
        scroll.addView(col, FrameLayout.LayoutParams(MATCH, WRAP))

        val card = card()
        card.addView(label("Ajustes", 20f, cTxt, bold = true))
        card.addView(label("conexão e atualização", 12.5f, cMut).apply { setPadding(0, dp(3), 0, dp(10)) })
        card.addView(button("Ver status", false) { showStatusOutput() }, mpl(bottom = 9))
        card.addView(button("Verificar atualização", true) { requestUpdate() }, mpl(bottom = 4))
        val out = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(out, mpl(top = 8))
        col.addView(card, mpl(bottom = 12))

        av = AjustesViews(out)
        refreshAjustes()
        return scroll
    }

    private fun showStatusOutput() {
        statusJson = try { JSONObject(Tracker.status().toString()) } catch (_: Exception) { null }
        updateData = null
        refreshAjustes()
    }

    private fun requestUpdate() {
        statusJson = null
        updateData = JSONObject().put("pending", true)
        refreshAjustes()
        Updater.check(this) { res ->
            runOnUiThread { if (!isFinishing && !isDestroyed) handleUpdateEvent(res) }
        }
    }

    private fun handleUpdateEvent(d: JSONObject) {
        updateData = d
        statusJson = null
        refreshAjustes()
        if (d.optBoolean("update", false)) showUpdateModal(d)
    }

    private fun refreshAjustes() {
        val v = av ?: return
        if (tab != "ajustes") return
        v.out.removeAllViews()
        val s = statusJson
        if (s != null) {
            val room = s.optString("room").ifEmpty { "-" }
            val roomName = s.optString("roomName")
            val text = buildString {
                append("versão: ").append(s.optString("version", "-")).append('\n')
                append("conectado: ").append(if (s.optBoolean("loggedIn")) "sim" else "nao").append('\n')
                append("canal IMQ: ").append(if (s.optBoolean("imq")) "ativo" else "reconectando").append('\n')
                append("alvo: ").append(s.optString("targetNick", "").ifEmpty { "-" }).append('\n')
                append("sala: ").append(room).append(if (roomName.isNotEmpty()) " $roomName" else "").append('\n')
                append("ocupantes: ").append(s.optInt("occupants", 0))
            }
            v.out.addView(
                label(text, 12.5f, cTxt, mono = true).apply {
                    background = rounded(cPanel2, 12, cLine)
                    setPadding(dp(11), dp(10), dp(11), dp(10))
                    setLineSpacing(0f, 1.3f)
                },
                mpl()
            )
        }
        val u = updateData
        if (u != null) {
            when {
                u.optBoolean("pending", false) -> {
                    v.out.addView(label("consultando…", 13f, cMut))
                }
                u.optBoolean("update", false) -> {
                    v.out.addView(
                        badge("ATUALIZAÇÃO DISPONÍVEL", cOk, 10.5f),
                        LinearLayout.LayoutParams(WRAP, WRAP).apply { bottomMargin = dp(8) }
                    )
                    v.out.addView(label("versão ${u.optInt("versionCode")}", 13f, cMut), mpl(bottom = 8))
                    addNotes(v.out, u)
                    v.out.addView(button("Baixar e instalar", true) { doUpdate(u.optString("url")) }, mpl(top = 10))
                }
                u.optBoolean("ok", false) -> {
                    v.out.addView(label("você já está na última versão", 13f, cMut), mpl(bottom = 8))
                    addNotes(v.out, u)
                }
                else -> {
                    v.out.addView(label("sem novidades: ${u.optString("error")}", 13f, cMut))
                }
            }
        }
    }

    private fun addNotes(box: LinearLayout, d: JSONObject) {
        val notes = notesText(d.opt("notes"))
        if (notes.isEmpty()) return
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(withAlpha(cAcc, .08f), 12, cLine2)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        wrap.addView(
            label("O QUE FOI CORRIGIDO", 10f, cAcc2, bold = true).apply { letterSpacing = 0.05f },
            mpl(bottom = 6)
        )
        wrap.addView(
            label(notes, 12.5f, 0xFFD6E0FF.toInt()).apply { setLineSpacing(0f, 1.25f) },
            mpl()
        )
        box.addView(wrap, mpl(bottom = 8))
    }

    private fun notesText(v: Any?): String {
        val raw = when (v) {
            null, JSONObject.NULL -> ""
            is JSONArray -> {
                val parts = ArrayList<String>()
                for (i in 0 until v.length()) {
                    val s = v.optString(i, "")
                    if (s.isNotEmpty()) parts.add(s)
                }
                parts.joinToString("\n")
            }
            is JSONObject -> v.optString("value", "").ifEmpty { v.optString("body", "") }
            else -> v.toString()
        }
        return raw.trim()
    }

    // ---------------- atualizacao / APK ----------------

    private fun notifyUpdate(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        updStatusView?.text = msg
    }

    private fun setUpdatingUi(busy: Boolean) {
        updButton?.let {
            it.isEnabled = !busy
            it.alpha = if (busy) 0.7f else 1f
            it.text = if (busy) "Baixando..." else "Baixar e instalar"
        }
    }

    private fun doUpdate(url: String) {
        if (updating) return
        if (url.isBlank()) return
        updating = true
        downloadInFlight = true
        setUpdatingUi(true)
        notifyUpdate("baixando atualização...")
        Updater.download(this, url) { file ->
            runOnUiThread {
                downloadInFlight = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (file == null) {
                    updating = false
                    setUpdatingUi(false)
                    notifyUpdate("falha no download ou assinatura inválida")
                } else {
                    installApk(file)
                }
            }
        }
    }

    private fun installApk(apk: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            pendingApk = apk
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                )
                notifyUpdate("libere instalar apps desconhecidos e volte ao app")
            } catch (e: Exception) {
                pendingApk = null
                updating = false
                setUpdatingUi(false)
                notifyUpdate("erro ao abrir configurações: ${e.message}")
            }
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
            val i = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
        } catch (e: Exception) {
            updating = false
            setUpdatingUi(false)
            notifyUpdate("erro ao abrir instalador: ${e.message}")
        }
    }

    // ---------------- modais ----------------

    private fun showSheet(build: (LinearLayout) -> Unit) {
        modalOverlay.removeAllViews()
        val scroll = ScrollView(this).apply { isFillViewport = false }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradient(
                intArrayOf(0xFF131B2E.toInt(), 0xFF090D17.toInt()),
                18, GradientDrawable.Orientation.TOP_BOTTOM, cLine2
            )
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        build(panel)
        scroll.addView(panel, FrameLayout.LayoutParams(MATCH, WRAP))
        val w = minOf(resources.displayMetrics.widthPixels - dp(36), dp(520)).coerceAtLeast(dp(240))
        modalOverlay.addView(
            scroll,
            FrameLayout.LayoutParams(w, MATCH, Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(24)
                bottomMargin = dp(24)
            }
        )
        modalOverlay.visibility = View.VISIBLE
    }

    private fun hideModal() {
        if (!::modalOverlay.isInitialized) return
        modalOverlay.visibility = View.GONE
        modalOverlay.removeAllViews()
        modalKind = ""
        updStatusView = null
        updButton = null
        loginMsgView = null
    }

    private fun showLoginModal(msg: String) {
        val text = msg.ifBlank { "informe a conta e a senha da sua conta IMVU (ficam cifradas no aparelho)" }
        if (modalKind == "login" && modalOverlay.visibility == View.VISIBLE) {
            loginMsgView?.text = text
            return
        }
        modalKind = "login"
        showSheet { panel ->
            panel.addView(label("Conectar", 20f, cTxt, bold = true), mpl(bottom = 4))
            val m = label(text, 13f, cMut).apply { setLineSpacing(0f, 1.25f) }
            loginMsgView = m
            panel.addView(m, mpl(bottom = 12))
            val u = editField("avatar / e-mail")
            val p = editField("senha", password = true)
            panel.addView(u, mpl(bottom = 10))
            panel.addView(p, mpl(bottom = 12))
            panel.addView(button("Conectar", true) {
                try {
                    Tracker.setCredentials(u.text.toString().trim(), p.text.toString())
                } catch (_: Exception) {
                }
                hideModal()
            })
        }
    }

    private fun showUpdateModal(d: JSONObject) {
        modalKind = "update"
        showSheet { panel ->
            panel.addView(label("Atualização disponível", 20f, cTxt, bold = true), mpl(bottom = 4))
            panel.addView(label("versão ${d.optInt("versionCode")}", 12.5f, cMut), mpl(bottom = 10))
            addNotes(panel, d)
            val st = label("", 12f, cMut).apply { setPadding(0, dp(2), 0, dp(10)) }
            updStatusView = st
            panel.addView(st, mpl())
            val b = button("Baixar e instalar", true) { doUpdate(d.optString("url")) }
            updButton = b
            panel.addView(b)
            setUpdatingUi(updating)
        }
    }

    private fun showPersonModal(p: JSONObject) {
        modalKind = "person"
        showSheet { panel ->
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            head.addView(
                label(visibleName(p.optString("display_name"), p.optString("username")), 18f, cTxt, bold = true),
                wpl(1f)
            )
            head.addView(closeButton())
            panel.addView(head, mpl(bottom = 8))
            panel.addView(
                label("${p.optString("username")} · cid ${p.optString("cid")}", 12f, cMut, mono = true),
                mpl(bottom = 10)
            )
            val avatar = p.optString("avatar")
            val render = p.optString("render")
            if (avatar.isNotEmpty()) {
                val iv = ImageView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(MATCH, dp(200))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(0xFF0B1220.toInt())
                    clipRounded(this, 12)
                }
                ImageLoader.load(iv, avatar, 480)
                panel.addView(iv, mpl(bottom = 6))
                panel.addView(label("foto no jogo", 11f, cMut), mpl(bottom = 10))
            }
            if (render.isNotEmpty()) {
                val iv = ImageView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(MATCH, dp(220))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(0xFF0B1220.toInt())
                    clipRounded(this, 12)
                }
                ImageLoader.load(iv, render, 480)
                panel.addView(iv, mpl(bottom = 6))
                panel.addView(label("avatar 3D", 11f, cMut))
            }
        }
    }

    private fun closeButton(): TextView = label("✕", 16f, cTxt).apply {
        gravity = Gravity.CENTER
        background = rounded(0x14FFFFFF, 11, cLine)
        isClickable = true
        setOnClickListener { hideModal() }
        layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
    }

    // ---------------- permissoes ----------------

    private fun askNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                notifPerm.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun askBatteryExemption() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val dg = getSystemService(android.os.PowerManager::class.java)
                if (dg != null && !dg.isIgnoringBatteryOptimizations(packageName)) {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
    }

    // ---------------- helpers de UI ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun withAlpha(color: Int, alpha: Float): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0f, 1f) * 255f).toInt() shl 24)

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null, strokeDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (strokeColor != null) setStroke(dp(strokeDp.toInt()).coerceAtLeast(1), strokeColor)
        }

    private fun gradient(
        colors: IntArray,
        radiusDp: Int,
        orientation: GradientDrawable.Orientation = GradientDrawable.Orientation.TL_BR,
        strokeColor: Int? = null,
        strokeDp: Float = 1f
    ): GradientDrawable = GradientDrawable(orientation, colors).apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != null) setStroke(dp(strokeDp.toInt()).coerceAtLeast(1), strokeColor)
    }

    private fun oval(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun clipRounded(view: View, radiusDp: Int) {
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, dp(radiusDp).toFloat())
            }
        }
        view.clipToOutline = true
    }

    private fun label(
        text: CharSequence,
        sizeSp: Float = 14f,
        color: Int = cTxt,
        bold: Boolean = false,
        mono: Boolean = false
    ): TextView = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        includeFontPadding = false
        val base = if (mono) Typeface.MONOSPACE else Typeface.DEFAULT
        typeface = if (bold) Typeface.create(base, Typeface.BOLD) else base
    }

    private fun badge(text: String, color: Int, sizeSp: Float = 10f): TextView =
        label(text, sizeSp, color, bold = true).apply {
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = rounded(withAlpha(color, .10f), 99, withAlpha(color, .42f))
        }

    private fun card(border: Int? = null, bg: Int = cPanel): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(bg, 18, border ?: 0xFF1E2C47.toInt())
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

    private fun sectionTitle(text: String): TextView =
        label(text.uppercase(), 12.5f, 0xFFD6E0FF.toInt(), bold = true).apply { letterSpacing = 0.045f }

    private fun button(text: String, primary: Boolean, onClick: () -> Unit): TextView =
        label(text, 14f, if (primary) Color.WHITE else cMut, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(13), dp(10), dp(13))
            background = if (primary) {
                gradient(intArrayOf(cAcc, 0xFF3F7DFF.toInt()), 12)
            } else {
                rounded(Color.TRANSPARENT, 12, cLine2)
            }
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun editField(hint: String, value: String = "", password: Boolean = false): EditText =
        EditText(this).apply {
            this.hint = hint
            textSize = 15f
            setTextColor(cTxt)
            setHintTextColor(cMut)
            background = rounded(0xFF070B14.toInt(), 12, cLine2)
            setPadding(dp(13), dp(12), dp(13), dp(12))
            isSingleLine = true
            inputType = if (password) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            imeOptions = EditorInfo.IME_ACTION_DONE
            if (value.isNotEmpty()) setText(value)
        }

    private fun mpl(height: Int = WRAP, top: Int = 0, bottom: Int = 0, left: Int = 0, right: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(MATCH, height).apply { setMargins(dp(left), dp(top), dp(right), dp(bottom)) }

    private fun wpl(
        weight: Float = 1f,
        height: Int = WRAP,
        top: Int = 0,
        bottom: Int = 0,
        left: Int = 0,
        right: Int = 0
    ): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, height, weight).apply { setMargins(dp(left), dp(top), dp(right), dp(bottom)) }

    private fun nowTime(): String = timeOf(System.currentTimeMillis())

    private fun timeOf(ts: Long): String = try {
        SimpleDateFormat("HH:mm:ss", Locale("pt", "BR")).format(Date(ts))
    } catch (_: Exception) {
        ""
    }
}
