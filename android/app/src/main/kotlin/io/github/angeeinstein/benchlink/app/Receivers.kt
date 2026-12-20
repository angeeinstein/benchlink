package io.github.angeeinstein.benchlink.app

import android.app.Activity
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import io.github.angeeinstein.benchlink.core.ConfigException
import io.github.angeeinstein.benchlink.core.Log

/** Starts the agent after a reboot or an update, if it is configured and not switched off. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Log.i("benchlink", "${intent.action?.substringAfterLast('.')}: starting the agent")
        if (Settings.enabled(context) && Settings.hasConfig(context)) AgentService.send(context)
    }
}

/** Every 15 minutes: restarts the service if the instrument's firmware stopped it. */
class WatchdogJob : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        if (Settings.enabled(this) && Settings.hasConfig(this) && !AgentState.running) {
            Log.w("benchlink", "watchdog: the agent was not running; starting it")
            AgentService.send(this)
        }
        return false
    }

    override fun onStopJob(params: JobParameters?) = false
}

/**
 * Settings over ADB. Only senders holding android.permission.DUMP get here (see the manifest):
 *
 *   adb shell am broadcast -n io.github.angeeinstein.benchlink/.app.ConfigReceiver --es config <base64 of agent.toml>
 *   adb shell am broadcast -n io.github.angeeinstein.benchlink/.app.ConfigReceiver --es command start|stop|restart|status
 *
 * The answer is in the broadcast's result: code -1 (OK) or 1 (error), data a short text.
 */
class ConfigReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val (ok, text) = try {
            handle(context, intent)
        } catch (e: Throwable) {
            false to "error: ${e.message ?: e.javaClass.simpleName}"
        }
        Log.log(if (ok) Log.Level.INFO else Log.Level.WARNING, "benchlink.adb", text.lineSequence().first())
        // a refused configuration: the old one runs on. The setup script installs the app first, which
        // stops it, so start it here rather than wait for Android's update broadcast (no-op if it runs)
        if (!ok && intent.hasExtra("config") && Settings.enabled(context) && Settings.hasConfig(context)) {
            AgentService.send(context)
        }
        if (isOrderedBroadcast) {
            resultCode = if (ok) Activity.RESULT_OK else 1
            resultData = text
        }
    }

    private fun handle(ctx: Context, intent: Intent): Pair<Boolean, String> {
        intent.getStringExtra("config")?.let { b64 ->
            val text = try {
                String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
            } catch (e: IllegalArgumentException) {
                return false to "error: config is not base64"
            }
            val oldHub = try { if (Settings.hasConfig(ctx)) Settings.loadFile(ctx).hubUrl else null } catch (e: ConfigException) { null }
            val cfg = try {
                // another benchlink: what the phone shared before does not carry over (once saved)
                Settings.install(ctx, text) {
                    val newHub = try { Settings.loadFile(ctx).hubUrl } catch (e: ConfigException) { null }
                    if (oldHub != null && newHub != oldHub) Settings.forgetChoices(ctx)
                }
            } catch (e: ConfigException) {
                return false to "error: ${e.message}"
            }
            return true to "ok: saved, ${cfg.devices.size} device(s): ${cfg.devices.joinToString(", ") { it.id }}; hub ${cfg.hubUrl}"
        }
        return when (val cmd = intent.getStringExtra("command") ?: "status") {
            "start" -> {
                if (!Settings.hasConfig(ctx)) return false to "error: no configuration yet (send one with --es config)"
                Settings.setEnabled(ctx, true)
                (AgentService.send(ctx) to "ok: starting")
            }
            "restart" -> {
                Settings.setEnabled(ctx, true)
                (AgentService.send(ctx, AgentService.ACTION_RESTART) to "ok: restarting")
            }
            "stop" -> {
                Settings.setEnabled(ctx, false)
                AgentService.send(ctx, AgentService.ACTION_STOP)
                true to "ok: stopped (it stays off after a reboot until started again)"
            }
            "status" -> true to buildString {
                append(if (AgentState.running) "running" else "not running")
                append(if (Settings.hasConfig(ctx)) "" else ", no configuration")
                append(if (Settings.enabled(ctx)) "" else ", switched off")
                append("\n").append(AgentState.summary())
                append("\n--- log ---\n").append(AgentState.log(30).joinToString("\n"))
            }
            else -> false to "error: unknown command '$cmd' (start, stop, restart, status)"
        }
    }
}
