package io.github.angeeinstein.benchlink.app

import android.Manifest
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import io.github.angeeinstein.benchlink.core.DeviceConfig
import io.github.angeeinstein.benchlink.core.DeviceLink
import io.github.angeeinstein.benchlink.core.Drivers
import io.github.angeeinstein.benchlink.core.PhoneDriver
import io.github.angeeinstein.benchlink.core.SensorKind
import io.github.angeeinstein.benchlink.core.b64decode
import io.github.angeeinstein.benchlink.core.strOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/**
 * The "This phone" tab (docs/DEVICE_MODEL.md section 6): what this phone shares with benchlink, as
 * tiles. A tile's switch decides whether benchlink may use the feature at all; it shows the value as
 * sent and Android's permission (a tap asks for it); a tap on a tile with more opens its page
 * ([detail]: camera, motion, bluetooth, sound). A switch changes the app's own setting
 * (Settings.share); the agent then connects again with the new list.
 */
class PhonePage(a: MainActivity, private val detail: String? = null) : TabPage(a) {
    /** device id -> (switch key -> value text): filled from the newest values every second. */
    private val values = mutableMapOf<String, MutableMap<String, TextView>>()
    private val headers = mutableMapOf<String, TextView>()
    override val view: View = build()

    private fun build(): View {
        val col = ui.column(16)
        val file = a.fileDevices()
        val phones = file.filter { it.driver == "phone" }
        for (p in phones) if (detail == null) tiles(col, p) else detailOf(col, p, detail)
        if (phones.isEmpty() && detail == null && file.none { it.driver in LEGACY }) {
            // only instruments here so far: this phone itself shares nothing until it is paired
            val c = ui.card()
            ui.add(c, ui.title("This phone is not paired yet"), 0)
            ui.add(c, ui.note("Its camera, sensors and microphone can be in benchlink too: in the dashboard, Add device, " +
                "Phone, tablet or scope, then scan the code or paste the link here. Its instruments stay as they are."))
            ui.add(c, ui.button("Paste a pairing link", primary = true) { a.pastePairingLink() })
            ui.add(col, c, 0)
        }
        // devices set up before the phone device: their camera settings stay here
        if (detail == null) for (d in file.filter { it.driver in LEGACY }) {
            val c = ui.card()
            ui.add(c, ui.title("${d.id} (${d.driver})"), 0)
            ui.add(c, ui.note("Set up as a single ${d.driver} device. To choose here what the phone shares, pair this phone in the dashboard (Add device, Phone, tablet or scope): it becomes one device."))
            if (d.driver == "camera") cameraControls(c, d)
            // Android's permissions for it: here, since such a device has no tiles
            if (d.id in Settings.cameraDevices(a) && !a.hasPermission(Manifest.permission.CAMERA)) ui.add(c, ui.button("Allow camera") { a.askForCamera() })
            if (d.id in Settings.microphoneDevices(a) && !PhoneMicrophone.hasPermission(a)) ui.add(c, ui.button("Allow microphone") { a.askForMicrophone() })
            if (d.id in Settings.locationDevices(a) && !PhoneSensors.hasLocationPermission(a)) ui.add(c, ui.button("Allow location") { a.askForLocation() })
            if (d.id in Settings.bluetoothDevices(a) && !PhoneBluetooth.hasPermission(a)) ui.add(c, ui.button("Allow Bluetooth") { a.askForBluetooth() })
            ui.add(col, c, 12)
        }
        refresh()
        return ui.page(col)
    }

    /** One feature of the phone as a tile. */
    private class Feature(val key: String, val title: String, val about: String, val detail: String? = null,
                          val allowed: (() -> Boolean)? = null, val ask: (() -> Unit)? = null, val value: String? = null, val live: Boolean = false)

