package dev.kinetrace

// Only one UI callback is in flight. While it waits for the main thread,
// replace its pose and mask together with the most recent camera result.
internal class PreviewFrames {
    class Frame {
        val pose = FloatArray(19)
        var stamp = 0L
        var inputTime = 0L
        var elapsed = 0L
        var mask: MaskShape? = null
        var selecting: Prompt? = null
        var uncertain = false
        var debug: DebugPreview? = null
    }

    private var pending = Frame()
    private var displayed = Frame()
    @Volatile private var queued = false

    // Debug stages share a single native pixel buffer. Leave it untouched
    // until the UI has copied its pixels and stats for the matching pose.
    fun canPublish(debug: DebugPreview?) = debug == null || !queued

    @Synchronized
    fun offer(pose: FloatArray, stamp: Long, inputTime: Long, elapsed: Long,
              mask: MaskShape?, selecting: Prompt?, uncertain: Boolean, debug: DebugPreview?): Boolean {
        pose.copyInto(pending.pose)
        pending.stamp = stamp
        pending.inputTime = inputTime
        pending.elapsed = elapsed
        pending.mask = mask
        pending.selecting = selecting
        pending.uncertain = uncertain
        pending.debug = debug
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
        queued = false
        return displayed
    }
}
