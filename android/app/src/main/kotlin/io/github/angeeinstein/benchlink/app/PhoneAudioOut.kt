package io.github.angeeinstein.benchlink.app

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import io.github.angeeinstein.benchlink.core.AudioSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * The phone's audio output for the signal generator (GeneratorDriver): Android's AudioTrack, stereo
 * 16-bit, where Android routes media (the headset jack or a USB audio adapter when one is plugged
 * in, else the speaker). The phone's media volume scales the level; the app does not change it.
 */
class PhoneAudioOut(private val ctx: Context) : AudioSink {
    override val backend = "android"
    override val model = "${Build.MANUFACTURER} ${Build.MODEL} audio output"
    private val am = ctx.service<AudioManager>(Context.AUDIO_SERVICE)

    override suspend fun play(rate: Int, seconds: Double, fill: (ShortArray) -> Int, shouldStop: () -> Boolean) = withContext(Dispatchers.IO) {
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw java.io.IOException("this phone cannot play $rate Hz stereo")
        val bufferBytes = maxOf(min, rate / 5 * 4)
        val bufferFrames = bufferBytes / 4L
        @Suppress("DEPRECATION") // the stream-type constructor: the one Android 5 has
        val track = AudioTrack(AudioManager.STREAM_MUSIC, rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes, AudioTrack.MODE_STREAM)
        if (track.state != AudioTrack.STATE_INITIALIZED) { track.release(); throw java.io.IOException("the audio output could not be opened") }
        var cut = true
        try {
            track.play()
            val buf = ShortArray(2 * 1024)
            var frames = 0L
            val total = (seconds * rate).toLong()
            // a cancelled request (timeout, the hub gone) ends the sound too
            while (frames < total && !shouldStop() && isActive) {
                val n = fill(buf)
                if (n == 0) break
                var off = 0
                while (off < 2 * n) {
                    val w = track.write(buf, off, 2 * n - off)
                    if (w < 0) throw java.io.IOException("the audio output stopped (error $w)")
                    off += w
                }
                frames += n
            }
            if (!shouldStop() && isActive) {
                // played to the end: stop() plays what is still in the buffer (also a sound shorter than the
                // buffer, which has not even begun), then wait for it: release drops what has not played
                track.stop()
                val deadline = System.nanoTime() + 1_500_000_000L + bufferFrames * 1_000_000_000L / rate
                while ((track.playbackHeadPosition.toLong() and 0xffffffffL) < frames && !shouldStop() && isActive && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                cut = shouldStop() || !isActive
            }
        } finally {
            try {
                if (cut) { track.pause(); track.flush() } // stopped: silence at once
                track.stop()
            } catch (e: IllegalStateException) {}
            track.release()
        }
    }

    override fun route(): String? {
        val m = am ?: return null
        if (Build.VERSION.SDK_INT >= 23) {
            val types = m.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
            return when {
                types.any { it == AudioDeviceInfo.TYPE_WIRED_HEADSET || it == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it == AudioDeviceInfo.TYPE_LINE_ANALOG } -> "headset"
                types.any { it == AudioDeviceInfo.TYPE_USB_DEVICE || it == AudioDeviceInfo.TYPE_USB_ACCESSORY || (Build.VERSION.SDK_INT >= 26 && it == AudioDeviceInfo.TYPE_USB_HEADSET) } -> "usb"
                types.any { it == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP } -> "bluetooth"
                else -> "speaker"
            }
        }
        @Suppress("DEPRECATION")
        return if (m.isWiredHeadsetOn) "headset" else "speaker"
    }

    override fun volumePercent(): Int? {
        val m = am ?: return null
        val max = m.getStreamMaxVolume(AudioManager.STREAM_MUSIC).takeIf { it > 0 } ?: return null
        return m.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max
    }
}