    private fun features(p: DeviceConfig): List<Feature> {
        val cams = PhoneCamera.list(a)
        val has = try { PhoneSensors(a, PhoneDriver.partConfig(p, "sensors")).available() } catch (e: Exception) { emptySet() }
        return buildList {
            if (cams.isNotEmpty()) add(Feature("camera", "Camera", "pictures, flash", "camera", { a.hasPermission(Manifest.permission.CAMERA) }, { a.askForCamera() },
                if (cams.size == 1) "1 camera" else "${cams.size} cameras"))
            if (SensorKind.ACCEL in has) add(Feature("sensors.motion", "Tilt and motion", "spirit level, vibration", "motion", live = true))
            if (SensorKind.ACCEL in has && SensorKind.MAGNETIC in has) add(Feature("sensors.compass", "Compass", "heading", live = true))
            if (SensorKind.LIGHT in has) add(Feature("sensors.light", "Light", "brightness", live = true))
            if (SensorKind.PRESSURE in has) add(Feature("sensors.pressure", "Air pressure", "barometer", live = true))
            add(Feature("sensors.battery", "Battery", "charge, temperature", live = true))
            add(Feature("microphone", "Microphone", "recordings, sound level", null, { PhoneMicrophone.hasPermission(a) }, { a.askForMicrophone() }))
            add(Feature("location", "Position", "where the phone is (GPS)", null, { PhoneSensors.hasLocationPermission(a) }, { a.askForLocation() }))
            add(Feature("generator", "Sound output", "tones and sweeps from the jack", "sound"))
            add(Feature("bluetooth", "Bluetooth", "devices in range", "bluetooth", { PhoneBluetooth.hasPermission(a) }, { a.askForBluetooth() }))
        }
    }

    /** The switches of a phone device: turned on or off in the app's own settings, then the agent runs again. */
    private fun toggler(p: DeviceConfig): (String, Boolean) -> Unit {
        val on = Settings.share(a, p).toMutableSet()
        return { key, enable ->
            if (enable) on += key else on -= key
            if (key == "camera" && !enable) on -= "camera.light"
            if (key == "camera" && enable) on += "camera.light"
            Settings.setShare(a, p.id, on)
            // a feature that needs Android's permission: asked right away
            if (enable) when (key) {
                "camera" -> a.askForCamera()
                "microphone" -> a.askForMicrophone()
                "location" -> a.askForLocation()
                "bluetooth" -> a.askForBluetooth()
            }
            a.applyChanges()
            a.handler.post { a.rebuild() }
        }
    }

    // -- the tiles ------------------------------------------------------------------------------------
    private fun tiles(col: LinearLayout, p: DeviceConfig) {
        val on = Settings.share(a, p)
        val toggle = toggler(p)
        val vals = mutableMapOf<String, TextView>()
        values[p.id] = vals
        val head = ui.text("", 13f, color = Ui.MUT).apply { setPadding(ui.dp(4), 0, ui.dp(4), 0) }
        headers[p.id] = head
        ui.add(col, head, 0)
        val count = features(p).count { it.key in on }
        val label = ui.row()
        ui.addInRow(label, ui.text("WHAT THIS PHONE SHARES", 12f, bold = true, color = Ui.MUT).apply { letterSpacing = 0.05f }, 1f)
        ui.addInRow(label, ui.text("$count of ${features(p).size} on", 12f, color = Ui.MUT))
        label.setPadding(ui.dp(4), 0, ui.dp(4), 0)
        ui.add(col, label, 10)
        val perRow = if (a.resources.configuration.screenWidthDp >= 600) 3 else 2
        var row: LinearLayout? = null
        for ((n, f) in features(p).withIndex()) {
            if (n % perRow == 0) row = ui.row(10).also { ui.add(col, it, 10) }
            ui.addInRow(row!!, tile(f, f.key in on, toggle, vals), 1f, gap = 10)
        }
        // an incomplete last row: the tiles keep their width
        val rest = features(p).size % perRow
        if (rest != 0) repeat(perRow - rest) { ui.addInRow(row!!, View(a), 1f, gap = 10) }
        ui.add(col, ui.note("Off: benchlink cannot use it at all. On: the dashboard can use it, and AI agents as far as the dashboard allows them. " +
            "Measurements use the sensors that are on.").apply { setPadding(ui.dp(4), 0, ui.dp(4), 0) }, 12)
    }

