package dev.kinetrace

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.*
import kotlin.math.roundToInt

/** Silent emulator footage with native captions and chapter controls. */
class TutorialActivity : Activity() {
    private val chapters = listOf(
        0 to R.string.guide_track,
        8000 to R.string.guide_lock,
        17000 to R.string.guide_record,
        26000 to R.string.guide_library
    )
    private val captions = listOf(
        0 to R.string.guide_select,
        2000 to R.string.guide_follow,
        5800 to R.string.guide_stop,
        8000 to R.string.guide_mode,
        10700 to R.string.guide_anchor,
        13400 to R.string.guide_live,
        17000 to R.string.guide_start,
        20000 to R.string.guide_process,
        23000 to R.string.guide_result,
        26000 to R.string.guide_open,
        29800 to R.string.guide_compare,
        34500 to R.string.guide_delete
    )
    private lateinit var video: VideoView
    private lateinit var heading: TextView
    private lateinit var caption: TextView
    private lateinit var previous: ImageButton
    private lateinit var next: ImageButton
    private lateinit var toggle: ImageButton
    private lateinit var progress: ProgressBar
    private var chapter = -1
    private var cue = -1
    private var position = 0
    private var playing = true
    private var finished = false
    private var prepared = false

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        position = state?.getInt("position") ?: 0
        playing = state?.getBoolean("playing") ?: true
        finished = state?.getBoolean("finished") ?: false
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
        }
        video = VideoView(this).apply {
            setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE)
            setOnPreparedListener {
                prepared = true
                progress.max = duration
                if (position > 0) seekTo(position)
                if (playing) start()
                refresh()
            }
            setOnCompletionListener {
                finished = true
                playing = false
                position = duration.coerceAtLeast(position)
                refresh()
            }
            setOnErrorListener { _, _, _ ->
                Toast.makeText(context,R.string.playback_error,Toast.LENGTH_SHORT).show()
                finish()
                true
            }
        }
        root.addView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(video, FrameLayout.LayoutParams(-1,-1,Gravity.CENTER))
        }, LinearLayout.LayoutParams(-1,0,1f))
        progress = ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal)
        root.addView(progress,LinearLayout.LayoutParams(-1,dp(4)))
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16),dp(6),dp(10),dp(6))
        }
        val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        heading = TextView(this).apply {
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xff54f0be.toInt())
        }
        caption = TextView(this).apply {
            textSize = 14f
            minLines = 2
            setTextColor(Color.WHITE)
        }
        text.addView(heading)
        text.addView(caption)
        bar.addView(text,LinearLayout.LayoutParams(0,-2,1f))
        fun control(icon: Int, label: Int, action: () -> Unit) = ImageButton(this).apply {
            setImageResource(icon)
            contentDescription = getString(label)
            setBackgroundResource(android.R.drawable.list_selector_background)
            setOnClickListener { action() }
            bar.addView(this,LinearLayout.LayoutParams(dp(48),dp(48)))
        }
        previous = control(android.R.drawable.ic_media_previous,R.string.guide_previous) {
            jump(chapter-1)
        }
        toggle = control(android.R.drawable.ic_media_pause,R.string.guide_pause) {
            when {
                finished -> return@control jump(0)
                playing -> {
                    video.pause()
                    playing = false
                }
                else -> {
                    video.start()
                    playing = true
                }
            }
            refresh()
        }
        next = control(android.R.drawable.ic_media_next,R.string.guide_next) { jump(chapter+1) }
        bar.addView(Button(this).apply {
            setText(R.string.guide_done)
            isAllCaps = false
            highlight(true)
            setOnClickListener { finish() }
        })
        root.addView(bar)
        setContentView(root)
        refresh()
    }

    private fun jump(index: Int) {
        position = chapters[index].first
        finished = false
        playing = true
        video.seekTo(position)
        video.start()
        refresh()
    }

    private fun updateTimeline() {
        val index = chapters.indexOfLast { it.first <= position }
        if (index != chapter) {
            chapter = index
            val number: Int = index + 1
            heading.text = getString(R.string.chapter_title,number,chapters.size,getString(chapters[index].second))
        }
        val label = captions.last { it.first <= position }.second
        if (cue != label) {
            cue = label
            caption.setText(label)
        }
        progress.progress = position
        previous.isEnabled = prepared && chapter > 0
        next.isEnabled = prepared && chapter < chapters.lastIndex
        previous.alpha = if (previous.isEnabled) 1f else .3f
        next.alpha = if (next.isEnabled) 1f else .3f
    }

    private fun refresh() {
        updateTimeline()
        toggle.isEnabled = prepared
        toggle.setImageResource(if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
        toggle.contentDescription = getString(when {
            finished -> R.string.guide_replay
            playing -> R.string.guide_pause
            else -> R.string.guide_resume
        })
        video.removeCallbacks(tick)
        if (prepared && playing) video.postDelayed(tick,100)
    }

    private val tick = object : Runnable {
        override fun run() {
            position = video.currentPosition.coerceAtLeast(0)
            updateTimeline()
            video.postDelayed(this,100)
        }
    }

    override fun onStart() {
        super.onStart()
        video.setVideoURI(Uri.parse("android.resource://$packageName/${R.raw.tutorial}"))
    }

    override fun onStop() {
        video.removeCallbacks(tick)
        prepared = false
        video.stopPlayback()
        super.onStop()
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putInt("position",position)
        out.putBoolean("playing",playing)
        out.putBoolean("finished",finished)
        super.onSaveInstanceState(out)
    }
}
