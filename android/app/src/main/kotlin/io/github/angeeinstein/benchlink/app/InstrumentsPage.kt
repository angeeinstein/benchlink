package io.github.angeeinstein.benchlink.app

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import io.github.angeeinstein.benchlink.core.ConfigException
import io.github.angeeinstein.benchlink.core.DeviceConfig
import io.github.angeeinstein.benchlink.core.InstrumentLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The Instruments tab (docs/DEVICE_MODEL.md section 2): instruments plugged into this phone. Each is
 * its own device in benchlink with this phone as its gateway: Share with benchlink adds it there with
 * the phone's own key (no step in the dashboard), Stop sharing deletes it. Here also: Android's
 * permission for an adapter, each instrument's switch and its settings (baud rate, SCPI, emergency
 * stop commands).
 */
class InstrumentsPage(a: MainActivity) : TabPage(a) {
    override val view: View = build()

    private fun build(): View {
        val col = ui.column(16)
        ui.add(col, ui.note("Instruments plugged into this phone. Each one is its own device in benchlink, with its own STOP, " +
            "history and access; this phone is its gateway.").apply { setPadding(ui.dp(4), 0, ui.dp(4), 0) }, 0)
        val bt = bluetooth(col, a.fileDevices().filter { Settings.isBtInstrument(it) })
        if (!usb(col, a.fileDevices().filter { it.driver in Settings.USB_DRIVERS && !Settings.isBtInstrument(it) }) && !bt) {
            val c = ui.card()
            ui.add(c, ui.title("No instrument yet"), 0)
            ui.add(c, ui.note("Plug one in with a USB OTG cable (a USB serial adapter, or an instrument with USBTMC such as Rigol, Siglent, Keysight), " +
                "allow it, and tap Share with benchlink. A Bluetooth device: This phone, Bluetooth, Add as instrument."))
            ui.add(col, c)
        }
        return ui.page(col)
    }

    // -- Bluetooth instruments (added on the Bluetooth page) -------------------------------------------
    /** The Bluetooth instruments' card; false when there are none. */
    private fun bluetooth(col: LinearLayout, devs: List<DeviceConfig>): Boolean {
        if (devs.isEmpty()) return false
        val c = ui.card()
        ui.add(c, ui.title("Bluetooth instruments"), 0)
        val phones = a.fileDevices().filter { it.driver == "phone" }
        if (phones.isNotEmpty() && phones.none { "bluetooth" in Settings.share(a, it) }) {
            ui.add(c, ui.note("Off: the phone's Bluetooth is switched off (This phone, Bluetooth), so these do not run."), 6)
        }
        for (d in devs) {
            val addr = InstrumentLink.selectorOf(d)!!.removePrefix("bt:")
            val kind = if (d.driver == "serial") "serial (SPP)" else "Bluetooth LE"
            val name = PhoneBluetooth.names[addr]?.let { "$it, " }.orEmpty()
            ui.add(c, ui.text(d.id, 15f, bold = true), 14)
            ui.add(c, ui.note(listOfNotNull(d.str("description")?.takeIf { it.isNotBlank() }, "$name$addr · $kind").joinToString("\n")), 2)
            ui.add(c, ui.button("Stop sharing ${d.id}", danger = true) { askStop(d.id) }, 6)
        }
        ui.add(col, c)
        return true
    }