    private fun tile(f: Feature, on: Boolean, toggle: (String, Boolean) -> Unit, vals: MutableMap<String, TextView>): View {
        val ask = on && f.allowed?.invoke() == false
        val c = ui.column(12)
        c.background = ui.touch(ui.rounded(Ui.CARD, 16, stroke = if (ask) Ui.WARN else Ui.LINE), 16)
        c.minimumHeight = ui.dp(124)
        val top = ui.row()
        ui.addInRow(top, ui.text(f.title, 15f, bold = true), 1f)
        ui.addInRow(top, ui.toggle(on, f.title) { toggle(f.key, it) })
        c.addView(top)
        val value = ui.text(if (!on) "off" else f.value ?: "", 17f, bold = true, color = if (on) Ui.FG else Ui.MUT).apply {
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
        }
        if (on && f.live) vals[f.key] = value
        c.addView(value)
        val (status, colour) = when {
            !on -> "benchlink cannot use it" to Ui.MUT
            ask -> "Android: tap to allow" to Ui.WARN
            f.allowed != null -> "Android: allowed" to Ui.OK
            else -> f.about to Ui.MUT
        }
        c.addView(ui.text(status, 12f, color = colour).apply { setPadding(0, ui.dp(2), 0, 0) })
        c.isClickable = true
        c.isFocusable = true
        c.contentDescription = "${f.title}: ${if (on) "on" else "off"}, $status"
        c.setOnClickListener {
            when {
                ask -> f.ask?.invoke()
                f.detail != null -> a.openSub("feature:${f.detail}")
            }
        }
        return c
    }

    // -- a feature's own page ----------------------------------------------------------------------------
    private fun detailOf(col: LinearLayout, p: DeviceConfig, which: String) {
        val on = Settings.share(a, p)
        val toggle = toggler(p)
        val vals = mutableMapOf<String, TextView>()
        values[p.id] = vals
        when (which) {
            "camera" -> {
                val cams = PhoneCamera.list(a)
                val cam = ui.card()
                if (cams.isEmpty()) ui.add(cam, ui.note("This phone has no camera benchlink can use."), 0)
                else {
                    val allowed = a.hasPermission(Manifest.permission.CAMERA)
                    ui.add(cam, ui.switchRow("Pictures", cams.joinToString(", ") { it.name } + if ("camera" in on && !allowed) " · not allowed yet" else "", "camera" in on) { toggle("camera", it) }.first, 0)
                    if ("camera" in on) {
                        if (!allowed) ui.add(cam, ui.button("Allow camera") { a.askForCamera() })
                        val source = PhoneCamera(a, p.id)
                        if (cams.any { source.hasLight(it) }) {
                            ui.add(cam, ui.switchRow("Flash light", "for pictures, and as a lamp", "camera.light" in on) { toggle("camera.light", it) }.first)
                        }
                        cameraControls(cam, p)
                    }
                }
                ui.add(col, cam, 0)
            }
            "motion" -> {
                val c = ui.card()
                val (row, _, v) = ui.switchRow("Tilt and motion", "spirit level, vibration, rotation · no Android permission needed", "sensors.motion" in on) { toggle("sensors.motion", it) }
                vals["sensors.motion"] = v
                ui.add(c, row, 0)
                if ("sensors.motion" in on) {
                    val r = ui.row()
                    ui.addInRow(r, ui.button("Zero here", primary = true) { level(p.id, "zero") }, 1f)
                    ui.addInRow(r, ui.button("True level") { level(p.id, "clear_zero") }, 1f)
                    ui.add(c, r)
                    ui.add(c, ui.note("Zero here: this position counts as level from now on. True level: back to the phone's own level."))
                }
                ui.add(col, c, 0)
            }
            "sound" -> {
                val c = ui.card()
                ui.add(c, ui.switchRow("Tones and sweeps", "from the headset jack (or the speaker): sine, square, noise, sweeps" +
                    if ("generator" in on && "microphone" in on) "; with the microphone: frequency response" else "", "generator" in on) { toggle("generator", it) }.first, 0)
                ui.add(c, ui.note("The level is a share of full scale; the phone's media volume scales it. AC only, about 1 V at most. " +
                    "For a circuit: a headset cable (TRRS) from the jack; with the microphone shared too, benchlink can measure its frequency response."))
                ui.add(col, c, 0)
            }
            "bluetooth" -> bluetooth(col, "bluetooth" in on) { toggle("bluetooth", it) }
        }
    }

