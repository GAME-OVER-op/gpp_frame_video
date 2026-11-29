package com.gppfrc.video

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.StringRes

internal class ExportProblem(@param:StringRes val messageId: Int, vararg val args: Any) : Exception()

internal data class VideoInfo(
    val name: String,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val durationUs: Long,
    val fps: Double?,
    val audioMime: String?,
    val hdr: Boolean,
) {
    val portraitRotation get() = rotation == 90 || rotation == 270
    val displayWidth get() = if (portraitRotation) height else width
    val displayHeight get() = if (portraitRotation) width else height
    val audioSupported get() = audioMime == null || audioMime in MP4_AUDIO
}

internal val MP4_AUDIO = setOf("audio/mp4a-latm", "audio/3gpp", "audio/amr-wb")

internal fun MediaExtractor.open(context: Context, uri: Uri) = setDataSource(context, uri, null)

internal fun MediaExtractor.firstTrack(prefix: String): Int = (0 until trackCount).firstOrNull {
    getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true
} ?: -1

internal fun MediaFormat.rotation() = intOr(MediaFormat.KEY_ROTATION, 0).let { degrees ->
    ((degrees % 360 + 360) % 360).takeIf { it % 90 == 0 } ?: 0
}

internal fun MediaFormat.intOr(key: String, fallback: Int) =
    if (containsKey(key)) getInteger(key) else fallback

internal fun MediaFormat.durationUs() =
    if (containsKey(MediaFormat.KEY_DURATION)) getLong(MediaFormat.KEY_DURATION) else 0L

internal fun MediaFormat.nominalFps(): Double? = if (containsKey(MediaFormat.KEY_FRAME_RATE)) {
    val key = MediaFormat.KEY_FRAME_RATE
    runCatching { getInteger(key).toDouble() }.getOrElse {
        runCatching { getFloat(key).toDouble() }.getOrDefault(0.0)
    }.takeIf { it.isFinite() && it > 0 }
} else null

internal fun MediaFormat.isHdr() = intOr(MediaFormat.KEY_COLOR_TRANSFER, 0).let {
    it == MediaFormat.COLOR_TRANSFER_HLG || it == MediaFormat.COLOR_TRANSFER_ST2084 ||
        getString(MediaFormat.KEY_MIME) == "video/dolby-vision"
}

internal fun readVideoInfo(context: Context, uri: Uri): VideoInfo {
    val name = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: context.getString(R.string.selected_video)
    val extractor = MediaExtractor()
    try {
        extractor.open(context, uri)
        val video = extractor.firstTrack("video/")
        if (video < 0) throw ExportProblem(R.string.error_no_track)
        val format = extractor.getTrackFormat(video)
        val audio = extractor.firstTrack("audio/").takeIf { it >= 0 }?.let {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)
        }
        return VideoInfo(
            name, format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT),
            format.rotation(), format.durationUs(), format.nominalFps(), audio, format.isHdr(),
        )
    } finally {
        extractor.release()
    }
}
