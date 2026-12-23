package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Ready measurements: pipelines for [MeasureEngine] with params the caller may change. They are
 * also the examples Claude learns pipelines from (measure_presets with a name shows one whole).
 */
object MeasurePresets {
    class Preset(
        val name: String,
        val description: String,
        /** The inputs (clocks) it reads. */
        val needs: List<String>,
        /** param -> what it is (its default is in the pipeline's params). */
        val paramInfo: Map<String, String>,
        pipelineText: String,
    ) {
        val pipeline: JsonObject = Json.parseToJsonElement(pipelineText).jsonObject

        /** The pipeline with [given] params instead of the defaults (only known ones, numbers). */
        fun withParams(given: JsonObject?): JsonObject {
            if (given == null || given.isEmpty()) return pipeline
            val defaults = pipeline["params"] as? JsonObject ?: JsonObject(emptyMap())
            for ((k, v) in given) {
                if (k !in defaults) throw ActionException("preset $name has no param '$k' (it has ${defaults.keys.joinToString(", ").ifEmpty { "none" }})")
                if ((v as? JsonPrimitive)?.doubleOrNull == null) throw ActionException("param $k must be a number")
            }
            return JsonObject(pipeline + ("params" to JsonObject(defaults + given)))
        }

        fun json(available: Boolean, withPipeline: Boolean, missing: List<String>): JsonObject = buildJsonObject {
            put("name", name)
            put("about", description)
            putJsonArray("needs") { needs.forEach { add(JsonPrimitive(it)) } }
            put("available", available)
            if (missing.isNotEmpty()) putJsonArray("not_shared") { missing.forEach { add(JsonPrimitive(it)) } }
            val defaults = pipeline["params"] as? JsonObject
            if (defaults != null && defaults.isNotEmpty()) putJsonObject("params") {
                for ((k, v) in defaults) putJsonObject(k) { put("default", v); put("about", paramInfo[k] ?: "") }
            }
            if (withPipeline) put("pipeline", pipeline)
        }
    }

