package io.github.angeeinstein.benchlink.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import io.github.angeeinstein.benchlink.core.ConfigException
import io.github.angeeinstein.benchlink.core.DeviceConfig
import io.github.angeeinstein.benchlink.core.PhoneDriver

/** One tab's content: built once when shown (and again when the configuration or a permission changes), refreshed every second. */
abstract class TabPage(val a: MainActivity) {
    val ui get() = a.ui
    abstract val view: View
    open fun refresh() {}
}

/** What a device is, in a few words, for lists. */
fun describeDevice(d: DeviceConfig, effective: DeviceConfig?): String = when (d.driver) {
    "phone" -> {
        val f = effective?.let { PhoneDriver.featuresOf(it).keys } ?: emptySet()
        "Phone · " + if (f.isEmpty()) "nothing shared yet" else f.joinToString(", ") { PhoneDriver.LABELS[it] ?: it }
    }
    "serial" -> if (effective == null) "USB instrument · switched off in this app" else "USB instrument"
    "usbtmc" -> if (effective == null) "USB instrument (USBTMC) · switched off in this app" else "USB instrument (USBTMC)"
    "rigol_mho" -> "Oscilloscope"
    "scpi_raw" -> "SCPI instrument"
    "camera" -> "Camera"
    "sensors" -> "Sensors"
    "microphone" -> "Microphone"
    "generator" -> "Signal output"
    else -> d.driver
}

/** Tab 1: on a phone the place of the web dashboard (later); now this app's devices, a link to the dashboard and one STOP. */
class HomePage(a: MainActivity) : TabPage(a) {
    private val rows = mutableMapOf<String, Pair<TextView, TextView>>()
    /** The page's STOP, shown while a device of the app can switch something (checked each refresh). */
    private var stopButton: View? = null
    override val view: View = build()

    private fun build(): View {
        val col = ui.column(16)
        if (!Settings.hasConfig(a)) {
            val c = ui.card()
            ui.add(c, ui.text("Connect this app to benchlink", 20f, bold = true), 0)
            ui.add(c, ui.text("In the benchlink dashboard: Devices, + Add device. Scan its QR code here, " +
                "or paste its link: the app asks before it pairs. The scope is paired by the setup script on a PC (ADB).", 14f, color = Ui.MUT))
            a.addPairButtons(c)
            ui.add(col, c, 0)
            return ui.page(col)
        }
        val file = a.fileDevices()
        val effective = try { Settings.load(a).devices.associateBy { it.id } } catch (e: ConfigException) { emptyMap() }
        val devices = ui.card()
        ui.add(devices, ui.title(if (file.size == 1) "This app's device" else "This app's devices"), 0)
        for (d in file) {
            val r = ui.row()
            val dot = ui.text("●", 14f, color = Ui.MUT)
            ui.addInRow(r, dot)
            val texts = ui.column()
            texts.addView(ui.text(d.id, 15f, bold = true))
            texts.addView(ui.text(describeDevice(d, effective[d.id]), 13f, color = Ui.MUT))
            ui.addInRow(r, texts, 1f, gap = 10)
            val st = ui.text("", 13f)
            ui.addInRow(r, st)
            ui.add(devices, r, 10)
            rows[d.id] = dot to st
        }
        ui.add(col, devices, 0)
        val dash = ui.card()
        ui.add(dash, ui.title("Your benchlink dashboard"), 0)
        ui.add(dash, ui.text("Benches, devices, their history and Claude's activity." + when {
            !a.isPhone() -> ""
            !DashboardWeb.supported(a) -> " It opens in the browser: this phone's Android System WebView is too old to show it here (update it in the Play Store)."
            else -> " It opens in the browser (Settings → App → Dashboard in the app is off)."
        }, 14f, color = Ui.MUT))
        val url = try { dashboardUrl(Settings.loadFile(a).hubUrl) } catch (e: ConfigException) { null }
        if (url != null) ui.add(dash, ui.button("Open the dashboard", primary = true) {
            try { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { toast(a, "No browser on this device: open $url elsewhere.") }
        })
        ui.add(col, dash)
        stopButton = ui.button(if (file.size == 1) "STOP" else "STOP all of this app's devices", danger = true) { a.stopAll() }.also { ui.add(col, it) }
        refresh()
        return ui.page(col)
    }

    override fun refresh() {
        stopButton?.let { b ->
            // after a restart the same devices may switch something now (the flash, the sound output)
            val v = if (AgentState.links.any { it.driver.outputs }) View.VISIBLE else View.GONE
            if (b.visibility != v) b.visibility = v
        }
        val links = AgentState.links.associateBy { it.deviceId }
        for ((id, v) in rows) {
            val l = links[id]
            val (t, c) = when {
                l == null -> (if (AgentState.running) "not running" else "stopped") to Ui.MUT
                l.connected -> "online" to Ui.OK
                l.status.startsWith("offline") -> "offline" to Ui.WARN
                else -> l.status to Ui.ACCENT
            }
            v.first.setTextColor(c); v.second.text = t; v.second.setTextColor(c)
        }
    }

    companion object {
        /** The dashboard's address from the hub's (wss://host/device/connect → https://host). */
        fun dashboardUrl(hub: String): String? {
            val m = Regex("^(wss?)://([^/]+)").find(hub) ?: return null
            return (if (m.groupValues[1] == "ws") "http://" else "https://") + m.groupValues[2]
        }
    }
}

fun toast(ctx: Context, text: String) = android.widget.Toast.makeText(ctx, text, android.widget.Toast.LENGTH_LONG).show()

/** Tab 3: this app's own log, newest first, filtered by warnings or device; share or copy it. */
class LogPage(a: MainActivity) : TabPage(a) {
    private var filter = "all"
    private val chips = mutableMapOf<String, TextView>()
    private lateinit var lines: TextView
    private var shown: List<String>? = null
    override val view: View = build()

