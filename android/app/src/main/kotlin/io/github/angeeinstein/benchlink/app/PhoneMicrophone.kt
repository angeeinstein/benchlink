package io.github.angeeinstein.benchlink.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.MicrophoneInfo
import android.os.Build
import io.github.angeeinstein.benchlink.core.ActionException
import io.github.angeeinstein.benchlink.core.AudioSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.coroutines.coroutineContext

/**
 * The phone's microphone through Android's AudioRecord: mono, 16 bit, one recording at a time.
 * Android gives an app sound in the background only while its foreground service has the microphone
 * type (Android 14+: started while the app is on the screen, see AgentService); otherwise it delivers
 * silence, which the driver points out.
 */
class PhoneMicrophone(private val ctx: Context) : AudioSource {
    override val backend = "android"
    override val model: String = "${Build.MANUFACTURER} ${Build.MODEL}"

    /** Null before Android 10, which does not tell. */
    @Volatile override var silenced: Boolean? = null
        private set

    /** Asks Android whether it gives [rec] silence now (another app has the microphone); [once]: true stays true for this recording. */
    private fun checkSilenced(rec: AudioRecord, once: Boolean) {
        if (Build.VERSION.SDK_INT < 29) return
        val now = rec.activeRecordingConfiguration?.isClientSilenced ?: return
        silenced = now || (once && silenced == true)
    }

    override suspend fun record(seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray =
        io.github.angeeinstein.benchlink.core.ActivityLog.shared.track("microphone") { record(seconds, rate, shouldStop, MediaRecorder.AudioSource.MIC) }

    override val stereoInputs: List<String> get() = INPUTS.keys.filter { it != "unprocessed" || hasUnprocessed() }

    override suspend fun recordStereo(input: String, seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray =
        io.github.angeeinstein.benchlink.core.ActivityLog.shared.track("microphone") { record(seconds, rate, shouldStop, INPUTS.getValue(input), channels = 2) }

    /** The input without any processing, where the phone has it (Android 7+). */
    private fun hasUnprocessed(): Boolean = Build.VERSION.SDK_INT >= 24 &&
        ctx.service<AudioManager>(Context.AUDIO_SERVICE)?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"

    private fun rawInput(): Int = if (hasUnprocessed()) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION

    override fun hardware(): JsonObject = buildJsonObject {
        put("unprocessed_input", hasUnprocessed())
        val am = ctx.service<AudioManager>(Context.AUDIO_SERVICE) ?: return@buildJsonObject
        // channel counts and rates: an empty list means the system converts to any
        if (Build.VERSION.SDK_INT >= 23) putJsonArray("inputs") {
            for (d in am.getDevices(AudioManager.GET_DEVICES_INPUTS)) if (d.type != REMOTE) add(buildJsonObject {
                put("type", INPUT_TYPES[d.type] ?: "type ${d.type}")
                putJsonArray("channels") { d.channelCounts.sorted().forEach { add(JsonPrimitive(it)) } }
                putJsonArray("sample_rates") { d.sampleRates.sorted().forEach { add(JsonPrimitive(it)) } }
            })
        }
        if (Build.VERSION.SDK_INT >= 28) putJsonArray("microphones") {
            val mics = try { am.microphones } catch (e: Exception) { emptyList() }
            for (m in mics) if (m.type != REMOTE) add(buildJsonObject {
                put("name", m.description)
                put("type", INPUT_TYPES[m.type] ?: "type ${m.type}")
                // metres from the phone's bottom left back corner, where the maker tells it
                m.position.takeIf { it != MicrophoneInfo.POSITION_UNKNOWN }?.let { p ->
                    putJsonArray("position_m") { for (v in listOf(p.x, p.y, p.z)) add(JsonPrimitive(v)) }
                }
            })
        }
    }

    /** For measuring: the input without automatic gain and noise suppression (UNPROCESSED where the phone has it, else VOICE_RECOGNITION, which Android requires to be without them). */
    override suspend fun recordRaw(seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray =
        io.github.angeeinstein.benchlink.core.ActivityLog.shared.track("microphone") { record(seconds, rate, shouldStop, rawInput()) }

    /** One recording without end for the measurement engine: pieces of 10 ms as they come, without voice processing. */
    override suspend fun stream(rate: Int, shouldStop: () -> Boolean, chunk: (ShortArray, Int) -> Unit) =
        io.github.angeeinstein.benchlink.core.ActivityLog.shared.track("microphone") { streamNow(rate, shouldStop, chunk) }

    private suspend fun streamNow(rate: Int, shouldStop: () -> Boolean, chunk: (ShortArray, Int) -> Unit) = withContext(Dispatchers.IO) {
        if (!hasPermission(ctx)) throw ActionException("the app may not use the microphone yet: open benchlink on the phone and tap Allow microphone")
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw ActionException("the microphone does not record at $rate Hz on this phone")
        val rec = try {
            @Suppress("MissingPermission") // checked above
            AudioRecord(rawInput(), rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate / 2 * 2))
        } catch (e: IllegalArgumentException) {
            throw ActionException("the microphone does not record at $rate Hz on this phone: ${e.message}")
        }
        try {
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw ActionException("the microphone is not available (another app may be using it)")
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw ActionException("the microphone did not start (another app may be using it)")
            silenced = null
            var pieces = 0
            val buf = ShortArray(maxOf(16, rate / 100))
            while (!shouldStop()) {
                if (pieces++ % 25 == 0) checkSilenced(rec, once = false) // four times a second
                coroutineContext.ensureActive()
                val r = rec.read(buf, 0, buf.size)
                if (r < 0) throw ActionException("the microphone stopped (error $r)")
                if (r > 0) chunk(buf, r)
            }
        } finally {
            try { rec.stop() } catch (_: IllegalStateException) {}
            rec.release()
        }
    }

    override fun supportsRate(rate: Int): Boolean =
        AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) > 0

    private suspend fun record(seconds: Double, rate: Int, shouldStop: () -> Boolean, input: Int, channels: Int = 1): ShortArray = withContext(Dispatchers.IO) {
        if (!hasPermission(ctx)) throw ActionException(
            "the app may not use the microphone yet: open benchlink on the phone and tap Allow microphone " +
                "(or: adb shell pm grant io.github.angeeinstein.benchlink android.permission.RECORD_AUDIO)",
        )
        val mask = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val min = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw ActionException("the microphone does not record at $rate Hz${if (channels == 2) " with two channels" else ""} on this phone")
        val total = (seconds * rate).toInt() * channels
        val rec = try {
            @Suppress("MissingPermission") // checked above
            AudioRecord(input, rate, mask, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate / 5 * 2 * channels))
        } catch (e: IllegalArgumentException) {
            throw ActionException("the microphone does not record at $rate Hz on this phone: ${e.message}")
        }
        try {
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw ActionException("the microphone is not available (another app may be using it)")
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw ActionException("the microphone did not start (another app may be using it)")
            silenced = null
            val out = ShortArray(total)
            var n = 0
            var blocks = 0
            val block = maxOf(256, rate / 20) * channels
            while (n < total && !shouldStop()) {
                coroutineContext.ensureActive()
                val r = rec.read(out, n, minOf(block, total - n))
                if (r < 0) throw ActionException("the microphone stopped (error $r)")
                n += r
                if (blocks++ % 5 == 0 || n >= total) checkSilenced(rec, once = true)
            }
            if (n < total) out.copyOf(n) else out
        } finally {
            try { rec.stop() } catch (_: IllegalStateException) {}
            rec.release()
        }
    }

