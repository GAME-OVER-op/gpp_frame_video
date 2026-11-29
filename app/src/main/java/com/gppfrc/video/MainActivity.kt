package com.gppfrc.video

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.format.DateUtils
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.gppfrc.video.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat

class MainActivity : AppCompatActivity() {
    private lateinit var ui: ActivityMainBinding
    private var input: Uri? = null
    private var video: VideoInfo? = null
    private var sourceError: String? = null
    private var reading = false
    private var copying = false
    private var pendingStart = false
    private var metadataJob: Job? = null
    private var copySource: Uri? = null

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            rememberDocument(uri)
            select(uri)
        }
    }
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        pendingStart = true
        if (!reading) afterPermission()
    }
    private val saveCopy = registerForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { target ->
        val source = copySource
        copySource = null
        if (target != null && source != null) copyResult(source, target)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ui = ActivityMainBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ExportService.restore(this)
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val options = getPreferences(MODE_PRIVATE)
        val legacyFactor = when (options.getInt("factor", 0)) {
            0x7f0800a4 -> 3 // resource IDs stored by the public 1.1.x build
            0x7f0800a5 -> 4
            else -> 2
        }
        val legacySize = when (options.getInt("size", 0)) {
            0x7f08017d -> 1080
            0x7f08017e -> 720
            else -> 0
        }
        val selectedFactor = options.getInt("multiplier", legacyFactor)
        ui.factorGroup.check(factorIds.entries.firstOrNull { it.value == selectedFactor }?.key ?: R.id.factor2)
        ui.sizeGroup.check(when (options.getInt("shortEdgeLimit", legacySize)) {
            1080 -> R.id.size1080
            720 -> R.id.size720
            else -> R.id.sizeOriginal
        })
        ui.strengthBar.progress = options.getInt("strength", 85)
        ui.duplicateBar.progress = options.getInt("duplicateSensitivity", DEFAULT_DUPLICATE_SENSITIVITY)
        ui.keepAudio.isChecked = options.getBoolean("audio", true)
        ui.factorGroup.setOnCheckedChangeListener { _, _ -> updateOptions() }
        ui.sizeGroup.setOnCheckedChangeListener { _, _ -> updateOptions() }
        ui.keepAudio.setOnCheckedChangeListener { _, _ -> updateOptions() }
        val updateOnProgress = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) = updateOptions()
            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        }
        ui.strengthBar.setOnSeekBarChangeListener(updateOnProgress)
        ui.duplicateBar.setOnSeekBarChangeListener(updateOnProgress)
        ui.pickButton.setOnClickListener { pickVideo.launch(arrayOf("video/*")) }
        ui.previewButton.setOnClickListener { input?.let { play(it, false) } }
        ui.startButton.setOnClickListener { start() }
        ui.cancelButton.setOnClickListener { ExportService.requestCancel() }
        ui.openButton.setOnClickListener { resultUri()?.let { play(it, true) } }
        ui.shareButton.setOnClickListener { resultUri()?.let(::share) }
        ui.saveButton.setOnClickListener {
            copySource = resultUri()
            if (copySource != null) saveCopy.launch("GPP_FRC_${System.currentTimeMillis()}.mp4")
        }

        pendingStart = savedInstanceState?.getBoolean("pendingStart") ?: false
        copySource = savedInstanceState?.getString("copySource")?.toUri()
        val restored = savedInstanceState?.getString("input")?.toUri()
        if (restored != null) inspect(restored)
        else if (savedInstanceState != null || !acceptSharedVideo(intent)) {
            options.getString("sourceDocument", null)?.toUri()?.let(::inspect)
        }
        updateOptions()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { ExportService.status.collect { render() } }
                launch { ExportService.latest.collect { render() } }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptSharedVideo(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("input", input?.toString())
        outState.putBoolean("pendingStart", pendingStart)
        outState.putString("copySource", copySource?.toString())
        super.onSaveInstanceState(outState)
    }

    private fun rememberDocument(uri: Uri) {
        val options = getPreferences(MODE_PRIVATE)
        val previous = options.getString("sourceDocument", null)?.toUri()
        val persisted = runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.isSuccess
        options.edit { putString("sourceDocument", uri.toString().takeIf { persisted }) }
        if (previous != null && previous != uri) {
            runCatching { contentResolver.releasePersistableUriPermission(previous, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    private fun acceptSharedVideo(intent: Intent): Boolean {
        if (intent.action != Intent.ACTION_SEND || intent.type?.startsWith("video/") != true) return false
        val uri = runCatching {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        }.getOrNull()
        if (uri?.scheme != "content") return false
        if (ExportService.status.value.isBusy || copying) {
            Toast.makeText(this, R.string.finish_current_work, Toast.LENGTH_LONG).show()
            return false
        }
        select(uri)
        return true
    }

    private fun select(uri: Uri) {
        ExportService.clearStatus()
        inspect(uri)
    }

    private fun inspect(uri: Uri) {
        metadataJob?.cancel()
        input = uri
        reading = true
        video = null
        sourceError = null
        render()
        metadataJob = lifecycleScope.launch {
            try {
                video = withContext(Dispatchers.IO) { readVideoInfo(applicationContext, uri) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sourceError = exportError(this@MainActivity, e)
            }
            reading = false
            if (pendingStart) afterPermission()
            render()
        }
    }

    private fun updateOptions() {
        getPreferences(MODE_PRIVATE).edit {
            putInt("multiplier", factor())
            putInt("shortEdgeLimit", shortEdgeLimit() ?: 0)
            putInt("strength", ui.strengthBar.progress)
            putInt("duplicateSensitivity", ui.duplicateBar.progress)
            putBoolean("audio", ui.keepAudio.isChecked)
        }
        render()
    }

    private fun factor() = factorIds[ui.factorGroup.checkedRadioButtonId] ?: 2

    private fun shortEdgeLimit() = when (ui.sizeGroup.checkedRadioButtonId) {
        R.id.size1080 -> 1080
        R.id.size720 -> 720
        else -> null
    }

    private fun params() = FrameInterpolator.Params(
        multiplier = factor(),
        motionStrength = ui.strengthBar.progress / 100f,
        maxShortEdge = shortEdgeLimit(),
        keepAudio = ui.keepAudio.isChecked && video?.audioSupported == true,
        duplicateSensitivity = ui.duplicateBar.progress,
    )

    private fun start() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !getPreferences(MODE_PRIVATE).getBoolean("askedNotifications", false)
        ) {
            getPreferences(MODE_PRIVATE).edit { putBoolean("askedNotifications", true) }
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else export()
    }

    private fun afterPermission() {
        pendingStart = false
        if (video != null) export()
    }

    private fun export() {
        if (video?.hdr == false) input?.let { ExportService.start(this, it, params()) }
    }

    private fun render() {
        val state = ExportService.status.value
        val busy = state.isBusy
        val info = video
        val finished = ExportService.latest.value
        ui.pickButton.isEnabled = !busy && !copying
        ui.previewButton.isVisible = info != null
        ui.previewButton.isEnabled = !busy
        ui.startButton.isEnabled = !busy && !copying && info?.hdr == false
        (ui.factorGroup.children + ui.sizeGroup.children).forEach { it.isEnabled = !busy }
        ui.strengthBar.isEnabled = !busy
        ui.strengthLabel.text = getString(R.string.strength_label, ui.strengthBar.progress)
        ui.duplicateBar.isEnabled = !busy
        ui.duplicateLabel.text = if (ui.duplicateBar.progress == 0) {
            getString(R.string.duplicate_off)
        } else {
            getString(R.string.duplicate_level, ui.duplicateBar.progress)
        }
        ui.keepAudio.isVisible = info?.audioMime != null && info.audioSupported
        ui.keepAudio.isEnabled = !busy
        ui.fileName.text = when {
            info != null -> info.name
            reading -> getString(R.string.reading)
            else -> getString(R.string.no_video)
        }
        ui.fileDetails.isVisible = info != null
        ui.fileDetails.text = info?.let {
            val size = "${it.displayWidth} × ${it.displayHeight}"
            val duration = it.durationUs.takeIf { value -> value > 0 }?.let { value -> DateUtils.formatElapsedTime(value / 1_000_000) }
            val fps = it.fps?.let { value -> getString(R.string.fps, number(value)) }
            listOfNotNull(size, duration, fps, getString(if (it.audioMime != null) R.string.has_audio else R.string.silent)).joinToString("  ·  ")
        }
        ui.outputHint.isVisible = info != null
        ui.outputHint.text = when {
            info?.hdr == true -> getString(R.string.error_hdr)
            info?.audioSupported == false -> getString(R.string.audio_will_be_omitted)
            info?.fps != null -> getString(R.string.estimated_fps, number(info.fps * factor()))
            else -> getString(R.string.variable_rate)
        }
        ui.progress.isVisible = busy || copying
        val progress = (state as? ExportState.Running)?.progress
        ui.progress.isIndeterminate = progress == null
        if (progress != null) ui.progress.progress = progress
        ui.cancelButton.isVisible = busy
        ui.cancelButton.isEnabled = state is ExportState.Running
        ui.status.text = when {
            copying -> getString(R.string.saving)
            state is ExportState.Running -> when {
                state.saving -> getString(R.string.saving)
                progress != null -> getString(R.string.processing_progress, progress)
                else -> getString(R.string.processing)
            }
            state is ExportState.Cancelling -> getString(R.string.cancelling)
            state is ExportState.Cancelled -> getString(R.string.cancelled)
            state is ExportState.Failed -> state.message
            else -> sourceError.orEmpty()
        }
        ui.status.isVisible = ui.status.text.isNotEmpty()
        ui.resultActions.isVisible = finished != null
        ui.resultDetails.text = finished?.video?.run {
            val portrait = rotation == 90 || rotation == 270
            val saved = getString(if (Build.VERSION.SDK_INT >= 29) R.string.saved_gallery else R.string.saved_app)
            val details = getString(R.string.result_details, if (portrait) height else width, if (portrait) width else height, frames, saved)
            duplicates?.let { "$details\n${getString(R.string.result_duplicates, it)}" } ?: details
        }
        ui.openButton.isEnabled = !busy
        ui.saveButton.isEnabled = !busy && !copying
    }

    private fun number(value: Double): String = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 }.format(value)
    private fun resultUri() = ExportService.latest.value?.uri

    private fun play(uri: Uri, result: Boolean) = launchExternal(Intent(this, PlaybackActivity::class.java).apply {
        data = uri
        putExtra(PlaybackActivity.EXTRA_RESULT, result)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    })

    private fun share(uri: Uri) = launchExternal(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
        type = "video/mp4"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri("GPP FRC Video", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }, getString(R.string.share_result)))

    private fun launchExternal(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_viewer, Toast.LENGTH_SHORT).show()
        } catch (error: SecurityException) {
            Toast.makeText(this, exportError(this, error), Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyResult(source: Uri, target: Uri) {
        copying = true
        render()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    var finished = false
                    try {
                        val input = contentResolver.openInputStream(source) ?: throw ExportProblem(R.string.error_access)
                        input.use { from ->
                            val output = contentResolver.openOutputStream(target, "wt") ?: throw ExportProblem(R.string.error_save)
                            output.use { to -> ExportFiles.copy(from, to) { ensureActive() } }
                        }
                        finished = true
                    } finally {
                        if (!finished) runCatching { DocumentsContract.deleteDocument(contentResolver, target) }
                    }
                }
                Toast.makeText(this@MainActivity, R.string.copy_saved, Toast.LENGTH_SHORT).show()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Toast.makeText(this@MainActivity, exportError(this@MainActivity, error), Toast.LENGTH_LONG).show()
            } finally {
                copying = false
                render()
            }
        }
    }

    private companion object {
        val factorIds = mapOf(R.id.factor2 to 2, R.id.factor3 to 3, R.id.factor4 to 4, R.id.factor6 to 6, R.id.factor8 to 8)
    }
}