    // -- Bluetooth: the switch, and which devices Claude may use ------------------------------------
    private fun bluetooth(col: LinearLayout, on: Boolean, toggle: (Boolean) -> Unit) {
        val c = ui.card()
        ui.add(c, ui.title("Bluetooth"), 0)
        val allowedPerm = PhoneBluetooth.hasPermission(a)
        ui.add(c, ui.switchRow("Bluetooth devices", "scan, Bluetooth LE and serial (SPP), only with the devices allowed below" +
            if (on && !allowedPerm) " · not allowed yet" else "", on) { toggle(it) }.first)
        if (on) {
            if (!allowedPerm) ui.add(c, ui.button("Allow Bluetooth") { a.askForBluetooth() })
            ui.add(c, ui.note("Claude may connect only to the devices switched on here. Classic (serial) devices are paired in Android's Bluetooth settings first. Writing to a device is explicit: Claude asks first, unless you allow more in the dashboard."), 10)
            val bt = PhoneBluetooth(a)
            val allowed = Settings.btAllowed(a)
            val known = linkedMapOf<String, io.github.angeeinstein.benchlink.core.BtDevice>()
            for (d in lastScan) known[d.address] = d
            for (addr in allowed) if (addr !in known) known[addr] = io.github.angeeinstein.benchlink.core.BtDevice(addr, null, "?")
            if (known.isEmpty()) ui.add(c, ui.text("No devices yet: look for them (in range and switched on).", 13f, color = Ui.MUT), 10)
            for (d in known.values.sortedWith(compareBy({ it.address !in allowed }, { -(it.rssi ?: -200) }))) {
                val sub = listOfNotNull(d.address, d.type.takeIf { it != "?" }, d.rssi?.let { "$it dBm" }, "paired".takeIf { d.paired }).joinToString(" · ")
                ui.add(c, ui.switchRow(d.name ?: "(no name)", sub, d.address in allowed) { allow -> Settings.setBtAllowed(a, d.address, allow) }.first, 4)
            }
            ui.add(c, ui.button("Look for devices") { b ->
                val problem = bt.problem()
                if (problem != null) { toast(a, problem); return@button }
                b.isEnabled = false
                (b as android.widget.Button).text = "Looking…"
                a.scope.launch {
                    try {
                        lastScan = withContext(Dispatchers.IO) { bt.scan(5.0) }
                    } catch (e: Exception) {
                        toast(a, "Bluetooth: ${e.message}")
                    }
                    a.rebuild()
                }
            })
        }
        ui.add(col, c)
    }

    private fun link(id: String): DeviceLink? = AgentState.links.firstOrNull { it.deviceId == id }

    private fun level(id: String, action: String) {
        val l = link(id) ?: run { toast(a, "The phone is not running: start it in Settings."); return }
        a.scope.launch {
            val r = withContext(Dispatchers.IO) { try { l.driver.handle(action, JsonObject(emptyMap())); null } catch (e: Exception) { e.message } }
            toast(a, r ?: if (action == "zero") "This position is now 0°" else "Tilt relative to true level again")
        }
    }