    companion object {
        /** Android's inputs worth comparing for two channels: phones often give real stereo only to some of them. */
        private val INPUTS = mapOf(
            "mic" to MediaRecorder.AudioSource.MIC,
            "camcorder" to MediaRecorder.AudioSource.CAMCORDER,
            "unprocessed" to 9, // MediaRecorder.AudioSource.UNPROCESSED (Android 7+)
        )
        /** AudioDeviceInfo.TYPE_REMOTE_SUBMIX: the sound other apps play, on its way to a car or a cast; no microphone. */
        private const val REMOTE = 25

        @SuppressLint("InlinedApi") // only numbers, compared with what the phone itself lists
        private val INPUT_TYPES = mapOf(
            AudioDeviceInfo.TYPE_BUILTIN_MIC to "built-in microphone", AudioDeviceInfo.TYPE_TELEPHONY to "phone call",
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO to "Bluetooth headset", AudioDeviceInfo.TYPE_WIRED_HEADSET to "wired headset",
            AudioDeviceInfo.TYPE_USB_DEVICE to "USB", AudioDeviceInfo.TYPE_USB_HEADSET to "USB headset", AudioDeviceInfo.TYPE_FM_TUNER to "FM radio",
        )

        fun hasPermission(ctx: Context): Boolean = ctx.hasPermission(Manifest.permission.RECORD_AUDIO)
    }
}
