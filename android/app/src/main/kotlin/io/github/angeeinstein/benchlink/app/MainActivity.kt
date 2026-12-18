package io.github.angeeinstein.benchlink.app

import io.github.angeeinstein.benchlink.R
import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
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
import io.github.angeeinstein.benchlink.core.b64decode
import io.github.angeeinstein.benchlink.core.strOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Status screen: the configuration in short, each device's connection, start/stop and the log.
 * Settings come over ADB (ConfigReceiver), so this screen needs no keyboard.
 */
class MainActivity : Activity() {
    private lateinit var config: TextView
    private lateinit var status: TextView
    private lateinit var log: TextView
    private lateinit var logScroll: ScrollView
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var cameraBox: LinearLayout
    private var cameraFor: List<String>? = null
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
        logScroll = ScrollView(this).apply { addView(log) }
        cameraBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val buttons = LinearLayout(this).apply {
            gravity = Gravity.START
            addView(Button(this@MainActivity).apply {
                text = getString(R.string.start)
                setOnClickListener { Settings.setEnabled(this@MainActivity, true); AgentService.send(this@MainActivity, AgentService.ACTION_RESTART) }
            })
            addView(Button(this@MainActivity).apply {
                text = getString(R.string.stop)
                setOnClickListener { Settings.setEnabled(this@MainActivity, false); AgentService.send(this@MainActivity, AgentService.ACTION_STOP) }
            })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(label(20f, bold = true).apply { text = "benchlink ${BuildConfig.VERSION_NAME}" })
            addView(config)
            addView(status)
            addView(buttons)
            addView(cameraBox)
            addView(logScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }, android.view.ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        if (Settings.enabled(this) && Settings.hasConfig(this) && !AgentState.running) AgentService.send(this)
    }

    override fun onResume() {
        super.onResume()
        AgentState.screenVisible = true
        buildCameraSection()
        // with a camera device: the service may become a camera service now (Android 14+)
        if (Build.VERSION.SDK_INT >= 34 && cameraFor.orEmpty().isNotEmpty() && Settings.enabled(this) && Settings.hasConfig(this)) {
            AgentService.send(this, AgentService.ACTION_SCREEN)
        }
        ui.post(tick)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        cameraFor = null
        buildCameraSection()
        // the service becomes a camera service too (Android 14+)
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && Settings.enabled(this) && Settings.hasConfig(this)) {
            AgentService.send(this, AgentService.ACTION_SCREEN)
        }
    }

    /**
     * Only with camera devices in the configuration (a phone used as a camera; never on the scope):
     * permission, which camera and rotation (they win over the configuration), and a test picture.
     */
    private fun buildCameraSection() {
        val devices = Settings.cameraDevices(this)
        if (devices == cameraFor) return
        cameraFor = devices
        cameraBox.removeAllViews()
        if (devices.isEmpty()) return
        val pad = (8 * resources.displayMetrics.density).toInt()
        val cams = PhoneCamera.list(this)
        val allowed = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        fun text(t: String, size: Float = 14f, bold: Boolean = false) = TextView(this).apply {
            text = t; textSize = size; if (bold) setTypeface(typeface, Typeface.BOLD); setPadding(0, pad / 2, 0, pad / 2)
        }
        if (!allowed) {
            cameraBox.addView(text("Camera: benchlink may not use the camera yet.", 14f, bold = true))
            cameraBox.addView(Button(this).apply {
                text = "Allow camera"
                setOnClickListener { requestPermissions(arrayOf(Manifest.permission.CAMERA), 1) }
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
                                val drv = Drivers.create(devCfg)
                                val out = drv.handle("capture", JsonObject(emptyMap()))
                                val img = out.first { it.strOrNull("type") == "image" }
                                val meta = out.firstOrNull { it.strOrNull("type") == "json" }?.get("data") as? JsonObject
                                b64decode(img.strOrNull("data") ?: "") to
                                    "${meta?.strOrNull("camera")}: ${meta?.get("width")}x${meta?.get("height")}"
                            }
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = 2 })
                            picture.setImageBitmap(bmp)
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
            "No configuration yet. Download the device's agent config in the benchlink dashboard and " +
                "hand it over with the setup script (android/scripts) over ADB."
        } else try {
            val c = Settings.load(this)
            "Hub: ${c.hubUrl.substringAfter("://").substringBefore('/')}\nDevices: ${c.devices.joinToString(", ") { "${it.id} (${it.driver})" }}"
        } catch (e: ConfigException) {
            "Configuration error: ${e.message}"
        }
        status.text = AgentState.summary() + if (!Settings.enabled(this)) "\n(switched off: Start to run it again)" else ""
        val atBottom = !logScroll.canScrollVertically(1)
        log.text = AgentState.log(200).joinToString("\n")
        if (atBottom) logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
