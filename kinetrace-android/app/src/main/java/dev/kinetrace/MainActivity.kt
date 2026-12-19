package dev.kinetrace

import android.Manifest.permission.*
import android.app.*
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.*
import android.hardware.camera2.CameraCharacteristics as Key
import android.hardware.camera2.CameraManager
import android.media.MediaCodec
import android.net.Uri
import android.os.*
import android.util.Log
import android.util.Size
import android.view.*
import android.widget.*
import androidx.media3.common.util.UnstableApi
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.*

@UnstableApi
class MainActivity : Activity(), TextureView.SurfaceTextureListener {
    private val worker = HandlerThread("kt-analysis").apply { start() }
    private val handler = Handler(worker.looper)
    private val posted = AtomicBoolean()
    private val folder by lazy { File(getExternalFilesDir(null), "KineTrace").apply { mkdirs() } }
    private lateinit var texture: TextureView
    private lateinit var overlay: Overlay
    private lateinit var stage: FrameLayout
    private lateinit var status: TextView
    private lateinit var videoMode: Switch
    private lateinit var modeHint: TextView
    private lateinit var clearTarget: Button
    private lateinit var record: Button
    private lateinit var render: Button
    private lateinit var compare: Button
    private lateinit var library: Button
    private lateinit var demo: Button
    private var comparing = false
    private var benchmarking = false
    private var canRecord = false
    private lateinit var square: CheckBox
    private var active = false
    private var ready = false
    private var recording = false
    private var selected = false
    private var busy = false
    private var lastHint = -1
    private var lastSecond = -1L
    private var clip: Clip? = null
    private var export: Export? = null
    private var opened: SurfaceTexture? = null

    // These fields are confined to the camera handler.
    private var handle = 0L
    private var recorder: Recorder? = null
    private var current: Clip? = null
    private var pending: FloatArray? = null
    private var rotation = 0
    private var size = Size(0,0)
    private var thermal = 0
    private var lastThermal = 0L
    private val result = FloatArray(12)
    private val displayFrame = FloatArray(12)
    private var started = 0L
    private var lastImage = 0L
    private var test: DeviceRun? = null
    private var autoSelect = 0L
    private val timedStop = Runnable {
        val run = test
        if (run?.preview == true && handle != 0L) {
            val ok = Native.measurements(handle,File(filesDir,"tracking.csv").path)
            run.report(if (ok) "measurements saved" else "no tracking data")
            test = null
            runOnUiThread { finish() }
        } else if (recorder!=null) finishClip(false)
    }

