package com.kevintv.firetv

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.io.ByteArrayInputStream

/**
 * One full-screen activity: the Kevin TV web page (same HTML/CSS/JS as the browser version) in a
 * transparent WebView, with the native video player underneath it.
 *
 * The page is served from app assets under a private https origin; its /api and /img requests are
 * answered in-process (Api, Images) instead of by the web app's Python server.
 */
class MainActivity : Activity() {
    companion object {
        const val ORIGIN = "https://appassets.androidplatform.net"
        private const val HOST = "appassets.androidplatform.net"
        private val MIME = mapOf("html" to "text/html", "js" to "application/javascript", "css" to "text/css",
            "svg" to "image/svg+xml", "png" to "image/png", "json" to "application/json", "txt" to "text/plain")

        // App-wide state survives the activity being recreated.
        @Volatile private var inited = false
        lateinit var catalog: Catalog
        lateinit var epg: Epg
        lateinit var profiles: Profiles
        lateinit var images: Images
        lateinit var api: Api

        @Synchronized fun init(ctx: Context) {
            if (inited) return
            Config.init(ctx)
            catalog = Catalog(ctx)
            epg = Epg(ctx, catalog)
            profiles = Profiles(ctx)
            images = Images(ctx)
            api = Api(catalog, epg, profiles)
            Thread({ catalog.load(); epg.start(); try { images.trim() } catch (_: Exception) {} }, "startup").start()
            inited = true
        }
    }

    private lateinit var web: WebView
    private lateinit var player: PlayerController
    private var pageReady = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        init(applicationContext)

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        val pv = PlayerView(this)
        pv.useController = false
        pv.isFocusable = false
        pv.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        pv.setShutterBackgroundColor(Color.BLACK)
        pv.visibility = View.GONE
        root.addView(pv, FrameLayout.LayoutParams(-1, -1))
        web = WebView(this)
        web.setBackgroundColor(Color.TRANSPARENT)
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        root.addView(web, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        player = PlayerController(this, pv)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            // index.html asks for a 1280px-wide viewport, so the page lays out like a desktop browser
            // window and is scaled to fill the TV (1.5x on 1080p), whatever the device's pixel density.
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            textZoom = 100
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        web.addJavascriptInterface(Bridge(), "Native")
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                Log.d("KevinTV-js", "${m.message()} (${m.sourceId()?.substringAfterLast('/')}:${m.lineNumber()})")
                return true
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                if (u.host != HOST) return null
                return try {
                    serve(request)
                } catch (e: Exception) {
                    Log.w("KevinTV", "Request failed: ${u.path} ${e.javaClass.simpleName} ${Config.redact(e.message)}")
                    json(Api.Resp(500, "{\"error\":\"server error\"}"))
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.host != HOST    // nothing leaves the app (no browser on the stick to hand links to)

            override fun onPageFinished(view: WebView, url: String) { pageReady = true }
        }
        web.loadUrl(if (Config.login != null) "$ORIGIN/" else "$ORIGIN/setup")
        web.requestFocus()
    }

    private fun serve(request: WebResourceRequest): WebResourceResponse {
        val u = request.url
        val path = u.path ?: "/"
        if (path.startsWith("/api/")) {
            return json(if (request.method == "GET") api.get(path.substring(5), u) else Api.Resp(405, "{\"error\":\"use the bridge\"}"))
        }
        if (path == "/img") return images.response(u.getQueryParameter("u"), u.getQueryParameter("hq") != null)
        var name = when (path) { "", "/" -> "index.html"; "/setup" -> "setup.html"; else -> path.trimStart('/') }
        if (name.contains("..")) name = "index.html"
        val stream = try { assets.open("web/$name") } catch (_: Exception) { name = "index.html"; assets.open("web/index.html") }
        val mime = MIME[name.substringAfterLast('.', "")] ?: "application/octet-stream"
        return WebResourceResponse(mime, "utf-8", 200, "OK", mapOf("Cache-Control" to "no-cache"), stream)
    }

    private fun json(r: Api.Resp): WebResourceResponse {
        val reason = when (r.code) { 200 -> "OK"; 404 -> "Not Found"; 503 -> "Service Unavailable"; else -> "Error" }
        return WebResourceResponse("application/json", "utf-8", r.code, reason, mapOf("Cache-Control" to "no-store"),
            ByteArrayInputStream(r.body.toByteArray(Charsets.UTF_8)))
    }

    /** Run JavaScript in the page (safe to call from any thread). */
    fun js(code: String, cb: ((String) -> Unit)? = null) {
        runOnUiThread { if (!isDestroyed) web.evaluateJavascript(code) { cb?.invoke(it ?: "null") } }
    }

    /** window.Native in the page. Called on a WebView thread, so anything touching views hops to the UI thread. */
    inner class Bridge {
        @JavascriptInterface fun post(path: String, body: String): String {
            val r = api.post(path, body)
            return "{\"s\":${r.code},\"b\":${r.body}}"
        }
        @JavascriptInterface fun play(json: String) = runOnUiThread { player.play(json) }
        @JavascriptInterface fun stop() = runOnUiThread { player.stop() }
        @JavascriptInterface fun pause() = runOnUiThread { player.pause() }
        @JavascriptInterface fun resume() = runOnUiThread { player.resume() }
        @JavascriptInterface fun seek(sec: Double) = runOnUiThread { player.seek(sec) }
        @JavascriptInterface fun subtitle(id: String) = runOnUiThread { player.subtitle(id) }
        @JavascriptInterface fun volume(v: Double) = runOnUiThread { player.volume(v) }
        @JavascriptInterface fun showKeyboard() = runOnUiThread {
            // (No web.requestFocus() here: re-requesting focus makes the WebView jump to the first link on the page.)
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(web, 0)
        }
        @JavascriptInterface fun hideKeyboard() = runOnUiThread {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(web.windowToken, 0)
        }
        @JavascriptInterface fun info(): String = JSONObject().put("version", Config.VERSION)
            .put("device", android.os.Build.MODEL).put("android", android.os.Build.VERSION.RELEASE).toString()
        @JavascriptInterface fun exit() = runOnUiThread { finish() }
    }

    // ---------------------------------------------------------------- remote control
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val media = when (e.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> "playpause"
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "ff"
            KeyEvent.KEYCODE_MEDIA_REWIND -> "rw"
            KeyEvent.KEYCODE_MEDIA_NEXT -> "next"
            KeyEvent.KEYCODE_MENU -> "menu"
            else -> null
        }
        if (media != null) {
            if (e.action == KeyEvent.ACTION_DOWN && pageReady) js("window.__tv&&__tv.media('$media')")
            return true
        }
        if ((e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) &&
            e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0 && pageReady) js("window.__tv&&__tv.select&&__tv.select()")
        if (e.keyCode == KeyEvent.KEYCODE_BACK) {
            if (e.action == KeyEvent.ACTION_UP && !e.isCanceled) {
                // The page decides what Back means (close player / dialog / go to the previous page); false = leave the app.
                if (!pageReady) finish()
                else js("window.__tv?__tv.back():false") { if (it == "false") finish() }
            }
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    // ---------------------------------------------------------------- lifecycle
    override fun onStop() {
        super.onStop()
        // Leaving the app (Home button, sleep): save progress and free the provider's single connection.
        js("window.__tv&&__tv.hidden()")
        player.stop()
    }

    override fun onDestroy() {
        player.release()
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }
}
