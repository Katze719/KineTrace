package dev.kinetrace

import android.graphics.Bitmap
import android.view.Surface

internal object Native {
    init { System.loadLibrary("kinetrace") }

    external fun differenceBench(optimized: Boolean): Long
    external fun open(id: String, preview: Surface, w: Int, h: Int, aw: Int, ah: Int,
                      rotation: Int, realtime: Boolean, minFps: Int, maxFps: Int,
                      previewMin: Int, previewMax: Int): Long
    external fun configure(handle: Long, encoder: Surface?): Boolean
    external fun preview(handle: Long, enabled: Boolean, benchmark: Boolean): Boolean
    external fun measurements(handle: Long, path: String): Boolean
    external fun clearTarget(handle: Long)
    external fun close(handle: Long)
    external fun format(handle: Long, square: Boolean, options: Int)
    external fun awaitImage(handle: Long)
    external fun poll(handle: Long, tap: FloatArray?, thermal: Int, result: FloatArray,
                      rgba: java.nio.ByteBuffer?, stage: Int, luma: java.nio.ByteBuffer?,
                      stride: Int, stats: FloatArray?): Long
    external fun seedMask(scores: java.nio.FloatBuffer, queue: java.nio.IntBuffer, side: Int,
                          x: Int, y: Int, seed: java.nio.ByteBuffer, w: Int, h: Int): Boolean
    external fun renderMask(mask: java.nio.ByteBuffer, offset: Int, overlay: Bitmap, binary: Bitmap?): Int
    external fun refine(handle: Long, stamp: Long, id: Long, box: FloatArray, quality: Float, region: ByteArray): Boolean
    external fun save(handle: Long, path: String, origin: Long, duration: Long): Boolean
    external fun path(path: String, w: Int, h: Int, pts: LongArray, result: FloatArray, options: Int): Boolean
}
