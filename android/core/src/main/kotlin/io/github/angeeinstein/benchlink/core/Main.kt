package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File
import kotlin.system.exitProcess

private const val USAGE = """benchlink agent (the Android app's core, on a PC)

    benchlink-core [-c agent.toml] [run]                   run all configured devices
    benchlink-core [-c agent.toml] check                   validate the config, print the manifests
    benchlink-core [-c agent.toml] local <device> <action> ['{"json": "args"}'] [--allow-mutating]
        run one action directly against the instrument, without the hub
Options: --log-level DEBUG|INFO|WARNING|ERROR"""

private val pretty = Json { prettyPrint = true }

fun main(argv: Array<String>) {
    exitProcess(cli(argv.toList()))
}

fun cli(argv: List<String>): Int {
    var configPath = "agent.toml"
    var logLevel: String? = null
    var allowMutating = false
    val rest = mutableListOf<String>()
    val it = argv.iterator()
    while (it.hasNext()) {
        when (val a = it.next()) {
            "-c", "--config" -> configPath = if (it.hasNext()) it.next() else return usage()
            "--log-level" -> logLevel = if (it.hasNext()) it.next() else return usage()
            "--allow-mutating" -> allowMutating = true
            "-h", "--help" -> { println(USAGE); return 0 }
            else -> rest += a
        }
    }
    val cmd = rest.firstOrNull() ?: "run"
    val cfg = try {
        Config.load(File(configPath))
    } catch (e: ConfigException) {
        System.err.println("config error: ${e.message}")
        return 2
    }
    Log.minLevel = levelOf(logLevel ?: cfg.logLevel)
    return when (cmd) {
        "check" -> {
            for (d in cfg.devices) {
                println("# ${d.id} (${d.driver})")
                println(pretty.encodeToString(JsonElement.serializer(), Drivers.create(d).manifest()))
            }
            println("hub: ${cfg.hubUrl}")
            0
        }
        "local" -> {
            if (rest.size !in 3..4) return usage()
            if (logLevel == null) Log.minLevel = Log.Level.WARNING
            runLocal(cfg, rest[1], rest[2], rest.getOrElse(3) { "{}" }, allowMutating)
        }
        "run" -> runBlocking(Dispatchers.Default) {
            val job = Agent.start(this, cfg)
            Runtime.getRuntime().addShutdownHook(Thread { runBlocking { job.cancel(); job.join() } })
            job.join()
            0
        }
        else -> usage()
    }
}

private fun usage(): Int {
    System.err.println(USAGE)
    return 2
}

private fun levelOf(s: String) = Log.Level.entries.firstOrNull { it.name == s.uppercase() } ?: Log.Level.INFO

private fun runLocal(cfg: Config, deviceId: String, action: String, argsJson: String, allowMutating: Boolean): Int {
    val dev = cfg.devices.firstOrNull { it.id == deviceId } ?: run {
        System.err.println("unknown device '$deviceId'")
        return 2
    }
    val args = try {
        Json.parseToJsonElement(argsJson) as? JsonObject ?: throw IllegalArgumentException("not an object")
    } catch (e: Exception) {
        System.err.println("args must be a JSON object: ${e.message}")
        return 2
    }
    val drv = Drivers.create(dev)
    val spec = drv.actionSpecs()[action] ?: run {
        System.err.println("unknown action '$action'. Available: ${drv.actionSpecs().keys.sorted().joinToString(", ")}")
        return 2
    }
    val mutating = if (action == "scpi") !ScpiText.isQuery(args.str("command")) else spec.mutating
    if (mutating && !allowMutating) {
        System.err.println("'$action' can change the instrument state; add --allow-mutating to run it.")
        return 3
    }
    val content = runBlocking {
        try {
            drv.handle(action, args)
        } catch (e: ActionException) {
            System.err.println("error: ${e.message}")
            null
        } finally {
            drv.close()
        }
    } ?: return 1
    for (item in content) {
        when (item.str("type")) {
            "text" -> println(item.str("text"))
            "json" -> println(pretty.encodeToString(JsonElement.serializer(), item["data"]!!))
            "image" -> {
                val name = "${deviceId}_$action.${item.str("mime_type").substringAfter('/')}"
                File(name).writeBytes(b64decode(item.str("data")))
                println("image written to $name")
            }
        }
    }
    return 0
}
