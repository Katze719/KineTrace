package dev.kinetrace

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class RecordingsActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val dates = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)
    private var recordings = emptyList<Recording>()
    private var player: Dialog? = null
    private var confirmation: AlertDialog? = null
    private lateinit var empty: TextView
    private lateinit var list: ListView
    private val adapter = object : BaseAdapter() {
        override fun getCount() = recordings.size
        override fun getItem(position: Int) = recordings[position]
        override fun getItemId(position: Int) = getItem(position).timestamp
        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val row = recycled as? Row ?: Row()
            row.bind(getItem(position))
            return row
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20),dp(6),dp(16),dp(6))
        }
        header.addView(TextView(this).apply {
            setText(R.string.recordings)
            textSize = 21f
            setTextColor(0xff54f0be.toInt())
        }, LinearLayout.LayoutParams(0,-2,1f))
        header.addView(Button(this).apply {
            setText(R.string.back)
            isAllCaps = false
            highlight(false)
            setOnClickListener { finish() }
        })
        root.addView(header)
        empty = TextView(this).apply {
            gravity = Gravity.CENTER
            setText(R.string.loading_recordings)
        }
        root.addView(empty, LinearLayout.LayoutParams(-1,0,1f))
        list = ListView(this).apply {
            adapter = this@RecordingsActivity.adapter
            emptyView = empty
        }
        root.addView(list, LinearLayout.LayoutParams(-1,0,1f))
        setContentView(root)
        refresh()
    }

    private fun refresh(remove: Recording? = null) {
        list.visibility = View.GONE
        empty.setText(R.string.loading_recordings)
        empty.visibility = View.VISIBLE
        worker.execute {
            val deleted = remove?.delete()
            val found = Recording.list(recordingsFolder())
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                recordings = found
                empty.setText(R.string.no_recordings)
                adapter.notifyDataSetChanged()
                if (deleted != null) {
                    val message = if (deleted) R.string.recording_deleted else R.string.delete_failed
                    Toast.makeText(this,message,Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun confirmDelete(recording: Recording, date: String, size: String) {
        confirmation = AlertDialog.Builder(this)
            .setTitle(R.string.delete_title)
            .setMessage(getString(R.string.delete_details,date,size))
            .setNegativeButton(android.R.string.cancel,null)
            .setPositiveButton(R.string.delete_recording) { _,_ -> refresh(recording) }
            .setOnDismissListener { confirmation = null }
            .show().apply {
                getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(0xffff866c.toInt())
            }
    }

    private inner class Row : LinearLayout(this@RecordingsActivity) {
        private val play = LinearLayout(context)
        private val thumb = ImageView(context)
        private val title = TextView(context)
        private val details = TextView(context)
        private val delete = Button(context)
        @Volatile private var bound: Recording? = null

        init {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16),0,dp(16),0)
            play.gravity = Gravity.CENTER_VERTICAL
            play.setPadding(0,dp(10),dp(8),dp(10))
            play.isFocusable = true
            val preview = FrameLayout(context)
            preview.setBackgroundColor(Color.BLACK)
            preview.addView(thumb, FrameLayout.LayoutParams(-1,-1))
            preview.addView(ImageView(context).apply {
                setImageResource(android.R.drawable.ic_media_play)
                setColorFilter(Color.WHITE)
                setBackgroundColor(0x66000000)
            }, FrameLayout.LayoutParams(dp(32),dp(32),Gravity.CENTER))
            play.addView(preview, LayoutParams(dp(112),dp(64)))
            val labels = LinearLayout(context)
            labels.orientation = VERTICAL
            labels.setPadding(dp(16),0,0,0)
            title.textSize = 17f
            title.setTextColor(Color.WHITE)
            details.setPadding(0,dp(4),0,0)
            labels.addView(title)
            labels.addView(details)
            play.addView(labels, LayoutParams(0,-2,1f))
            addView(play, LayoutParams(0,-2,1f))
            delete.isAllCaps = false
            delete.setText(R.string.delete_recording)
            delete.highlight(false)
            delete.setTextColor(0xffff9984.toInt())
            addView(delete)
        }

        fun bind(recording: Recording) {
            if (bound === recording) return
            bound = recording
            val date = dates.format(Date(recording.timestamp))
            val size = Formatter.formatFileSize(context,recording.bytes)
            title.text = date
            details.text = size
            play.contentDescription = getString(R.string.play_recording,date)
            play.setOnClickListener {
                val versions = recording.videos.map { (label,file) -> label to Uri.fromFile(file) }
                player = showPlayback(versions) { player = null }
            }
            delete.setOnClickListener { confirmDelete(recording,date,size) }
            thumb.setImageDrawable(null)
            worker.execute {
                if (bound !== recording || isDestroyed) return@execute
                runCatching {
                    MediaMetadataRetriever().use { media ->
                        media.setDataSource(recording.videos.last().second.path)
                        val ms = media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                        val frame = media.getScaledFrameAtTime(-1,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,320,180)
                        post {
                            if (bound !== recording || isDestroyed) return@post
                            thumb.setImageBitmap(frame)
                            if (ms != null) details.text = getString(R.string.recording_details,
                                DateUtils.formatElapsedTime((ms+500)/1000),size)
                        }
                    }
                }
            }
        }
    }

    override fun onPause() {
        player?.dismiss()
        super.onPause()
    }

    override fun onDestroy() {
        confirmation?.dismiss()
        worker.shutdown()
        super.onDestroy()
    }
}
