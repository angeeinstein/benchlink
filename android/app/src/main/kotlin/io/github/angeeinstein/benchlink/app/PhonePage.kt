package io.github.angeeinstein.benchlink.app

import android.Manifest
import android.content.Context
import android.hardware.usb.UsbManager
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import io.github.angeeinstein.benchlink.core.ConfigException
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
 * Tab 2, on phones: what this phone shares with benchlink (a switch per feature and per sensor, with
 * the values as sent), its camera settings and test picture, and the USB instruments at its port.
 * A switch changes the app's own setting (Settings.share); the agent then connects again with the
 * new list, and the dashboard shows it within seconds.
 */
class PhonePage(a: MainActivity) : TabPage(a) {
    /** device id -> (switch key -> value text): filled from the newest values every second. */
    private val values = mutableMapOf<String, MutableMap<String, TextView>>()
    private val headers = mutableMapOf<String, TextView>()
    override val view: View = build()

    private fun build(): View {
        val col = ui.column(16)
        val file = a.fileDevices()
        val phones = file.filter { it.driver == "phone" }
        if (phones.isNotEmpty()) {
            ui.add(col, ui.note("Turn on what benchlink may use. Whether Claude may use it freely or only when you ask: in the dashboard, " +
                "the device's Manage → Permissions.").apply { setPadding(ui.dp(4), 0, ui.dp(4), 0) }, 0)
        }
        for (p in phones) phone(col, p)
        // devices set up before the phone device: their camera settings stay here
        for (d in file.filter { it.driver in setOf("camera", "sensors", "microphone") }) {
            val c = ui.card()
            ui.add(c, ui.title("${d.id} (${d.driver})"), 0)
            ui.add(c, ui.note("Set up as a single ${d.driver} device. To choose here what the phone shares, create a new key for it in the dashboard (Manage → New key), choose Android phone and import that file: it keeps its history."))
            if (d.driver == "camera") cameraControls(c, d)
            ui.add(col, c)
        }
        usb(col, file.filter { it.driver in Settings.USB_DRIVERS })
        refresh()
        return ui.page(col)
    }

