package dev.kinetrace

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.MediaPlayer
import android.net.Uri
import android.view.Gravity
import android.widget.*

internal fun Button.highlight(active: Boolean, stop: Boolean = false) {
    val tint = when {
        !isEnabled -> 0xff1a2731
        stop -> 0xffff866c
        active -> 0xff54f0be
        else -> 0xff283a46
    }
    backgroundTintList = ColorStateList.valueOf(tint.toInt())
    setTextColor(when {
        !isEnabled -> 0xff83949f.toInt()
        active || stop -> 0xff08141b.toInt()
        else -> Color.WHITE
    })
}

/** Only one player and audio stream are active. Switching preserves the time in the clip. */
internal fun Activity.showComparison(original: Uri, follow: Uri, dismiss: () -> Unit) {
    val dialog = Dialog(this, android.R.style.Theme_Material_NoActionBar_Fullscreen)
    val layout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(0xff0c151d.toInt())
    }
    val video = VideoView(this)
    layout.addView(FrameLayout(this).apply {
        addView(video, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
    }, LinearLayout.LayoutParams(-1, 0, 1f))
    val choices = LinearLayout(this).apply { gravity = Gravity.CENTER }
    fun button(label: Int) = Button(this).apply {
        isAllCaps = false
        setText(label)
        highlight(false)
        choices.addView(this)
    }
    val before = button(R.string.original)
    val after = button(R.string.reframed)
    var current: Uri? = null
    fun play(uri: Uri) {
        if (current == uri) return
        val position = video.currentPosition.coerceAtLeast(0)
        current = uri
        before.highlight(uri == original)
        after.highlight(uri == follow)
        video.setOnPreparedListener {
            it.isLooping = true
            if (position > 0) it.seekTo(position.toLong(), MediaPlayer.SEEK_CLOSEST)
            video.start()
        }
        video.setVideoURI(uri)
    }
    before.setOnClickListener { play(original) }
    after.setOnClickListener { play(follow) }
    button(R.string.back).setOnClickListener { dialog.dismiss() }
    layout.addView(choices)
    dialog.setContentView(layout)
    dialog.setOnDismissListener {
        video.stopPlayback()
        dismiss()
    }
    dialog.show()
    play(follow)
}
