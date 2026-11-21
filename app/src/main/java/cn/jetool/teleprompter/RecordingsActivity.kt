package cn.jetool.teleprompter

import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/** 录音列表：显示、播放、删除 */
class RecordingsActivity : AppCompatActivity() {

    private lateinit var listView: ListView
    private lateinit var tvEmpty: TextView
    private lateinit var tvCount: TextView
    private lateinit var adapter: RecordingAdapter
    private val items = mutableListOf<Recording>()

    private var player: MediaPlayer? = null
    private var playingPath: String? = null

    private val handler = Handler(Looper.getMainLooper())
    private val progressRunnable = object : Runnable {
        override fun run() {
            adapter.notifyDataSetChanged()
            if (player?.isPlaying == true) handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_recordings)

        listView = findViewById(R.id.listView)
        tvEmpty = findViewById(R.id.tvEmpty)
        tvCount = findViewById(R.id.tvCount)

        adapter = RecordingAdapter()
        listView.adapter = adapter

        listView.setOnItemClickListener { _, _, position, _ ->
            val item = items.getOrNull(position) ?: return@setOnItemClickListener
            togglePlay(item)
        }

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnRefresh).setOnClickListener {
            stopPlayback()
            reload()
        }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onPause() {
        super.onPause()
        stopPlayback()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(progressRunnable)
        stopPlayback()
    }

    private fun reload() {
        items.clear()
        items.addAll(RecordingStore.list(this))
        adapter.notifyDataSetChanged()
        tvCount.text = if (items.isEmpty()) "" else getString(R.string.recordings_count, items.size)
        tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        listView.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun togglePlay(item: Recording) {
        if (playingPath == item.file.absolutePath && player != null) {
            stopPlayback()
            return
        }
        stopPlayback()
        try {
            val mp = MediaPlayer()
            mp.setDataSource(item.file.absolutePath)
            mp.prepare()
            mp.setOnCompletionListener { stopPlayback() }
            mp.setOnErrorListener { _, _, _ ->
                stopPlayback()
                Toast.makeText(
                    this@RecordingsActivity,
                    getString(R.string.msg_play_failed, item.name),
                    Toast.LENGTH_SHORT
                ).show()
                true
            }
            mp.start()
            player = mp
            playingPath = item.file.absolutePath
            handler.removeCallbacks(progressRunnable)
            handler.post(progressRunnable)
        } catch (e: Exception) {
            player?.release()
            player = null
            playingPath = null
            Toast.makeText(this, getString(R.string.msg_play_failed, e.message ?: ""), Toast.LENGTH_SHORT).show()
        }
        adapter.notifyDataSetChanged()
    }

    private fun stopPlayback() {
        handler.removeCallbacks(progressRunnable)
        try {
            player?.stop()
        } catch (_: Exception) {
        }
        try {
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        playingPath = null
        adapter.notifyDataSetChanged()
    }

    private fun confirmDelete(item: Recording) {
        AlertDialog.Builder(this)
            .setTitle(R.string.dlg_delete_recording_title)
            .setMessage(getString(R.string.dlg_delete_recording_message, item.name))
            .setPositiveButton(R.string.action_delete) { _, _ ->
                if (playingPath == item.file.absolutePath) stopPlayback()
                if (RecordingStore.delete(item.file)) {
                    Toast.makeText(this, R.string.msg_recording_deleted, Toast.LENGTH_SHORT).show()
                    reload()
                } else {
                    Toast.makeText(this, R.string.msg_delete_failed, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private inner class RecordingAdapter : BaseAdapter() {
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Recording = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView
                ?: LayoutInflater.from(this@RecordingsActivity)
                    .inflate(R.layout.item_recording, parent, false)
            val item = items[position]
            val isPlaying = playingPath == item.file.absolutePath && player != null

            view.findViewById<TextView>(R.id.tvName).text = RecordingStore.displayName(item.name)

            val total = RecordingStore.durationMillis(item.sizeBytes)
            val meta = view.findViewById<TextView>(R.id.tvMeta)
            meta.text = if (isPlaying) {
                val pos = try {
                    player?.currentPosition?.toLong() ?: 0L
                } catch (e: Exception) {
                    0L
                }
                getString(
                    R.string.recording_meta_playing,
                    RecordingStore.formatDuration(pos),
                    RecordingStore.formatDuration(total)
                )
            } else {
                getString(
                    R.string.recording_meta,
                    RecordingStore.formatTime(item.recordedAt),
                    RecordingStore.formatDuration(total),
                    RecordingStore.formatSize(item.sizeBytes)
                )
            }

            view.findViewById<Button>(R.id.btnPlay).apply {
                text = getString(if (isPlaying) R.string.recording_stop else R.string.recording_play)
                setOnClickListener { togglePlay(item) }
            }
            view.findViewById<Button>(R.id.btnDelete).setOnClickListener { confirmDelete(item) }
            return view
        }
    }
}
