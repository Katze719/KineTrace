package dev.kinetrace

import android.Manifest.permission.*
import android.app.*
import android.content.Intent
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
import kotlin.math.*

@UnstableApi
class MainActivity : Activity(), TextureView.SurfaceTextureListener {
    private val worker = HandlerThread("kt-analysis").apply { start() }
    private val handler = Handler(worker.looper)
    private val frames = PreviewFrames()
    @Volatile private var gl: CameraGl? = null // Only the camera handler uses the context.
    private var direct = false
    @Volatile private var viewSettings = ViewSettings()
    private val folder by lazy { recordingsFolder() }
    private lateinit var texture: TextureView
    private lateinit var overlay: Overlay
    private lateinit var stage: FrameLayout
    private lateinit var status: TextView
    private lateinit var videoMode: Switch
    private lateinit var modeHint: TextView
    private lateinit var tapModes: RadioGroup
    private var detail = false
    private lateinit var clearTarget: Button
    private lateinit var record: Button
    private lateinit var library: Button
    private lateinit var demo: Button
    private lateinit var debugButton: Button
    private lateinit var effectsButton: Button
    private lateinit var visionButton: Button
    private lateinit var photoButton: Button
    private var effect = EffectSettings()
    private var framing = Stabilization(Stabilization.FULL,false)
    private var savingPhoto = false
    @Volatile private var previewColor: PreviewColor? = null
    private var effectRecording: EffectRecording? = null
    private var previewStage = PreviewStage.CAMERA
    private var debugSize = Size(0,0)
    @Volatile private var debugPreview: DebugPreview? = null
    private var player: Dialog? = null
    private var benchmarking = false
    private var canRecord = false
    private lateinit var square: CheckBox
    private lateinit var stabilization: Button
    private lateinit var settings: Stabilization
    private val orientation = Matrix()
    private val previewMatrix = Matrix()
    private var transformed = false
    private var active = false
    private var ready = false
    private var recording = false
    private var selected = false
    private var busy = false
    private var lastHint = -1
    private var lastSecond = -1L
    private var export: Export? = null
    private var opened: SurfaceTexture? = null

