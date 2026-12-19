package dev.kinetrace

import android.content.Context
import android.graphics.Matrix
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.MatrixTransformation
import androidx.media3.transformer.*
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

internal class Clip(val dir: File) {
    val original = File(dir, "original.mp4")
    val track = File(dir, "track.jsonl")
    val stats = File(dir, "track.jsonl.csv")
    fun rendered(square: Boolean) = File(dir, if (square) "square.mp4" else "follow.mp4")
}

@UnstableApi
private class Path(clip: Clip, square: Boolean) : MatrixTransformation {
    private val times: LongArray
    private val boxes: FloatArray
    private val size: Size
    private val matrix = Matrix()

    init {
        val src = clip.track.bufferedReader().use { JSONObject(it.readLine()).getJSONArray("source") }
        val w = src.getInt(0) / 3 * 2
        val h = src.getInt(1) / 3 * 2
        val side = minOf(w, h)
        size = if (square) Size(side, side) else Size(w, h)
        val input = MediaExtractor()
        try {
            input.setDataSource(clip.original.path)
            input.selectTrack((0 until input.trackCount).first {
                input.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/")
            })
            val pts = mutableListOf<Long>()
            while (input.sampleTime >= 0) {
                pts += input.sampleTime
                if (!input.advance()) break
            }
            times = pts.sorted().toLongArray()
        } finally {
            input.release()
        }
        boxes = FloatArray(times.size * 4)
        check(Native.path(clip.track.path, size.width, size.height, times, boxes)) { "Invalid tracking data" }
    }

    override fun configure(inputWidth: Int, inputHeight: Int) = size
    override fun getMatrix(presentationTimeUs: Long): Matrix {
        val found = times.binarySearch(presentationTimeUs)
        val index = if (found >= 0) found else (-found - 1).coerceIn(0, times.lastIndex)
        val i = index * 4
        val w = boxes[i+2]
        val h = boxes[i+3]
        matrix.setTranslate(1f - 2*boxes[i] - w, 2*boxes[i+1] + h - 1f)
        matrix.postScale(1f/w, 1f/h)
        return matrix
    }
}

@UnstableApi
internal class Export(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var transformer: Transformer? = null
    private var cancelled = false
    private var temp: File? = null

    fun start(clip: Clip, square: Boolean, done: (Throwable?) -> Unit) {
        val staging = File(clip.dir, "render-${System.nanoTime()}.tmp.mp4")
        temp = staging
        thread(name = "kt-path") {
            val path = runCatching { Path(clip, square) }
            main.post {
                if (cancelled) return@post
                runCatching {
                    val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(clip.original)))
                        .setEffects(Effects(emptyList(), listOf(path.getOrThrow()))).build()
                    transformer = Transformer.Builder(context).addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            if (exportResult.videoFrameCount > 0 && staging.renameTo(clip.rendered(square))) {
                                done(null)
                            } else {
                                staging.delete()
                                done(IllegalStateException("Could not save the exported video."))
                            }
                        }
                        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                            staging.delete()
                            done(exportException)
                        }
                    }).build()
                    transformer!!.start(item, staging.path)
                }.onFailure { staging.delete(); done(it) }
            }
        }
    }

    fun cancel() {
        cancelled = true
        transformer?.cancel()
        temp?.delete()
    }
}
