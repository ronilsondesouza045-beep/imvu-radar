package br.com.imvuradar.app

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import br.com.imvuradar.app.core.ChristmasGift
import br.com.imvuradar.app.core.Tracker
import br.com.imvuradar.app.service.TrackerService
import br.com.imvuradar.app.update.Updater
import org.json.JSONObject
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private var pendingApk: File? = null

    private val ui = Handler(Looper.getMainLooper())
    private val pendingEvents = ArrayList<JSONObject>()
    @Volatile private var pageReady = false

    // Interface propria do app, embutida no APK (assets/web). Nao carrega site externo.
    private val localUiUrl = "https://appassets.androidplatform.net/assets/web/index.html"

    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /**
     * Eventos (update, track_*, log...) podem chegar antes da pagina terminar de
     * carregar. Ficam numa fila curta e sao entregues assim que a pagina fica
     * pronta - garante o aviso de atualizacao (com o que foi corrigido) na tela.
     */
    private fun dispatchEvent(evt: JSONObject) {
        ui.post {
            if (!pageReady) {
                synchronized(pendingEvents) {
                    if (pendingEvents.size >= 60) pendingEvents.removeAt(0)
                    pendingEvents.add(evt)
                }
                return@post
            }
            evalEvent(evt)
        }
    }

    private fun evalEvent(evt: JSONObject) {
        try {
            web.evaluateJavascript("window.__radarEvent && window.__radarEvent($evt)", null)
        } catch (_: Exception) {
        }
    }

    private fun flushEvents() {
        ui.post {
            pageReady = true
            val copy = synchronized(pendingEvents) {
                val c = ArrayList(pendingEvents)
                pendingEvents.clear()
                c
            }
            for (e in copy) evalEvent(e)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        web = WebView(this)
        setContentView(web)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            // assets locais: sem cache velho entre atualizacoes do APK
            cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
            userAgentString = Config.UA
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                val local = loader.shouldInterceptRequest(req.url)
                if (local != null) return local
                // So os arquivos internos do APK podem virar pagina/documento.
                // Imagens/recursos externos continuam passando; navegacao externa nunca.
                if (req.isForMainFrame) {
                    return WebResourceResponse(
                        "text/plain", "utf-8", 403, "Bloqueado",
                        emptyMap(), java.io.ByteArrayInputStream(ByteArray(0))
                    )
                }
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean = true

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                pageReady = false
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                flushEvents()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    try {
                        view.loadUrl(localUiUrl)
                    } catch (_: Exception) {
                    }
                }
            }
        }
        web.addJavascriptInterface(Bridge(), "Radar")

        Tracker.listener = { evt -> dispatchEvent(evt) }
        ChristmasGift.listener = { evt -> dispatchEvent(evt) }
        ChristmasGift.start()

        // abre direto a interface propria embutida no APK (sem pagina externa)
        web.loadUrl(localUiUrl)

        askNotifications()
        askBatteryExemption()

        // auto-update: consulta a release mais nova no launch (respeita a fila da pagina)
        Updater.check(this) { res ->
            dispatchEvent(JSONObject().put("type", "update").put("data", res))
        }
    }

    override fun onResume() {
        super.onResume()
        Tracker.start()
        // app em primeiro plano: rearma o servico (Android 15+ pode ter parado o FGS)
        TrackerService.start(this)
        // voltou da tela de "instalar apps desconhecidos": instala o APK baixado
        val apk = pendingApk
        if (apk != null && apk.exists() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls())
        ) {
            pendingApk = null
            installApk(apk)
        }
    }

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

    fun doUpdate(url: String) {
        pushToast("baixando atualização...")
        Updater.download(this, url) { file ->
            runOnUiThread {
                if (file == null) {
                    pushToast("falha no download ou assinatura inválida")
                    return@runOnUiThread
                }
                installApk(file)
            }
        }
    }

    private fun installApk(apk: File) {
        // Android exige permissao explicita para instalar APK fora da loja.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            pendingApk = apk
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                )
                pushToast("libere instalar apps desconhecidos e volte ao app")
            } catch (e: Exception) {
                pushToast("erro ao abrir configurações: ${e.message}")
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
            pushToast("erro ao abrir instalador: ${e.message}")
        }
    }

    private fun pushToast(msg: String) {
        dispatchEvent(JSONObject().put("type", "log").put("msg", msg))
    }

    inner class Bridge {

        @JavascriptInterface
        fun where(nick: String): String {
            Tracker.where(nick)
            return "queued"
        }

        @JavascriptInterface
        fun track(nick: String): String {
            Tracker.track(nick)
            return "queued"
        }

        @JavascriptInterface
        fun stopTrack(): String {
            Tracker.stopTrack()
            return "ok"
        }

        /** abre link externo (a WebView bloqueia navegacao interna) */
        @JavascriptInterface
        fun openLink(url: String): String {
            if (url.isBlank()) return "ok"
            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
            }
            return "ok"
        }

        @JavascriptInterface
        fun status(): String = Tracker.status().toString()

        /** aba Presente (Natal 2027): wishlist e envio do presente pela conta tropinha2 */
        @JavascriptInterface
        fun natalWishlist(nick: String): String {
            ChristmasGift.wishlist(nick)
            return "queued"
        }

        @JavascriptInterface
        fun natalClaim(nick: String, productId: String): String {
            ChristmasGift.claim(nick, productId)
            return "queued"
        }

        @JavascriptInterface
        fun natalStatus(): String = ChristmasGift.status().toString()

        /** render do IMVU com sessao -> data URI (imagens do imvu pedem login) */
        @JavascriptInterface
        fun fetchImage(url: String, cb: String) {
            if (url.isBlank()) return
            Thread {
                val data = try {
                    val bytes = Tracker.api.authGetBytes(url)
                    if (bytes == null) "" else "data:image/png;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                } catch (e: Exception) {
                    ""
                }
                runOnUiThread {
                    try {
                        web.evaluateJavascript(
                            "window.__radarImage && window.__radarImage('${cb.replace("'", "")}','${data}')",
                            null
                        )
                    } catch (_: Exception) {
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun hasCredentials(): String = Tracker.hasCredentials().toString()

        @JavascriptInterface
        fun setCredentials(user: String, pass: String): String {
            Tracker.setCredentials(user, pass)
            return "ok"
        }

        @JavascriptInterface
        fun checkUpdate(): String {
            Updater.check(this@MainActivity) { res ->
                dispatchEvent(JSONObject().put("type", "update").put("data", res))
            }
            return "checking"
        }

        @JavascriptInterface
        fun installUpdate(url: String): String {
            doUpdate(url)
            return "ok"
        }
    }
}