    // -- USB instruments ------------------------------------------------------------------------------
    /** The USB instruments' card; false when there is nothing to show. */
    private fun usb(col: LinearLayout, serials: List<DeviceConfig>): Boolean {
        val mgr = a.service<UsbManager>(Context.USB_SERVICE)
        val adapters = mgr?.deviceList?.values?.filter { UsbSerialTransport.isSerial(it) || UsbTmcBulk.isTmc(it) }.orEmpty()
        if (serials.isEmpty() && adapters.isEmpty()) return false
        val c = ui.card()
        ui.add(c, ui.title("USB instruments"), 0)
        for (d in UsbSerialTransport.withoutPermission(a)) {
            ui.add(c, ui.text("Adapter ${UsbSerialTransport.hex(d.vendorId)}:${UsbSerialTransport.hex(d.productId)}${d.productName?.let { " ($it)" } ?: ""}: benchlink may not use it yet.", 14f, bold = true))
            ui.add(c, ui.button("Allow USB device") { UsbSerialTransport.requestPermission(a, d) })
        }
        // plugged in and allowed, not shared yet: Share with benchlink
        // the USB devices the shared ones use: each configuration resolved to its adapter, as its driver
        // does (an empty usb option: the first one of its kind), so only those are left out
        val used = if (mgr == null) emptySet() else serials.mapNotNull { sd ->
            val want = (Settings.usb(a, sd.id)["usb"] as? JsonPrimitive)?.content
                ?: (((sd.raw["options"] as? JsonObject)?.get("usb")) as? JsonPrimitive)?.content.orEmpty()
            try { if (sd.driver == "usbtmc") UsbTmcBulk.find(mgr, want) else UsbSerialTransport.find(mgr, want) } catch (e: Exception) { null }
        }.map { it.deviceName }.toSet()
        val allowed = adapters.filter { mgr?.hasPermission(it) == true }
        fun vpOf(d: UsbDevice) = "${UsbSerialTransport.hex(d.vendorId)}:${UsbSerialTransport.hex(d.productId)}"
        for (d in allowed) {
            val vp = vpOf(d)
            if (d.deviceName in used) continue
            // the configuration picks an adapter by VID:PID: two alike cannot be told apart
            if (allowed.count { vpOf(it) == vp } > 1) {
                ui.add(c, ui.text("${d.productName ?: "USB device"} ($vp)", 14f, bold = true), 14)
                ui.add(c, ui.note("Two adapters of the same kind ($vp) are plugged in: benchlink cannot tell them apart. Share one with only it plugged in."), 2)
                continue
            }
            val tmc = UsbTmcBulk.isTmc(d)
            ui.add(c, ui.text("${d.productName ?: if (tmc) "USB instrument" else "USB serial adapter"} ($vp${if (tmc) ", USBTMC" else ""})", 14f, bold = true), 14)
            ui.add(c, ui.note("Plugged in, not in benchlink yet."), 2)
            ui.add(c, ui.button("Share with benchlink…", primary = true) { askShare(d, vp, tmc) }.also { it.contentDescription = "Share $vp with benchlink" }, 6)
        }
        for (d in serials) serial(c, d, mgr)
        ui.add(col, c)
        return true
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
        val note = d.str("description")?.takeIf { it.isNotBlank() }
        ui.add(c, ui.switchRow(d.id, (if (note != null) "$note\n" else "") + if (tmc) "$where · USBTMC" else "$where · ${str("baud") ?: "9600"} baud", enabled) { on ->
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
        ui.add(c, ui.button("Stop sharing ${d.id}", danger = true) { askStop(d.id) }, 8)
    }

    // -- Share with benchlink: the instrument becomes its own device, behind this phone --------------
    private fun askShare(d: UsbDevice, vp: String, tmc: Boolean) {
        val form = ui.column(20)
        fun field(label: String, value: String, hint: String = "", type: Int = InputType.TYPE_CLASS_TEXT): EditText {
            ui.add(form, ui.text(label, 12f, color = Ui.MUT), 8)
            return EditText(a).apply { setText(value); this.hint = hint; inputType = type; setSingleLine(true); contentDescription = label }.also { ui.add(form, it, 2) }
        }
        val name = field("Name in benchlink", d.productName?.take(60) ?: if (tmc) "usb-instrument" else "usb-serial")
        val note = field("What it is, for AI agents (optional)", "", "e.g. Riden RD6024, Modbus RTU, 115200 baud")
        val baud = if (tmc) null else field("Baud rate", "9600", type = InputType.TYPE_CLASS_NUMBER)
        val scpi = if (tmc) null else ui.switchRow("SCPI", "it answers *IDN? (off: raw serial, lines and bytes)", true) {}.also { ui.add(form, it.first, 8) }
        android.app.AlertDialog.Builder(a)
            .setTitle("Share with benchlink?")
            .setMessage("$vp becomes its own device in benchlink, plugged into this phone: AI agents and the dashboard can use it.")
            .setView(form)
            .setPositiveButton("Share") { _, _ ->
                val b = baud?.text?.toString()?.trim()?.toIntOrNull()
                if (baud != null && (b == null || b !in 50..4_000_000)) { toast(a, "Baud rate: a number between 50 and 4000000"); return@setPositiveButton }
                share(name.text.toString().trim(), note.text.toString().trim(), vp, tmc, b, scpi?.second?.isChecked)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun share(name: String, note: String, vp: String, tmc: Boolean, baud: Int?, scpi: Boolean?) {
        InstrumentShare.start(a, name.ifEmpty { vp }, note, "usb:$vp") { id, key ->
            JsonObject(buildMap {
                put("id", JsonPrimitive(id)); put("driver", JsonPrimitive(if (tmc) "usbtmc" else "serial"))
                put("key", JsonPrimitive(key))
                if (note.isNotEmpty()) put("description", JsonPrimitive(note))
                put("options", JsonObject(buildMap {
                    put("usb", JsonPrimitive(vp))
                    baud?.let { put("baud", JsonPrimitive(it)) }
                    scpi?.let { put("scpi", JsonPrimitive(it)) }
                }))
            })
        }
    }

    /** Stop sharing: the instrument is deleted in benchlink and leaves this app. */
    private fun askStop(id: String) = InstrumentShare.askStop(a, id)

    private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())
}

/**
 * Share with benchlink and Stop sharing (docs/DEVICE_MODEL.md section 2), for the Instruments tab (USB)
 * and the Bluetooth page: the instrument is added in benchlink with the phone's own key and to this
 * app's configuration, or deleted in both. One at a time with pairing (AppScope.configOps); the
 * configuration file itself only for a moment (synchronized(Settings)).
 */
object InstrumentShare {
    /** Instruments (their selector, InstrumentLink.selectorOf) whose share runs now. */
    private val SHARING: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

    /** Shares the instrument attached by [selector] ("usb:<vid:pid>", "bt:<address>"); [device] is its configuration, given its id and key. */
    fun start(a: MainActivity, name: String, note: String, selector: String, device: (String, String) -> JsonObject) {
        val app = a.applicationContext
        // one share per instrument at a time (a second tap while the first runs)
        if (!SHARING.add(selector)) { toast(a, "${selector.substringAfter(':')} is being shared already"); return }
        toast(a, "Sharing ${selector.substringAfter(':')}…")
        AppScope.io.launch {
          try {
            val result: Result<String> = AppScope.configOps.withLock { try {
                val cfg = Settings.loadFile(app)
                val phone = cfg.devices.firstOrNull { it.driver == "phone" }
                    ?: throw ConfigException("pair this phone with benchlink first (Settings, Pair with benchlink)")
                val added = InstrumentLink.add(cfg.hubUrl, phone.key, name, note)
                try {
                    val dev = device(added.deviceId, added.key)
                    // read, change and save in one step: two shares at once do not overwrite each other
                    synchronized(Settings) {
                        // paired again meanwhile (another benchlink, or a new phone identity): this
                        // instrument belongs to the old one; it is removed there again (below)
                        val now = Settings.loadFile(app)
                        if (now.hubUrl != cfg.hubUrl || now.devices.none { it.driver == "phone" && it.key == phone.key }) {
                            throw ConfigException("this phone was paired again meanwhile: share it again")
                        }
                        // the same instrument shared meanwhile: one device per instrument (this one is removed again)
                        now.devices.firstOrNull { InstrumentLink.selectorOf(it) == selector }
                            ?.let { throw ConfigException("${selector.substringAfter(':')} is shared already, as ${it.id}") }
                        val text = InstrumentLink.withDevice(Settings.configFile(app).readText(), dev)
                        // paused: it stays paused (the instrument connects on Resume), as removing one does
                        if (Settings.enabled(app)) Settings.install(app, text) else Settings.save(app, text)
                    }
                } catch (e: Exception) {
                    // not in the app: not in benchlink either
                    runCatching { InstrumentLink.remove(cfg.hubUrl, phone.key, added.deviceId) }
                    throw e
                }
                Result.success(added.deviceId)
            } catch (e: ConfigException) {
                Result.failure(e)
            } catch (e: java.io.IOException) {
                Result.failure(e)
            } catch (e: RuntimeException) {
                Result.failure(Exception(e.message ?: e.javaClass.simpleName))
            } }
            withContext(Dispatchers.Main) {
                toast(app, result.fold({ "Shared: $it is in benchlink, behind this phone" + if (Settings.enabled(app)) "" else " (connects when you resume)" }, { "Not shared: ${it.message}" }))
                if (!a.isDestroyed) a.handler.postDelayed({ a.rebuild() }, 300)
            }
          } finally {
            SHARING.remove(selector)
          }
        }
    }

    /** Stop sharing [id], after asking: deleted in benchlink and in this app. */
    fun askStop(a: MainActivity, id: String) {
        android.app.AlertDialog.Builder(a)
            .setTitle("Stop sharing $id?")
            .setMessage("$id is deleted in benchlink (with its history) and leaves this app. You can share it again later.")
            .setPositiveButton("Stop sharing") { _, _ ->
                val app = a.applicationContext
                AppScope.io.launch {
                    val text = try {
                        // against the configuration as it is now: pairing again (a new phone identity,
                        // another benchlink) waits until this is done, and cannot change it underneath
                        AppScope.configOps.withLock {
                            val cfg = Settings.loadFile(app)
                            if (cfg.devices.none { it.id == id }) throw ConfigException("not in this app any more")
                            val phone = cfg.devices.firstOrNull { it.driver == "phone" }
                            // false: not this phone's (added with a key from the dashboard), so not deleted in benchlink
                            val deleted = phone != null && InstrumentLink.remove(cfg.hubUrl, phone.key, id)
                            if (Settings.loadFile(app).devices.any { it.id == id }) Settings.removeDevice(app, id)
                            if (deleted) "$id: no longer shared, deleted in benchlink"
                            else "$id: removed from this app; it was added in the dashboard, delete it there (Devices, $id, Manage)"
                        }
                    } catch (e: Exception) {
                        "$id: ${e.message ?: e.javaClass.simpleName}"
                    }
                    withContext(Dispatchers.Main) {
                        toast(app, text)
                        if (!a.isDestroyed) a.handler.postDelayed({ a.rebuild() }, 300)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
