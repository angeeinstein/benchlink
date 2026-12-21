package io.github.angeeinstein.benchlink.app

import android.content.Context
import android.hardware.usb.UsbManager
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import io.github.angeeinstein.benchlink.core.DeviceConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The Instruments tab (docs/DEVICE_MODEL.md section 2): instruments plugged into this phone. Each is
 * its own device in benchlink with this phone as its gateway; here: Android's permission for an
 * adapter, each instrument's switch and its settings (baud rate, SCPI, emergency stop commands).
 */
class InstrumentsPage(a: MainActivity) : TabPage(a) {
    override val view: View = build()

    private fun build(): View {
        val col = ui.column(16)
        ui.add(col, ui.note("Instruments plugged into this phone. Each one is its own device in benchlink, with its own STOP, " +
            "history and access; this phone is its gateway.").apply { setPadding(ui.dp(4), 0, ui.dp(4), 0) }, 0)
        if (!usb(col, a.fileDevices().filter { it.driver in Settings.USB_DRIVERS })) {
            val c = ui.card()
            ui.add(c, ui.title("No instrument yet"), 0)
            ui.add(c, ui.note("Plug one in with a USB OTG cable (a USB serial adapter, or an instrument with USBTMC such as Rigol, Siglent, Keysight). " +
                "Then, in the dashboard: Add device, With a device key, Serial or USBTMC instrument on a phone's USB port, and open its link here."))
            ui.add(col, c)
        }
        return ui.page(col)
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
        if (serials.isEmpty()) {
            ui.add(c, ui.note("A USB device is connected. To use it: in the dashboard, Add device → Serial instrument (a USB serial adapter) or USBTMC instrument on a phone's USB port, and open its link here."))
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
}
