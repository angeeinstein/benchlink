package io.github.angeeinstein.benchlink.app

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import io.github.angeeinstein.benchlink.core.ActivityLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The Activity tab (docs/DEVICE_MODEL.md section 6): what benchlink did on this phone, who asked for
 * it (an AI agent or the dashboard) and how it ended; the last 24 hours, at most 200 entries. Older
 * ones, and those of other devices, are in the dashboard's Activity page.
 */
class ActivityPage(a: MainActivity) : TabPage(a) {
    private lateinit var list: LinearLayout
    private var shown: String? = null
    override val view: View = build()

    private fun build(): View {
        val col = ui.column(16)
        ui.add(col, ui.note("What benchlink did on this phone and who asked for it: the last 24 hours, at most ${ActivityLog.MAX} entries. " +
            "Older ones, and other devices', are in the dashboard's Activity page."), 0)
        list = ui.column()
        ui.add(col, list)
        ui.add(col, ui.button("Clear") { ActivityLog.shared.clear(); shown = null; refresh() })
        refresh()
        return ui.page(col)
    }

    override fun refresh() {
        val all = ActivityLog.shared.all()
        // only when it changed (a screen redrawn every second never looks idle to Android)
        val key = all.joinToString("|") { "${it.id}:${it.end}:${it.count}" }
        if (key == shown) return
        shown = key
        list.removeAllViews()
        if (all.isEmpty()) {
            val c = ui.card()
            ui.add(c, ui.text("Nothing yet", 15f, bold = true), 0)
            ui.add(c, ui.note("When an AI agent or the dashboard uses this phone (a picture, a measurement, Bluetooth, ...), it shows here."), 6)
            ui.add(list, c, 0)
            return
        }
        val card = ui.card()
        var day: String? = null
        val days = DAY
        val today = days.format(Date())
        val times = TIME
        for (e in all) {
            val d = days.format(Date(e.start))
            if (d != day) {
                day = d
                ui.add(card, ui.text(if (d == today) "Today" else d, 12f, bold = true, color = Ui.MUT), if (card.childCount == 0) 0 else 14)
            }
            ui.add(card, row(e, times), 8)
        }
        ui.add(list, card, 0)
    }

    private fun row(e: ActivityLog.Entry, times: SimpleDateFormat): View {
        val r = ui.column()
        val what = buildString {
            append(e.action)
            if (e.count > 1) append(" \u00d7${e.count}")
        }
        val head = ui.row()
        ui.addInRow(head, ui.text(times.format(Date(e.start)), 13f, color = Ui.MUT))
        ui.addInRow(head, ui.text(what, 14f, bold = true), 1f, gap = 10)
        val (state, colour) = when {
            e.running -> "running" to Ui.ACCENT
            !e.ok -> "failed" to Ui.STOP
            else -> "" to Ui.MUT
        }
        if (state.isNotEmpty()) ui.addInRow(head, ui.text(state, 12f, bold = true, color = colour))
        ui.add(r, head, 0)
        val sub = listOfNotNull(e.byText, e.category, e.deviceId.takeIf { a.fileDevices().size > 1 }).joinToString(" \u00b7 ")
        ui.add(r, ui.text(sub, 12f, color = if (e.by?.isAi == true) Ui.ACCENT else Ui.MUT), 2)
        e.error?.let { ui.add(r, ui.text(it, 12f, color = Ui.STOP), 2) }
        r.contentDescription = "${e.action}, ${e.byText}" + if (state.isNotEmpty()) ", $state" else ""
        return r
    }

    // the phone's language now (it can change while the app runs)
    private val DAY get() = SimpleDateFormat("EEE d MMM", Locale.getDefault())
    private val TIME get() = SimpleDateFormat("HH:mm", Locale.getDefault())
}

/** Keeps the activity list over restarts of the app: a small file, written a moment after each change. */
object ActivityStore {
    @Volatile private var pending = false
    private val io = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "benchlink-activity").apply { isDaemon = true } }

    fun install(ctx: Context) {
        val f = File(ctx.filesDir, "activity.json")
        io.execute {
            try { if (f.exists()) ActivityLog.shared.load(f.readText()) } catch (e: Exception) {}
            ActivityLog.shared.addListener {
                if (pending) return@addListener
                pending = true
                io.schedule({
                    pending = false
                    try {
                        val tmp = File(ctx.filesDir, "activity.json.tmp")
                        tmp.writeText(ActivityLog.shared.toJson())
                        tmp.renameTo(f)
                    } catch (e: Exception) {}
                }, 2, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
    }

    /** Whether somebody asked for that use (not the app itself, for its sound level): then it can be stopped. */
    fun recordingFor(): Boolean = ActivityLog.shared.inUse().any { (it.resource == "microphone" || it.resource == "camera") && it.by != null }

    /** The microphone or the camera at work now, for whomever: for the notification, as others may be in the room. */
    fun recordingNow(): String? {
        val uses = ActivityLog.shared.inUse().filter { it.resource == "microphone" || it.resource == "camera" }
        if (uses.isEmpty()) return null
        val what = listOfNotNull("Microphone".takeIf { uses.any { it.resource == "microphone" } }, "Camera".takeIf { uses.any { it.resource == "camera" } })
        val who = uses.mapNotNull { it.by }.distinct().joinToString(", ") { it.text() }
        return (if (what.size == 2) "Microphone and camera" else what[0]) + " in use now" + if (who.isEmpty()) "" else " · $who"
    }

    /**
     * What AI agents use now, for the "in use now" line: the camera, the microphone, the position,
     * also for a measurement that runs on after measure_start (ActivityLog.track).
     */
    fun inUseNow(): String? {
        val ai = ActivityLog.shared.inUse().filter { it.by?.isAi == true }
        if (ai.isEmpty()) return null
        val what = ai.map { it.resource }.distinct().joinToString(", ") { if (it == "location") "position" else it }
        val who = ai.mapNotNull { it.by }.distinct().joinToString(", ") { it.text() }
        return "In use now: $what · $who"
    }
}