    val all: List<Preset> = listOf(
        Preset(
            "stopwatch_sound",
            "Time between two loud sounds (claps, a ball hitting the floor twice, a starting shot and the finish), to about 1 ms. " +
                "Ends after the second sound; lap is the time.",
            listOf("mic"),
            mapOf("threshold_db" to "how loud a sound must be, dBFS (quiet room about -60, a clap near the phone about -10)", "min_gap_s" to "sounds closer together count once (a clap's echo in a room comes back for 0.1 to 0.2 s); lower it to time something shorter", "max_wait_s" to "give up after"),
            """{
              "params": {"threshold_db": -20, "min_gap_s": 0.3, "max_wait_s": 120},
              "mic": {"window_ms": 1},
              "steps": [
                {"id": "sound", "type": "events", "input": "mic.level", "above": "threshold_db", "below": "threshold_db", "min_gap_s": "min_gap_s"},
                {"id": "lap", "type": "timer", "start": "sound", "stop": "sound"}
              ],
              "stop": "lap.count >= 1", "timeout_s": "max_wait_s",
              "results": {"seconds": "lap.last"}
            }""",
        ),
        Preset(
            "stopwatch_motion",
            "Time between two shocks of the phone (a tap to start, a tap to stop; or the start and the end of a slide), " +
                "from the acceleration without gravity, as fast as the phone's sensor goes.",
            listOf("acc"),
            mapOf("threshold" to "how hard a shock must be, m/s² (a firm tap about 15)", "min_gap_s" to "shocks closer together count once", "max_wait_s" to "give up after"),
            """{
              "params": {"threshold": 15, "min_gap_s": 0.2, "max_wait_s": 120},
              "rate_hz": "max",
              "steps": [
                {"id": "shake", "formula": "hypot(lin.x, lin.y, lin.z)"},
                {"id": "hit", "type": "events", "input": "shake", "above": "threshold", "below": 3, "min_gap_s": "min_gap_s"},
                {"id": "lap", "type": "timer", "start": "hit", "stop": "hit"}
              ],
              "stop": "lap.count >= 1", "timeout_s": "max_wait_s",
              "results": {"seconds": "lap.last"}
            }""",
        ),
        Preset(
            "drop_height",
            "Drop the phone (onto something soft!): the time it falls freely (the accelerometer reads almost 0) gives the height h = g t²/2.",
            listOf("acc"),
            mapOf("max_wait_s" to "give up after"),
            """{
              "params": {"max_wait_s": 60},
              "rate_hz": "max",
              "steps": [
                {"id": "a", "formula": "hypot(acc.x, acc.y, acc.z)"},
                {"id": "fall", "type": "events", "input": "a", "above": 6, "below": 3, "edge": "both", "min_gap_s": 0.05},
                {"id": "flight", "type": "timer", "start": "fall", "stop": "fall"}
              ],
              "stop": "flight.count >= 1 && flight.last > 0.08", "timeout_s": "max_wait_s",
              "results": {"fall_s": "flight.last", "height_m": "g0 * flight.last^2 / 2"}
            }""",
        ),
        Preset(
            "stopwatch_camera",
            "Light barrier with the camera: time between two moments something passes a part of the picture (camera.crop), " +
                "e.g. a cart through a gap; about 1/30 s per frame. Pairs: 1st to 2nd passing, 3rd to 4th, ... Keep the area " +
                "still for the first 2 s: its brightness then is the reference.",
            listOf("cam"),
            mapOf("change" to "how much the area's brightness must change, as a share of its brightness at the start (0.06: 6 %); never less than 6 times its noise then", "laps" to "how many times to measure", "max_wait_s" to "give up after"),
            """{
              "params": {"change": 0.06, "laps": 1, "max_wait_s": 120},
              "camera": {},
              "steps": [
                {"id": "ref", "type": "baseline", "input": "cam.bright", "seconds": 0.5},
                {"id": "diff", "formula": "ref.ready ? abs(cam.bright - ref) / max(change * ref, 6 * ref.std, 0.004) : 0"},
                {"id": "pass", "type": "events", "input": "diff", "above": 1, "below": 0.5, "min_gap_s": 0.1},
                {"id": "lap", "type": "timer", "start": "pass", "stop": "pass"}
              ],
              "stop": "lap.count >= laps", "timeout_s": "max_wait_s",
              "record": ["cam.bright"],
              "results": {"seconds": "lap.last", "brightness_at_start": "ref", "noise_at_start": "ref.std", "change_needed": "max(change * ref, 6 * ref.std, 0.004)"}
            }""",
        ),
        Preset(
            "sound_frequency",
            "The pitch of a sound (a tone, a whistle, a buzzer, a tuning fork) and the strongest frequencies of the spectrum, over a few seconds.",
            listOf("audio"),
            mapOf("seconds" to "how long to listen", "min_hz" to "lowest frequency of interest", "max_hz" to "highest frequency of interest"),
            """{
              "params": {"seconds": 2, "min_hz": 50, "max_hz": 4000},
              "mic": {"sample_rate": 16000},
              "steps": [
                {"id": "pitch", "type": "frequency", "input": "audio", "min_hz": "min_hz", "max_hz": "max_hz", "window_s": 0.5},
                {"id": "spectrum", "type": "spectrum", "input": "audio", "min_hz": "min_hz", "max_hz": "max_hz", "window_s": 2, "peaks": 5}
              ],
              "duration_s": "seconds",
              "results": {"hz": "pitch.hz", "loudest_hz": "spectrum.peak_hz"}
            }""",
        ),
        Preset(
            "vibration_spectrum",
            "The frequencies a machine shakes the phone at (lay it on the machine): the spectrum of the acceleration, as fast as the phone's sensor goes: it shows frequencies up to half the rate_hz in the answer.",
            listOf("acc"),
            mapOf("seconds" to "how long to measure"),
            """{
              "params": {"seconds": 10},
              "rate_hz": "max",
              "steps": [
                {"id": "shake", "formula": "lin.x + lin.y + lin.z"},
                {"id": "level", "type": "stats", "input": "shake"},
                {"id": "spectrum", "type": "spectrum", "input": "shake", "min_hz": 1, "peaks": 5}
              ],
              "duration_s": "seconds",
              "results": {"main_hz": "spectrum.peak_hz", "rms_m_s2": "level.rms"}
            }""",
        ),
        Preset(
            "pendulum",
            "A pendulum's period with the phone as the bob (or fixed to it): the rotation rate swings with it. With length_m, " +
                "also g = 4π²L/T² (for a small swing; L to the phone's middle).",
            listOf("gyro"),
            mapOf("seconds" to "how long to measure (several swings)", "length_m" to "the pendulum's length, for g (0: not computed)"),
            """{
              "params": {"seconds": 20, "length_m": 0},
              "rate_hz": 100,
              "steps": [
                {"id": "swing", "formula": "gyro.x + gyro.y + gyro.z"},
                {"id": "period", "type": "frequency", "input": "swing", "min_hz": 0.1, "max_hz": 5},
                {"id": "turn", "type": "events", "input": "swing", "above": 0.05, "below": -0.05, "edge": "rising"}
              ],
              "duration_s": "seconds",
              "record": ["swing"],
              "results": {"period_s": "period.period_s", "period_by_crossings_s": "turn.interval_mean",
                          "g_m_s2": "length_m > 0 ? 4 * pi^2 * length_m / period.period_s^2 : nan"}
            }""",
        ),
        Preset(
            "spring",
            "A spring's oscillation with the phone hanging on it: the period from the acceleration; with mass_kg (phone included), the spring constant k = 4π²m/T².",
            listOf("acc"),
            mapOf("seconds" to "how long to measure", "mass_kg" to "the mass on the spring, for k (0: not computed)"),
            """{
              "params": {"seconds": 15, "mass_kg": 0},
              "rate_hz": 100,
              "steps": [
                {"id": "a", "formula": "hypot(acc.x, acc.y, acc.z)"},
                {"id": "osc", "type": "frequency", "input": "a", "min_hz": 0.2, "max_hz": 20},
                {"id": "range", "type": "stats", "input": "a"}
              ],
              "duration_s": "seconds",
              "record": ["a"],
              "results": {"period_s": "osc.period_s", "hz": "osc.hz", "k_n_per_m": "mass_kg > 0 ? 4 * pi^2 * mass_kg / osc.period_s^2 : nan"}
            }""",
        ),
        Preset(
            "elevator",
            "An elevator ride (or stairs): height from the air pressure against the start, the speed from its slope; " +
                "about 10 cm resolution. Only for a ride of up to a minute or so: a phone's pressure sensor drifts, by several " +
                "hPa within minutes on some (1 hPa is about 8 m), apparently as the phone warms or cools (battery_temp_c shows by how much).",
            listOf("pressure"),
            mapOf("seconds" to "how long to measure"),
            """{
              "params": {"seconds": 60},
              "steps": [
                {"id": "p0", "type": "baseline", "input": "pressure", "seconds": 2},
                {"id": "h", "formula": "height(pressure, p0)"},
                {"id": "hs", "type": "smooth", "input": "h", "tau_s": 0.5},
                {"id": "range", "type": "stats", "input": "hs"},
                {"id": "speed", "type": "slope", "input": "hs", "window_s": 3}
              ],
              "duration_s": "seconds",
              "record": ["hs"],
              "results": {"height_change_m": "range.last - range.first", "highest_m": "range.max", "lowest_m": "range.min"}
            }""",
        ),
        Preset(
            "rotation_sound",
            "Rotation speed of a fan, a drill or a motor from its sound: the strongest frequency divided by the blades " +
                "(or poles) that pass per turn. Check it: a harmonic can be stronger than the blade frequency.",
            listOf("audio"),
            mapOf("blades" to "how many blades pass per turn", "seconds" to "how long to listen", "min_hz" to "lowest frequency of interest", "max_hz" to "highest"),
            """{
              "params": {"blades": 1, "seconds": 4, "min_hz": 5, "max_hz": 2000},
              "mic": {"sample_rate": 16000},
              "steps": [
                {"id": "spectrum", "type": "spectrum", "input": "audio", "min_hz": "min_hz", "max_hz": "max_hz", "window_s": 4, "peaks": 5}
              ],
              "duration_s": "seconds",
              "results": {"rpm": "spectrum.peak_hz / blades * 60", "hz": "spectrum.peak_hz"}
            }""",
        ),
        Preset(
            "rotation_optical",
            "Optical tachometer: the flashlight lights a rotating part with a mark (a strip of tape or a white spot) in a " +
                "part of the picture (camera.crop on the mark's path); the camera counts its passes. Up to about 15 turns a " +
                "second at 30 frames a second (faster ones alias: a slower speed is read).",
            listOf("cam"),
            mapOf("marks" to "how many marks per turn", "seconds" to "how long to measure"),
            """{
              "params": {"marks": 1, "seconds": 5},
              "camera": {},
              "light": {"mode": "on"},
              "steps": [
                {"id": "turns", "type": "frequency", "input": "cam.bright", "max_hz": 15},
                {"id": "level", "type": "stats", "input": "cam.bright"}
              ],
              "duration_s": "seconds",
              "record": ["cam.bright"],
              "results": {"rpm": "turns.hz / marks * 60", "clarity": "turns.clarity"}
            }""",
        ),
        Preset(
            "stroboscope",
            "The flashlight as a stroboscope: it blinks at hz (or sweeps from_hz to to_hz). Where a rotating part with a mark seems " +
                "to stand still, its speed is hz × 60 / marks rpm, or a whole multiple of it. For a person watching, or a " +
                "video; a phone's flashlight blinks at most about 20 times a second.",
            listOf("flash"),
            mapOf("hz" to "flashes per second", "seconds" to "how long"),
            """{
              "params": {"hz": 10, "seconds": 20},
              "light": {"mode": "blink", "hz": "hz", "duty": 0.2},
              "steps": [
                {"id": "flashes", "type": "events", "input": "flash", "above": 0.5, "below": 0.5}
              ],
              "duration_s": "seconds",
              "results": {"flash_hz": "flashes.rate_hz", "rpm_if_still_one_mark": "flashes.rate_hz * 60"}
            }""",
        ),
        Preset(
            "led_blink",
            "An LED or a display area in the picture (camera.crop): how often it blinks, how long it is on (duty cycle) and its colour.",
            listOf("cam"),
            mapOf("seconds" to "how long to watch", "on_level" to "brightness above which it counts as on (0..1)"),
            """{
              "params": {"seconds": 5, "on_level": 0.5},
              "camera": {},
              "steps": [
                {"id": "on", "formula": "cam.bright > on_level"},
                {"id": "duty", "type": "stats", "input": "on"},
                {"id": "blink", "type": "events", "input": "cam.bright", "above": "on_level", "below": "on_level", "min_gap_s": 0.03},
                {"id": "r", "type": "stats", "input": "cam.r"}, {"id": "g", "type": "stats", "input": "cam.g"}, {"id": "b", "type": "stats", "input": "cam.b"}
              ],
              "duration_s": "seconds",
              "record": ["cam.bright"],
              "results": {"blinks_per_s": "blink.rate_hz", "duty_percent": "duty.mean * 100", "red": "r.max", "green": "g.max", "blue": "b.max"}
            }""",
        ),
    )

    fun get(name: String) = all.firstOrNull { it.name == name }
    fun names() = all.map { it.name }
}
