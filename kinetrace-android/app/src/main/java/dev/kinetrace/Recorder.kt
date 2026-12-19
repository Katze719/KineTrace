package dev.kinetrace

import android.annotation.SuppressLint
import android.media.*
import android.os.SystemClock
import android.os.Trace
import android.util.Size
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import kotlin.concurrent.thread
import kotlin.math.abs

/** One thread drains both codecs. Never runs on the camera or UI handler. */
internal class Recorder(private val staging: File) {
    private val video = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private var audio: MediaCodec? = null
    private var mic: AudioRecord? = null
    private var surface: Surface? = null
    private var worker: Thread? = null
    private var failure: Throwable? = null
    @Volatile private var finishing = false
    private var base = Long.MIN_VALUE
    private var last = 0L
    @Volatile var frameCount = 0L
        private set
    @Volatile var gaps = 0L
        private set
    private val rate = 48000
    private var audioBase = 0L
    private var samples = 0L

    @SuppressLint("MissingPermission")
    fun prepare(size: Size, sound: Boolean): Surface {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, size.width * size.height * 6)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        video.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val input = video.createInputSurface()
        surface = input
        video.start()
        if (sound) {
            val pcm = AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
            mic = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                .setAudioFormat(pcm).setBufferSizeInBytes(rate).build()
            audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                it.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 96000)
                }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                it.start()
            }
        }
        return input
    }

    fun start(rotation: Int) {
        worker = thread(name = "kt-encoder") {
            try {
                mic?.startRecording()
                audioBase = System.nanoTime() / 1000
                val muxer = MediaMuxer(staging.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                try {
                    muxer.setOrientationHint(rotation)
                    drain(muxer)
                    muxer.stop()
                } finally {
                    muxer.release()
                }
            } catch (e: Throwable) {
                failure = e
            }
        }
    }

    private fun feedAudio(codec: MediaCodec, stop: Boolean): Boolean {
        val i = codec.dequeueInputBuffer(0)
        if (i < 0) return false
        val buf = codec.getInputBuffer(i)!!
        buf.clear()
        val n = if (stop) 0 else mic!!.read(buf, minOf(2048, buf.capacity()), AudioRecord.READ_NON_BLOCKING)
        check(n >= 0) { "Microphone error $n" }
        codec.queueInputBuffer(i, 0, n, audioBase + samples * 1000000 / rate,
            if (stop) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
        samples += n / 2
        return stop
    }

    private fun drain(muxer: MediaMuxer) {
        val codecs = listOfNotNull(video, audio)
        val tracks = IntArray(codecs.size) { -1 }
        val done = BooleanArray(codecs.size)
        val info = MediaCodec.BufferInfo()
        var started = false
        var stoppingAt = 0L
        var micStopped = false
        var audioShift = 0L
        var frame = 0L
        while (!done.all { it }) {
            if (finishing && stoppingAt == 0L) {
                stoppingAt = SystemClock.elapsedRealtime()
                video.signalEndOfInputStream()
            }
            check(stoppingAt == 0L || SystemClock.elapsedRealtime() - stoppingAt < 5000) { "Encoder timed out" }
            if (!micStopped) audio?.let { micStopped = feedAudio(it, finishing) }
            for ((k, codec) in codecs.withIndex()) {
                // Leave samples in the bounded codec until all formats are known.
                if (done[k] || (!started && tracks[k] >= 0) || (k == 1 && base == Long.MIN_VALUE && started)) continue
                val index = codec.dequeueOutputBuffer(info, 2000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    tracks[k] = muxer.addTrack(codec.outputFormat)
                    if (tracks.all { it >= 0 }) {
                        muxer.start()
                        started = true
                    }
                } else if (index >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            if (k == 0 && base == Long.MIN_VALUE) {
                                base = info.presentationTimeUs
                                val bootOffset = SystemClock.elapsedRealtimeNanos() / 1000 - System.nanoTime() / 1000
                                if (abs(base - audioBase - bootOffset) < abs(base - audioBase)) audioShift = bootOffset
                            }
                            info.presentationTimeUs += (if (k == 1) audioShift else 0L) - base
                            if (info.presentationTimeUs >= 0) {
                                if (k == 0) {
                                    if (last > 0L && info.presentationTimeUs-last>50000) gaps++
                                    frameCount++
                                    last = info.presentationTimeUs
                                    Trace.setCounter("encoder frame", frame++)
                                }
                                muxer.writeSampleData(tracks[k], codec.getOutputBuffer(index)!!, info)
                            }
                        }
                        done[k] = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                }
            }
        }
        check(last > 0L) { "Recording too short" }
    }

    fun finish(): Pair<Long, Long> {
        finishing = true
        worker?.join()
        release()
        failure?.let { throw it }
        return base to last
    }

    fun release() {
        mic?.release()
        audio?.release()
        video.release()
        surface?.release()
    }
}
