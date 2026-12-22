package io.github.angeeinstein.benchlink.app

import android.Manifest
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import io.github.angeeinstein.benchlink.core.ActionException
import io.github.angeeinstein.benchlink.core.AudioSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * The phone's microphone through Android's AudioRecord: mono, 16 bit, one recording at a time.
 * Android gives an app sound in the background only while its foreground service has the microphone
 * type (Android 14+: started while the app is on the screen, see AgentService); otherwise it delivers
 * silence, which the driver points out.
 */
class PhoneMicrophone(private val ctx: Context) : AudioSource {
    override val backend = "android"
    override val model: String = "${Build.MANUFACTURER} ${Build.MODEL} microphone"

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

    /** For measuring: the input without automatic gain and noise suppression (UNPROCESSED where the phone has it, else VOICE_RECOGNITION, which Android requires to be without them). */
    override suspend fun recordRaw(seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray {
        val am = ctx.service<AudioManager>(Context.AUDIO_SERVICE)
        val unprocessed = Build.VERSION.SDK_INT >= 24 && am?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        return io.github.angeeinstein.benchlink.core.ActivityLog.shared.track("microphone") {
            record(seconds, rate, shouldStop, if (unprocessed) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION)
        }
    }

    /** One recording without end for the measurement engine: pieces of 10 ms as they come, without voice processing. */
    override suspend fun stream(rate: Int, shouldStop: () -> Boolean, chunk: (ShortArray, Int) -> Unit) =
        io.github.angeeinstein.benchlink.core.ActivityLog.shared.track("microphone") { streamNow(rate, shouldStop, chunk) }

    private suspend fun streamNow(rate: Int, shouldStop: () -> Boolean, chunk: (ShortArray, Int) -> Unit) = withContext(Dispatchers.IO) {
        if (!hasPermission(ctx)) throw ActionException("the app may not use the microphone yet: open benchlink on the phone and tap Allow microphone")
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw ActionException("the microphone does not record at $rate Hz on this phone")
        val am = ctx.service<AudioManager>(Context.AUDIO_SERVICE)
        val unprocessed = Build.VERSION.SDK_INT >= 24 && am?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val rec = try {
            @Suppress("MissingPermission") // checked above
            AudioRecord(if (unprocessed) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate / 2 * 2))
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

    private suspend fun record(seconds: Double, rate: Int, shouldStop: () -> Boolean, input: Int): ShortArray = withContext(Dispatchers.IO) {
        if (!hasPermission(ctx)) throw ActionException(
            "the app may not use the microphone yet: open benchlink on the phone and tap Allow microphone " +
                "(or: adb shell pm grant io.github.angeeinstein.benchlink android.permission.RECORD_AUDIO)",
        )
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw ActionException("the microphone does not record at $rate Hz on this phone")
        val total = (seconds * rate).toInt()
        val rec = try {
            @Suppress("MissingPermission") // checked above
            AudioRecord(input, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate / 5 * 2))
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
            val block = maxOf(256, rate / 20)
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
        fun hasPermission(ctx: Context): Boolean = ctx.hasPermission(Manifest.permission.RECORD_AUDIO)
    }
}
