package dev.kinetrace

import android.content.Context
import androidx.media3.common.util.UnstableApi
import java.nio.file.Files
import kotlin.math.abs

/** Test the Media3 y-up and preview y-down transforms against identical motion. */
@UnstableApi
internal fun checkStabilization(context: Context) {
    val clip = Clip(Files.createTempDirectory(context.cacheDir.toPath(),"stab").toFile())
    try {
        context.resources.openRawResource(R.raw.demo_original).use { input ->
            clip.original.outputStream().use { input.copyTo(it) }
        }
        clip.track.writeText("""
            {"version":1,"source":[960,540],"rotation_cw":0,"coordinates":"upright-normalized-xywh","analysis":[640,360],"clock":"video"}
            {"pts_us":0,"frame_id":0,"track_id":1,"box_xywh":[0.45,0.45,0.1,0.1],"velocity":[0,0],"state":"tracked","confidence":1,"motion":[0,0,0,0,0]}
            {"pts_us":100000,"frame_id":1,"track_id":1,"box_xywh":[0.45,0.45,0.1,0.1],"velocity":[0,0],"state":"tracked","confidence":1,"motion":[0,0,0,0,1.57079633]}
        """.trimIndent())
        for (square in listOf(false,true)) {
            val mode = Stabilization.SUBJECT_ROLL or Stabilization.FOLLOW
            val path = ExportPath(clip,square,mode)
            val h = 360
            val w = if (square) h else 640
            val boxes = FloatArray(10)
            check(Native.path(clip.track.path,w,h,longArrayOf(0,100000),boxes,mode))
            val frame = FloatArray(19)
            boxes.copyInto(frame,4,5,9)
            frame[17] = boxes[9]
            val overlay = Overlay(context) {}
            overlay.layout(0,0,960,540)
            overlay.frameView(frame,true,square)
            val screen = floatArrayOf(480f,330f)
            overlay.viewport.mapPoints(screen)
            val gl = floatArrayOf(0f,-120f/540f)
            path.getMatrix(100000).mapPoints(gl)
            check(gl[0]>0 && abs(gl[1])<.001f)
            check(abs(480f+gl[0]*(if (square) 270 else 480)-screen[0])<.1f)
            check(abs(screen[1]-270)<.1f)
        }

        // Remembered subject controls must not affect a start-frame lock.
        val lock = Stabilization(Stabilization.START_FRAME or Stabilization.FULL,true)
        check(!lock.needsSubject && lock.locksStart)
        clip.track.writeText("""
            {"version":1,"source":[960,540],"rotation_cw":0,"coordinates":"upright-normalized-xywh","analysis":[640,360],"clock":"video"}
            {"pts_us":0,"frame_id":0,"track_id":0,"box_xywh":[0,0,0,0],"velocity":[0,0],"state":"idle","confidence":0,"motion":[0.12,0,0.2,0,0]}
            {"pts_us":100000,"frame_id":1,"track_id":0,"box_xywh":[0,0,0,0],"velocity":[0,0],"state":"idle","confidence":0,"motion":[0.2,0,0.24,0,0]}
            {"pts_us":2000000,"frame_id":2,"track_id":0,"box_xywh":[0,0,0,0],"velocity":[0,0],"state":"idle","confidence":0,"motion":[0.2,0,0.24,0,0]}
        """.trimIndent())
        val boxes = FloatArray(15)
        check(Native.path(clip.track.path,640,360,longArrayOf(0,100000,2000000),boxes,lock.options))
        check(abs(boxes[0]+boxes[2]/2-.5f)<.001f && boxes[4]==0f)
        for (i in listOf(5,10)) {
            check(abs(boxes[i]+boxes[i+2]/2-.58f)<.001f)
            check(abs(boxes[i+4]-.04f)<.001f)
        }
    } finally { clip.dir.deleteRecursively() }
}
