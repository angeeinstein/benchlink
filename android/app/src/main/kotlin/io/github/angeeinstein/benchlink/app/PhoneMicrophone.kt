package io.github.angeeinstein.benchlink.app

import android.Manifest
import android.content.Context
import android.media.AudioFormat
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

    override suspend fun record(seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray = withContext(Dispatchers.IO) {
        if (!hasPermission(ctx)) throw ActionException(
            "the app may not use the microphone yet: open benchlink on the phone and tap Allow microphone " +
                "(or: adb shell pm grant io.github.angeeinstein.benchlink android.permission.RECORD_AUDIO)",
        )
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw ActionException("the microphone does not record at $rate Hz on this phone")
        val total = (seconds * rate).toInt()
        val rec = try {
            @Suppress("MissingPermission") // checked above
            AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate / 5 * 2))
        } catch (e: IllegalArgumentException) {
            throw ActionException("the microphone does not record at $rate Hz on this phone: ${e.message}")
        }
        try {
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw ActionException("the microphone is not available (another app may be using it)")
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw ActionException("the microphone did not start (another app may be using it)")
            val out = ShortArray(total)
            var n = 0
            val block = maxOf(256, rate / 20)
            while (n < total && !shouldStop()) {
                coroutineContext.ensureActive()
                val r = rec.read(out, n, minOf(block, total - n))
                if (r < 0) throw ActionException("the microphone stopped (error $r)")
                n += r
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
