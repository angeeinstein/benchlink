package io.github.angeeinstein.benchlink.app

import android.content.Context
import android.media.AudioAttributes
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

    override suspend fun play(rate: Int, seconds: Double, output: String, onRoute: (String) -> Unit, fill: (ShortArray) -> Int, shouldStop: () -> Boolean) = withContext(Dispatchers.IO) {
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw java.io.IOException("this phone cannot play $rate Hz stereo")
        val bufferBytes = maxOf(min, rate / 5 * 4)
        val bufferFrames = bufferBytes / 4L
        @Suppress("DEPRECATION") // the stream-type constructor: the one Android 5 has
        val track = AudioTrack(AudioManager.STREAM_MUSIC, rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes, AudioTrack.MODE_STREAM)
        if (track.state != AudioTrack.STATE_INITIALIZED) { track.release(); throw java.io.IOException("the audio output could not be opened") }
        var cut = true
        var told: String? = null
        // where Android really sends it: known a moment after the start, and it may change while it plays
        fun tellRoute() {
            if (Build.VERSION.SDK_INT < 23) return
            val now = track.routedDevice?.let { nameOf(it.type) } ?: return
            if (now != told) { told = now; onRoute(now) }
        }
        try {
            if (output == "speaker") {
                if (Build.VERSION.SDK_INT < 23) throw java.io.IOException("choosing the speaker needs Android 6 or newer")
                val speaker = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?: throw java.io.IOException("this phone lists no speaker of its own")
                if (!track.setPreferredDevice(speaker)) throw java.io.IOException("Android refused to use the phone's speaker")
            }
            if (Build.VERSION.SDK_INT < 23) route()?.let(onRoute) // Android 5 does not tell: the likely one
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
                tellRoute()
            }
            if (!shouldStop() && isActive) {
                // played to the end: stop() plays what is still in the buffer (also a sound shorter than the
                // buffer, which has not even begun), then wait for it: release drops what has not played
                track.stop()
                val deadline = System.nanoTime() + 1_500_000_000L + bufferFrames * 1_000_000_000L / rate
                while ((track.playbackHeadPosition.toLong() and 0xffffffffL) < frames && !shouldStop() && isActive && System.nanoTime() < deadline) {
                    tellRoute()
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

    /** Where media would go now: Android's own answer from 13 on, before that the likely one from what is connected. */
    override fun route(): String? {
        val m = am ?: return null
        if (Build.VERSION.SDK_INT >= 33) {
            val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            m.getAudioDevicesForAttributes(media).firstOrNull()?.let { return nameOf(it.type) }
        }
        if (Build.VERSION.SDK_INT >= 23) {
            val names = m.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { nameOf(it.type) }
            return listOf("headset", "usb", "bluetooth").firstOrNull { it in names } ?: "speaker"
        }
        @Suppress("DEPRECATION")
        return if (m.isWiredHeadsetOn) "headset" else "speaker"
    }

    /** Android's kind of output (AudioDeviceInfo.TYPE_...) as a word. The numbers themselves: half of the names are newer than the oldest Android the app runs on. */
    private fun nameOf(type: Int): String = when (type) {
        1 -> "earpiece"
        2, 24 -> "speaker" // 24: the speaker at a safe level
        3, 4, 5 -> "headset" // with and without a microphone, line out
        6, 19 -> "line"
        7, 8, 23, 26, 27, 30 -> "bluetooth" // calls, media, hearing aid, LE audio
        9, 10, 29 -> "hdmi"
        11, 12, 22 -> "usb"
        13, 31 -> "dock"
        20 -> "network"
        21 -> "car" // the car's own system
        25 -> "remote" // another app takes the sound: Android Auto, casting, screen recording
        else -> "other ($type)"
    }

    override fun volumePercent(): Int? {
        val m = am ?: return null
        val max = m.getStreamMaxVolume(AudioManager.STREAM_MUSIC).takeIf { it > 0 } ?: return null
        return m.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max
    }
}