    override fun refresh() {
        val now = System.currentTimeMillis()
        for ((id, head) in headers) {
            val l = link(id)
            val (word, colour) = linkState(id)
            val text = when {
                l == null || !l.connected -> "$id · $word"
                l.lastSentAt == 0L -> "$id · online" + if (l.isLive) " · live: a page is watching" else ""
                else -> "$id · values sent ${ago(now - l.lastSentAt)}" + if (l.isLive) " · live: a page is watching" else ""
            }
            // only when it changed: a screen changed every second never looks idle to Android (its
            // accessibility services, and the UI dumps of the emulator checks on Android 14)
            val shown = "$colour $text"
            if (head.tag != shown) {
                head.tag = shown
                head.text = android.text.SpannableString("\u25cf  $text").apply {
                    setSpan(android.text.style.ForegroundColorSpan(colour), 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
        // the values: on the tiles and on a feature's page (which has no header line)
        for ((id, map) in values) {
            val v = link(id)?.lastValues
            fun num(k: String) = (v?.get(k) as? JsonPrimitive)?.doubleOrNull
            fun show(key: String, x: Double?, unit: String, digits: Int = 1) {
                val t = if (x == null) "" else "%.${digits}f %s".format(java.util.Locale.ROOT, x, unit).trim()
                map[key]?.let { tv -> if (tv.text.toString() != t) tv.text = t }
            }
            show("sensors.motion", num("tilt.angle"), "°")
            show("sensors.compass", num("heading"), "°", 0)
            show("sensors.light", num("light"), "lx", 0)
            show("sensors.pressure", num("pressure"), "hPa")
            show("sensors.battery", num("battery.level"), "%", 0)
        }
    }

    /** How long ago, in steps that do not change every second while values come in steadily. */
    private fun ago(ms: Long) = when {
        ms < 5_000 -> "just now"
        ms < 60_000 -> "${ms / 1000 / 5 * 5} s ago"
        else -> "${ms / 60_000} min ago"
    }

    // -- camera settings and the test picture (phone devices and older camera devices) -------------
    private fun cameraControls(parent: LinearLayout, dev: DeviceConfig) {
        val id = dev.id
        val cams = PhoneCamera.list(a)
        if (cams.isEmpty()) return
        val labels = listOf("default camera: as configured") + cams.map { c ->
            val d = c.details
            val size = (d["max_size"] as? JsonArray)?.joinToString("x") { it.toString() } ?: "?"
            "${c.name} ($size)"
        }
        fun labelled(label: String, v: View) {
            val r = ui.row()
            ui.addInRow(r, ui.text(label, 14f, color = Ui.MUT).apply { minWidth = ui.dp(76) })
            ui.addInRow(r, v, 1f)
            ui.add(parent, r, 6)
        }
        labelled("Camera", Spinner(a).apply {
            adapter = ArrayAdapter(a, android.R.layout.simple_spinner_dropdown_item, labels)
            setSelection(cams.indexOfFirst { it.name == Settings.camera(a, id) } + 1)
            onItemSelectedListener = a.selected { i -> Settings.setCamera(a, id, if (i == 0) null else cams[i - 1].name) }
        })
        val rotations = listOf("as configured", "0°", "90°", "180°", "270°")
        labelled("Rotation", Spinner(a).apply {
            adapter = ArrayAdapter(a, android.R.layout.simple_spinner_dropdown_item, rotations)
            setSelection(Settings.rotation(a, id)?.let { it / 90 + 1 } ?: 0)
            onItemSelectedListener = a.selected { i -> if (i == 0) Settings.setRotation(a, id, -1) else Settings.setRotation(a, id, (i - 1) * 90) }
        })
        val result = ui.text("", 13f, color = Ui.MUT).apply { visibility = View.GONE }
        // only once there is a picture: no empty space below the button before that
        val picture = ImageView(a).apply {
            adjustViewBounds = true
            maxHeight = ui.dp(360)
            visibility = View.GONE
            contentDescription = "Test picture (tap to see it larger)"
            setOnClickListener { v -> ((v as ImageView).drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap?.let { full(it) } }
        }
        ui.add(parent, ui.button("Test picture") { b ->
            b.isEnabled = false
            result.visibility = View.VISIBLE
            result.text = "taking a picture..."
            a.scope.launch {
                try {
                    // the same driver and settings as a picture from the dashboard: configured camera,
                    // rotation and size, unless chosen here
                    val (bytes, label) = withContext(Dispatchers.IO) {
                        val devCfg = Settings.loadFile(a).devices.first { it.id == id }
                        val drv = Drivers.create(if (devCfg.driver == "phone") PhoneDriver.partConfig(devCfg, "camera") else devCfg)
                        val out = drv.handle("capture", JsonObject(emptyMap()))
                        val img = out.first { it.strOrNull("type") == "image" }
                        val meta = out.firstOrNull { it.strOrNull("type") == "json" }?.get("data") as? JsonObject
                        b64decode(img.strOrNull("data") ?: "") to "${meta?.strOrNull("camera")}: ${meta?.get("width")}x${meta?.get("height")}"
                    }
                    picture.setImageBitmap(a.upright(bytes))
                    picture.visibility = View.VISIBLE
                    result.text = "$label, ${bytes.size / 1024} KB: as the dashboard gets it"
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    result.text = "no picture: ${e.message ?: e.javaClass.simpleName}"
                } finally {
                    b.isEnabled = true
                }
            }
        })
        ui.add(parent, result, 6)
        ui.add(parent, picture, 8).layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ui.dp(8) }
    }

    /** The test picture over the whole screen; a tap closes it. */
    private fun full(bmp: android.graphics.Bitmap) {
        val d = android.app.Dialog(a, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        d.setContentView(ImageView(a).apply {
            setImageBitmap(bmp)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xff000000.toInt())
            setOnClickListener { d.dismiss() }
        })
        d.show()
    }

    private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())

    companion object {
        /** Older single-feature devices (before the phone device): a card each, with their permissions. */
        private val LEGACY = setOf("camera", "sensors", "microphone", "bluetooth")

        /** The devices the last "Look for devices" found (kept while the app runs). */
        @Volatile var lastScan: List<io.github.angeeinstein.benchlink.core.BtDevice> = emptyList()
    }
}