    private fun build(): View {
        val col = ui.column(16)
        val bar = ui.row()
        val keys = listOf("all", "warnings") + a.fileDevices().map { it.id }
        for (k in keys) {
            val c = ui.pill(if (k == "all") "All" else if (k == "warnings") "Warnings" else k, Ui.CARD, Ui.FG).apply {
                textSize = 13f
                setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8))
                isClickable = true
                setOnClickListener { filter = k; paint(); shown = null; refresh() }
            }
            ui.addInRow(bar, c)
            chips[k] = c
        }
        ui.add(col, android.widget.HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(bar) }, 0)
        lines = ui.text("", 12f).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true); setLineSpacing(0f, 1.2f) }
        val card = ui.card()
        ui.add(card, lines, 0)
        ui.add(col, card)
        val buttons = ui.row()
        ui.addInRow(buttons, ui.button("Share log") { share() }, 1f)
        ui.addInRow(buttons, ui.button("Copy") { copy() }, 1f)
        ui.add(col, buttons)
        ui.add(col, ui.note("This app's own log: what it did and why. Who used this phone, and for what, is in the Activity tab; all devices' in the dashboard's Activity page."))
        paint()
        refresh()
        return ui.page(col)
    }

    private fun paint() {
        for ((k, c) in chips) {
            val on = k == filter
            c.background = ui.rounded(if (on) Ui.INFO_BG else Ui.CARD, 999, stroke = if (on) Ui.ACCENT else Ui.BORDER)
            c.setTextColor(if (on) Ui.ACCENT else Ui.FG)
        }
    }

    private fun selected(): List<String> {
        val all = AgentState.log(500).asReversed()
        return when (filter) {
            "all" -> all
            // "HH:mm:ss L tag: message": L is the level's first letter
            "warnings" -> all.filter { it.length > 9 && it[9] in "WE" }
            else -> all.filter { it.contains(" $filter:") || it.contains(" $filter.") }
        }
    }

    override fun refresh() {
        val l = selected().take(300)
        if (l == shown) return
        shown = l
        lines.text = if (l.isEmpty()) "Nothing yet." else l.joinToString("\n")
    }

    private fun share() {
        val text = selected().joinToString("\n")
        try {
            a.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_SUBJECT, "benchlink log"), "Share the log"))
        } catch (e: Exception) { toast(a, "Nothing to share it with on this device: use Copy.") }
    }

    private fun copy() {
        a.service<ClipboardManager>(Context.CLIPBOARD_SERVICE)?.setPrimaryClip(ClipData.newPlainText("benchlink log", selected().joinToString("\n")))
        toast(a, "Log copied")
    }
}

