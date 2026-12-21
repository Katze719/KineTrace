package dev.kinetrace

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.view.View
import android.widget.*

internal data class Stabilization(val options: Int, val live: Boolean) {
    val locksStart get() = options and START_FRAME != 0
    val needsSubject get() = !locksStart && options and (FOLLOW or SUBJECT_ROLL) != 0

    companion object {
        // Keep in sync with stabilization.rs. The high byte holds strength.
        const val FOLLOW = 1
        const val FIT = 2
        const val PAN = 4
        const val ZOOM = 8
        const val CAMERA_ROLL = 16
        const val SUBJECT_ROLL = 32
        const val START_FRAME = 64
        const val FULL = FOLLOW or FIT or PAN or ZOOM or CAMERA_ROLL or (75 shl 8)

        fun load(activity: Activity): Stabilization {
            val prefs = activity.getPreferences(Activity.MODE_PRIVATE)
            return Stabilization(prefs.getInt("stabilization", FULL),prefs.getBoolean("live", false))
        }
    }
}

internal fun Activity.showStabilization(current: Stabilization, apply: (Stabilization) -> Unit) {
    fun dp(n: Int) = (resources.displayMetrics.density*n).toInt()
    fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val controls = column()
    val rotation = column()
    val row = LinearLayout(this).apply {
        setPadding(dp(20),dp(4),dp(20),dp(4))
        for (c in listOf(controls,rotation)) addView(c,LinearLayout.LayoutParams(0,-2,1f))
    }
    fun title(parent: LinearLayout, label: Int) = TextView(this).also {
        it.setText(label)
        it.setTextColor(Color.rgb(84,240,190))
        it.setPadding(dp(4),dp(6),0,dp(4))
        parent.addView(it)
    }
    fun option(label: Int, flag: Int) = CheckBox(this).also {
        it.setText(label)
        it.isChecked = current.options and flag != 0
        controls.addView(it)
    }
    title(controls,R.string.framing)
    val start = option(R.string.lock_start_frame,Stabilization.START_FRAME)
    val follow = option(R.string.follow_subject,Stabilization.FOLLOW)
    val fit = option(R.string.fit_subject,Stabilization.FIT)
    val shake = option(R.string.shake,Stabilization.PAN)
    val zoom = option(R.string.smooth_zoom,Stabilization.ZOOM)
    val live = option(R.string.live_stabilization,0).apply { isChecked = current.live }

    val heading = title(rotation,R.string.rotation)
    val group = RadioGroup(this)
    rotation.addView(group)
    fun choice(label: Int) = RadioButton(this).also {
        it.id = View.generateViewId()
        it.setText(label)
        group.addView(it)
    }
    val off = choice(R.string.no_rotation)
    val camera = choice(R.string.smooth_roll)
    val subject = choice(R.string.lock_roll)
    val strength = title(rotation,R.string.strength)
    val slider = SeekBar(this).apply {
        min = 1
        max = 100
        progress = current.options shr 8
        contentDescription = getString(R.string.strength)
    }
    rotation.addView(slider,LinearLayout.LayoutParams(-1,dp(38)))
    val description = TextView(this).apply {
        setText(R.string.start_frame_help)
        setPadding(dp(4),dp(6),dp(8),dp(4))
        rotation.addView(this)
    }
    fun refresh() {
        val locked = start.isChecked
        for (c in listOf(follow,fit,shake,zoom,heading,group,strength,slider))
            c.visibility = if (locked) View.GONE else View.VISIBLE
        description.visibility = if (locked) View.VISIBLE else View.GONE
        if (subject.isChecked) follow.isChecked = true
        follow.isEnabled = !subject.isChecked
        fit.isEnabled = follow.isChecked
        slider.isEnabled = shake.isChecked || zoom.isChecked || camera.isChecked
        strength.text = getString(R.string.strength_value,slider.progress)
    }
    slider.setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) = refresh()
        override fun onStartTrackingTouch(view: SeekBar) {}
        override fun onStopTrackingTouch(view: SeekBar) {}
    })
    for (c in listOf(start,follow,shake,zoom)) c.setOnCheckedChangeListener { _,_ -> refresh() }
    group.setOnCheckedChangeListener { _,_ -> refresh() }
    group.check(when {
        current.options and Stabilization.SUBJECT_ROLL != 0 -> subject.id
        current.options and Stabilization.CAMERA_ROLL != 0 -> camera.id
        else -> off.id
    })
    refresh()
    val dialog = AlertDialog.Builder(this).setTitle(R.string.stabilization)
        .setView(ScrollView(this).apply { addView(row) })
        .setNegativeButton(android.R.string.cancel,null)
        .setNeutralButton(R.string.full_stabilization,null)
        .setPositiveButton(R.string.apply_settings) { _,_ ->
            var flags = slider.progress shl 8
            if (start.isChecked) flags = flags or Stabilization.START_FRAME
            if (follow.isChecked) flags = flags or Stabilization.FOLLOW
            if (follow.isChecked && fit.isChecked) flags = flags or Stabilization.FIT
            if (shake.isChecked) flags = flags or Stabilization.PAN
            if (zoom.isChecked) flags = flags or Stabilization.ZOOM
            if (camera.isChecked) flags = flags or Stabilization.CAMERA_ROLL
            if (subject.isChecked) flags = flags or Stabilization.SUBJECT_ROLL
            getPreferences(Activity.MODE_PRIVATE).edit().putInt("stabilization",flags)
                .putBoolean("live",live.isChecked).apply()
            apply(Stabilization(flags,live.isChecked))
        }.show()
    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
        start.isChecked = false
        for (c in listOf(follow,fit,shake,zoom)) c.isChecked = true
        if (!subject.isChecked) camera.isChecked = true
        slider.progress = 100
    }
}
