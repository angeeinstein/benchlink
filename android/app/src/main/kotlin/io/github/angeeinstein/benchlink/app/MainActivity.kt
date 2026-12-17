package io.github.angeeinstein.benchlink.app

import io.github.angeeinstein.benchlink.R
import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.angeeinstein.benchlink.BuildConfig
import io.github.angeeinstein.benchlink.core.ConfigException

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
            addView(logScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }, android.view.ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        if (Settings.enabled(this) && Settings.hasConfig(this) && !AgentState.running) AgentService.send(this)
    }

    override fun onResume() {
        super.onResume()
        ui.post(tick)
    }

    override fun onPause() {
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