/** A titled section of a list page (Settings, a device's page): its heading above a card. */
fun section(ui: Ui, col: LinearLayout, title: String): LinearLayout {
    ui.add(col, ui.text(title.uppercase(), 12f, bold = true, color = Ui.MUT).apply { letterSpacing = 0.05f; setPadding(ui.dp(4), 0, 0, 0) }, if (col.childCount == 0) 0 else 22)
    val c = ui.card().apply { setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6)) }
    ui.add(col, c, 8)
    return c
}

/**
 * One entry of a section: a title, a line below and something at the right (a switch, a status, an
 * arrow). With [onClick] the whole entry can be tapped (and shows an arrow unless [right] is given).
 * Returns the line below, to update it.
 */
fun entry(ui: Ui, parent: LinearLayout, title: String, sub: String, right: View? = null, onClick: (() -> Unit)? = null): TextView {
    val r = ui.row()
    r.minimumHeight = ui.dp(56)
    r.setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6))
    val t = ui.column()
    t.addView(ui.text(title, 15f, bold = true))
    val s = ui.text(sub, 13f, color = Ui.MUT)
    if (sub.isNotEmpty()) t.addView(s)
    ui.addInRow(r, t, 1f)
    val end = right ?: if (onClick != null) ui.text("\u203a", 22f, color = Ui.MUT) else null
    if (end != null) ui.addInRow(r, end, gap = 12)
    if (onClick != null) { ui.tappable(r, onClick); r.contentDescription = title }
    if (parent.childCount > 0) ui.add(parent, android.view.View(ui.ctx).apply { setBackgroundColor(Ui.LINE) }, 0).layoutParams =
        LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { leftMargin = ui.dp(8); rightMargin = ui.dp(8) }
    ui.add(parent, r, 0)
    return s
}

/** A device's state in a word, with its colour (lists and the device's page). */
fun linkState(id: String): Pair<String, Int> {
    val l = AgentState.links.firstOrNull { it.deviceId == id }
    return when {
        l == null -> (if (AgentState.running) "not running" else "stopped") to Ui.MUT
        l.connected -> "online" to Ui.OK
        l.status.startsWith("offline") -> "offline" to Ui.WARN
        else -> l.status to Ui.ACCENT
    }
}

/**
 * Tab 4: what is set up once, as a list in sections. Connection (benchlink, on or off), this app's
 * devices (each opens its own page), on a phone Android's permissions, and the app itself.
 */
class SettingsPage(a: MainActivity) : TabPage(a) {
    private val states = mutableMapOf<String, TextView>()
    private var updateLine: TextView? = null
    private var updateButton: TextView? = null
    override val view: View = build()

    /** The version's line and button: check, then download to Downloads, then open that folder. */
    private fun showUpdate() {
        val u = AppUpdate.shown
        updateLine?.text = u.text
        updateButton?.apply {
            text = when (u.step) {
                AppUpdate.Step.CHECK, AppUpdate.Step.BUSY -> "Check"
                AppUpdate.Step.DOWNLOAD -> "Download"
                AppUpdate.Step.OPEN -> "Open"
            }
            contentDescription = when (u.step) {
                AppUpdate.Step.DOWNLOAD -> "Download the update"
                AppUpdate.Step.OPEN -> "Open Downloads"
                else -> "Check for updates"
            }
            isEnabled = u.step != AppUpdate.Step.BUSY
            alpha = if (isEnabled) 1f else 0.5f
        }
    }

