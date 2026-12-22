package io.github.angeeinstein.benchlink.app

import io.github.angeeinstein.benchlink.R
import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AdapterView
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.angeeinstein.benchlink.core.ConfigException
import io.github.angeeinstein.benchlink.core.Log
import io.github.angeeinstein.benchlink.core.PairLink
import io.github.angeeinstein.benchlink.core.strOrNull
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/**
 * The app's screen: a top bar with the connection, and tabs. On a phone a bar at the bottom
 * (Dashboard, Phone, Log, Settings), on a wide screen such as the scope a rail at the side. The
 * Dashboard tab is where the web dashboard will appear later; everything set up once is in
 * Settings, so nothing has to move then. The Phone tab only shows when the configuration has a
 * phone or a USB instrument. The configuration can also come over ADB (ConfigReceiver), so an
 * instrument needs no keyboard.
 */
class MainActivity : Activity() {
    lateinit var ui: Ui
    internal val handler = Handler(Looper.getMainLooper())
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var current = "home"
    /** A page opened from a tab (a device's page: "device:<id>"), shown with a back arrow; null: the tab itself. */
    /** Pages opened over the tab (Settings, a device, a feature), the newest last; Back closes the newest. */
    private val subs = ArrayList<String>()
    private val sub: String? get() = subs.lastOrNull()
    private lateinit var content: FrameLayout
    private lateinit var chip: TextView
    private lateinit var title: TextView
    private lateinit var back: View
    private lateinit var logo: View
    private lateinit var gear: View
    private lateinit var stopButton: View
    /** The page shown is one with the top bar's STOP (the tabs, a feature's details). */
    private var stopPlace = false
    /** "In use now": an AI agent uses the camera or the microphone (docs/DEVICE_MODEL.md section 6). */
    private lateinit var inUse: TextView
    private val nav = mutableMapOf<String, Pair<ImageView, TextView>>()
    private var navKeys: List<String> = emptyList()
    private var page: TabPage? = null
    /** The web dashboard, kept while the app is open (DashboardWeb); null until first shown. */
    private var dashboard: DashboardWeb? = null
    private var pageKey: String? = null
    private var shownState: List<Any?>? = null
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        current = savedInstanceState?.getString("tab") ?: "home"
        savedInstanceState?.getString("sub")?.split('|')?.filter { it.isNotEmpty() }?.let { subs.addAll(it) }
        buildShell()
        // a connect link's question that was open when the screen turned: asked again
        val pending = savedInstanceState?.getString("pending_link")
        if (pending != null) handleLinkUri(android.net.Uri.parse(pending))
        else if (savedInstanceState == null) handleLink(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLink(intent)
    }

    /**
     * A link from the dashboard (benchlink://connect?hub=…&id=…&key=…&type=phone): checked, then the
     * app asks, saying which benchlink and which device, before it connects. Nobody can connect the
     * app to a server of theirs by sending a link.
     */
    /** A connect link whose question is open (kept when the screen turns, until Connect or Cancel). */
    private var pendingLink: android.net.Uri? = null
    private var linkDialog: android.app.AlertDialog? = null

    private fun handleLink(i: Intent?) {
        val uri = i?.data ?: return
        if (uri.scheme != "benchlink" || (uri.host != "connect" && uri.host != "pair")) return
        i.data = null // once: not again after the screen turns
        handleLinkUri(uri)
    }