    // -- a phone device: its switches -----------------------------------------------------------------
    private fun phone(col: LinearLayout, p: DeviceConfig) {
        val on = Settings.share(a, p).toMutableSet()
        val vals = mutableMapOf<String, TextView>()
        values[p.id] = vals
        val head = ui.text("", 13f, color = Ui.MUT).apply { setPadding(ui.dp(4), 0, ui.dp(4), 0) }
        headers[p.id] = head
        ui.add(col, head, 10)

        fun toggle(key: String, enable: Boolean) {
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

        // camera
        val cams = PhoneCamera.list(a)
        val cam = ui.card()
        ui.add(cam, ui.title("Camera"), 0)
        if (cams.isEmpty()) ui.add(cam, ui.note("This phone has no camera benchlink can use."))
        else {
            val allowed = a.hasPermission(Manifest.permission.CAMERA)
            val names = cams.joinToString(", ") { it.name }
            ui.add(cam, ui.switchRow("Pictures", names + if ("camera" in on && !allowed) " · not allowed yet" else "", "camera" in on) { toggle("camera", it) }.first)
            if ("camera" in on) {
                if (!allowed) ui.add(cam, ui.button("Allow camera") { a.askForCamera() })
                val source = PhoneCamera(a, p.id)
                if (cams.any { source.hasLight(it) }) {
                    ui.add(cam, ui.switchRow("Flash light", "on for a picture, or as a torch", "camera.light" in on) { toggle("camera.light", it) }.first)
                }
                cameraControls(cam, p)
            }
        }
        ui.add(col, cam)

        // sensors: one switch per group, with its value as sent
        val has = try { PhoneSensors(a, PhoneDriver.partConfig(p, "sensors")).available() } catch (e: Exception) { emptySet() }
        val sens = ui.card()
        val head2 = ui.row()
        ui.addInRow(head2, ui.title("Sensors"), 1f)
        ui.addInRow(head2, ui.text("value as sent", 12f, color = Ui.MUT))
        ui.add(sens, head2, 0)
        fun sensor(key: String, title: String, sub: String) {
            val (row, _, v) = ui.switchRow(title, sub, key in on) { toggle(key, it) }
            vals[key] = v
            ui.add(sens, row, 4)
        }
        if (SensorKind.ACCEL in has) sensor("sensors.motion", "Tilt and motion", "spirit level, vibration, rotation")
        if (SensorKind.ACCEL in has && SensorKind.MAGNETIC in has) sensor("sensors.compass", "Compass", "heading")
        if (SensorKind.LIGHT in has) sensor("sensors.light", "Light", "brightness")
        if (SensorKind.PRESSURE in has) sensor("sensors.pressure", "Air pressure", "barometer")
        sensor("sensors.battery", "Battery", "charge and temperature")
        if ("sensors.motion" in on) {
            val r = ui.row()
            ui.addInRow(r, ui.button("Zero here") { level(p.id, "zero") }, 1f)
            ui.addInRow(r, ui.button("True level") { level(p.id, "clear_zero") }, 1f)
            ui.add(sens, r)
        }
        ui.add(col, sens)

        // microphone and position: each asks Android when switched on
        val mp = ui.card()
        ui.add(mp, ui.title("Microphone and position"), 0)
        val mic = PhoneMicrophone.hasPermission(a)
        ui.add(mp, ui.switchRow("Microphone", "recordings, sound level" + if ("microphone" in on && !mic) " · not allowed yet" else " · asks Android when turned on", "microphone" in on) { toggle("microphone", it) }.first)
        if ("microphone" in on && !mic) ui.add(mp, ui.button("Allow microphone") { a.askForMicrophone() })
        val loc = PhoneSensors.hasLocationPermission(a)
        ui.add(mp, ui.switchRow("Position (GPS)", "where the phone is" + if ("location" in on && !loc) " · not allowed yet" else " · asks Android when turned on", "location" in on) { toggle("location", it) }.first)
        if ("location" in on && !loc) ui.add(mp, ui.button("Allow location") { a.askForLocation() })
        ui.add(col, mp)

        bluetooth(col, "bluetooth" in on) { toggle("bluetooth", it) }

        // signal output: tones and sweeps from the headset jack (no permission needed)
        val out = ui.card()
        ui.add(out, ui.title("Signal output"), 0)
        ui.add(out, ui.switchRow("Tones and sweeps", "from the headset jack (or the speaker): sine, square, noise, sweeps" +
            if ("generator" in on && "microphone" in on) "; with the microphone: frequency response" else "", "generator" in on) { toggle("generator", it) }.first)
        if ("generator" in on) ui.add(out, ui.note("The level is a share of full scale; the phone's media volume scales it. AC only, about 1 V at most. " +
            "For a circuit: a headset cable (TRRS) from the jack; with the microphone shared too, Claude can measure its frequency response."))
        ui.add(col, out)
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
            val v = l?.lastValues
            val map = values[id] ?: continue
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

    // -- USB instruments ------------------------------------------------------------------------------
    private fun usb(col: LinearLayout, serials: List<DeviceConfig>) {
        val mgr = a.service<UsbManager>(Context.USB_SERVICE)
        val adapters = mgr?.deviceList?.values?.filter { UsbSerialTransport.isSerial(it) || UsbTmcBulk.isTmc(it) }.orEmpty()
        if (serials.isEmpty() && adapters.isEmpty()) return
        val c = ui.card()
        ui.add(c, ui.title("USB instruments"), 0)
        for (d in UsbSerialTransport.withoutPermission(a)) {
            ui.add(c, ui.text("Adapter ${UsbSerialTransport.hex(d.vendorId)}:${UsbSerialTransport.hex(d.productId)}${d.productName?.let { " ($it)" } ?: ""}: benchlink may not use it yet.", 14f, bold = true))
            ui.add(c, ui.button("Allow USB device") { UsbSerialTransport.requestPermission(a, d) })
        }
        if (serials.isEmpty()) {
            ui.add(c, ui.note("A USB device is connected. To use it: in the dashboard, Add device → Serial instrument (a USB serial adapter) or USBTMC instrument on a phone's USB port, and open its link here."))
        }
        for (d in serials) serial(c, d, mgr)
        ui.add(col, c)
    }

    private fun serial(c: LinearLayout, d: DeviceConfig, mgr: UsbManager?) {
        val saved = Settings.usb(a, d.id)
        val opts = (d.raw["options"] as? JsonObject).orEmpty() + saved
        fun str(k: String) = (opts[k] as? JsonPrimitive)?.content
        val enabled = str("enabled") != "false"
        val want = str("usb") ?: ""
        // a USBTMC instrument: no baud rate, always SCPI
        val tmc = d.driver == "usbtmc"
        val adapter = if (mgr == null) null else try { if (tmc) UsbTmcBulk.find(mgr, want) else UsbSerialTransport.find(mgr, want) } catch (e: Exception) { null }
        val where = adapter?.let { "${it.productName ?: if (tmc) "instrument" else "adapter"} ${UsbSerialTransport.hex(it.vendorId)}:${UsbSerialTransport.hex(it.productId)}" }
            ?: if (tmc) "no USBTMC instrument connected" else "no adapter connected"
        ui.add(c, ui.switchRow(d.id, if (tmc) "$where · USBTMC" else "$where · ${str("baud") ?: "9600"} baud", enabled) { on ->
            Settings.setUsb(a, d.id, JsonObject(Settings.usb(a, d.id) + ("enabled" to JsonPrimitive(on))))
            a.applyChanges()
            a.handler.post { a.rebuild() }
        }.first, 14)
        if (!enabled) return
        fun field(label: String, value: String, type: Int): EditText {
            ui.add(c, ui.text(label, 12f, color = Ui.MUT), 6)
            return EditText(a).apply { setText(value); inputType = type; setSingleLine(true); textSize = 15f }.also { ui.add(c, it, 2) }
        }
        val baud = if (tmc) null else field("Baud rate", str("baud") ?: "9600", InputType.TYPE_CLASS_NUMBER)
        val scpi = if (tmc) null else ui.switchRow("SCPI", "the instrument understands SCPI (*IDN?)", str("scpi") != "false") {}
        scpi?.let { ui.add(c, it.first, 6) }
        val stops = (opts["emergency_stop_commands"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
        val stop = field("Emergency stop commands (one per line)", stops.joinToString("\n"), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply { setSingleLine(false); minLines = 2 }
        ui.add(c, ui.button("Save ${d.id}") {
            val b = baud?.text?.toString()?.trim()?.toIntOrNull()
            if (baud != null && (b == null || b !in 50..4_000_000)) { toast(a, "Baud rate: a number between 50 and 4000000"); return@button }
            val cmds = stop.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
            Settings.setUsb(a, d.id, JsonObject(Settings.usb(a, d.id) + buildMap {
                if (b != null) put("baud", JsonPrimitive(b))
                if (scpi != null) put("scpi", JsonPrimitive(scpi.second.isChecked))
                put("emergency_stop_commands", JsonArray(cmds.map { JsonPrimitive(it) }))
            }))
            toast(a, "${d.id}: saved; it connects again with these settings")
            a.applyChanges()
        }, 8)
    }

    private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())

    companion object {
        /** The devices the last "Look for devices" found (kept while the app runs). */
        @Volatile var lastScan: List<io.github.angeeinstein.benchlink.core.BtDevice> = emptyList()
    }
}
