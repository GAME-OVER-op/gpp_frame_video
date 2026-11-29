package com.gppfrc.video

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface ExportState {
    data object Idle : ExportState
    data class Running(val progress: Int? = null, val saving: Boolean = false) : ExportState
    data object Cancelling : ExportState
    data object Cancelled : ExportState
    data class Done(val uri: Uri, val video: FrameInterpolator.Result) : ExportState
    data class Failed(val message: String) : ExportState
}

internal val ExportState.isBusy get() = this is ExportState.Running || this is ExportState.Cancelling

/** The foreground service owns the job, not the current Activity instance. */
class ExportService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val notifications get() = getSystemService(NotificationManager::class.java)
    private var active = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.export_channel), NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) {
            if (active) {
                requestCancel()
                notifications.notify(NOTIFICATION, notification(null, getString(R.string.cancelling), false))
            } else stopSelf()
            return START_NOT_STICKY
        }
        if (active) return START_NOT_STICKY
        val input = intent?.data
        if (input == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val notice = notification(null, getString(R.string.processing), true)
            // Older AndroidX ServiceCompat versions mask the API 35 media-processing bit.
            when {
                Build.VERSION.SDK_INT >= 35 -> startForeground(NOTIFICATION, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
                Build.VERSION.SDK_INT >= 29 -> startForeground(NOTIFICATION, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                else -> startForeground(NOTIFICATION, notice)
            }
        } catch (error: RuntimeException) {
            state.value = ExportState.Failed(exportError(this, error))
            stopSelf()
            return START_NOT_STICKY
        }
        active = true
        scope.launch {
            val terminal = try {
                val params = FrameInterpolator.Params(
                    multiplier = intent.getIntExtra("factor", 2),
                    motionStrength = intent.getFloatExtra("strength", .85f),
                    maxShortEdge = intent.getIntExtra("shortEdge", 0).takeIf { it > 0 },
                    keepAudio = intent.getBooleanExtra("audio", true),
                    duplicateSensitivity = intent.getIntExtra("duplicateSensitivity", DEFAULT_DUPLICATE_SENSITIVITY),
                )
                withContext(Dispatchers.IO) { exportWithWakeLock(input, params) }
            } catch (_: CancellationException) {
                ExportState.Cancelled
            } catch (error: Exception) {
                ExportState.Failed(exportError(this@ExportService, error))
            }
            active = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (terminal is ExportState.Done) {
                lastResult.value = terminal
                notifications.notify(COMPLETE, notification(null, getString(R.string.done), false, true))
            }
            stopSelf()
            state.value = terminal
        }
        return START_NOT_STICKY
    }

    private fun exportWithWakeLock(uri: Uri, params: FrameInterpolator.Params): ExportState.Done {
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:export")
        lock.acquire(6L * 60 * 60 * 1_000)
        try {
            return export(uri, params)
        } finally {
            lock.release()
        }
    }

    private fun export(uri: Uri, params: FrameInterpolator.Params): ExportState.Done {
        fun checkActive() {
            if (cancelled.get()) throw CancellationException()
        }
        checkActive()
        val files = ExportFiles(this)
        val temp = files.stage()
        try {
            val result = FrameInterpolator(this).process(uri, temp.absolutePath, params, ::checkActive) { progress ->
                report(ExportState.Running(progress))
            }
            checkActive()
            report(ExportState.Running(saving = true))
            val saved = files.publish(temp, ::checkActive)
            lastExport(this).edit {
                putString("uri", saved.toString())
                putInt("width", result.width)
                putInt("height", result.height)
                putInt("rotation", result.rotation)
                putInt("frames", result.frames)
                putInt("duplicates", result.duplicates ?: -1)
            }
            return ExportState.Done(saved, result)
        } finally {
            temp.delete()
        }
    }

    private var notifiedAt = 0L

    private fun report(progress: ExportState.Running) {
        val previous = state.value
        if (previous !is ExportState.Running || cancelled.get() || !state.compareAndSet(previous, progress)) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (progress.saving || now - notifiedAt >= 750) {
            notifiedAt = now
            // Post on the main thread, and do not replace a cancellation/final notification.
            scope.launch {
                if (active && !cancelled.get()) {
                    val text = getString(if (progress.saving) R.string.saving else R.string.processing)
                    notifications.notify(NOTIFICATION, notification(progress.progress, text, true))
                }
            }
        }
    }

    private fun notification(progress: Int?, text: String, ongoing: Boolean, done: Boolean = false) =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_export)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(done)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }, PendingIntent.FLAG_IMMUTABLE))
            .apply {
                if (ongoing) {
                    setProgress(100, progress ?: 0, progress == null)
                    addAction(0, getString(R.string.cancel_export), PendingIntent.getService(
                        this@ExportService, 0, Intent(this@ExportService, ExportService::class.java).setAction(CANCEL),
                        PendingIntent.FLAG_IMMUTABLE,
                    ))
                }
            }.build()

    override fun onTimeout(startId: Int, fgsType: Int) {
        requestCancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (active) requestCancel()
        super.onDestroy()
    }

    internal companion object {
        private const val CHANNEL = "exports"
        private const val NOTIFICATION = 1
        private const val COMPLETE = 2
        private const val CANCEL = "com.gppfrc.video.CANCEL_EXPORT"
        private val cancelled = AtomicBoolean(false)
        private val state = MutableStateFlow<ExportState>(ExportState.Idle)
        private val lastResult = MutableStateFlow<ExportState.Done?>(null)
        val status = state.asStateFlow()
        val latest = lastResult.asStateFlow()

        private fun lastExport(context: Context) = context.getSharedPreferences("last-export", Context.MODE_PRIVATE)

        fun restore(context: Context) {
            if (lastResult.value != null) return
            val history = lastExport(context)
            val uri = history.getString("uri", null)?.toUri() ?: return
            val video = FrameInterpolator.Result(
                history.getInt("width", 0), history.getInt("height", 0),
                history.getInt("rotation", 0), history.getInt("frames", 0),
                history.getInt("duplicates", -1).takeIf { it >= 0 },
            )
            lastResult.compareAndSet(null, ExportState.Done(uri, video))
        }

        fun start(context: Context, uri: Uri, params: FrameInterpolator.Params) {
            if (state.value.isBusy) return
            cancelled.set(false)
            state.value = ExportState.Running()
            try {
                context.getSystemService(NotificationManager::class.java).cancel(COMPLETE)
                ContextCompat.startForegroundService(context, Intent(context, ExportService::class.java).apply {
                    data = uri
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    putExtra("factor", params.multiplier)
                    putExtra("strength", params.motionStrength)
                    putExtra("shortEdge", params.maxShortEdge ?: 0)
                    putExtra("audio", params.keepAudio)
                    putExtra("duplicateSensitivity", params.duplicateSensitivity)
                })
            } catch (error: RuntimeException) {
                state.value = ExportState.Failed(exportError(context, error))
            }
        }

        fun requestCancel() {
            cancelled.set(true)
            state.update { if (it is ExportState.Running) ExportState.Cancelling else it }
        }

        fun clearStatus() {
            state.update { if (it.isBusy) it else ExportState.Idle }
        }
    }
}

internal fun exportError(context: Context, error: Exception): String = when (error) {
    is ExportProblem -> context.getString(error.messageId, *error.args)
    is SecurityException -> context.getString(R.string.error_access)
    else -> {
        Log.e("GppFrcVideo", "Video operation failed", error)
        context.getString(R.string.error_generic)
    }
}
