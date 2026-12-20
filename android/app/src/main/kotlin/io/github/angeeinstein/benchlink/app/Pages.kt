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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import io.github.angeeinstein.benchlink.core.strOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
        "Phone · " + if (f.isEmpty()) "nothing shared yet" else f.joinToString(", ")
    }
    "serial" -> if (effective == null) "USB instrument · switched off in this app" else "USB instrument"
    "rigol_mho" -> "Oscilloscope"
    "scpi_raw" -> "SCPI instrument"
    "camera" -> "Camera"
    "sensors" -> "Sensors"
    "microphone" -> "Microphone"
    else -> d.driver
}

/** Tab 1: on a phone the place of the web dashboard (later); now this app's devices, a link to the dashboard and one STOP. */
class HomePage(a: MainActivity) : TabPage(a) {
    private val rows = mutableMapOf<String, Pair<TextView, TextView>>()
    override val view: View = build()

    private fun build(): View {
        val col = ui.column(16)
        if (!Settings.hasConfig(a)) {
            val c = ui.card()
            ui.add(c, ui.text("Connect this app to benchlink", 20f, bold = true), 0)
            ui.add(c, ui.text("In the benchlink dashboard: Add device, then download its configuration file here and import it. " +
                "On an instrument without a browser (the scope), hand it over with the setup script (ADB).", 14f, color = Ui.MUT))
            ui.add(c, ui.button("Import configuration…", primary = true) { a.pickConfig() })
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
        ui.add(dash, ui.text("Benches, devices, their history and Claude's activity. For now it opens in the browser; later it appears right here.", 14f, color = Ui.MUT))
        val url = try { dashboardUrl(Settings.loadFile(a).hubUrl) } catch (e: ConfigException) { null }
        if (url != null) ui.add(dash, ui.button("Open the dashboard", primary = true) {
            try { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { toast(a, "No browser on this device: open $url elsewhere.") }
        })
        ui.add(col, dash)
        ui.add(col, ui.button(if (file.size == 1) "STOP" else "STOP all of this app's devices", danger = true) { stopAll() })
        refresh()
        return ui.page(col)
    }

    /** Every device of this app to its safe state at once (each driver's emergency_stop), as the dashboard's STOP. */
    private fun stopAll() {
        val links = AgentState.links
        if (links.isEmpty()) { toast(a, "Nothing runs: no device to stop."); return }
        a.scope.launch {
            // all at once: one slow instrument must not hold up the others; each driver's own answer is
            // shown (a device without stop commands says that nothing was sent)
            val results = withContext(Dispatchers.IO) {
                links.map { l ->
                    async {
                        l.deviceId to try {
                            l.driver.handle("emergency_stop", null).joinToString(" ") { it.strOrNull("text") ?: "done" }
                        } catch (e: Exception) { "FAILED: ${e.message}" }
                    }
                }.awaitAll()
            }
            val text = results.joinToString("; ") { (id, r) -> "$id: $r" }
            io.github.angeeinstein.benchlink.core.Log.w("benchlink.app", "STOP from the app: $text")
            toast(a, text)
        }
    }

    override fun refresh() {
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
        ui.add(col, ui.note("This app's own log: what it did and why. Requests from Claude and the dashboard for all devices are in the dashboard's Activity page."))
        paint()
        refresh()
        return ui.page(col)
    }

    private fun paint() {
        for ((k, c) in chips) {
            val on = k == filter
            c.background = ui.rounded(if (on) Ui.INFO_BG else Ui.CARD, 999, stroke = if (on) Ui.ACCENT else 0xffc9c9c2.toInt())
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

/**
 * Tab 4: what is set up once. The connection (benchlink, this app's devices, import, start and
 * stop), on a phone Android's permissions and the battery, and the app (version, updates, about).
 * Room for what comes later (notifications, the dashboard in the app) is kept here.
 */
class SettingsPage(a: MainActivity) : TabPage(a) {
    private val status = mutableMapOf<String, TextView>()
    override val view: View = build()

    private fun group(col: LinearLayout, title: String): LinearLayout {
        ui.add(col, ui.text(title.uppercase(), 12f, bold = true, color = Ui.MUT).apply { letterSpacing = 0.05f }, if (col.childCount == 0) 0 else 20)
        val c = ui.card()
        ui.add(col, c, 6)
        return c
    }

    private fun line(parent: LinearLayout, title: String, sub: String, right: View? = null): TextView {
        val r = ui.row()
        r.minimumHeight = ui.dp(48)
        val t = ui.column()
        t.addView(ui.text(title, 15f, bold = true))
        val s = ui.text(sub, 13f, color = Ui.MUT)
        t.addView(s)
        ui.addInRow(r, t, 1f)
        if (right != null) ui.addInRow(r, right, gap = 12)
        ui.add(parent, r, if (parent.childCount == 0) 0 else 8)
        return s
    }

    private fun allowed(ok: Boolean, ask: () -> Unit): View =
        if (ok) ui.text("Allowed", 13f, bold = true, color = Ui.OK)
        else ui.pill("Allow", Ui.WARN_BG, Ui.WARN).apply { textSize = 14f; setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8)); isClickable = true; setOnClickListener { ask() } }

    private fun build(): View {
        val col = ui.column(16)
        val conn = group(col, "Connection")
        if (Settings.hasConfig(a)) {
            val cfg = try { Settings.loadFile(a) } catch (e: ConfigException) { null }
            if (cfg == null) line(conn, "Configuration", "has an error: import it again")
            else {
                line(conn, "benchlink", cfg.hubUrl.substringAfter("://").substringBefore('/'))
                val effective = try { Settings.load(a).devices.associateBy { it.id } } catch (e: ConfigException) { emptyMap() }
                for (d in cfg.devices) status[d.id] = line(conn, d.id, describeDevice(d, effective[d.id]), ui.button("Remove") { remove(d.id) }.apply {
                    contentDescription = "Remove ${d.id}"
                })
            }
        } else line(conn, "Not connected yet", "import the configuration file from the benchlink dashboard")
        ui.add(conn, ui.button("Import configuration…") { a.pickConfig() })
        val r = ui.row()
        ui.addInRow(r, ui.button("Stop") {
            Settings.setEnabled(a, false)
            AgentService.send(a, AgentService.ACTION_STOP)
        }, 1f)
        ui.addInRow(r, ui.button(a.getString(io.github.angeeinstein.benchlink.R.string.start).let { if (AgentState.running) "Restart" else it }, primary = true) {
            if (!Settings.hasConfig(a)) { toast(a, "No configuration yet: import it first."); return@button }
            Settings.setEnabled(a, true)
            AgentService.send(a, AgentService.ACTION_RESTART)
        }, 1f)
        ui.add(conn, r)

        if (a.isPhone()) {
            val ph = group(col, "This phone")
            line(ph, "What this phone shares", "camera, sensors, microphone, position: in the Phone tab", ui.button("Open") { a.select("phone") })
            if (Settings.cameraDevices(a).isNotEmpty()) line(ph, "Camera", "for pictures", allowed(a.hasPermission(android.Manifest.permission.CAMERA)) { a.askForCamera() })
            if (Settings.microphoneDevices(a).isNotEmpty()) line(ph, "Microphone", "for recordings", allowed(PhoneMicrophone.hasPermission(a)) { a.askForMicrophone() })
            if (Settings.locationDevices(a).isNotEmpty()) line(ph, "Position", "where the phone is", allowed(PhoneSensors.hasLocationPermission(a)) { a.askForLocation() })
            if (android.os.Build.VERSION.SDK_INT >= 33) line(ph, "Notifications", "the status notification", allowed(a.hasPermission(android.Manifest.permission.POST_NOTIFICATIONS)) {
                a.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, a.packageName))
            })
            val battery = android.os.Build.VERSION.SDK_INT >= 23 && a.service<android.os.PowerManager>(Context.POWER_SERVICE)?.isIgnoringBatteryOptimizations(a.packageName) == false
            line(ph, "Battery use", if (battery) "restricted: the phone may stop benchlink" else "keeps running", if (!battery) ui.text("OK", 13f, bold = true, color = Ui.OK) else ui.pill("Change", Ui.WARN_BG, Ui.WARN).apply {
                textSize = 14f; setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8)); isClickable = true
                setOnClickListener {
                    try { a.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    catch (e: Exception) { toast(a, "Open Android's settings → Apps → benchlink → Battery.") }
                }
            })
        }

        val app = group(col, "App")
        line(app, "Version", "${io.github.angeeinstein.benchlink.BuildConfig.VERSION_NAME} · updates are installed from the dashboard (device page → App update)")
        line(app, "Notifications", "later: only for events you choose", ui.pill("later", Ui.GREY_BG, Ui.MUT))
        line(app, "Dashboard in the app", "later: the dashboard in the first tab", ui.pill("later", Ui.GREY_BG, Ui.MUT))
        line(app, "About", "open source: github.com/angeeinstein/benchlink", ui.button("Open") {
            try { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/angeeinstein/benchlink"))) } catch (e: Exception) { toast(a, "No browser on this device.") }
        })
        refresh()
        return ui.page(col)
    }

    /** Removes one device from this app, after asking; the others run on. */
    private fun remove(id: String) {
        val last = try { Settings.loadFile(a).devices.size <= 1 } catch (e: ConfigException) { false }
        android.app.AlertDialog.Builder(a)
            .setTitle("Remove $id?")
            .setMessage(buildString {
                append("This app stops connecting as $id")
                append(if (last) ". It is the only device here: the app is then not connected until you import a configuration or open a link again." else "; the other devices run on.")
                append(" What it shared and its settings in the Phone tab are forgotten.\n\n")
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
                a.rebuild()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun refresh() {
        val links = AgentState.links.associateBy { it.deviceId }
        for ((id, v) in status) {
            val l = links[id] ?: continue
            val base = v.tag as? String ?: v.text.toString().also { v.tag = it }
            v.text = "$base · ${if (l.connected) "online" else l.status}"
        }
    }
}
