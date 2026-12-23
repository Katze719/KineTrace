package dev.kinetrace

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.*

internal fun Activity.showEffects(current: EffectSettings, apply: (EffectSettings) -> Unit) {
    fun dp(value: Int) = (value*resources.displayMetrics.density).toInt()
    val panel = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20),dp(8),dp(20),dp(8))
    }
    val modes = LinearLayout(this)
    panel.addView(modes)
    val description = TextView(this).apply {
        textSize = 13f
        setPadding(dp(4),dp(4),dp(4),dp(6))
        setTextColor(0xff54f0be.toInt())
        panel.addView(this)
    }
    val row = LinearLayout(this)
    panel.addView(row)
    fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        row.addView(this,LinearLayout.LayoutParams(0,-2,1f))
    }
    val left = column()
    val right = column()
    fun slider(column: LinearLayout, label: Int, low: Int, high: Int, value: Int, step: Int = 1): SeekBar {
        val group = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(group)
        val title = TextView(this).apply { textSize = 13f }
        group.addView(title)
        return SeekBar(this).apply {
            min = low/step
            max = high/step
            progress = value/step
            fun refresh() {
                title.text = getString(label,progress*step)
                contentDescription = title.text
            }
            setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) = refresh()
                override fun onStartTrackingTouch(view: SeekBar) {}
                override fun onStopTrackingTouch(view: SeekBar) {}
            })
            refresh()
            group.addView(this, LinearLayout.LayoutParams(-1,dp(32)))
        }
    }
    fun toggle(column: LinearLayout, label: Int, value: Boolean) = CheckBox(this).apply {
        setText(label)
        isChecked = value
        textSize = 13f
        column.addView(this)
    }
    val intensity = slider(left,R.string.effect_intensity,1,100,current.intensity)
    val duration = slider(left,R.string.effect_duration,200,2000,current.durationMs,100)
    val copies = slider(right,R.string.effect_copies,2,8,current.copies)
    val anchorX = slider(left,R.string.anchor_x,0,100,current.anchorX)
    val anchorY = slider(right,R.string.anchor_y,0,100,current.anchorY)
    val speed = toggle(right,R.string.show_speed,current.speed)
    val freeze = toggle(right,R.string.freeze_echo,current.freeze)
    val compare = toggle(left,R.string.compare,current.compare)
    val blur = toggle(right,R.string.motion_blur,current.blur)
    var selected = current.mode
    val buttons = EffectMode.entries.map { mode ->
        Button(this).apply {
            setText(mode.label)
            textSize = 13f
            isAllCaps = false
            setPadding(dp(3),0,dp(3),0)
            modes.addView(this,LinearLayout.LayoutParams(0,-1,1f))
        }
    }
    fun select(mode: EffectMode) {
        selected = mode
        for ((i,button) in buttons.withIndex()) {
            button.isSelected = i == mode.ordinal
            button.highlight(button.isSelected)
        }
        description.setText(when (mode) {
            EffectMode.NORMAL -> R.string.normal_help
            EffectMode.TRAILS -> R.string.trails_help
            EffectMode.POP -> R.string.pop_help
            EffectMode.ECHO -> R.string.echo_help
            EffectMode.LOCK -> R.string.cinematic_help
        })
        fun View.visible(show: Boolean) { visibility = if (show) View.VISIBLE else View.GONE }
        fun SeekBar.show(show: Boolean) = (parent as View).visible(show)
        right.visible(mode != EffectMode.POP)
        intensity.show(mode != EffectMode.NORMAL)
        duration.show(mode == EffectMode.TRAILS || mode == EffectMode.ECHO)
        copies.show(mode == EffectMode.ECHO)
        speed.visible(mode == EffectMode.TRAILS)
        freeze.visible(mode == EffectMode.ECHO)
        for (c in listOf(anchorX,anchorY)) c.show(mode == EffectMode.LOCK)
        for (c in listOf(compare,blur)) c.visible(mode == EffectMode.LOCK)
    }
    buttons.forEachIndexed { index, button -> button.setOnClickListener { select(EffectMode.entries[index]) } }
    select(selected)
    AlertDialog.Builder(this).setTitle(R.string.effects)
        .setView(ScrollView(this).apply { addView(panel) })
        .setNegativeButton(android.R.string.cancel,null)
        .setPositiveButton(R.string.apply_settings) { _,_ ->
            apply(EffectSettings(selected,intensity.progress,duration.progress*100,copies.progress,
                freeze.isChecked,speed.isChecked,anchorX.progress,anchorY.progress,compare.isChecked,blur.isChecked))
        }.show()
}