    private fun dp(n: Int) = (resources.displayMetrics.density*n).roundToInt()
    private fun allowed(name: String) = checkSelfPermission(name)==PERMISSION_GRANTED

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = LinearLayout(this).apply {
            setBackgroundColor(0xff0c151d.toInt())
            setOnApplyWindowInsetsListener { v, ins ->
                v.setPadding(ins.systemWindowInsetLeft, ins.systemWindowInsetTop,
                    ins.systemWindowInsetRight, ins.systemWindowInsetBottom)
                ins
            }
        }
        stage = FrameLayout(this)
        texture = TextureView(this).apply { surfaceTextureListener = this@MainActivity }
        overlay = Overlay(this) { box -> handler.post { pending = box } }
        stage.addView(texture)
        stage.addView(overlay)
        root.addView(stage, LinearLayout.LayoutParams(0,-1,1f))
        val menu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12),dp(10),dp(12),dp(10))
        }
        root.addView(ScrollView(this).apply { addView(menu) }, LinearLayout.LayoutParams(dp(190),-1))
        val title = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        menu.addView(title)
        title.addView(TextView(this).apply {
            setText(R.string.app_name)
            textSize = 18f
            setTextColor(0xff44f5bf.toInt())
            setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0,-2,1f))
        demo = Button(this).apply {
            isAllCaps = false
            setText(R.string.demo)
            textSize = 13f
            setPadding(0,0,0,0)
            setOnClickListener { compare(null) }
        }
        title.addView(demo,LinearLayout.LayoutParams(dp(58),dp(40)))
        status = TextView(this).apply {
            setText(R.string.starting_camera)
            minLines = 2
            textSize = 13f
            setPadding(0,dp(6),0,dp(6))
        }
        menu.addView(status)
        videoMode = Switch(this).apply {
            setText(R.string.video_mode)
            textSize = 15f
            isChecked = false
            isSaveEnabled = false
            setPadding(0,0,dp(4),0)
            setOnCheckedChangeListener { _, video ->
                this@MainActivity.overlay.showCrop = video
                if (video && clip==null) {
                    clip = clips().let { all -> all.firstOrNull { it.rendered(false).isFile } ?: all.firstOrNull() }
                }
                handler.post {
                    if (handle!=0L) Native.preview(handle,!video,false)
                }
                updateButtons()
                if (video && BuildConfig.SOUND && !allowed(RECORD_AUDIO))
                    requestPermissions(arrayOf(RECORD_AUDIO),2)
            }
        }
        menu.addView(videoMode,LinearLayout.LayoutParams(-1,dp(42)))
        modeHint = TextView(this).apply {
            setText(R.string.tracking_only)
            textSize = 13f
            setTextColor(0xff54f0be.toInt())
            setPadding(0,dp(10),0,dp(6))
        }
        menu.addView(modeHint)
        fun button(label: Int, action: () -> Unit) = Button(this).apply {
            setText(label)
            isAllCaps = false
            setOnClickListener { action() }
            menu.addView(this, LinearLayout.LayoutParams(-1, dp(44)))
        }
        clearTarget = button(R.string.stop_tracking) {
            handler.post {
                pending = null
                if (handle!=0L) Native.clearTarget(handle)
            }
        }
        record = button(R.string.record) {
            if (!videoMode.isChecked || !active) return@button
            busy = true
            updateButtons()
            if (recording) handler.post { finishClip(true) } else handler.post { beginClip() }
        }
        square = CheckBox(this).apply {
            setText(R.string.square)
            setOnCheckedChangeListener { _, checked ->
                handler.post { if (handle!=0L) Native.format(handle,checked) }
                updateButtons()
            }
        }
        menu.addView(square,LinearLayout.LayoutParams(-1,dp(40)))
        render = button(R.string.export_video) { clip?.let { render(it) } }
        compare = button(R.string.compare) { clip?.let { compare(it) } }
        library = button(R.string.recordings) {
            val clips = clips()
            AlertDialog.Builder(this).setTitle(R.string.recordings).setItems(clips.map {
                android.text.format.DateFormat.format("yyyy-MM-dd  HH:mm:ss", it.dir.lastModified())
            }.toTypedArray()) { _, i ->
                clip = clips[i]
                updateButtons()
            }.show()
        }
        setContentView(root)
        updateButtons()
        if (!allowed(CAMERA)) requestPermissions(arrayOf(CAMERA),1)
    }

    private fun clips() = folder.listFiles().orEmpty().filter { it.isDirectory }
        .map { Clip(it) }.filter { it.track.isFile && it.original.isFile }.sortedByDescending { it.dir.name }

    private fun updateButtons() {
        val video = videoMode.isChecked
        modeHint.visibility = if (video) View.GONE else View.VISIBLE
        for (control in listOf(record, square, render, compare, library))
            control.visibility = if (video) View.VISIBLE else View.GONE
        record.setText(if (recording) R.string.stop_recording else R.string.record)
        record.isEnabled = video && !busy && (recording || (ready && selected && canRecord))
        val free = !recording && !busy
        clearTarget.visibility = if (!video && ready && lastHint>0 && !benchmarking) View.VISIBLE else View.GONE
        clearTarget.highlight(false)
        videoMode.isEnabled = free && !benchmarking && (video || canRecord)
        demo.isEnabled = free && !benchmarking
        demo.highlight(false)
        record.highlight(true,recording)
        square.isEnabled = video && free
        render.isEnabled = video && free && clip!=null
        library.isEnabled = render.isEnabled
        compare.isEnabled = render.isEnabled && clip?.rendered(square.isChecked)?.isFile == true
        for (button in listOf(render,compare,library)) button.highlight(false)
    }

    private fun message(e: Throwable) {
        Log.e("KineTrace", "Operation failed", e)
        Toast.makeText(this, e.message ?: getString(R.string.error), Toast.LENGTH_LONG).show()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code,perms,results)
        if (allowed(CAMERA)) connect() else status.setText(R.string.camera_permission)
    }

    override fun onResume() {
        super.onResume()
        active = true
        connect()
    }

    override fun onPause() {
        active = false
        disconnect()
        super.onPause()
    }

    override fun onDestroy() {
        export?.cancel()
        worker.quitSafely()
        super.onDestroy()
    }

    override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = connect()
    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
    override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean {
        disconnect()
        handler.post { s.release() }
        return false
    }

    private fun disconnect() {
        opened = null
        benchmarking = false
        canRecord = false
        modeHint.setText(R.string.tracking_only)
        lastHint = -1
        ready = false
        selected = false
        overlay.sensorTime = 0L
        updateButtons()
        handler.post {
            handler.removeCallbacks(poll)
            handler.removeCallbacks(timedStop)
            autoSelect = 0
            if (recorder!=null) finishClip(false)
            if (handle!=0L) Native.close(handle)
            handle = 0
            pending = null
            test = null
            result.fill(0f)
        }
    }

    private fun connect() {
        val surface = texture.surfaceTexture ?: return
        if (!active || comparing || !allowed(CAMERA) || opened!=null) return
        opened = surface
        val displayDegrees = texture.display.rotation * 90
        val isSquare = square.isChecked
        val video = videoMode.isChecked
        handler.post {
            try {
                test = DeviceRun.consume(this)
                test?.prepare()
                val manager = getSystemService(CameraManager::class.java)
                val id = manager.cameraIdList.first {
                    manager.getCameraCharacteristics(it)[Key.LENS_FACING] == Key.LENS_FACING_BACK
                }
                val props = manager.getCameraCharacteristics(id)
                val config = props[Key.SCALER_STREAM_CONFIGURATION_MAP]!!
                rotation = (props[Key.SENSOR_ORIENTATION]!! - displayDegrees + 360) % 360
                val realtime = props[Key.SENSOR_INFO_TIMESTAMP_SOURCE] == Key.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                val fps = props[Key.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]!!.minBy {
                    abs(it.upper-30)*100 + abs(it.lower-30)
                }
                val previews = config.getOutputSizes(SurfaceTexture::class.java).toSet()
                val limitRecording = test?.preview == false
                val encodable = config.getOutputSizes(MediaCodec::class.java).orEmpty().toSet()
                // Prefer a format that also allows enabling video in-place.
                // A preview-only stream is still useful if none match.
                val videos = previews.filter {
                    it.width<=(if (limitRecording) 1280 else 1920) && it.height<=(if (limitRecording) 720 else 1080)
                }.sortedWith(compareByDescending<Size> { it in encodable }.thenByDescending { it.width*it.height })
                var analysisSize: Size? = null
                val ys = config.getOutputSizes(ImageFormat.YUV_420_888)
                // Equal aspect ratio, no digital stabilization or zoom. Same active sensor field.
                for (v in videos) {
                    val analyses = ys.filter { it.width*v.height==it.height*v.width && it.width<=1280 }
                        .sortedBy { abs(it.width-640) }
                    surface.setDefaultBufferSize(v.width,v.height)
                    val target = Surface(surface)
                    try {
                        for (a in analyses) {
                            handle = Native.open(id,target,v.width,v.height,a.width,a.height,
                                rotation,realtime,fps.lower,fps.upper)
                            if (handle!=0L) { analysisSize=a; break }
                        }
                    } finally { target.release() }
                    if (handle!=0L) { size=v; break }
                }
                check(handle!=0L) { getString(R.string.unsupported_streams) }
                val measure = !video && test?.preview == true
                check(Native.preview(handle,!video,measure))
                Native.format(handle,isSquare)
                val ratio = if (rotation%180==0) size.width.toFloat()/size.height else size.height.toFloat()/size.width
                // SurfaceTexture already applies the sensor-to-natural-display transform.
                val angle = -displayDegrees
                runOnUiThread {
                    if (opened!==surface) return@runOnUiThread
                    val w = min(stage.width,(stage.height*ratio).roundToInt())
                    val h = min(stage.height,(w/ratio).roundToInt())
                    for (view in listOf(texture,overlay)) view.layoutParams = FrameLayout.LayoutParams(w,h,Gravity.CENTER)
                    texture.setTransform(Matrix().apply {
                        if (angle%180!=0) setScale(h.toFloat()/w,w.toFloat()/h,w/2f,h/2f)
                        postRotate(angle.toFloat(),w/2f,h/2f)
                    })
                    overlay.realtime = realtime
                    canRecord = size in encodable
                    benchmarking = measure
                    if (measure) modeHint.setText(R.string.tracking_test)
                    ready = true
                    updateButtons()
                }
                lastImage = SystemClock.elapsedRealtime()
                if (test!=null) {
                    if (measure) {
                        autoSelect = lastImage+1000
                        handler.postDelayed(timedStop,1000L+test!!.seconds*1000L)
                    }
                    test?.report("camera=$size rotation=$rotation fps=$fps analysis=$analysisSize")
                }
                handler.post(poll)
            } catch (e: Exception) {
                test?.report("camera error ${e.javaClass.simpleName}")
                runOnUiThread { status.setText(R.string.camera_unavailable); message(e) }
            }
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            if (handle==0L) return
            Native.awaitImage(handle)
            val now = SystemClock.elapsedRealtime()
            if (now-lastThermal>1000) {
                thermal = getSystemService(PowerManager::class.java).currentThermalStatus
                lastThermal = now
            }
            if (test?.preview==true && autoSelect>0 && now>=autoSelect) {
                if (pending==null && result[8]!=1f)
                    pending=floatArrayOf(.35f,.30f,.30f,.40f)
                autoSelect=0
            }
            val inputTime = SystemClock.elapsedRealtimeNanos()
            val stamp = Native.poll(handle,pending,thermal,result)
            if (stamp>0) {
                if (test!=null && pending!=null) test?.report("selection state=${result[8].toInt()}")
                pending = null
                lastImage = now
                recorder?.let { writer ->
                    test?.observe((now-started).coerceAtLeast(0),writer,thermal,result)
                    if (thermal>=PowerManager.THERMAL_STATUS_CRITICAL || destLowSpace(now)) {
                        test?.report("early stop thermal=$thermal or low storage")
                        finishClip(false)
                    }
                }
                if (posted.compareAndSet(false,true)) {
                    result.copyInto(displayFrame)
                    val elapsed = (now-started)/1000
                    runOnUiThread {
                        if (active && ready) {
                            overlay.show(displayFrame,stamp,inputTime)
                            val state = displayFrame[8].toInt()
                            val ok = state==1 || state==2
                            val refresh = selected!=ok || state!=lastHint
                            selected=ok
                            val second = if (recording) elapsed else -1L
                            if (!busy && (state != lastHint || second != lastSecond)) {
                                lastHint = state
                                lastSecond = second
                                val hint = when (state) {
                                    1 -> R.string.tracking
                                    2 -> R.string.occluded
                                    3 -> R.string.lost
                                    4 -> R.string.draw_box
                                    else -> R.string.select_subject
                                }
                                status.text = if (recording) {
                                    getString(R.string.recording_status, elapsed, getString(hint))
                                } else getString(hint)
                            }
                            if (refresh && !busy) updateButtons()
                        }
                        posted.set(false)
                    }
                }
            } else if (now-lastImage>4000) {
                lastImage = now
                runOnUiThread { status.setText(R.string.no_camera_frames) }
            }
            handler.post(this)
        }
    }

    private var nextSpaceCheck = 0L
    private fun destLowSpace(now: Long): Boolean {
        if (now < nextSpaceCheck) return false
        nextSpaceCheck = now + 5000
        return folder.usableSpace < 1024L*1024*1024
    }

    private fun beginClip() {
        if (recorder!=null || test?.preview == true) return
        val dest = Clip(File(folder,System.currentTimeMillis().toString()))
        var writer: Recorder? = null
        try {
            check(handle!=0L && dest.dir.mkdirs())
            writer = Recorder(File(dest.dir,"capture.tmp.mp4"))
            val input = writer.prepare(size,BuildConfig.SOUND && allowed(RECORD_AUDIO))
            check(Native.configure(handle,input)) { getString(R.string.unsupported_recording) }
            writer.start(rotation)
            started = SystemClock.elapsedRealtime()
            recorder = writer
            current = dest
            test?.let {
                it.report("recording ${dest.dir.name} size=$size")
                handler.postDelayed(timedStop,it.seconds*1000L+200)
            }
            runOnUiThread { busy=false; recording=true; updateButtons() }
        } catch (e: Exception) {
            if (handle!=0L) Native.configure(handle,null)
            writer?.release()
            test?.report("start error ${e.javaClass.simpleName}")
            runOnUiThread { busy=false; updateButtons(); message(e) }
        }
    }

    private fun finishClip(auto: Boolean) {
        handler.removeCallbacks(timedStop)
        val writer = recorder ?: return
        val dest = current!!
        recorder = null
        try {
            Native.configure(handle,null)
            val (base,last) = writer.finish()
            check(File(dest.dir,"capture.tmp.mp4").renameTo(dest.original))
            test?.report("video frames=${writer.frameCount} gaps=${writer.gaps} duration_us=$last")
            check(Native.save(handle,dest.track.path,base,last)) { getString(R.string.track_missing) }
            val run = test
            if (run!=null) dest.stats.copyTo(File(filesDir,"analysis.csv"),overwrite=true)
            test = null
            run?.report("track saved")
            runOnUiThread {
                recording = false
                busy = false
                clip = dest
                if (active && (run?.seconds ?: 0) in 1..60) render(dest,run)
                else if (active && auto && run==null) render(dest)
                else {
                    updateButtons()
                    if (run!=null) finish()
                }
            }
        } catch (e: Exception) {
            test?.report("finish error ${e.javaClass.simpleName}")
            runOnUiThread { recording=false; busy=false; updateButtons(); message(e) }
        }
    }

    private fun render(dest: Clip, run: DeviceRun? = null) {
        busy = true
        updateButtons()
        lastHint = -1
        status.setText(R.string.exporting)
        export = Export(this).also {
            it.start(dest,square.isChecked) { error ->
                busy = false
                export = null
                updateButtons()
                run?.report(if (error==null) "export saved" else "export error ${error.javaClass.simpleName}")
                if (error!=null) message(error) else if (active) compare(dest)
            }
        }
    }

    private fun compare(dest: Clip?) {
        comparing = true
        disconnect()
        fun sample(id: Int) = Uri.parse("android.resource://$packageName/$id")
        val original = dest?.let { Uri.fromFile(it.original) } ?: sample(R.raw.demo_original)
        val follow = dest?.let { Uri.fromFile(it.rendered(square.isChecked)) } ?: sample(R.raw.demo_follow)
        showComparison(original,follow) {
            comparing = false
            if (!isFinishing && !isDestroyed) connect()
        }
    }
}
