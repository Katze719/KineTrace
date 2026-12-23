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

private fun videoTimes(file: File): LongArray {
    val input = MediaExtractor()
    try {
        input.setDataSource(file.path)
        input.selectTrack((0 until input.trackCount).first {
            input.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/")
        })
        val pts = mutableListOf<Long>()
        while (input.sampleTime >= 0) {
            pts += input.sampleTime
            if (!input.advance()) break
        }
        check(pts.isNotEmpty()) { "No video frames" }
        return pts.sorted().toLongArray()
    } finally {
        input.release()
    }
}

@UnstableApi
internal class ExportPath(
    clip: Clip, square: Boolean, options: Int,
    private val times: LongArray = videoTimes(clip.original)
) : MatrixTransformation {
    private val boxes: FloatArray
    private val size: Size
    private val source: Size
    private val matrix = Matrix()

    init {
        val src = clip.track.bufferedReader().use { JSONObject(it.readLine()).getJSONArray("source") }
        source = Size(src.getInt(0),src.getInt(1))
        val w = src.getInt(0) / 3 * 2
        val h = src.getInt(1) / 3 * 2
        val side = minOf(w, h)
        size = if (square) Size(side, side) else Size(w, h)
        boxes = FloatArray(times.size * 5)
        check(Native.path(clip.track.path, size.width, size.height, times, boxes, options)) { "Invalid tracking data" }
    }

    override fun configure(inputWidth: Int, inputHeight: Int) = size
    override fun getMatrix(presentationTimeUs: Long): Matrix {
        val found = times.binarySearch(presentationTimeUs)
        val index = if (found >= 0) found else (-found - 1).coerceIn(0, times.lastIndex)
        val i = index * 5
        val w = boxes[i+2]
        val h = boxes[i+3]
        matrix.setTranslate(1f - 2*boxes[i] - w, 2*boxes[i+1] + h - 1f)
        // Media3 uses y-up normalized device coordinates. Rotate in pixels
        // around the sampling center, then normalize to the output crop.
        matrix.postScale(source.width.toFloat(),source.height.toFloat())
        matrix.postRotate(Math.toDegrees(boxes[i+4].toDouble()).toFloat())
        matrix.postScale(1f/(w*source.width),1f/(h*source.height))
        return matrix
    }
}

@UnstableApi
internal class Export(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var transformer: Transformer? = null
    private var cancelled = false
    private var temp: File? = null
    private var effects: EffectRecording? = null

    fun start(clip: Clip, square: Boolean, options: Int, capture: EffectRecording? = null,
              finished: (Throwable?) -> Unit) {
        effects = capture
        fun done(error: Throwable?) {
            effects?.close()
            effects = null
            finished(error)
        }
        val staging = File(clip.dir, "render-${System.nanoTime()}.tmp.mp4")
        temp = staging
        thread(name = "kt-path") {
            val path = runCatching { ExportPath(clip, square, options) }
            main.post {
                if (cancelled) return@post
                runCatching {
                    val passes = listOfNotNull(capture?.let { EffectExport(it) },path.getOrThrow())
                    val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(clip.original)))
                        .setEffects(Effects(emptyList(),passes)).build()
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
        effects?.close()
        effects = null
        temp?.delete()
    }
}
