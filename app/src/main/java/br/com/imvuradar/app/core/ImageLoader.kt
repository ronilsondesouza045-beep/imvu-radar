package br.com.imvuradar.app.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import br.com.imvuradar.app.App
import br.com.imvuradar.app.Config
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Carrega imagens (avatares, capas de sala, wishlist, arte do Natal) fora da
 * UI thread e guarda em cache de memoria. Tenta primeiro a sessao do IMVU
 * (CDN protegido) e, se nao decodificar, tenta o GET publico.
 */
object ImageLoader {

    private val cache = object : LruCache<String, Bitmap>(14 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val pool = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "radar-img").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val plain = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .build()

    fun load(view: ImageView, url: String?, maxSide: Int = 480) {
        val u = url?.trim().orEmpty()
        if (u.isEmpty()) {
            view.tag = null
            view.setImageDrawable(null)
            return
        }
        val key = "$maxSide|$u"
        view.tag = key
        val hit = cache.get(key)
        if (hit != null) {
            view.setImageBitmap(hit)
            return
        }
        view.setImageDrawable(null)
        pool.execute {
            val bmp = decode(fetch(u, authed = true), maxSide) ?: decode(fetch(u, authed = false), maxSide)
            if (bmp != null) {
                cache.put(key, bmp)
                main.post { if (view.tag == key) view.setImageBitmap(bmp) }
            }
        }
    }

    fun loadAsset(view: ImageView, assetPath: String, maxSide: Int = 900) {
        val key = "asset|$maxSide|$assetPath"
        view.tag = key
        val hit = cache.get(key)
        if (hit != null) {
            view.setImageBitmap(hit)
            return
        }
        view.setImageDrawable(null)
        pool.execute {
            val bytes = try {
                App.ctx.assets.open(assetPath).use { it.readBytes() }
            } catch (_: Exception) {
                null
            }
            val bmp = decode(bytes, maxSide)
            if (bmp != null) {
                cache.put(key, bmp)
                main.post { if (view.tag == key) view.setImageBitmap(bmp) }
            }
        }
    }

    private fun fetch(url: String, authed: Boolean): ByteArray? {
        return try {
            if (authed) {
                Tracker.api.authGetBytes(url)?.takeIf { it.isNotEmpty() }
            } else {
                val req = Request.Builder().url(url).header("User-Agent", Config.UA).build()
                plain.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null else resp.body?.bytes()
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun decode(bytes: ByteArray?, maxSide: Int): Bitmap? {
        if (bytes == null || bytes.isEmpty()) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            var sample = 1
            while (w / sample > maxSide || h / sample > maxSide) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Throwable) {
            null
        }
    }
}
