package io.github.angeeinstein.benchlink.app

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import io.github.angeeinstein.benchlink.core.strOrNull
import io.github.angeeinstein.benchlink.core.PhoneDriver
import io.github.angeeinstein.benchlink.core.ActivityLog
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

    /** The microphone or the camera in use, as the notification says it. */
    @Volatile private var recording: String? = null
    private var recordingAt = 0L
    @Volatile private var canStop = false

    /** Something began or ended using the microphone or the camera: the notification says so at once. */
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val used: () -> Unit = { wake.trySend(Unit) }

    override fun onBind(intent: Intent?): IBinder? = null

    // The wake lock is held for as long as the service runs, on purpose: an instrument on mains power
    // that sleeps would drop off the hub. It is released in onDestroy.
    @android.annotation.SuppressLint("WakelockTimeout")
    override fun onCreate() {
        super.onCreate()
        // Android 11+: the camera and the position are usable from the background only if the service was
        // started while the app was on the screen; the app restarts the service once when it was not (MainActivity)
        AgentState.activeTypes = 0
        goForeground("starting", inUseTypesNow()) // sets activeTypes to what Android allowed
        wakeLock = service<PowerManager>(POWER_SERVICE)!!
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "benchlink:link")
            .apply { setReferenceCounted(false); acquire() }
        ActivityLog.shared.addListener(used)
        scope.launch {
            while (isActive) {
                CrashReport.report(AgentState.links) // an earlier crash, once a device is connected
                // Android 11+ after a restart: pictures work only once the app was opened (MainActivity)
                val missing = if (Build.VERSION.SDK_INT < 30) 0 else neededTypes(this@AgentService) and AgentState.activeTypes.inv()
                val paused = listOfNotNull(
                    "Camera".takeIf { missing and TYPE_CAMERA != 0 },
                    "Position".takeIf { missing and TYPE_LOCATION != 0 },
                    "Microphone".takeIf { missing and TYPE_MICROPHONE != 0 },
                ).joinToString(" and ")
                // a moment longer than it lasts: short uses one after another do not make the notification flicker
                val inUse = ActivityStore.recordingNow()
                if (inUse != null) { recording = inUse; canStop = ActivityStore.recordingFor(); recordingAt = System.nanoTime() }
                else if (System.nanoTime() - recordingAt > 3_000_000_000L) recording = null
                val text = (if (recording != null) recording + "\n" else "") + (if (AgentState.sessions()?.running() != null) "Recording a session\n" else "") + (if (AgentState.series()?.running() != null) "Taking pictures\n" else "") + AgentState.summary() + if (paused.isNotEmpty()) "\n$paused paused after the restart: tap to open benchlink once" else ""
                if (text != lastText) {
                    lastText = text
                    showStatus(text)
                }
                // Android drops updates that come faster than about five a second
                delay(400)
                withTimeoutOrNull(1600) { wake.receive() }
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
            ACTION_STOP_RECORDING -> if (agentJob?.isActive == true) stopRecording() else startAgent()
            ACTION_RESTART -> {
                stopAgent()
                startAgent()
            }
            ACTION_SCREEN -> {
                // started again from the visible app: camera access for this service where Android allows it
                val types = inUseTypesNow()
                // a type allowed since the last start (e.g. location after the camera): added now
                if (types and AgentState.activeTypes.inv() != 0) goForeground(lastText.ifEmpty { "running" }, types or AgentState.activeTypes)
                if (agentJob?.isActive != true) startAgent()
            }
            else -> if (agentJob?.isActive != true) startAgent()
        }
        return START_STICKY
    }

    /** The notification's Stop: what listens, films or takes pictures here ends; outputs, connections and instruments go on. */
    private fun stopRecording() {
        for (l in AgentState.links) scope.launch {
            val said = try {
                l.driver.stopRecording() ?: return@launch
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "FAILED: ${e.message}"
            }
            Log.w("benchlink", "Stop from the notification: ${l.deviceId}: $said")
            wake.trySend(Unit)
        }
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
        ActivityLog.shared.removeListener(used)
        stopAgent()
        scope.cancel()
        wakeLock?.release()
        AgentState.activeTypes = 0
        super.onDestroy()
    }

    /** The notification shows the status: updated in place, the service's types stay as they are. */
    private fun showStatus(text: String) {
        service<NotificationManager>(NOTIFICATION_SERVICE)?.notify(NOTIFICATION, notification(text))
    }

    /**
     * The while-in-use access this service may have now (Android 14+ foreground service types): the camera
     * for camera devices, the position for sensors devices with location = true, each only with its
     * permission and the app on the screen (where the start comes from). 0: none.
     */
    private fun inUseTypesNow(): Int = if (AgentState.screenVisible) neededTypes(this) else 0

    /**
     * [types] (inUseTypesNow): Android 14+ also makes it a camera and/or location service, so pictures and
     * the position work while the app is in the background. Android allows that only while the app is on
     * the screen; a refusal falls back to the plain type instead of stopping the service (and the scope
     * and other devices with it).
     */
    private fun goForeground(text: String, types: Int = 0) {
        val n = notification(text)
        if (Build.VERSION.SDK_INT < 34) {
            startForeground(NOTIFICATION, n)
            AgentState.activeTypes = AgentState.activeTypes or types
            return
        }
        try {
            startForeground(NOTIFICATION, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or types)
            AgentState.activeTypes = types
        } catch (e: SecurityException) {
            Log.w("benchlink", "Android refused the camera/location/microphone service type (${e.message}): pictures, the position and sound only after the app is opened")
            startForeground(NOTIFICATION, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            AgentState.activeTypes = 0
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
            .apply {
                if (recording != null && canStop || AgentState.sessions()?.running() != null || AgentState.series()?.running() != null) {
                    val stop = PendingIntent.getService(this@AgentService, 1, Intent(this@AgentService, AgentService::class.java).setAction(ACTION_STOP_RECORDING), PendingIntent.FLAG_IMMUTABLE)
                    @Suppress("DEPRECATION") // the form with an icon's number is the one Android 5 has
                    addAction(Notification.Action.Builder(R.drawable.ic_stat, "Stop", stop).build())
                }
            }
            .build()
    }

    companion object {
        private const val NOTIFICATION = 1
        // ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA / _LOCATION (Android 11 / 10), only used from Android 14 on
        const val TYPE_CAMERA = 0x40
        const val TYPE_LOCATION = 0x08
        const val TYPE_MICROPHONE = 0x80

        /**
         * The while-in-use access the devices need now (Android 14+ foreground service types): the camera for
         * camera devices, the position for sensors devices with location = true, the microphone for microphone
         * devices, each only with its permission.
         */
        fun neededTypes(ctx: Context): Int {
            var t = 0
            if (Settings.cameraDevices(ctx).isNotEmpty() && ctx.hasPermission(Manifest.permission.CAMERA)) t = t or TYPE_CAMERA
            if (Settings.locationDevices(ctx).isNotEmpty() && PhoneSensors.hasLocationPermission(ctx)) t = t or TYPE_LOCATION
            if (Settings.microphoneDevices(ctx).isNotEmpty() && PhoneMicrophone.hasPermission(ctx)) t = t or TYPE_MICROPHONE
            return t
        }
        const val ACTION_STOP = "io.github.angeeinstein.benchlink.STOP"
        /** What the hub and the log show, e.g. benchlink-android/0.1.150 (the release's version). */
        val VERSION = "benchlink-android/${BuildConfig.VERSION_NAME}"
        const val ACTION_STOP_RECORDING = "io.github.angeeinstein.benchlink.STOP_RECORDING"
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