    private fun updateTapped() {
        when (AppUpdate.shown.step) {
            AppUpdate.Step.CHECK -> AppUpdate.check(a)
            AppUpdate.Step.DOWNLOAD -> a.saveUpdate()
            AppUpdate.Step.OPEN -> try { a.startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)) }
                catch (e: Exception) { toast(a, "Open the Downloads folder in the Files app.") }
            AppUpdate.Step.BUSY -> {}
        }
        showUpdate()
    }

    private fun allowed(ok: Boolean, ask: () -> Unit): View =
        if (ok) ui.text("Allowed", 13f, bold = true, color = Ui.OK)
        else ui.pill("Allow", Ui.WARN_BG, Ui.WARN).apply { textSize = 14f; setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8)); isClickable = true; setOnClickListener { ask() } }

    private fun build(): View {
        val col = ui.column(16)
        val cfg = if (Settings.hasConfig(a)) try { Settings.loadFile(a) } catch (e: ConfigException) { null } else null

        // connection: where, whether it runs in the background, and what lets it keep running
        val conn = section(ui, col, "Connection")
        when {
            !Settings.hasConfig(a) -> entry(ui, conn, "Not paired yet", "pair below with a link from the dashboard, or import a file")
            cfg == null -> entry(ui, conn, "Configuration", "has an error: pair again or import it again")
            else -> {
                entry(ui, conn, cfg.hubUrl.substringAfter("://").substringBefore('/'), "benchlink")
                // on or off: the page is built again when that changes (MainActivity.state)
                val (row, _, _) = ui.switchRow("Run in the background", "On: stays connected with the app closed and after a restart. " +
                    "Off: disconnects now and stays offline until you switch this on (the same as Pause).", Settings.enabled(a) && AgentState.running) { on ->
                    if (on) {
                        Settings.setEnabled(a, true)
                        AgentService.send(a, AgentService.ACTION_RESTART)
                    } else {
                        Settings.setEnabled(a, false)
                        AgentService.send(a, AgentService.ACTION_STOP)
                    }
                }
                row.setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6))
                ui.add(conn, android.view.View(a).apply { setBackgroundColor(Ui.LINE) }, 0).layoutParams =
                    LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { leftMargin = ui.dp(8); rightMargin = ui.dp(8) }
                ui.add(conn, row, 0)
            }
        }
        if (Settings.hasConfig(a)) {
            val battery = android.os.Build.VERSION.SDK_INT >= 23 && a.service<android.os.PowerManager>(Context.POWER_SERVICE)?.isIgnoringBatteryOptimizations(a.packageName) == false
            entry(ui, conn, "Battery use", if (battery) "restricted: Android may stop benchlink" else "not restricted: Android lets it run", if (!battery) ui.text("OK", 13f, bold = true, color = Ui.OK) else ui.pill("Change", Ui.WARN_BG, Ui.WARN).apply {
                textSize = 14f; setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8)); isClickable = true
                setOnClickListener {
                    try { a.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    catch (e: Exception) { toast(a, "Open Android's settings → Apps → benchlink → Battery.") }
                }
            })
            if (android.os.Build.VERSION.SDK_INT >= 33) entry(ui, conn, "Notifications", "that benchlink runs, and app updates", allowed(a.hasPermission(android.Manifest.permission.POST_NOTIFICATIONS)) {
                a.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, a.packageName))
            })
        }

        // the devices: each opens its page (status, what it is, Remove)
        val dev = section(ui, col, if (cfg?.devices?.size == 1) "This app's device" else "This app's devices")
        if (cfg != null) {
            val effective = try { Settings.load(a).devices.associateBy { it.id } } catch (e: ConfigException) { emptyMap() }
            for (d in cfg.devices) {
                states[d.id] = entry(ui, dev, d.id, describeDevice(d, effective[d.id])) { a.openSub("device:${d.id}") }
            }
        }
        if (a.canScan()) entry(ui, dev, "Scan a pairing code", "the QR code from the dashboard: Devices, + Add device") { a.scanPairingCode() }
        entry(ui, dev, "Paste a pairing link", "the same page's Copy link") { a.pastePairingLink() }

        // the dashboard: a tab in the app (optional), always the browser
        if (cfg != null) {
            val dash = section(ui, col, "Dashboard")
            if (a.isPhone() && DashboardWeb.supported(a)) {
                val (row, _, _) = ui.switchRow("Dashboard in the app", "its own tab; off: it opens in the browser", Settings.webDashboard(a)) { on ->
                    Settings.setWebDashboard(a, on)
                    a.handler.post { a.rebuild() }
                }
                row.setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6))
                ui.add(dash, row, 0)
            }
            val url = HomePage.dashboardUrl(cfg.hubUrl)
            if (url != null) entry(ui, dash, "Open in the browser", url.substringAfter("://").trimEnd('/')) {
                try { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { toast(a, "No browser on this device: open $url elsewhere.") }
            }
        }

        // the app itself
        val app = section(ui, col, "App")
        val button = ui.pill("Check", Ui.GREY_BG, Ui.FG).apply { textSize = 14f; setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8)); isClickable = true; setOnClickListener { updateTapped() } }
        updateButton = button
        updateLine = entry(ui, app, "Version ${io.github.angeeinstein.benchlink.BuildConfig.VERSION_NAME}", AppUpdate.shown.text, button)
        AppUpdate.checkNowAndThen(a)
        entry(ui, app, "Log", "what the app did and why, for troubleshooting") { a.openSub("log") }
        entry(ui, app, "About benchlink", "open source: github.com/angeeinstein/benchlink") {
            try { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/angeeinstein/benchlink"))) } catch (e: Exception) { toast(a, "No browser on this device.") }
        }
        refresh()
        return ui.page(col)
    }

    override fun refresh() {
        showUpdate()
        for ((id, v) in states) {
            val base = v.tag as? String ?: v.text.toString().also { v.tag = it }
            v.text = "$base · ${linkState(id).first}"
        }
    }
}

