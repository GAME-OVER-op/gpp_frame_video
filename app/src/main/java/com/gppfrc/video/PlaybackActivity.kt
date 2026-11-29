package com.gppfrc.video

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.widget.MediaController
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.gppfrc.video.databinding.ActivityPlaybackBinding

/** Platform player for local clips, with an external player as a fallback. */
class PlaybackActivity : AppCompatActivity() {
    private lateinit var ui: ActivityPlaybackBinding
    private lateinit var controls: MediaController
    private var positionMs = 0
    private var playWhenReady = true
    private var prepared = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data ?: run { finish(); return }
        val result = intent.getBooleanExtra(EXTRA_RESULT, false)
        enableEdgeToEdge()
        ui = ActivityPlaybackBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        positionMs = savedInstanceState?.getInt("positionMs") ?: 0
        playWhenReady = savedInstanceState?.getBoolean("playWhenReady", true) ?: true
        ui.title.setText(if (result) R.string.open_result else R.string.preview)
        ui.closeButton.setOnClickListener { finish() }
        ui.externalButton.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, if (result) "video/mp4" else "video/*")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, R.string.no_viewer, Toast.LENGTH_SHORT).show()
            } catch (_: SecurityException) {
                Toast.makeText(this, R.string.error_access, Toast.LENGTH_SHORT).show()
            }
        }
        controls = MediaController(this)
        ui.video.setMediaController(controls)
        ui.video.setOnPreparedListener {
            prepared = true
            ui.loading.isVisible = false
            if (positionMs > 0) ui.video.seekTo(positionMs)
            if (playWhenReady) ui.video.start() else controls.show(0)
        }
        ui.video.setOnErrorListener { _, _, _ ->
            prepared = false
            controls.hide()
            ui.loading.isVisible = false
            ui.playbackError.isVisible = true
            true
        }
    }

    override fun onStart() {
        super.onStart()
        if (!::ui.isInitialized) return
        ui.loading.isVisible = true
        ui.playbackError.isVisible = false
        ui.video.setVideoURI(intent.data)
    }

    override fun onStop() {
        if (::ui.isInitialized) {
            rememberPosition()
            controls.hide()
            ui.video.stopPlayback()
            prepared = false
        }
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        rememberPosition()
        outState.putInt("positionMs", positionMs)
        outState.putBoolean("playWhenReady", playWhenReady)
        super.onSaveInstanceState(outState)
    }

    private fun rememberPosition() {
        if (prepared) {
            positionMs = ui.video.currentPosition
            playWhenReady = ui.video.isPlaying
        }
    }

    companion object {
        internal const val EXTRA_RESULT = "isResult"
    }
}
