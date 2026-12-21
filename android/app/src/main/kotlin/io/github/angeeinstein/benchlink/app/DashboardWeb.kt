package io.github.angeeinstein.benchlink.app

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import io.github.angeeinstein.benchlink.core.DashboardLinks
import io.github.angeeinstein.benchlink.core.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

/**
 * The web dashboard inside the app (the first tab on a phone), as the Home Assistant app shows its
 * dashboard: one WebView for as long as the app is open, so switching tabs or turning the phone does
 * not load it again. The dashboard's pages and its GitHub login stay inside; connect links go to the
 * app's own question (DashboardLinks); files it offers (a device's configuration, CSV) are saved with
 * Android's "save as", and a configuration can be imported into this app right away.
 */
class DashboardWeb(private val a: MainActivity, val home: String) {
    /** The dashboard, the error view over it when it cannot be loaded, and a thin progress bar. */
    val root = FrameLayout(a)
    private val web: WebView = WebView(a)
    private val progress = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; visibility = View.GONE }
    private val error = a.ui.column(24).apply { visibility = View.GONE; setBackgroundColor(Ui.BG) }
    private var failedUrl: String? = null

    init {
        setUp()
        root.addView(web, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(error, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(progress, FrameLayout.LayoutParams(MATCH_PARENT, a.ui.dp(3)))
        web.loadUrl("$home/")
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun setUp() {
        CookieManager.getInstance().setAcceptCookie(true)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // the dashboard can tell it runs in the app (benchlinkApp/<version>)
            userAgentString = "$userAgentString benchlinkApp/${io.github.angeeinstein.benchlink.BuildConfig.VERSION_NAME}"
            allowFileAccess = false
            allowContentAccess = false
        }
        web.setBackgroundColor(Ui.BG)
        // a file the dashboard makes in the page (blob:): handed over by this bridge, only from the dashboard itself
        web.addJavascriptInterface(Bridge(), "BenchlinkApp")
        web.webViewClient = object : WebViewClient() {
            @Deprecated("for Android before 7")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = follow(url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                if (!request.isForMainFrame) false else follow(request.url.toString())

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                error.visibility = View.GONE
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, err: WebResourceError) {
                if (Build.VERSION.SDK_INT >= 23 && request.isForMainFrame) showError(request.url.toString(), err.description.toString())
            }

            @Deprecated("for Android before 6")
            override fun onReceivedError(view: WebView, errorCode: Int, description: String, failingUrl: String) {
                if (Build.VERSION.SDK_INT < 23) showError(failingUrl, description)
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                progress.progress = p
                progress.visibility = if (p in 1..99) View.VISIBLE else View.GONE
            }
        }
        web.setDownloadListener { url, _, disposition, mime, _ -> download(url, disposition, mime) }
    }

    /** True: the app handles [url] itself (the page stays where it is). */
    private fun follow(url: String): Boolean = when (val t = DashboardLinks.target(url, home)) {
        is DashboardLinks.Target.Inside -> false
        is DashboardLinks.Target.App -> { a.handleLinkUri(Uri.parse(t.url)); true }
        is DashboardLinks.Target.Outside -> {
            try { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(t.url))) } catch (e: Exception) { toast(a, "No app on this phone opens ${t.url}") }
            true
        }
        is DashboardLinks.Target.Blocked -> { Log.w("benchlink.dashboard", "not followed: ${url.take(80)}"); true }
    }

    private fun showError(url: String, why: String) {
        failedUrl = url
        error.removeAllViews()
        val ui = a.ui
        val c = ui.card()
        ui.add(c, ui.text("The dashboard cannot be loaded", 18f, bold = true), 0)
        ui.add(c, ui.text("$why\n\nIs the phone online? The devices of this app keep running and connect again by themselves.", 14f, color = Ui.MUT))
        val r = ui.row()
        ui.addInRow(r, ui.button("Try again", primary = true) { error.visibility = View.GONE; web.loadUrl(failedUrl ?: "$home/") }, 1f)
        ui.addInRow(r, ui.button("Open in the browser") { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(failedUrl ?: home))) }, 1f)
        ui.add(c, r)
        ui.add(error, c, 0)
        error.visibility = View.VISIBLE
    }

    /** Puts the dashboard into [parent] (taken out of the page it was in before). */
    fun attach(parent: ViewGroup) {
        (root.parent as? ViewGroup)?.removeView(root)
        parent.addView(root, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    /** Android's Back inside the dashboard: true when it went back a page. */
    fun back(): Boolean = if (web.canGoBack()) { web.goBack(); true } else false

    /** The tab tapped again: the dashboard's start page. */
    fun goHome() = web.loadUrl("$home/")

    fun pause() { web.onPause(); CookieManager.getInstance().flush() }
    fun resume() = web.onResume()
    fun destroy() { (root.parent as? ViewGroup)?.removeView(root); web.destroy() }

    // -- files the dashboard offers --------------------------------------------------------------------
    private fun download(url: String, disposition: String?, mime: String?) {
        val name = URLUtil.guessFileName(url, disposition, mime).let { if (it.endsWith(".bin") && url.startsWith("blob:")) "benchlink-download" else it }
        when {
            // made in the page (a device's configuration, a table as CSV): the page reads it and hands it over
            url.startsWith("blob:") -> web.evaluateJavascript(
                "(function(){fetch(${js(url)}).then(function(r){return r.blob()}).then(function(b){var f=new FileReader();" +
                    "f.onload=function(){BenchlinkApp.saveFile(${js(name)},b.type||${js(mime ?: "")},String(f.result).split(',')[1]||'')};f.readAsDataURL(b)})" +
                    ".catch(function(e){BenchlinkApp.saveFailed(String(e))})})()",
                null,
            )
            // from the dashboard's server (telemetry as CSV): fetched with the dashboard's login
            DashboardLinks.target(url, home) is DashboardLinks.Target.Inside -> a.scope.launch {
                try {
                    val (bytes, type) = withContext(Dispatchers.IO) {
                        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                        CookieManager.getInstance().getCookie(url)?.let { c.setRequestProperty("Cookie", it) }
                        c.connectTimeout = 15_000; c.readTimeout = 60_000
                        try {
                            if (c.responseCode != 200) throw java.io.IOException("the dashboard answered ${c.responseCode}")
                            val type = c.contentType
                            // at most one byte more than allowed is read: a larger file is refused without filling the memory
                            if (c.contentLength > MAX_FILE) throw java.io.IOException("larger than ${MAX_FILE / 1_000_000} MB")
                            val buf = java.io.ByteArrayOutputStream()
                            c.inputStream.use { inp ->
                                val chunk = ByteArray(64 * 1024)
                                while (true) {
                                    val n = inp.read(chunk)
                                    if (n < 0) break
                                    buf.write(chunk, 0, n)
                                    if (buf.size() > MAX_FILE) throw java.io.IOException("larger than ${MAX_FILE / 1_000_000} MB: download it in the browser")
                                }
                            }
                            buf.toByteArray() to type
                        } finally { c.disconnect() }
                    }
                    a.offerFile(URLUtil.guessFileName(url, disposition, type ?: mime), type ?: mime ?: "application/octet-stream", bytes)
                } catch (e: Exception) {
                    toast(a, "Download failed: ${e.message}")
                }
            }
            else -> follow(url)
        }
    }

    /** What the page may call: only while it shows the dashboard itself (not GitHub's login pages). */
    private inner class Bridge {
        @JavascriptInterface
        fun saveFailed(why: String) {
            a.handler.post { toast(a, "The file could not be saved: ${why.take(120)}") }
        }

        @JavascriptInterface
        fun saveFile(name: String, mime: String, base64: String) {
            a.handler.post {
                if (DashboardLinks.target(web.url ?: "", home) !is DashboardLinks.Target.Inside || DashboardLinks.host(web.url ?: "") != DashboardLinks.host(home)) return@post
                val bytes = try { android.util.Base64.decode(base64, android.util.Base64.DEFAULT) } catch (e: IllegalArgumentException) { return@post }
                if (bytes.size > MAX_FILE) { toast(a, "The file is too large"); return@post }
                a.offerFile(name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifEmpty { "benchlink-download" }, mime.ifEmpty { "application/octet-stream" }, bytes)
            }
        }
    }

    companion object {
        const val MAX_FILE = 20_000_000

        private fun js(s: String) = JsonPrimitive(s).toString()

        /**
         * Whether this phone's WebView runs the dashboard (built for browsers from 2022 on): Chrome's
         * WebView 94 or later. Older ones (an instrument such as the scope, old phones) keep the app's
         * own page with a button to the browser.
         */
        @SuppressLint("WebViewApiAvailability") // no AndroidX in this app: before Android 8 the packages are looked up below
        fun supported(ctx: android.content.Context): Boolean {
            val version = try {
                if (Build.VERSION.SDK_INT >= 26) WebView.getCurrentWebViewPackage()?.versionName
                else listOf("com.google.android.webview", "com.android.chrome", "com.android.webview").firstNotNullOfOrNull { p ->
                    try { ctx.packageManager.getPackageInfo(p, 0).versionName } catch (e: Exception) { null }
                }
            } catch (e: Exception) { null }
            val major = version?.substringBefore('.')?.toIntOrNull() ?: return false
            return major >= 94
        }
    }
}

/** Tab 1 on a phone: the web dashboard (kept by MainActivity, put into this page). */
class DashboardPage(a: MainActivity, val web: DashboardWeb) : TabPage(a) {
    override val view: View = FrameLayout(a).also { web.attach(it) }
}
