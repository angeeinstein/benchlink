package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * Runs all configured devices: one driver and one [DeviceLink] each. The CLI and the Android
 * service both use it. [onLinks] receives the links once they exist (status display).
 */
class Agent(
    private val cfg: Config,
    /** Sent to the hub as agent_version (the app passes its release, e.g. benchlink-android/0.1.150). */
    private val agentVersion: String = AGENT_VERSION,
    private val onLinks: (List<DeviceLink>) -> Unit = {},
    /** Actions of the program itself, added to every device (the app: app_update). */
    private val agentActions: (DeviceConfig) -> List<Pair<ActionSpec, suspend (JsonObject) -> Any?>> = { emptyList() },
) {
    /** Runs until the calling coroutine is cancelled; then closes the links and instrument sockets. */
    suspend fun run(): Nothing = coroutineScope {
        val drivers = cfg.devices.map { d -> Drivers.create(d).also { drv -> agentActions(d).forEach { (spec, run) -> drv.addAgentAction(spec, run) } } }
        drivers.forEach { it.manifest() } // fail early on driver errors
        drivers.forEach { it.start() }
        val links = cfg.devices.zip(drivers).map { (d, drv) -> DeviceLink(cfg, d, drv, agentVersion = agentVersion) }
        onLinks(links)
        Log.i("benchlink", "$agentVersion starting with ${links.size} device(s): ${cfg.devices.joinToString(", ") { it.id }}")
        val jobs: List<Job> = links.map { link -> launch { link.run() } }
        try {
            awaitCancellation()
        } finally {
            withContext(NonCancellable) {
                Log.i("benchlink", "shutting down")
                links.forEach { it.stop() }
                jobs.forEach { it.cancel() }
                // Close instrument sockets without sending anything.
                drivers.forEach { runCatching { it.close() } }
                Log.i("benchlink", "stopped")
            }
        }
    }

    companion object {
        fun start(scope: CoroutineScope, cfg: Config, onLinks: (List<DeviceLink>) -> Unit = {}): Job =
            scope.launch { Agent(cfg, onLinks = onLinks).run() }
    }
}
