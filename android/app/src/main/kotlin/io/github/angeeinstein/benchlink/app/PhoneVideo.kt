package io.github.angeeinstein.benchlink.app

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.view.Surface
import io.github.angeeinstein.benchlink.core.VideoMode
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Writes what the camera draws on [surface] as a video (MP4): the phone's encoder runs all the time, and
 * from [begin] on its frames go into the file, each with the camera's own time.
 */
class VideoWriter(mode: VideoMode, turn: Int, file: File) {
    private val codec: MediaCodec
    val surface: Surface
    private val muxer: MediaMuxer
    private val times = ArrayList<Long>()
    @Volatile private var limitUs = -1L
    @Volatile private var stop = false
    @Volatile var full = false
        private set
    @Volatile var frames = 0
        private set
    @Volatile var error: Exception? = null
        private set
    private var written = false
    private var closed = false
    private val thread: Thread

    init {
        val (c, s) = encoder(mode)
        codec = c
        surface = s
        muxer = try {
            MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply { setOrientationHint(turn) }
        } catch (e: Exception) {
            codec.release(); surface.release()
            throw IOException("the video could not be begun: ${e.message}", e)
        }
        thread = Thread({ try { drain() } catch (e: Exception) { error = e } }, "benchlink-encoder").apply { start() }
    }

    /** From the next key frame on, for [seconds]. */
    fun begin(seconds: Double) {
        limitUs = (seconds * 1e6).toLong()
        codec.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        var track = -1
        var first = -1L
        while (!stop) {
            val i = codec.dequeueOutputBuffer(info, 10_000)
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.outputFormat)
                muxer.start()
            } else if (i >= 0) {
                val frame = info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                if (frame && track >= 0 && limitUs >= 0 && !full) {
                    if (first < 0 && info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) first = info.presentationTimeUs
                    val t = info.presentationTimeUs - first
                    if (first >= 0 && t >= limitUs) full = true
                    else if (first >= 0 && (times.isEmpty() || t > times.last())) {
                        info.presentationTimeUs = t
                        muxer.writeSampleData(track, codec.getOutputBuffer(i)!!, info)
                        written = true
                        times += t
                        frames = times.size
                    }
                }
                codec.releaseOutputBuffer(i, false)
            }
        }
    }

    /** Completes the file; when each frame was, in seconds since the first. */
    fun finish(): DoubleArray {
        stop = true
        thread.join(5000)
        error?.let { throw IOException("the video could not be written: ${it.message}", it) }
        if (!written) throw IOException("the camera delivered no frames for the video")
        muxer.stop() // writes the index: without it the file cannot be played
        return DoubleArray(times.size) { times[it] / 1e6 }
    }

    fun close() {
        if (closed) return
        closed = true
        stop = true
        thread.join(5000)
        runCatching { codec.stop() }
        codec.release()
        surface.release()
        runCatching { muxer.release() }
    }

    companion object {
        /** The phone's best encoder for this size and rate, ready to run: one that promises the rate first, H.264 before H.265, hardware before software. */
        private fun encoder(mode: VideoMode): Pair<MediaCodec, Surface> {
            class Can(val name: String, val mime: String, val rank: Int, val bitrate: Int)
            val all = ArrayList<Can>()
            for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
                if (!info.isEncoder) continue
                for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)) {
                    if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
                    val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                    val v = caps.videoCapabilities ?: continue
                    if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats || !v.isSizeSupported(mode.w, mode.h)) continue
                    val soft = info.name.startsWith("OMX.google.") || info.name.startsWith("c2.android.")
                    val rank = (if (v.areSizeAndRateSupported(mode.w, mode.h, mode.fps.toDouble())) 0 else 4) + (if (soft) 2 else 0) + (if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) 0 else 1)
                    all += Can(info.name, mime, rank, v.bitrateRange.clamp(mode.bitrate))
                }
            }
            var last: Exception? = null
            for (c in all.sortedBy { it.rank }) {
                var codec: MediaCodec? = null
                try {
                    codec = MediaCodec.createByCodecName(c.name)
                    codec.configure(MediaFormat.createVideoFormat(c.mime, mode.w, mode.h).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, c.bitrate)
                        setInteger(MediaFormat.KEY_FRAME_RATE, mode.fps)
                        // key frames close together: single frames are found quickly
                        if (Build.VERSION.SDK_INT >= 25) setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, 0.25f) else setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                        if (Build.VERSION.SDK_INT >= 23 && mode.highSpeed) {
                            setInteger(MediaFormat.KEY_PRIORITY, 0)
                            setInteger(MediaFormat.KEY_OPERATING_RATE, mode.fps)
                        }
                    }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    val s = codec.createInputSurface()
                    try { codec.start() } catch (e: Exception) { s.release(); throw e }
                    return codec to s
                } catch (e: Exception) {
                    codec?.release()
                    last = e
                }
            }
            throw IOException("this phone cannot encode ${mode.w}x${mode.h} at ${mode.fps} fps" + (last?.let { ": ${it.message}" } ?: ""), last)
        }
    }
}

/** Reads single frames of such a video. */
object VideoReader {
    /** The frames numbered [n] (ascending) of those at [timesS], each through [picture] while it is there. */
    fun frames(file: File, timesS: DoubleArray, n: List<Int>, picture: (Image) -> ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val source = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            source.setDataSource(file.path)
            val track = (0 until source.trackCount).first { source.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            source.selectTrack(track)
            val format = source.getTrackFormat(track)
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            codec.configure(format, null, null, 0)
            codec.start()
            fun us(k: Int) = Math.round(timesS[k] * 1e6)
            // half a frame early: the file rounds the times a little
            val slack = (1 until timesS.size).minOfOrNull { us(it) - us(it - 1) }?.div(2) ?: 1000L
            source.seekTo(us(n[0]), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val info = MediaCodec.BufferInfo()
            var ended = false
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_S)
            while (out.size < n.size) {
                if (System.nanoTime() > until) throw IOException("this phone reads the video too slowly: ask for fewer pictures")
                if (!ended) {
                    val i = codec.dequeueInputBuffer(2000)
                    if (i >= 0) {
                        val size = source.readSampleData(codec.getInputBuffer(i)!!, 0)
                        ended = size < 0
                        if (ended) codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        else { codec.queueInputBuffer(i, 0, size, source.sampleTime, 0); source.advance() }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 2000)
                if (o < 0) continue
                val t = info.presentationTimeUs
                val last = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                var got = false
                if (info.size > 0 && t >= us(n[out.size]) - slack) {
                    val img = codec.getOutputImage(o) ?: throw IOException("this phone does not give an app the frames of a video")
                    out += try { picture(img) } finally { img.close() }
                    got = true
                }
                codec.releaseOutputBuffer(o, false)
                if (out.size == n.size) break
                if (got && us(n[out.size]) - t > JUMP_US) {
                    // far to the next one: on from the key frame before it
                    codec.flush()
                    source.seekTo(us(n[out.size]), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    ended = false
                } else if (last) throw IOException("the video ends before frame ${n[out.size] + 1}")
            }
            return out
        } finally {
            codec?.let { c -> runCatching { c.stop() }; c.release() }
            source.release()
        }
    }

    private const val LIMIT_S = 60L
    private const val JUMP_US = 600_000L
}