/**
 * A device's own page (from Settings): its state, what it is, its newest log lines, and Remove. The
 * place for more about one device later (its settings in the app, the dashboard's page for it).
 */
class DevicePage(a: MainActivity, private val id: String) : TabPage(a) {
    private lateinit var state: TextView
    private lateinit var lines: TextView
    private var shown: List<String>? = null
    override val view: View = build()

    private fun build(): View {
        val col = ui.column(16)
        val d = a.fileDevices().first { it.id == id }
        val effective = try { Settings.load(a).devices.firstOrNull { it.id == id } } catch (e: ConfigException) { null }
        val st = section(ui, col, "State")
        state = entry(ui, st, describeDevice(d, effective), "…")
        if (d.driver == "phone") entry(ui, st, "What it shares and its settings", "in the This phone tab") { a.goTo("phone") }
        if (Settings.isInstrument(d)) entry(ui, st, "Its settings", "in the Instruments tab (baud rate, emergency stop commands)") { a.goTo("instruments") }
        val host = (d.raw["host"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        if (host != null && host != Settings.THIS_INSTRUMENT) entry(ui, st, "Instrument", host)
        // Remove here, near the top (a small screen shows it without scrolling); it asks first
        val rm = entry(ui, st, "Remove from this app", "asks first; its key stays valid in benchlink", ui.text("")) { remove() }
        (rm.parent as? LinearLayout)?.let { col2 ->
            (col2.getChildAt(0) as? TextView)?.setTextColor(Ui.BAD)
            (col2.parent as? View)?.contentDescription = "Remove $id"
        }

        val log = section(ui, col, "Newest log lines")
        // one line each, not wrapped (scrolls sideways): a few lines, and Remove stays close below
        lines = ui.text("", 12f).apply { typeface = Typeface.MONOSPACE; setHorizontallyScrolling(true); setLineSpacing(0f, 1.2f); setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8)) }
        ui.add(log, android.widget.HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(lines) }, 0)
        entry(ui, log, "The whole log", "Settings, Log") { a.openSub("log") }

        refresh()
        return ui.page(col)
    }

    /** Removes this device from the app, after asking; the others run on. */
    private fun remove() {
        val last = try { Settings.loadFile(a).devices.size <= 1 } catch (e: ConfigException) { false }
        android.app.AlertDialog.Builder(a)
            .setTitle("Remove $id?")
            .setMessage(buildString {
                append("This app stops connecting as $id")
                append(if (last) ". It is the only device here: the app is then not connected until you import a configuration or open a link again." else "; the other devices run on.")
                append(" What it shared and its settings (This phone) are forgotten.\n\n")
                append("Its key stays valid in benchlink: delete the device in the dashboard (or give it a new key) to revoke it.")
            })
            .setPositiveButton("Remove") { _, _ ->
                try {
                    Settings.removeDevice(a, id)
                    toast(a, "Removed: $id")
                } catch (e: ConfigException) {
                    toast(a, "Not removed: ${e.message}")
                } catch (e: java.io.IOException) {
                    toast(a, "Not removed: ${e.message}")
                }
                a.closeSub()
                a.rebuild()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun refresh() {
        val (t, c) = linkState(id)
        state.text = t
        state.setTextColor(c)
        val l = AgentState.log(500).asReversed().filter { it.contains(" $id:") || it.contains(" $id.") }.take(6)
        if (l == shown) return
        shown = l
        lines.text = if (l.isEmpty()) "Nothing yet." else l.joinToString("\n")
    }
}