    internal fun handleLinkUri(uri: android.net.Uri) {
        // a pairing link (benchlink://pair?…, or the dashboard's https link pasted): pair, after asking
        val pairing = try {
            PairLink.parse(uri.toString())
        } catch (e: ConfigException) {
            importResult("Not paired: ${e.message}", ok = false)
            return
        }
        if (pairing != null) { askPair(uri, pairing); return }
        val link = try {
            io.github.angeeinstein.benchlink.core.ConnectLink.parse(uri.queryParameterNames.associateWith { uri.getQueryParameter(it) })
        } catch (e: ConfigException) {
            importResult("Not connected: ${e.message}", ok = false)
            return
        }
        val text = if (Settings.hasConfig(this)) try { Settings.configFile(this).readText() } catch (e: java.io.IOException) { null } else null
        val plan = io.github.angeeinstein.benchlink.core.ConnectLink.plan(text, link)
        val host = link.hubUrl.substringAfter("://").substringBefore('/')
        val phone = link.driver == "phone"
        val msg = buildString {
            append("benchlink: $host\nAs device: ${link.id} (${if (phone) "this phone" else if (link.driver == "usbtmc") "a USBTMC instrument at this phone" else "a USB instrument at this phone"})\n\n")
            plan.replacesHub?.let { append("This app is connected to ${it.substringAfter("://").substringBefore('/')} now: that connection is replaced, and its devices stop here.\n\n") }
            if (plan.replacesDevice) append("${link.id} is set up here already: it gets the new key.\n\n")
            append("Only connect if you just created this device yourself in your benchlink dashboard.")
            if (phone) append(" Nothing is shared until you switch it on in the app (This phone).")
        }
        pendingLink = uri
        linkDialog?.dismiss()
        linkDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Connect to benchlink?")
            .setMessage(msg)
            .setOnCancelListener { pendingLink = null }
            .setPositiveButton("Connect") { _, _ ->
                pendingLink = null
                try {
                    // another benchlink: nothing of what was shared before carries over; a device new to
                    // this app starts with nothing shared; the same device with a new key keeps its choices
                    Settings.install(this, plan.text) {
                        if (plan.replacesHub != null) Settings.forgetChoices(this)
                        else if (!plan.replacesDevice) Settings.forgetChoices(this, listOf(link.id))
                    }
                    importResult("Connected: ${link.id} to $host", ok = true)
                    // the new device's tab, not a device's page that was open before
                    subs.clear()
                    current = when { phone -> "phone"; link.driver in Settings.USB_DRIVERS -> "instruments"; else -> "home" }
                    rebuild()
                    ensureCameraAccess()
                } catch (e: ConfigException) {
                    importResult("Not connected: ${e.message}", ok = false)
                } catch (e: java.io.IOException) {
                    importResult("Not connected: ${e.message}", ok = false)
                }
            }
            .setNegativeButton("Cancel") { _, _ -> pendingLink = null }
            .show()
    }

    /**
     * Pairing (docs/DEVICE_MODEL.md section 1): asks first, naming the benchlink and this phone's name
     * there (which can be changed), then sends the link's secret and gets this phone's id and key.
     * The app is one device: pairing again replaces this phone's earlier device and keeps what it shares.
     */
    private fun askPair(uri: android.net.Uri, target: PairLink.Target) {
        val text = if (Settings.hasConfig(this)) try { Settings.configFile(this).readText() } catch (e: java.io.IOException) { null } else null
        val preview = PairLink.plan(text, target.hubUrl, PairLink.Paired("this-phone", "x".repeat(43), ""))
        val name = android.widget.EditText(this).apply {
            setSingleLine()
            setText(PairLink.suggestName(
                if (Build.VERSION.SDK_INT >= 25) android.provider.Settings.Global.getString(contentResolver, "device_name") else null,
                Build.MANUFACTURER, Build.MODEL))
            contentDescription = "This phone's name in benchlink"
        }
        val msg = buildString {
            append("benchlink: ${target.host}\n\n")
            preview.replacesHub?.let { append("This app is paired with ${it.substringAfter("://").substringBefore('/')} now: that ends here, with its devices.\n\n") }
            val old = preview.replacesPhones.filter { it != "this-phone" }
            if (old.isNotEmpty()) append("This phone is ${old.joinToString()} in benchlink now: it pairs anew (delete ${if (old.size == 1) "it" else "them"} in the dashboard if no longer needed).\n\n")
            append("Only pair with your own benchlink. Nothing is shared until you switch it on in the app (This phone).\n\nThis phone's name in benchlink:")
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
            addView(name)
        }
        pendingLink = uri
        linkDialog?.dismiss()
        linkDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Pair with benchlink?")
            .setMessage(msg)
            .setView(box)
            .setOnCancelListener { pendingLink = null }
            .setPositiveButton("Pair") { _, _ ->
                pendingLink = null
                pair(target, name.text.toString().trim().ifEmpty { "phone" })
            }
            .setNegativeButton("Cancel") { _, _ -> pendingLink = null }
            .show()
    }

    /**
     * Pairs, then saves the configuration: in the app's own scope, so that it completes even when this
     * screen is closed meanwhile (the link works once: its key must not be lost). Only the messages
     * and the page need the screen.
     */
    private fun pair(target: PairLink.Target, name: String) {
        toast(this, "Pairing with ${target.host}…")
        val app = applicationContext
        AppScope.io.launch {
            val outcome: Result<PairLink.Paired> = AppScope.configOps.withLock { try {
                val paired = PairLink.pair(target, name)
                val plan = synchronized(Settings) {
                val text = if (Settings.hasConfig(app)) try { Settings.configFile(app).readText() } catch (e: java.io.IOException) { null } else null
                val plan = PairLink.plan(text, target.hubUrl, paired)
                Settings.install(app, plan.text) {
                    // another benchlink: nothing of what was shared before carries over; the same one:
                    // what this phone shared goes to its new device
                    if (plan.replacesHub != null) Settings.forgetChoices(app)
                    else {
                        plan.replacesPhones.firstOrNull { it != paired.deviceId }?.let { Settings.moveChoices(app, it, paired.deviceId) }
                        Settings.forgetChoices(app, plan.replacesPhones.filter { it != paired.deviceId })
                    }
                }
                plan
                }
                // the same benchlink: the instruments behind this phone move to its new identity, so
                // deleting the old phone in the dashboard does not take them along (docs/PROTOCOL.md 2.2)
                if (plan.replacesHub == null) {
                    val kept = try { io.github.angeeinstein.benchlink.core.Config.parse(plan.text, env = { null }).devices } catch (e: ConfigException) { emptyList() }
                    for (d in kept.filter { Settings.isInstrument(it) && it.key.isNotEmpty() }) {
                        try {
                            io.github.angeeinstein.benchlink.core.InstrumentLink.adopt(target.hubUrl, paired.key, d.key)
                        } catch (e: ConfigException) {
                            io.github.angeeinstein.benchlink.core.Log.w("benchlink.pair", "${d.id} stays behind the old phone: ${e.message}")
                        }
                    }
                }
                Result.success(paired)
            } catch (e: ConfigException) {
                Result.failure(e)
            } catch (e: java.io.IOException) {
                Result.failure(e)
            } catch (e: RuntimeException) { // anything unforeseen: a message, never a crash of the app-wide scope
                Result.failure(Exception(e.message ?: e.javaClass.simpleName))
            } }
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                val text = outcome.fold({ "Paired: this phone is ${it.deviceId} in ${target.host}" }, { "Not paired: ${it.message}" })
                if (isDestroyed) { toast(app, text); return@withContext }
                importResult(text, ok = outcome.isSuccess)
                if (outcome.isSuccess) {
                    subs.clear()
                    current = "phone"
                    rebuild()
                    ensureCameraAccess()
                }
            }
        }
    }

    /** Paste a pairing link (the dashboard's Copy link): from the clipboard if one is there. */
    internal fun pastePairingLink() {
        val clip = (getSystemService(CLIPBOARD_SERVICE) as? android.content.ClipboardManager)?.primaryClip
        val copied = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        val field = android.widget.EditText(this).apply {
            hint = "https://…/device/connect/pair#…"
            if ("/device/connect/pair#" in copied || copied.startsWith("benchlink://pair")) setText(copied)
            contentDescription = "Pairing link"
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
            addView(field)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Paste a pairing link")
            .setMessage("In the benchlink dashboard: Devices, + Add device, then Copy link.")
            .setView(box)
            .setPositiveButton("Next") { _, _ ->
                val t = field.text.toString().trim()
                val target = try { PairLink.parse(t) } catch (e: ConfigException) { importResult("Not paired: ${e.message}", ok = false); null }
                if (target != null) askPair(android.net.Uri.parse(t), target)
                else if (t.isNotEmpty()) importResult("Not paired: this is no pairing link", ok = false)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("tab", current)
        if (subs.isNotEmpty()) outState.putString("sub", subs.joinToString("|"))
        pendingLink?.let { outState.putString("pending_link", it.toString()) }
    }

    /** The tabs this app shows: the Phone tab only with a phone or a USB instrument in the configuration. */
    /**
     * The tabs (docs/DEVICE_MODEL.md section 6): on a phone This phone, Instruments and the dashboard;
     * on an instrument (the scope) its status, and Instruments when it has USB instruments. Settings
     * is behind the gear in the top bar.
     */
    private fun tabKeys(): List<String> = buildList {
        val usb = fileDevices().any { Settings.isInstrument(it) }
        if (isPhone()) {
            // the dashboard: in the app, or (WebView too old, or switched off) a button to the browser
            add("phone"); add("instruments"); add("activity"); add("home")
        } else {
            add("home")
            if (usb) add("instruments")
            if (Settings.hasConfig(this@MainActivity)) add("activity")
        }
    }

    internal fun fileDevices(): List<io.github.angeeinstein.benchlink.core.DeviceConfig> =
        try { if (Settings.hasConfig(this)) Settings.loadFile(this).devices else emptyList() } catch (e: ConfigException) { emptyList() }

    /**
     * The web dashboard in the first tab: on a phone with a configuration, a WebView that runs it and
     * the owner's choice (Settings → App); else the app's own page with a button to the browser.
     */
    internal fun webDashboardUrl(): String? {
        if (!isPhone() || !Settings.hasConfig(this) || !Settings.webDashboard(this) || !DashboardWeb.supported(this)) return null
        return try { HomePage.dashboardUrl(Settings.loadFile(this).hubUrl) } catch (e: ConfigException) { null }
    }

    /** The dashboard for [url] (made once; again only for another benchlink). */
    internal fun dashboardFor(url: String): DashboardWeb {
        dashboard?.let { if (it.home == url) return it; it.destroy() }
        return DashboardWeb(this, url).also { dashboard = it }
    }

    /** A phone (camera, sensors, microphone or a USB instrument): Dashboard, else (an instrument) Status. */
    internal fun isPhone() = Settings.phoneDevices(this).isNotEmpty()

    private fun label(key: String) = when (key) {
        "home" -> if (isPhone() || !Settings.hasConfig(this)) "Dashboard" else "Status"
        "phone" -> "This phone"
        "instruments" -> "Instruments"
        "activity" -> "Activity"
        "log" -> "Log"
        else -> "Settings"
    }

    private fun icon(key: String) = when (key) {
        "home" -> R.drawable.ic_tab_dashboard
        "phone" -> R.drawable.ic_tab_phone
        "instruments" -> R.drawable.ic_tab_instruments
        "activity" -> R.drawable.ic_tab_activity
        "log" -> R.drawable.ic_tab_log
        else -> R.drawable.ic_tab_settings
    }

    /** The top bar's title: the open page's, else the tab's. */
    private fun titleOf(s: String?, key: String): String = when {
        s == null -> if (key == "home" && !isPhone()) "benchlink" else label(key)
        s == "settings" -> "Settings"
        s == "log" -> "Log"
        s.startsWith("device:") -> s.removePrefix("device:")
        s.startsWith("feature:") -> when (s.removePrefix("feature:")) {
            "camera" -> "Camera"; "motion" -> "Tilt and motion"; "bluetooth" -> "Bluetooth"; "sound" -> "Sound output"; else -> "This phone"
        }
        else -> label(key)
    }

    /** Top bar, content and the tabs: at the bottom on a phone, at the side on a wide screen (the scope). */
    private fun buildShell() {
        navKeys = tabKeys()
        if (current !in navKeys) { current = navKeys.first(); subs.clear() }
        nav.clear()
        val wide = resources.configuration.screenWidthDp >= 600
        content = FrameLayout(this)
        chip = ui.pill("", Ui.GREY_BG, Ui.MUT)
        val top = ui.row().apply {
            setBackgroundColor(Ui.CARD)
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
            logo = ImageView(this@MainActivity).apply { setImageResource(R.drawable.ic_tab_dashboard); setColorFilter(Ui.ACCENT); contentDescription = null }
            // a page opened from a tab: an arrow back to it (as Android's Back)
            back = ui.text("\u2190", 22f, bold = true).apply {
                setPadding(ui.dp(4), 0, ui.dp(10), 0)
                contentDescription = "Back"
                ui.tappable(this) { closeSub() }
            }
            ui.addInRow(this, back)
            if (!wide) ui.addInRow(this, logo)
            title = ui.text("benchlink", 19f, bold = true).apply { setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.END }
            ui.addInRow(this, title, 1f, gap = 10)
            // the chip: tap to pause benchlink on this device (or resume it)
            ui.addInRow(this, ui.tappable(chip) { askPause() }.also { chip.background = ui.rounded(Ui.GREY_BG, 999) })
            stopButton = ui.pill("STOP", Ui.STOP, 0xffffffff.toInt()).apply {
                textSize = 13f
                setPadding(ui.dp(12), ui.dp(7), ui.dp(12), ui.dp(7))
                contentDescription = "Emergency stop for this app's devices"
                isClickable = true
                setOnClickListener { askStop() }
            }
            ui.addInRow(this, stopButton)
            gear = ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_tab_settings)
                setColorFilter(Ui.FG)
                contentDescription = "Settings"
                setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8))
                ui.tappable(this) { openSub("settings") }
            }
            ui.addInRow(this, gear, gap = 4)
        }
        inUse = ui.text("", 13f, bold = true, color = Ui.ACCENT).apply {
            setBackgroundColor(Ui.INFO_BG)
            setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8))
            visibility = View.GONE
            ui.tappable(this) { goTo("activity") }
        }
        val tabs = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            setBackgroundColor(Ui.CARD)
            if (wide) setPadding(ui.dp(10), ui.dp(16), ui.dp(10), ui.dp(16))
        }
        if (navKeys.size < 2) tabs.visibility = View.GONE // one page: no tabs
        for (k in navKeys) {
            // the selected tab's icon sits on a pill (as Android's navigation bars)
            val icon = ImageView(this).apply {
                setImageResource(icon(k)); contentDescription = null
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(0, ui.dp(4), 0, ui.dp(4))
            }
            val lbl = ui.text(label(k), 12f).apply { gravity = Gravity.CENTER }
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                minimumHeight = ui.dp(if (wide) 64 else 60)
                setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6))
                addView(icon, LinearLayout.LayoutParams(ui.dp(56), ui.dp(32)))
                addView(lbl, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = ui.dp(2) })
                contentDescription = label(k)
                // the tab again: back to its own page (from a device's page)
                ui.tappable(this) {
                    if (k != current) select(k)
                    else if (sub != null) closeSub()
                    else (page as? DashboardPage)?.web?.goHome()
                }
            }
            if (wide) tabs.addView(item, LinearLayout.LayoutParams(ui.dp(80), WRAP_CONTENT).apply { bottomMargin = ui.dp(8) })
            else tabs.addView(item, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            nav[k] = icon to lbl
        }
        val line = { View(this).apply { setBackgroundColor(Ui.LINE) } }
        val root = if (wide) {
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(tabs, LinearLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT))
                addView(line(), LinearLayout.LayoutParams(ui.dp(1), MATCH_PARENT))
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(top)
                    addView(line(), LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(1)))
                    addView(inUse)
                    addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
                }, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            }
        } else {
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(top)
                addView(line(), LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(1)))
                addView(inUse)
                addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
                addView(line(), LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(1)))
                addView(tabs)
            }
        }
        root.setBackgroundColor(Ui.BG)
        setContentView(root, android.view.ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        select(current)
    }

    /** Opens a page from the current tab (a device's page), with a back arrow. */
    internal fun openSub(key: String) {
        if (sub == key) return
        subs.add(key)
        select(current)
    }

    internal fun closeSub() {
        if (subs.isEmpty()) return
        subs.removeAt(subs.size - 1)
        select(current)
    }

    @Deprecated("Activity's Back on Android before 13; also used by the system on later ones")
    override fun onBackPressed() {
        when {
            sub != null -> closeSub()
            // inside the dashboard: its page before
            (page as? DashboardPage)?.web?.back() == true -> {}
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    /** A tab, with the pages over it closed (a link from Settings or a device's page to a tab). */
    internal fun goTo(key: String) {
        subs.clear()
        select(key)
    }

    internal fun select(key: String) {
        if (key != current) subs.clear()
        current = key
        for ((k, v) in nav) {
            val on = k == key
            v.first.background = if (on) ui.rounded(Ui.INFO_BG, 999) else null
            v.first.setColorFilter(if (on) Ui.ACCENT else Ui.MUT)
            v.second.setTextColor(if (on) Ui.ACCENT else Ui.MUT)
            v.second.setTypeface(null, if (on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            (v.first.parent as View).isSelected = on
        }
        // the same tab built again (a switch tapped, the agent restarted): it stays where it was scrolled to
        val shownKey = sub ?: key
        val keepY = if (shownKey == pageKey) (page?.view as? android.widget.ScrollView)?.scrollY ?: 0 else 0
        pageKey = shownKey
        val s = sub
        page = when {
            s != null && s.startsWith("device:") && fileDevices().any { it.id == s.removePrefix("device:") } -> DevicePage(this, s.removePrefix("device:"))
            s == "settings" -> SettingsPage(this)
            s == "log" -> LogPage(this)
            s != null && s.startsWith("feature:") -> PhonePage(this, s.removePrefix("feature:"))
            key == "phone" -> PhonePage(this)
            key == "instruments" -> InstrumentsPage(this)
            key == "activity" -> ActivityPage(this)
            else -> webDashboardUrl()?.let { url -> try { DashboardPage(this, dashboardFor(url)) } catch (e: Exception) { null } } ?: HomePage(this)
        }
        if (s != null && s.startsWith("device:") && page !is DevicePage) subs.removeAt(subs.size - 1) // that device is gone (removed)
        back.visibility = if (sub != null) View.VISIBLE else View.GONE
        logo.visibility = if (sub != null) View.GONE else View.VISIBLE
        title.text = titleOf(sub, key)
        gear.visibility = if (sub == null) View.VISIBLE else View.GONE
        stopPlace = Settings.hasConfig(this) && (sub == null || sub!!.startsWith("feature:")) && key != "home"
        refreshStop()
        content.removeAllViews()
        content.addView(page!!.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        if (keepY > 0) (page!!.view as? android.widget.ScrollView)?.let { v ->
            // once laid out (before that a ScrollView keeps 0), before its first frame: no jump to the top
            v.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    v.viewTreeObserver.removeOnPreDrawListener(this)
                    v.scrollTo(0, keepY)
                    return true
                }
            })
        }
        shownState = state()
        refreshChip()
    }

    /** Builds the tabs and the current page again (the configuration or a permission changed). */
    internal fun rebuild() {
        if (tabKeys() != navKeys) buildShell() else select(current)
    }

    /** What the pages are built from: when it changes (a permission allowed in Android's settings, a new configuration), they are built again. */
    private fun state(): List<Any?> = listOf(
        if (Settings.hasConfig(this)) Settings.configFile(this).lastModified() else 0L,
        hasPermission(Manifest.permission.CAMERA), PhoneSensors.hasLocationPermission(this), PhoneMicrophone.hasPermission(this),
        Build.VERSION.SDK_INT < 33 || hasPermission(Manifest.permission.POST_NOTIFICATIONS),
        Build.VERSION.SDK_INT >= 23 && service<android.os.PowerManager>(POWER_SERVICE)?.isIgnoringBatteryOptimizations(packageName) == false,
        UsbSerialTransport.withoutPermission(this).map { it.deviceName },
        AgentState.links.map { it.deviceId }, AgentState.running, Settings.enabled(this),
    )

    private fun refresh() {
        refreshChip()
        refreshInUse()
        val s = state()
        if (s != shownState) { rebuild(); return }
        page?.refresh()
    }

    private fun refreshInUse() {
        val t = ActivityStore.inUseNow()
        if (inUse.tag == t) return
        inUse.tag = t
        inUse.text = t ?: ""
        inUse.visibility = if (t == null) View.GONE else View.VISIBLE
    }

    /**
     * STOP only while one of this app's devices can switch something (docs/DEVICE_MODEL.md section 5):
     * the flash, the sound output, Bluetooth, an instrument. Sensors and the microphone alone get Pause.
     */
    private fun refreshStop() {
        val v = if (stopPlace && AgentState.links.any { it.driver.outputs }) View.VISIBLE else View.GONE
        if (stopButton.visibility != v) stopButton.visibility = v
    }

    private fun refreshChip() {
        refreshStop()
        val links = AgentState.links
        val (t, bg, fg) = when {
            !Settings.hasConfig(this) -> Triple("Not set up", Ui.GREY_BG, Ui.MUT)
            !Settings.enabled(this) -> Triple("Paused", Ui.GREY_BG, Ui.MUT)
            !AgentState.running -> Triple("Stopped", Ui.GREY_BG, Ui.MUT)
            links.isNotEmpty() && links.all { it.connected } -> Triple("Connected", Ui.OK_BG, Ui.OK)
            links.any { it.status.startsWith("offline") } -> Triple("Offline", Ui.WARN_BG, Ui.WARN)
            else -> Triple("Connecting…", Ui.INFO_BG, Ui.ACCENT)
        }
        // only when it changed (a screen redrawn every second never looks idle to Android)
        if (chip.tag == t) return
        chip.tag = t
        chip.text = "● $t"
        chip.setTextColor(fg)
        chip.background = ui.rounded(bg, 999)
        chip.contentDescription = "Connection: $t. Tap to ${if (t == "Paused") "resume" else "pause"}"
    }

    /**
     * Pause (docs/DEVICE_MODEL.md section 5): ends what runs and keeps benchlink off on this device, for AI
     * agents and the dashboard, until Resume (the same as "Run in the background" off in Settings).
     */
    private fun askPause() {
        if (!Settings.hasConfig(this)) return
        val paused = !Settings.enabled(this)
        android.app.AlertDialog.Builder(this)
            .setTitle(if (paused) "Resume benchlink?" else "Pause benchlink?")
            .setMessage(if (paused) "This app connects again and its devices are back in benchlink."
                else "Everything running here ends (measurements, recordings, Bluetooth connections), and this app's devices stay offline for AI agents and the dashboard until you resume.")
            .setPositiveButton(if (paused) "Resume" else "Pause") { _, _ ->
                Settings.setEnabled(this, paused)
                AgentService.send(this, if (paused) AgentService.ACTION_RESTART else AgentService.ACTION_STOP)
                handler.postDelayed({ rebuild() }, 300)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun askStop() {
        val ids = AgentState.links.map { it.deviceId }
        android.app.AlertDialog.Builder(this)
            .setTitle("Stop everything here?")
            .setMessage(if (ids.isEmpty()) "Nothing runs: benchlink is paused or stopped here." else "Emergency stop for ${ids.joinToString()}: outputs off, what runs ends.")
            .setPositiveButton("STOP") { _, _ -> stopAll() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Every device of this app to its safe state at once (each driver's emergency_stop), as the dashboard's STOP. */
    internal fun stopAll() {
        val links = AgentState.links
        if (links.isEmpty()) { toast(this, "Nothing runs: no device to stop."); return }
        scope.launch {
            // all at once: one slow instrument must not hold up the others; each driver's own answer is shown
            val results = kotlinx.coroutines.withContext(Dispatchers.IO) {
                links.map { l ->
                    async {
                        l.deviceId to try {
                            l.driver.handle("emergency_stop", null).joinToString(" ") { it.strOrNull("text") ?: "done" }
                        } catch (e: Exception) { "FAILED: ${e.message}" }
                    }
                }.awaitAll()
            }
            val text = results.joinToString("; ") { (id, r) -> "$id: $r" }
            Log.w("benchlink.app", "STOP from the app: $text")
            toast(this@MainActivity, text)
        }
    }

    /** A change in the app (a switch in the Phone tab): the agent runs again with it, shortly after the last change. */
    private val restart = Runnable {
        if (Settings.enabled(this) && Settings.hasConfig(this)) {
            AgentService.send(this, AgentService.ACTION_RESTART)
            ensureCameraAccess()
        }
    }

    internal fun applyChanges() {
        handler.removeCallbacks(restart)
        handler.postDelayed(restart, 800)
    }

    override fun onResume() {
        super.onResume()
        AgentState.screenVisible = true
        rebuild()
        askForNotifications()
        if (Settings.enabled(this) && Settings.hasConfig(this) && !AgentState.running) {
            if (AgentService.send(this)) AgentState.startPending = true // started while visible
        }
        else ensureCameraAccess()
        handler.post(tick)
        dashboard?.resume()
    }

    /** The screen turned (or its size changed): laid out again, the dashboard kept as it is (no reload). */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        ui = Ui(this)
        buildShell()
    }

    /**
     * Android 11+ gives the service camera access only if it was started while the app was on the
     * screen; after a reboot (or a new permission) it was not: start it again once, now, from here.
     */
    internal fun ensureCameraAccess() {
        if (Build.VERSION.SDK_INT < 30 || !Settings.enabled(this) || !Settings.hasConfig(this)) return
        // the camera for camera devices, the position for sensors devices with location = true, the
        // microphone for microphone devices: restarted
        // when one of them is allowed but the running service does not have it yet (e.g. allowed later)
        val needed = AgentService.neededTypes(this)
        if (needed == 0 || needed and AgentState.activeTypes.inv() == 0) return
        // called twice in a row (allowing the camera or importing a configuration, then onResume): a second
        // stopService before the first start is handled would crash the app
        if (AgentState.startPending) return
        if (!AgentState.running) {
            if (AgentService.send(this)) AgentState.startPending = true
            return
        }
        Log.i("benchlink", "starting the service again from the app, so it may use the camera in the background")
        // stopService finishes the old service before the new start is handled: a fresh service, started
        // now while the app is visible, at once (no gap in which leaving the app or Stop could interfere)
        stopService(Intent(this, AgentService::class.java))
        if (AgentService.send(this, AgentService.ACTION_SCREEN)) AgentState.startPending = true
    }

    override fun onDestroy() {
        linkDialog?.dismiss() // not a cancel: a pending question is asked again after the screen turns
        dashboard?.destroy()
        dashboard = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != ASK_CAMERA && requestCode != ASK_LOCATION && requestCode != ASK_MICROPHONE && requestCode != ASK_BLUETOOTH) return
        rebuild()
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) ensureCameraAccess()
    }

    internal fun askForLocation() {
        if (Build.VERSION.SDK_INT >= 23 && !PhoneSensors.hasLocationPermission(this)) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), ASK_LOCATION)
        }
    }

    internal fun askForMicrophone() {
        if (Build.VERSION.SDK_INT >= 23 && !PhoneMicrophone.hasPermission(this)) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), ASK_MICROPHONE)
    }

    /** Bluetooth: Android 12+ "nearby devices", Android 6 to 11 the position (scanning needs it there). */
    internal fun askForBluetooth() {
        if (Build.VERSION.SDK_INT >= 23 && !PhoneBluetooth.hasPermission(this)) requestPermissions(PhoneBluetooth.permissions(), ASK_BLUETOOTH)
    }

    internal fun askForCamera() {
        if (Build.VERSION.SDK_INT >= 23 && !hasPermission(Manifest.permission.CAMERA)) requestPermissions(arrayOf(Manifest.permission.CAMERA), ASK_CAMERA)
    }

    /** Android 13+: the status notification (connection, camera state) needs a permission; asked once, on phones. */
    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT < 33 || hasPermission(Manifest.permission.POST_NOTIFICATIONS)) return
        val prefs = getSharedPreferences("benchlink", MODE_PRIVATE)
        if (prefs.getBoolean("asked_notifications", false) || !Settings.hasConfig(this)) return
        prefs.edit().putBoolean("asked_notifications", true).apply()
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), ASK_NOTIFICATIONS)
    }

    /** The picture as a browser shows it: phones may only note the rotation in the JPEG (EXIF). */
    internal fun upright(jpeg: ByteArray): Bitmap? {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 2 }) ?: return null
        val deg = try {
            // reading from memory needs Android 7; before that from a file
            val exif = if (Build.VERSION.SDK_INT >= 24) ExifInterface(ByteArrayInputStream(jpeg))
            else java.io.File(cacheDir, "test.jpg").let { f -> f.writeBytes(jpeg); ExifInterface(f.path).also { f.delete() } }
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } catch (e: Exception) {
            0f
        }
        return if (deg == 0f) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg) }, true)
    }

    /** Import configuration: the agent config downloaded from the dashboard, picked with Android's file picker. */
    @Suppress("DEPRECATION") // startActivityForResult: the plain-Activity way, from Android 7 on
    internal fun pickConfig() {
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/toml", "text/*", "application/octet-stream"))
        try {
            startActivityForResult(pick, PICK_CONFIG)
        } catch (e: android.content.ActivityNotFoundException) {
            importResult("This device has no file picker: hand the configuration over with the setup script (ADB).", ok = false)
        }
    }

    @Deprecated("the plain-Activity callback")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == SAVE_FILE) {
            val pending = pendingSave()
            try {
                if (resultCode != RESULT_OK || uri == null) return
                if (!pending.isFile) { toast(this, "Not saved: the file is gone, download it again"); return }
                contentResolver.openOutputStream(uri)?.use { out -> pending.inputStream().use { it.copyTo(out) } } ?: throw java.io.IOException("cannot write there")
                toast(this, "Saved")
            } catch (e: Exception) {
                toast(this, "Not saved: ${e.message}")
            } finally {
                pending.delete()
            }
            return
        }
        if (requestCode != PICK_CONFIG || resultCode != RESULT_OK || uri == null) return
        val text = try {
            contentResolver.openInputStream(uri)?.use { inp ->
                // at most one byte more than allowed is read: a wrong, large file is refused without loading it
                val buf = ByteArray(MAX_CONFIG_BYTES + 1)
                var n = 0
                while (n < buf.size) {
                    val k = inp.read(buf, n, buf.size - n)
                    if (k < 0) break
                    n += k
                }
                if (n > MAX_CONFIG_BYTES) throw java.io.IOException("the file is larger than ${MAX_CONFIG_BYTES / 1024} KB: not an agent config")
                String(buf, 0, n, Charsets.UTF_8)
            } ?: throw java.io.IOException("cannot open the file")
        } catch (e: Exception) {
            importResult("Not imported: ${e.message}", ok = false)
            return
        }
        importConfig(text)
    }

    /** A configuration's text (picked, or offered by the dashboard): checked, then imported, asking before it replaces one. */
    internal fun importConfig(text: String) {
        // checked before anything is replaced; the same checks as the setup script's
        val cfg = try {
            io.github.angeeinstein.benchlink.core.Config.parse(text, filesDir, env = { null }, defaultHost = Settings.THIS_INSTRUMENT)
        } catch (e: ConfigException) {
            importResult("Not imported: ${e.message}", ok = false)
            return
        }
        val oldHub = try { if (Settings.hasConfig(this)) Settings.loadFile(this).hubUrl else null } catch (e: ConfigException) { null }
        val apply = {
            try {
                // a configuration for another benchlink: what the phone shared before does not carry over
                importResult("Imported: ${Settings.describe(Settings.install(this, text) { if (oldHub != null && oldHub != cfg.hubUrl) Settings.forgetChoices(this) })}", ok = true)
                rebuild()
                // a configuration that now has a camera device: ask for the camera right away, and the
                // service may need camera access (Android 11+)
                if (Settings.cameraDevices(this).isNotEmpty()) askForCamera()
                else if (Settings.locationDevices(this).isNotEmpty()) askForLocation()
                else if (Settings.microphoneDevices(this).isNotEmpty()) askForMicrophone()
                ensureCameraAccess()
            } catch (e: ConfigException) {
                importResult("Not imported: ${e.message}", ok = false)
            } catch (e: java.io.IOException) {
                importResult("Not imported: ${e.message}", ok = false)
            }
        }
        if (!Settings.hasConfig(this)) apply()
        else android.app.AlertDialog.Builder(this)
            .setTitle("Replace the configuration?")
            .setMessage("New: ${Settings.describe(cfg)}\n\nThe current configuration is replaced and the agent restarts with the new one.")
            .setPositiveButton("Replace") { _, _ -> apply() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // -- files the dashboard offers (DashboardWeb) -----------------------------------------------------
    /** A file waiting for Android's "save as": in the app's own storage, so it survives the app being ended meanwhile. */
    private fun pendingSave() = java.io.File(cacheDir, "pending-save.bin")

    /**
     * A file from the dashboard: a device's configuration can go straight into this app; any file can
     * be saved where the owner chooses (Android's "save as", no storage permission needed).
     */
    internal fun offerFile(name: String, mime: String, bytes: ByteArray) {
        val text = if (bytes.size <= MAX_CONFIG_BYTES) String(bytes, Charsets.UTF_8) else ""
        val save = save@{
            // one file at a time waits for the picker (a leftover older than 10 minutes is stale)
            val waiting = pendingSave()
            if (waiting.isFile && System.currentTimeMillis() - waiting.lastModified() < 600_000) {
                toast(this, "Another file is waiting to be saved: finish that first, then download this one again")
                return@save
            }
            try {
                waiting.writeBytes(bytes)
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime).putExtra(Intent.EXTRA_TITLE, name), SAVE_FILE)
            } catch (e: android.content.ActivityNotFoundException) {
                pendingSave().delete()
                toast(this, "No app on this phone saves files")
            } catch (e: java.io.IOException) {
                toast(this, "Not saved: ${e.message}")
            }
        }
        if (text.startsWith("# benchlink agent config")) {
            android.app.AlertDialog.Builder(this)
                .setTitle("A device's configuration")
                .setMessage("$name\n\nImport it into this app (the app asks before it replaces anything), or save the file?")
                .setPositiveButton("Import") { _, _ -> importConfig(text) }
                .setNeutralButton("Save file") { _, _ -> save() }
                .setNegativeButton("Cancel", null)
                .show()
        } else save()
    }

    private fun importResult(text: String, ok: Boolean) {
        Log.log(if (ok) io.github.angeeinstein.benchlink.core.Log.Level.INFO else io.github.angeeinstein.benchlink.core.Log.Level.WARNING, "benchlink.import", text)
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()
    }

    internal fun selected(f: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) = f(position)
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }

    override fun onPause() {
        AgentState.screenVisible = false
        handler.removeCallbacks(tick)
        dashboard?.pause()
        super.onPause()
    }

    companion object {
        private const val PICK_CONFIG = 7
        private const val SAVE_FILE = 8
        private const val ASK_CAMERA = 1
        private const val ASK_NOTIFICATIONS = 2
        private const val ASK_LOCATION = 3
        private const val ASK_MICROPHONE = 5
        private const val ASK_BLUETOOTH = 6
        private const val MAX_CONFIG_BYTES = 64 * 1024
    }
}
