package dev.kinetrace

import android.graphics.Bitmap
import java.nio.ByteBuffer

// Native.poll and live_frame share this layout. Box 0..3, crop 4..7,
// state/confidence/quality/cost/id 8..12, mask transform 13..16, roll 17,
// RGBA availability 18, cumulative camera motion 19..22, velocity 23..24.
internal const val POSE_SIZE = 25

// Only one UI callback is in flight. While it waits for the main thread,
// replace its pose and mask together with the most recent camera result.
internal class PreviewFrames {
    class Frame {
        val pose = FloatArray(POSE_SIZE)
        var stamp = 0L
        var inputTime = 0L
        var elapsed = 0L
        var mask: MaskShape? = null
        var selecting: Prompt? = null
        var uncertain = false
        var debug: DebugPreview? = null
        var color: PreviewColor? = null
    }

    private var pending = Frame()
    private var displayed = Frame()
    @Volatile private var queued = false

    // Debug stages share a single native pixel buffer. Leave it untouched
    // until the UI has copied its pixels and stats for the matching pose.
    fun canPublish(debug: DebugPreview?, color: PreviewColor? = null) = (debug == null && color == null) || !queued

    @Synchronized
    fun offer(pose: FloatArray, stamp: Long, inputTime: Long, elapsed: Long,
              mask: MaskShape?, selecting: Prompt?, uncertain: Boolean, debug: DebugPreview?,
              color: PreviewColor? = null): Boolean {
        pose.copyInto(pending.pose)
        pending.stamp = stamp
        pending.inputTime = inputTime
        pending.elapsed = elapsed
        pending.mask = mask
        pending.selecting = selecting
        pending.uncertain = uncertain
        pending.debug = debug
        pending.color = color
        if (queued) return false
        queued = true
        return true
    }

    // Only the UI thread takes frames. It owns this one until the next take.
    @Synchronized
    fun take(): Frame {
        val previous = displayed
        displayed = pending
        pending = previous
        displayed.debug?.let { trace("debug publish") { it.publish() } }
        displayed.color?.let { trace("RGBA to bitmap") { it.publish() } }
        queued = false
        return displayed
    }
}

// A single direct buffer is shared with the camera until take() copies it.
// No readback from TextureView and no second YUV conversion for the model.
internal class PreviewColor(val width: Int, val height: Int) {
    val pixels = ByteBuffer.allocateDirect(width*height*4)
    val bitmap = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
    fun publish() {
        pixels.rewind()
        bitmap.copyPixelsFromBuffer(pixels)
    }
}