    // These fields are confined to the camera handler.
    private var handle = 0L
    private var recorder: Recorder? = null
    private var current: Clip? = null
    private var pending: Prompt? = null
    private var masks: MaskWorker? = null
    private var rotation = 0
    private var size = Size(0,0)
    private var thermal = 0
    private var lastThermal = 0L
    private val result = FloatArray(POSE_SIZE)
    private var started = 0L
    private var lastImage = 0L
    private var test: DeviceRun? = null
    private var autoSelect = 0L
    private val timedStop = Runnable {
        val run = test
        if (run?.preview == true && handle != 0L) {
            masks?.report()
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
        settings = Stabilization.load(this)
        framing = settings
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
        detail = getPreferences(MODE_PRIVATE).getBoolean("tapDetail",false)
        overlay = Overlay(this) { box ->
            // Keep the tap preference with the frame even if the user
            // switches modes while the mask worker is busy.
            val prompt = if (detail && !box.drag) box.copy(detail = true) else box
            handler.post { pending = prompt }
        }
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
            contentDescription = getString(R.string.tutorial)
            setOnClickListener { startActivity(Intent(this@MainActivity,TutorialActivity::class.java)) }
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
                lastHint = -1
                configureFraming()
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
        tapModes = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            isSaveEnabled = false
        }
        fun tapChoice(label: Int, description: Int) = RadioButton(this).apply {
            id = View.generateViewId()
            isSaveEnabled = false
            buttonDrawable = null
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(5).toFloat()
            }
            setPadding(0,0,0,0)
            gravity = Gravity.CENTER
            setText(label)
            contentDescription = getString(description)
            setOnCheckedChangeListener { _, checked -> highlight(checked) }
            highlight(false)
            tapModes.addView(this,RadioGroup.LayoutParams(0,-1,1f).apply {
                setMargins(dp(2),dp(3),dp(2),dp(3))
            })
        }
        val whole = tapChoice(R.string.tap_object,R.string.tap_object_hint)
        val part = tapChoice(R.string.tap_detail,R.string.tap_detail_hint)
        tapModes.check(if (detail) part.id else whole.id)
        tapModes.setOnCheckedChangeListener { _, id ->
            detail = id == part.id
            getPreferences(MODE_PRIVATE).edit().putBoolean("tapDetail",detail).apply()
            lastHint = -1
            if (selected) Toast.makeText(this,R.string.tap_again,Toast.LENGTH_SHORT).show()
        }
        menu.addView(tapModes,LinearLayout.LayoutParams(-1,dp(44)))
        fun button(label: Int, action: () -> Unit) = Button(this).apply {
            setText(label)
            isAllCaps = false
            setOnClickListener { action() }
            menu.addView(this, LinearLayout.LayoutParams(-1, dp(44)))
        }
        clearTarget = button(R.string.stop_tracking) {
            handler.post {
                pending = null
                masks?.clear()
                if (handle!=0L) Native.clearTarget(handle)
            }
        }
        record = button(R.string.record) {
            if (!videoMode.isChecked || !active) return@button
            busy = true
            updateButtons()
            if (recording) handler.post { finishClip(true) } else {
                val chosen = effect
                val analysis = debugSize
                handler.post { beginClip(chosen,analysis) }
            }
        }
        stabilization = button(R.string.stabilization) {
            showStabilization(settings) {
                settings = it
                lastHint = -1
                configureFraming()
                updateButtons()
            }
        }
        effectsButton = button(R.string.effects) {
            showEffects(effect) {
                effect = it
                if (previewStage != PreviewStage.VISION) previewStage = PreviewStage.CAMERA
                lastHint = -1
                configureFraming()
                configureDebug()
            }
        }
        photoButton = button(R.string.effect_photo) {
            val gpu = overlay.gpu
            val bitmap = if (gpu) null else overlay.actionPhoto() ?: return@button
            savingPhoto = true
            photoButton.isEnabled = false
            handler.post {
                val photo = runCatching { checkNotNull(bitmap ?: gl?.photo()) }
                kotlin.concurrent.thread(name = "kt-photo") {
                    val error = runCatching { saveActionPhoto(photo.getOrThrow()) }.exceptionOrNull()
                    runOnUiThread {
                        if (!isDestroyed) {
                            savingPhoto = false
                            if (error == null) Toast.makeText(this,R.string.photo_saved,Toast.LENGTH_SHORT).show()
                            else message(error)
                            updateButtons()
                        }
                    }
                }
            }
        }
        visionButton = button(R.string.live_vision) {
            previewStage = if (previewStage == PreviewStage.VISION) PreviewStage.CAMERA else PreviewStage.VISION
            configureDebug()
        }
        square = CheckBox(this).apply {
            setText(R.string.square)
            setOnCheckedChangeListener { _, _ ->
                configureFraming()
                updateButtons()
            }
        }
        menu.addView(square,LinearLayout.LayoutParams(-1,dp(40)))
        debugButton = button(R.string.debug_view) {
            pickDebugView(previewStage) { stage ->
                if (ready) {
                    previewStage = stage
                    configureDebug()
                }
            }
        }
        library = button(R.string.recordings) {
            startActivity(Intent(this,RecordingsActivity::class.java))
        }
        setContentView(root)
        updateButtons()
        if (!allowed(CAMERA)) requestPermissions(arrayOf(CAMERA),1)
    }

    private fun refreshView() {
        val vision = debugPreview?.vision
        val visible = debugPreview == null || vision != null
        val video = videoMode.isChecked
        viewSettings = ViewSettings(
            if (visible && !benchmarking) effect else EffectSettings(),
            visible && (effect.lock || video && (framing.live || vision != null)),
            framing.needsSubject,video && square.isChecked,
            vision?.scale(overlay.layoutParams.height.coerceAtLeast(1)) ?: 0f,
            debugPreview?.stage == PreviewStage.MASK)
    }

    private fun configureDebug() {
        val mode = if (benchmarking) PreviewStage.CAMERA else previewStage
        debugPreview = if (mode == PreviewStage.CAMERA) null
            else DebugPreview(this,mode,debugSize.width,debugSize.height,overlay.gpu && (mode == PreviewStage.VISION || mode == PreviewStage.MASK))
        val vision = mode == PreviewStage.VISION
        val showEffect = !benchmarking && effect.active && (vision || mode == PreviewStage.CAMERA)
        overlay.gpuEffect = if (showEffect && overlay.gpu) effect else null
        overlay.effects = if (showEffect && (!overlay.gpu || effect.mode == EffectMode.TRAILS))
            SubjectEffects(effect,debugSize.width,debugSize.height) else null
        previewColor = if (!overlay.gpu && (vision || showEffect && effect.needsColor))
            PreviewColor(debugSize.width,debugSize.height) else null
        val binary = vision || mode == PreviewStage.MASK || effect.needsMask
        refreshView()
        handler.post { masks?.keepBinary = binary; gl?.renderer?.clear() }
        updateButtons()
    }

    private fun configureFraming() {
        framing = effect.framing(settings)
        refreshView()
        val options = framing.options
        val isSquare = videoMode.isChecked && square.isChecked
        val locked = videoMode.isChecked && framing.locksStart
        val simplePreview = !videoMode.isChecked && !effect.active
        overlay.isEnabled = !locked
        overlay.effects?.clear()
        if (locked) selected = false
        handler.post {
            if (locked) {
                pending = null
                masks?.clear()
                if (handle!=0L) Native.clearTarget(handle)
            }
            if (handle!=0L) {
                Native.preview(handle,simplePreview,false)
                Native.format(handle,isSquare,options)
            }
        }
    }

    private fun updateButtons() {
        val video = videoMode.isChecked
        tapModes.visibility = if (benchmarking || (video && framing.locksStart)) View.GONE else View.VISIBLE
        modeHint.visibility = if (video || effect.mode == EffectMode.ECHO) View.GONE else View.VISIBLE
        for (control in listOf(record, stabilization, square))
            control.visibility = if (video) View.VISIBLE else View.GONE
        record.setText(if (recording) R.string.stop_recording else R.string.record)
        record.isEnabled = video && !busy && (recording || (ready && (selected || !framing.needsSubject) && canRecord))
        val free = !recording && !busy
        clearTarget.visibility = if (!video && ready && lastHint>0 && !benchmarking) View.VISIBLE else View.GONE
        clearTarget.highlight(false)
        videoMode.isEnabled = free && !benchmarking && (video || canRecord)
        demo.isEnabled = free && !benchmarking
        demo.highlight(false)
        record.highlight(true,recording)
        effectsButton.isEnabled = ready && free && !benchmarking
        effectsButton.setText(when {
            effect.lock -> R.string.short_lock
            effect.active -> effect.mode.label
            else -> R.string.effects
        })
        effectsButton.highlight(effect.active)
        photoButton.visibility = if (effect.mode == EffectMode.ECHO && !video) View.VISIBLE else View.GONE
        photoButton.isEnabled = ready && !savingPhoto && overlay.canSavePhoto
        photoButton.highlight(false)
        visionButton.isEnabled = ready && !busy && !benchmarking
        visionButton.highlight(previewStage == PreviewStage.VISION)
        stabilization.isEnabled = video && free && !effect.lock
        stabilization.highlight(false)
        square.isEnabled = video && free
        library.isEnabled = free && !benchmarking
        library.highlight(false)
        debugButton.isEnabled = ready && !busy && !benchmarking
        debugButton.highlight(debugPreview != null && previewStage != PreviewStage.VISION)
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
        player?.dismiss()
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
        debugPreview = null
        previewColor = null
        overlay.clearDebug()
        overlay.effects = null
        updateButtons()
        handler.post {
            handler.removeCallbacks(waitForImage)
            handler.removeCallbacks(poll)
            handler.removeCallbacks(timedStop)
            autoSelect = 0
            if (recorder!=null) finishClip(false)
            masks?.close()
            masks = null
            if (handle!=0L) Native.close(handle)
            handle = 0
            gl?.close()
            gl = null
            pending = null
            test = null
            result.fill(0f)
        }
    }

    private fun connect() {
        val surface = texture.surfaceTexture ?: return
        if (!active || player!=null || !allowed(CAMERA) || opened!=null) return
        opened = surface
        val displayDegrees = texture.display.rotation * 90
        val video = videoMode.isChecked
        val isSquare = video && square.isChecked
        val simplePreview = !video && !effect.active
        val options = framing.options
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
                val ranges = props[Key.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]!!
                val fps = ranges.minBy {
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
                var requested = fps
                var analysisSize: Size? = null
                val ys = config.getOutputSizes(ImageFormat.YUV_420_888)
                // Equal aspect ratio, no digital stabilization or zoom. Same active sensor field.
                for (v in videos) {
                    val analyses = ys.filter { it.width*v.height==it.height*v.width && it.width<=1280 }
                        .sortedWith(compareBy<Size> { it.width < 480 }.thenBy { abs(it.width-640) })
                    for (a in analyses) {
                        val divisor = if (a.width >= 960) 2 else 1
                        val aw = (if (rotation%180==0) a.width else a.height)/divisor
                        val ah = (if (rotation%180==0) a.height else a.width)/divisor
                        val outW = if (rotation%180==0) v.width else v.height
                        val outH = if (rotation%180==0) v.height else v.width
                        surface.setDefaultBufferSize(outW,outH)
                        gl = if (direct) null else CameraGl.create(surface,displayDegrees,aw,ah)
                        val input = gl?.input ?: surface
                        input.setDefaultBufferSize(v.width,v.height)
                        val target = Surface(input)
                        try {
                            requested = previewRate(ranges,fps,
                                config.getOutputMinFrameDuration(SurfaceTexture::class.java,v),
                                config.getOutputMinFrameDuration(ImageFormat.YUV_420_888,a))
                            handle = Native.open(id,target,v.width,v.height,a.width,a.height,
                                rotation,realtime,fps.lower,fps.upper,requested.lower,requested.upper)
                            if (handle!=0L) { analysisSize=a; break }
                        } finally { target.release() }
                        gl?.close()
                        gl = null
                    }
                    if (handle!=0L) { size=v; break }
                }
                check(handle!=0L) { getString(R.string.unsupported_streams) }
                val measure = !video && test?.preview == true
                check(Native.preview(handle,simplePreview || measure,measure))
                Native.format(handle,isSquare,options)
                val analysis = checkNotNull(analysisSize)
                val divisor = if (analysis.width >= 960) 2 else 1
                val aw = (if (rotation%180==0) analysis.width else analysis.height)/divisor
                val ah = (if (rotation%180==0) analysis.height else analysis.width)/divisor
                masks = MaskWorker(applicationContext, handler, aw, ah, test,gl != null) { time, id, mask ->
                    handle != 0L && Native.refine(handle,time,id,mask.box,mask.quality,mask.foreground)
                }
                val ratio = if (rotation%180==0) size.width.toFloat()/size.height else size.height.toFloat()/size.width
                // SurfaceTexture already applies the sensor-to-natural-display transform.
                val gpu = gl != null
                val angle = if (gpu) 0 else -displayDegrees
                runOnUiThread {
                    if (opened!==surface) return@runOnUiThread
                    val w = min(stage.width,(stage.height*ratio).roundToInt())
                    val h = min(stage.height,(w/ratio).roundToInt())
                    for (view in listOf(texture,overlay)) view.layoutParams = FrameLayout.LayoutParams(w,h,Gravity.CENTER)
                    orientation.reset()
                    orientation.apply {
                        if (angle%180!=0) setScale(h.toFloat()/w,w.toFloat()/h,w/2f,h/2f)
                        postRotate(angle.toFloat(),w/2f,h/2f)
                    }
                    transformed = false
                    texture.clipBounds = null
                    texture.setTransform(orientation)
                    overlay.gpu = gpu
                    overlay.realtime = realtime
                    canRecord = size in encodable
                    benchmarking = measure
                    if (measure) modeHint.setText(R.string.tracking_test)
                    ready = true
                    debugSize = Size(aw,ah)
                    configureDebug()
                }
                lastImage = SystemClock.elapsedRealtime()
                if (test!=null) {
                    if (measure) {
                        autoSelect = lastImage+1000
                        handler.postDelayed(timedStop,1000L+test!!.seconds*1000L)
                    }
                    test?.report("camera=$size rotation=$rotation previewFps=$requested recordingFps=$fps analysis=$analysisSize")
                }
                handler.post(waitForImage)
            } catch (e: Exception) {
                test?.report("camera error ${e.javaClass.simpleName}")
                runOnUiThread { status.setText(R.string.camera_unavailable); message(e) }
            }
        }
    }

    // Give taps and mask corrections queued during the wait a chance to run
    // before acquiring this frame. Both steps stay on the camera handler.
    private val waitForImage: Runnable = Runnable {
        if (handle!=0L) {
            trace("wait for image") { Native.awaitImage(handle) }
            handler.post(poll)
        }
    }

    private val poll: Runnable = object : Runnable {
        override fun run() {
            if (handle==0L) return
            val now = SystemClock.elapsedRealtime()
            if (now-lastThermal>1000) {
                thermal = getSystemService(PowerManager::class.java).currentThermalStatus
                lastThermal = now
            }
            if (test?.preview==true && autoSelect>0 && now>=autoSelect) {
                if (pending==null && result[8]!=1f)
                    pending=Prompt(floatArrayOf(.35f,.30f,.30f,.40f),.5f,.5f,false)
                autoSelect=0
            }
            val inputTime = SystemClock.elapsedRealtimeNanos()
            val pixels = masks?.acquire(now,pending,thermal)
            val stage = debugPreview
            val color = previewColor
            val publish = frames.canPublish(stage,color)
            val rgb = if (publish) color?.pixels else null
            val debug = if (publish) stage else null
            val stamp = trace("camera poll") {
                val reuse = pixels != null && pending == null && stage == null &&
                    rgb == null && masks?.canReuse(now) == true
                Native.poll(handle,pending?.box,thermal,result,pixels ?: rgb,reuse,
                    debug?.stage?.nativeCode ?: 0,debug?.pixels,debug?.stride ?: 0,debug?.stats)
            }
            if (stamp > 0 && result[18] != 0f && rgb != null && pixels != null) {
                rgb.clear()
                rgb.put(pixels.duplicate().apply { clear() })
            }
            masks?.submit(pixels,stamp,pending,result,thermal,now)
            if (stamp>0) {
                if (test!=null && pending!=null) test?.report("selection state=${result[8].toInt()}")
                pending = null
                lastImage = now
                recorder?.let { writer ->
                    effectRecording?.let { trace("effect record") { it.append(stamp,result,masks?.shape?.binary) } }
                    test?.observe((now-started).coerceAtLeast(0),writer,thermal,result)
                    if (thermal>=PowerManager.THERMAL_STATUS_CRITICAL || destLowSpace(now)) {
                        test?.report("early stop thermal=$thermal or low storage")
                        finishClip(false)
                    }
                }
                // Let the UI prepare cues while the GPU submits this same pose.
                val queued = publish && frames.offer(result,stamp,inputTime,(now-started)/1000,
                    masks?.shape,masks?.selecting,masks?.uncertain == true,debug,color)
                masks?.pace?.preview(queued)
                if (queued) overlay.postOnAnimation(renderPreview)
                gl?.let { camera ->
                    try {
                        trace("GL preview") {
                            camera.draw(stamp,result,masks?.shape,masks?.uncertain == true,viewSettings,
                                debug?.takeIf { it.vision != null },overlay.divider)
                        }
                    } catch (e: Exception) {
                        Log.w("KineTrace","Preview surface lost",e)
                        runOnUiThread {
                            if (active && opened != null && gl === camera) {
                                direct = true
                                disconnect()
                                connect()
                            }
                        }
                        return
                    }
                }
            } else if (now-lastImage>4000) {
                lastImage = now
                runOnUiThread { status.setText(R.string.no_camera_frames) }
            }
            handler.post(waitForImage)
        }
    }

    private val renderPreview = Runnable {
        val frame = frames.take()
        val debug = frame.debug
        if (!active || !ready || debug !== debugPreview || frame.color !== previewColor) return@Runnable
        val displayFrame = frame.pose
        val vision = debug?.stage == PreviewStage.VISION
        val stabilized = (debug == null || vision) && (effect.lock || videoMode.isChecked && (framing.live || vision)) &&
            (!framing.needsSubject || displayFrame[8]!=0f)
        overlay.frameView(displayFrame,stabilized,videoMode.isChecked && square.isChecked)
        if (!overlay.gpu && (stabilized || transformed)) {
            previewMatrix.setConcat(overlay.viewport,orientation)
            texture.clipBounds = if (vision) null else overlay.bounds
            texture.setTransform(previewMatrix)
            transformed = stabilized
        }
        val image = if (displayFrame[18] == 1f) frame.color?.bitmap else null
        overlay.show(displayFrame,frame.stamp,frame.inputTime,frame.mask,frame.selecting,frame.uncertain,debug,image)
        val state = when {
            frame.selecting != null -> 5
            displayFrame[8] == 1f && effect.needsMask && frame.mask?.binary == null -> 6
            else -> displayFrame[8].toInt()
        }
        val ok = state==1 || state==2 || state==6
        val refresh = selected!=ok || state!=lastHint ||
            (effect.mode == EffectMode.ECHO && !savingPhoto && photoButton.isEnabled != overlay.canSavePhoto)
        selected=ok
        val second = if (recording) frame.elapsed else -1L
        if (!busy && (state != lastHint || second != lastSecond)) {
            lastHint = state
            lastSecond = second
            val hint = when (state) {
                1 -> R.string.tracking
                2 -> R.string.occluded
                3 -> R.string.lost
                4 -> R.string.draw_box
                5 -> R.string.selecting
                6 -> R.string.effect_mask_wait
                else -> when {
                    !videoMode.isChecked || framing.needsSubject ->
                        if (detail) R.string.tap_detail_hint else R.string.tap_object_hint
                    !framing.locksStart -> R.string.ready_video
                    recording -> R.string.start_locked
                    else -> R.string.ready_lock
                }
            }
            status.text = if (recording) {
                getString(R.string.recording_status, frame.elapsed, getString(hint))
            } else getString(hint)
        }
        if (refresh && !busy) updateButtons()
    }

    private var nextSpaceCheck = 0L
    private fun destLowSpace(now: Long): Boolean {
        if (now < nextSpaceCheck) return false
        nextSpaceCheck = now + 5000
        return folder.usableSpace < 1024L*1024*1024
    }

    private fun beginClip(chosen: EffectSettings, analysis: Size) {
        if (recorder!=null || test?.preview == true) return
        val dest = Clip(File(folder,System.currentTimeMillis().toString()))
        var writer: Recorder? = null
        try {
            check(handle!=0L && dest.dir.mkdirs())
            if (chosen.needsMask || chosen.mode == EffectMode.TRAILS)
                effectRecording = EffectRecording(cacheDir,chosen,analysis.width,analysis.height)
            writer = Recorder(File(dest.dir,"capture.tmp.mp4"))
            val input = writer.prepare(size,BuildConfig.SOUND && allowed(RECORD_AUDIO))
            check(Native.configure(handle,input)) { getString(R.string.unsupported_recording) }
            writer.start(rotation)
            gl?.renderer?.clear()
            started = SystemClock.elapsedRealtime()
            recorder = writer
            current = dest
            test?.let {
                it.report("recording ${dest.dir.name} size=$size")
                handler.postDelayed(timedStop,it.seconds*1000L+200)
            }
            runOnUiThread {
                overlay.effects?.clear()
                busy=false
                recording=true
                updateButtons()
            }
        } catch (e: Exception) {
            if (handle!=0L) Native.configure(handle,null)
            effectRecording?.close()
            effectRecording = null
            writer?.release()
            test?.report("start error ${e.javaClass.simpleName}")
            runOnUiThread { busy=false; updateButtons(); message(e) }
        }
    }

    private fun finishClip(auto: Boolean) {
        handler.removeCallbacks(timedStop)
        val writer = recorder ?: return
        val dest = current!!
        val capture = effectRecording
        effectRecording = null
        recorder = null
        try {
            Native.configure(handle,null)
            val (base,last) = writer.finish()
            check(File(dest.dir,"capture.tmp.mp4").renameTo(dest.original))
            test?.report("video frames=${writer.frameCount} gaps=${writer.gaps} duration_us=$last")
            check(Native.save(handle,dest.track.path,base,last)) { getString(R.string.track_missing) }
            capture?.finish(base)
            val run = test
            if (run!=null) dest.stats.copyTo(File(filesDir,"analysis.csv"),overwrite=true)
            test = null
            run?.report("track saved")
            runOnUiThread {
                recording = false
                busy = false
                if (active && (run?.seconds ?: 0) in 1..60) render(dest,capture,run)
                else if (active && auto && run==null) render(dest,capture)
                else {
                    capture?.close()
                    updateButtons()
                    if (run!=null) finish()
                }
            }
        } catch (e: Exception) {
            capture?.close()
            test?.report("finish error ${e.javaClass.simpleName}")
            runOnUiThread { recording=false; busy=false; updateButtons(); message(e) }
        }
    }

    private fun render(dest: Clip, capture: EffectRecording?, run: DeviceRun? = null) {
        busy = true
        updateButtons()
        lastHint = -1
        status.setText(R.string.exporting)
        export = Export(this).also {
            it.start(dest,square.isChecked,framing.options,capture) { error ->
                busy = false
                export = null
                updateButtons()
                run?.report(if (error==null) "export saved" else "export error ${error.javaClass.simpleName}")
                if (error!=null) message(error) else if (active) play(dest)
            }
        }
    }

    private fun play(dest: Clip) {
        disconnect()
        val original = Uri.fromFile(dest.original)
        val follow = Uri.fromFile(dest.rendered(square.isChecked))
        player = showPlayback(listOf(R.string.original to original, R.string.reframed to follow)) {
            player = null
            if (!isFinishing && !isDestroyed) connect()
        }
    }
}
