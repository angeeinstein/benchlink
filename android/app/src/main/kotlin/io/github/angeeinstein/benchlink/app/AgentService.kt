package io.github.angeeinstein.benchlink.app

import android.Manifest
import io.github.angeeinstein.benchlink.BuildConfig
import io.github.angeeinstein.benchlink.R
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import io.github.angeeinstein.benchlink.core.Agent
import io.github.angeeinstein.benchlink.core.ConfigException
import io.github.angeeinstein.benchlink.core.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service holding the hub connections (one per configured device). Runs until stopped;
 * restarts the agent after a failure, and Android restarts the service (START_STICKY).
 */
class AgentService : Service() {
    // Whatever fails inside the agent is logged and the agent restarted (see startAgent): an
    // uncaught exception would end the process with "benchlink has stopped" on top of the
    // instrument's own screen.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
        AgentState.problem = "internal error: ${e.javaClass.simpleName}: ${e.message}"
        Log.e("benchlink", "uncaught in the agent: $e")
    })
    private var agentJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastText = ""

    override fun onBind(intent: Intent?): IBinder? = null

    // The wake lock is held for as long as the service runs, on purpose: an instrument on mains power
    // that sleeps would drop off the hub. It is released in onDestroy.
    @android.annotation.SuppressLint("WakelockTimeout")
    override fun onCreate() {
        super.onCreate()
        // Android 11+: the camera is usable from the background only if the service was started while
        // the app was on the screen; the app restarts the service once when it was not (MainActivity)
        AgentState.cameraReady = false
        goForeground("starting", camera = cameraAllowedNow()) // sets cameraReady only if Android allowed it
        wakeLock = service<PowerManager>(POWER_SERVICE)!!
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "benchlink:link")
            .apply { setReferenceCounted(false); acquire() }
        scope.launch {
            while (isActive) {
                CrashReport.report(AgentState.links) // an earlier crash, once a device is connected
                // Android 11+ after a restart: pictures work only once the app was opened (MainActivity)
                val cameraPaused = Build.VERSION.SDK_INT >= 30 && !AgentState.cameraReady && Settings.cameraDevices(this@AgentService).isNotEmpty()
                val text = AgentState.summary() + if (cameraPaused) "\nCamera paused after the restart: tap to open benchlink once" else ""
                if (text != lastText) {
                    lastText = text
                    showStatus(text)
                }
                delay(2000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AgentState.startPending = false // startForeground ran in onCreate (or the service already was in the foreground)
        when (intent?.action) {
            ACTION_STOP -> {
                stopAgent()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                stopAgent()
                startAgent()
            }
            ACTION_SCREEN -> {
                // started again from the visible app: camera access for this service where Android allows it
                if (!AgentState.cameraReady && cameraAllowedNow()) {
                    goForeground(lastText.ifEmpty { "running" }, camera = true)
                }
                if (agentJob?.isActive != true) startAgent()
            }
            else -> if (agentJob?.isActive != true) startAgent()
        }
        return START_STICKY
    }

    private fun startAgent() {
        val cfg = try {
            Settings.load(this)
        } catch (e: ConfigException) {
            AgentState.problem = "no usable configuration: ${e.message}"
            Log.e("benchlink", AgentState.problem!!)
            stopSelf()
            return
        }
        AgentState.problem = null
        AgentState.running = true
        agentJob = scope.launch {
            waitForNetwork()
            while (isActive) {
                try {
                    Agent(cfg, agentVersion = VERSION, onLinks = { AgentState.links = it }, agentActions = { d -> AppUpdate.actionsFor(this@AgentService, cfg, d) }).run()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // a driver or configuration problem: report it, try again later
                    AgentState.problem = "agent stopped: ${e.message ?: e.javaClass.simpleName}"
                    AgentState.links = emptyList()
                    Log.e("benchlink", "${AgentState.problem}; restarting in 30 s")
                    delay(30_000)
                }
            }
        }
    }

    /** After boot the network (WLAN) often comes up a few seconds later: wait for it (at most a minute). */
    @Suppress("DEPRECATION") // activeNetworkInfo: the simple check that works from Android 7 on
    private suspend fun waitForNetwork() {
        val cm = service<ConnectivityManager>(CONNECTIVITY_SERVICE) ?: return
        for (i in 0 until 60) {
            if (cm.activeNetworkInfo?.isConnected == true) return
            if (i == 0) Log.i("benchlink", "waiting for the network")
            delay(1000)
        }
    }

    private fun stopAgent() {
        agentJob?.cancel()
        agentJob = null
        AgentState.links = emptyList()
        AgentState.running = false
    }

    override fun onDestroy() {
        stopAgent()
        scope.cancel()
        wakeLock?.release()
        AgentState.cameraReady = false
        super.onDestroy()
    }

    /** The notification shows the status: updated in place, the service's types stay as they are. */
    private fun showStatus(text: String) {
        service<NotificationManager>(NOTIFICATION_SERVICE)?.notify(NOTIFICATION, notification(text))
    }

    /** A camera device, the permission, and the app on the screen (where the start comes from). */
    private fun cameraAllowedNow() = AgentState.screenVisible && Settings.cameraDevices(this).isNotEmpty() &&
        hasPermission(Manifest.permission.CAMERA)

    /**
     * [camera]: Android 14+ also makes it a camera service, so pictures work while the app is in the
     * background. Android allows that only while the app is on the screen; a refusal falls back to
     * the plain type instead of stopping the service (and the scope and other devices with it).
     */
    private fun goForeground(text: String, camera: Boolean = false) {
        val n = notification(text)
        if (Build.VERSION.SDK_INT < 34) {
            startForeground(NOTIFICATION, n)
            if (camera) AgentState.cameraReady = true
            return
        }
        try {
            startForeground(NOTIFICATION, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or (if (camera) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0))
            if (camera) AgentState.cameraReady = true
        } catch (e: SecurityException) {
            Log.w("benchlink", "Android refused the camera service type (${e.message}): pictures only after the app is opened")
            startForeground(NOTIFICATION, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            AgentState.cameraReady = false
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, BenchlinkApp.CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text.lineSequence().first())
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val NOTIFICATION = 1
        const val ACTION_STOP = "io.github.angeeinstein.benchlink.STOP"
        /** What the hub and the log show, e.g. benchlink-android/0.1.150 (the release's version). */
        val VERSION = "benchlink-android/${BuildConfig.VERSION_NAME}"
        const val ACTION_RESTART = "io.github.angeeinstein.benchlink.RESTART"
        const val ACTION_SCREEN = "io.github.angeeinstein.benchlink.SCREEN"

        /** Starts (or restarts) the service; false if Android refused (background start limits). */
        fun send(ctx: Context, action: String? = null): Boolean = try {
            val i = Intent(ctx, AgentService::class.java).setAction(action)
            if (action == ACTION_STOP) ctx.startService(i)
            else if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            true
        } catch (e: Throwable) { // IllegalStateException / ForegroundServiceStartNotAllowedException
            Log.w("benchlink", "cannot start the service now: ${e.message}")
            false
        }
    }
}
