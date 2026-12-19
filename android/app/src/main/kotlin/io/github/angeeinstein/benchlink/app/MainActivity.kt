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
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.Spinner
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.angeeinstein.benchlink.BuildConfig
import io.github.angeeinstein.benchlink.core.ConfigException
import io.github.angeeinstein.benchlink.core.Drivers
import io.github.angeeinstein.benchlink.core.Log
import io.github.angeeinstein.benchlink.core.PhoneDriver
import io.github.angeeinstein.benchlink.core.b64decode
import io.github.angeeinstein.benchlink.core.strOrNull
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Status screen: the configuration in short, each device's connection, start/stop, Import
 * configuration… (the file from the dashboard) and the log; on phones the Camera section. The
 * configuration can also come over ADB (ConfigReceiver), so an instrument needs no keyboard.
 */
class MainActivity : Activity() {
    private lateinit var config: TextView
    private lateinit var status: TextView
    private lateinit var log: TextView
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var cameraBox: LinearLayout
    private var cameraFor: List<String>? = null
    private var cameraStateShown: List<Any>? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        fun label(size: Float, bold: Boolean = false) = TextView(this).apply {
            textSize = size
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, pad / 2, 0, pad / 2)
        }
        config = label(14f)
        status = label(16f, bold = true)
        log = label(12f).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) }
        cameraBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val buttons = LinearLayout(this).apply {
            gravity = Gravity.START
            addView(Button(this@MainActivity).apply {
                text = getString(R.string.start)
                setOnClickListener {
                    if (!Settings.hasConfig(this@MainActivity)) {
                        android.widget.Toast.makeText(this@MainActivity, "No configuration yet: tap Import configuration… first.", android.widget.Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    Settings.setEnabled(this@MainActivity, true); AgentService.send(this@MainActivity, AgentService.ACTION_RESTART)
                }
            })
            addView(Button(this@MainActivity).apply {
                text = getString(R.string.import_config)
                setOnClickListener { pickConfig() }
            })
            addView(Button(this@MainActivity).apply {
                text = getString(R.string.stop)
                setOnClickListener {
                    Settings.setEnabled(this@MainActivity, false)
                    AgentService.send(this@MainActivity, AgentService.ACTION_STOP)
                }
            })
        }
        // the whole screen scrolls: on a small phone the camera section would otherwise be cut off
        // below the log; the log comes last, newest first, so the controls stay at the top
        val page = ScrollView(this).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
                addView(label(20f, bold = true).apply { text = "benchlink ${BuildConfig.VERSION_NAME}" })
                addView(config)
                addView(status)
                addView(buttons)
                addView(cameraBox)
                addView(label(14f, bold = true).apply { text = "Log (newest first)" })
                addView(log)
            }, android.view.ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        setContentView(page, android.view.ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    override fun onResume() {
        super.onResume()
        AgentState.screenVisible = true
        buildCameraSection()
        askForNotifications()
        if (Settings.enabled(this) && Settings.hasConfig(this) && !AgentState.running) {
            if (AgentService.send(this)) AgentState.startPending = true // started while visible
        }
        else ensureCameraAccess()
        ui.post(tick)
    }

    /**
     * Android 11+ gives the service camera access only if it was started while the app was on the
     * screen; after a reboot (or a new permission) it was not: start it again once, now, from here.
     */
    private fun ensureCameraAccess() {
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
        scope.cancel()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != ASK_CAMERA && requestCode != ASK_LOCATION && requestCode != ASK_MICROPHONE) return
        cameraFor = null
        buildCameraSection()
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) ensureCameraAccess()
    }

    private fun askForLocation() {
        if (Build.VERSION.SDK_INT >= 23 && !PhoneSensors.hasLocationPermission(this)) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), ASK_LOCATION)
        }
    }

    private fun askForMicrophone() {
        if (Build.VERSION.SDK_INT >= 23 && !PhoneMicrophone.hasPermission(this)) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), ASK_MICROPHONE)
    }

    private fun askForCamera() {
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

    /**
     * Only with camera devices in the configuration (a phone used as a camera; never on the scope):
     * permission, which camera and rotation (they win over the configuration), and a test picture.
     */
    private fun buildCameraSection() {
        val devices = Settings.cameraDevices(this)
        // phones (camera or sensors devices; never the scope): permissions and the battery
        val phone = Settings.phoneDevices(this)
        val loc = Settings.locationDevices(this)
        // built again when the devices or a permission changed (also when allowed in Android's settings)
        val battery = Build.VERSION.SDK_INT >= 23 && service<android.os.PowerManager>(POWER_SERVICE)?.isIgnoringBatteryOptimizations(packageName) == false
        val mics = Settings.microphoneDevices(this)
        val serial = Settings.serialDevices(this)
        val usbAsk = if (serial.isEmpty()) emptyList() else UsbSerialTransport.withoutPermission(this)
        val shown: List<Any> = listOf(hasPermission(Manifest.permission.CAMERA), battery, PhoneSensors.hasLocationPermission(this), PhoneMicrophone.hasPermission(this), phone, loc, mics, serial, usbAsk.map { it.deviceName })
        if (devices == cameraFor && shown == cameraStateShown) return
        cameraFor = devices
        cameraStateShown = shown
        cameraBox.removeAllViews()
        if (phone.isEmpty()) return
        val pad = (8 * resources.displayMetrics.density).toInt()
        val cams = PhoneCamera.list(this)
        val allowed = hasPermission(Manifest.permission.CAMERA)
        fun text(t: String, size: Float = 14f, bold: Boolean = false) = TextView(this).apply {
            text = t; textSize = size; if (bold) setTypeface(typeface, Typeface.BOLD); setPadding(0, pad / 2, 0, pad / 2)
        }
        if (loc.isNotEmpty() && !PhoneSensors.hasLocationPermission(this)) {
            cameraBox.addView(text("Position: ${loc.joinToString(", ")} may report the phone's position, but benchlink may not use it yet.", 14f, bold = true))
            cameraBox.addView(Button(this).apply {
                text = "Allow location"
                setOnClickListener { askForLocation() }
            })
        }
        for (d in usbAsk) {
            cameraBox.addView(text("USB: the adapter ${UsbSerialTransport.hex(d.vendorId)}:${UsbSerialTransport.hex(d.productId)}${d.productName?.let { " ($it)" } ?: ""} is connected, but benchlink may not use it yet.", 14f, bold = true))
            cameraBox.addView(Button(this).apply {
                text = "Allow USB device"
                setOnClickListener { UsbSerialTransport.requestPermission(this@MainActivity, d) }
            })
        }
        if (mics.isNotEmpty() && !PhoneMicrophone.hasPermission(this)) {
            cameraBox.addView(text("Microphone: ${mics.joinToString(", ")} may record sound, but benchlink may not use the microphone yet.", 14f, bold = true))
            cameraBox.addView(Button(this).apply {
                text = "Allow microphone"
                setOnClickListener { askForMicrophone() }
            })
        }
        if (devices.isNotEmpty() && !allowed) {
            cameraBox.addView(text("Camera: benchlink may not use the camera yet.", 14f, bold = true))
            cameraBox.addView(Button(this).apply {
                text = "Allow camera"
                setOnClickListener { askForCamera() }
            })
        }
        // phones: battery savers (Samsung, Xiaomi, ...) may end the service, and pictures with it
        if (battery) {
            cameraBox.addView(text("Keep benchlink running: set its battery use to \"Unrestricted\" (or \"Don't optimize\"), so the phone does not stop it."))
            cameraBox.addView(Button(this).apply {
                text = "Battery settings"
                setOnClickListener {
                    try { startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    catch (e: Exception) { android.widget.Toast.makeText(this@MainActivity, "Open Android's settings → Apps → benchlink → Battery.", android.widget.Toast.LENGTH_LONG).show() }
                }
            })
        }
        for (dev in devices) {
            cameraBox.addView(text("Camera device $dev", 16f, bold = true))
            if (cams.isEmpty()) { cameraBox.addView(text("No camera found on this device.")); continue }
            val labels = listOf("as configured") + cams.map { c ->
                val d = c.details
                val size = (d["max_size"] as? kotlinx.serialization.json.JsonArray)?.joinToString("x") { it.toString() } ?: "?"
                val mm = (d["focal_length_mm"] as? kotlinx.serialization.json.JsonArray)?.joinToString("/") { it.toString().take(4) }
                "${c.name} (id ${c.id}, $size${if (mm != null) ", $mm mm" else ""})"
            }
            cameraBox.addView(Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, labels)
                setSelection(cams.indexOfFirst { it.name == Settings.camera(this@MainActivity, dev) } + 1)
                onItemSelectedListener = selected { i -> Settings.setCamera(this@MainActivity, dev, if (i == 0) null else cams[i - 1].name) }
            })
            val rotations = listOf("rotation as configured", "rotate 0°", "rotate 90°", "rotate 180°", "rotate 270°")
            cameraBox.addView(Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, rotations)
                setSelection(Settings.rotation(this@MainActivity, dev)?.let { it / 90 + 1 } ?: 0)
                onItemSelectedListener = selected { i ->
                    if (i == 0) Settings.setRotation(this@MainActivity, dev, -1) else Settings.setRotation(this@MainActivity, dev, (i - 1) * 90)
                }
            })
            val result = text("")
            val picture = ImageView(this).apply { adjustViewBounds = true }
            cameraBox.addView(Button(this).apply {
                text = "Test picture"
                setOnClickListener {
                    isEnabled = false
                    result.text = "taking a picture..."
                    scope.launch {
                        try {
                            // the same driver and settings as a picture from the dashboard: configured
                            // camera, rotation and size, unless chosen here
                            val (bytes, label) = withContext(Dispatchers.IO) {
                                val devCfg = Settings.load(this@MainActivity).devices.first { it.id == dev }
                                // a phone device: only its camera
                                val drv = Drivers.create(if (devCfg.driver == "phone") PhoneDriver.partConfig(devCfg, "camera") else devCfg)
                                val out = drv.handle("capture", JsonObject(emptyMap()))
                                val img = out.first { it.strOrNull("type") == "image" }
                                val meta = out.firstOrNull { it.strOrNull("type") == "json" }?.get("data") as? JsonObject
                                b64decode(img.strOrNull("data") ?: "") to
                                    "${meta?.strOrNull("camera")}: ${meta?.get("width")}x${meta?.get("height")}"
                            }
                            picture.setImageBitmap(upright(bytes))
                            result.text = "$label, ${bytes.size / 1024} KB: as the dashboard gets it"
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            result.text = "no picture: ${e.message ?: e.javaClass.simpleName}"
                        } finally {
                            isEnabled = true
                        }
                    }
                }
            })
            cameraBox.addView(result)
            cameraBox.addView(picture, LinearLayout.LayoutParams(MATCH_PARENT, (180 * resources.displayMetrics.density).toInt()))
        }
    }

    /** The picture as a browser shows it: phones may only note the rotation in the JPEG (EXIF). */
    private fun upright(jpeg: ByteArray): Bitmap? {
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
    private fun pickConfig() {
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
        // checked before anything is replaced; the same checks as the setup script's
        val cfg = try {
            io.github.angeeinstein.benchlink.core.Config.parse(text, filesDir, env = { null }, defaultHost = Settings.THIS_INSTRUMENT)
        } catch (e: ConfigException) {
            importResult("Not imported: ${e.message}", ok = false)
            return
        }
        val apply = {
            try {
                importResult("Imported: ${Settings.describe(Settings.install(this, text))}", ok = true)
                cameraFor = null
                buildCameraSection()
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

    private fun importResult(text: String, ok: Boolean) {
        Log.log(if (ok) io.github.angeeinstein.benchlink.core.Log.Level.INFO else io.github.angeeinstein.benchlink.core.Log.Level.WARNING, "benchlink.import", text)
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()
    }

    private fun selected(f: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) = f(position)
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }

    override fun onPause() {
        AgentState.screenVisible = false
        ui.removeCallbacks(tick)
        super.onPause()
    }

    private fun refresh() {
        config.text = if (!Settings.hasConfig(this)) {
            "No configuration yet. Download the device's agent config in the benchlink dashboard, then " +
                "Import configuration (on a phone: download it there and pick it), or hand it over with the setup script over ADB."
        } else try {
            val c = Settings.load(this)
            "Hub: ${c.hubUrl.substringAfter("://").substringBefore('/')}\nDevices: ${c.devices.joinToString(", ") { "${it.id} (${it.driver})" }}"
        } catch (e: ConfigException) {
            "Configuration error: ${e.message}"
        }
        status.text = AgentState.summary() + if (!Settings.enabled(this)) "\n(switched off: Start to run it again)" else ""
        log.text = AgentState.log(200).asReversed().joinToString("\n")
    }

    companion object {
        private const val PICK_CONFIG = 7
        private const val ASK_CAMERA = 1
        private const val ASK_NOTIFICATIONS = 2
        private const val ASK_LOCATION = 3
        private const val ASK_MICROPHONE = 5
        private const val MAX_CONFIG_BYTES = 64 * 1024
    }
}
