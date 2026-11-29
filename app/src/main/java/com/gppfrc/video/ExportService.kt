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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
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
        val type = when {
            Build.VERSION.SDK_INT >= 35 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION, notification(null, getString(R.string.processing), true), type)
        } catch (error: RuntimeException) {
            state.value = ExportState.Failed(exportError(this, error))
            stopSelf()
            return START_NOT_STICKY
        }
        active = true
        scope.launch {
            val terminal = try {
                val params = FrameInterpolator.Params(
                    intent.getIntExtra("factor", 2), intent.getFloatExtra("strength", .85f),
                    intent.getIntExtra("shortEdge", 0).takeIf { it > 0 }, intent.getBooleanExtra("audio", true),
                )
                withContext(Dispatchers.IO) { export(input, params) }
            } catch (_: CancellationException) {
                ExportState.Cancelled
            } catch (error: Exception) {
                ExportState.Failed(exportError(this@ExportService, error))
            }
            active = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (terminal is ExportState.Done) {
                notifications.notify(COMPLETE, notification(null, getString(R.string.done), false, true))
            }
            stopSelf()
            state.value = terminal
        }
        return START_NOT_STICKY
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
        val status = state.asStateFlow()

        private fun lastExport(context: Context) = context.getSharedPreferences("last-export", Context.MODE_PRIVATE)

        fun restore(context: Context) {
            if (state.value != ExportState.Idle) return
            val history = lastExport(context)
            val uri = history.getString("uri", null)?.toUri() ?: return
            val video = FrameInterpolator.Result(
                history.getInt("width", 0), history.getInt("height", 0),
                history.getInt("rotation", 0), history.getInt("frames", 0),
            )
            state.compareAndSet(ExportState.Idle, ExportState.Done(uri, video))
        }

        fun start(context: Context, uri: Uri, params: FrameInterpolator.Params) {
            if (state.value is ExportState.Running || state.value is ExportState.Cancelling) return
            cancelled.set(false)
            lastExport(context).edit { clear() }
            state.value = ExportState.Running()
            try {
                context.getSystemService(NotificationManager::class.java).cancel(COMPLETE)
                ContextCompat.startForegroundService(context, Intent(context, ExportService::class.java).apply {
                    data = uri
                    putExtra("factor", params.multiplier)
                    putExtra("strength", params.motionStrength)
                    putExtra("shortEdge", params.maxShortEdge ?: 0)
                    putExtra("audio", params.keepAudio)
                })
            } catch (error: RuntimeException) {
                state.value = ExportState.Failed(exportError(context, error))
            }
        }

        fun requestCancel() {
            cancelled.set(true)
            state.update { if (it is ExportState.Running) ExportState.Cancelling else it }
        }

        fun dismiss(context: Context) {
            val previous = state.value
            if (previous !is ExportState.Running && previous !is ExportState.Cancelling) {
                if (state.compareAndSet(previous, ExportState.Idle)) lastExport(context).edit { clear() }
            }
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
