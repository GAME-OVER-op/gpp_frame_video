package com.gppfrc.video

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.gppfrc.video.gl.BlendProgram
import com.gppfrc.video.gl.DecoderOutputSurface
import com.gppfrc.video.gl.EglCore
import com.gppfrc.video.gl.FrameAnalysis
import com.gppfrc.video.gl.FrameHistory
import com.gppfrc.video.gl.GlUtil
import com.gppfrc.video.gl.MotionField
import com.gppfrc.video.gl.OesCopyProgram
import com.gppfrc.video.gl.PassProgram
import com.gppfrc.video.gl.WindowSurface
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** Single-threaded, synchronous MediaCodec/GLES pipeline. Pixels never leave the GPU. */
internal class FrameInterpolator(private val context: Context) {
    data class Params(
        val multiplier: Int = 2,
        val motionStrength: Float = 0.85f,
        val maxShortEdge: Int? = null,
        val keepAudio: Boolean = true,
        val duplicateSensitivity: Int = DEFAULT_DUPLICATE_SENSITIVITY,
    ) {
        init {
            require(multiplier in ExportRates.multipliers && motionStrength in 0f..1f)
            require(duplicateSensitivity in 0..100)
        }
    }

    data class Result(val width: Int, val height: Int, val rotation: Int, val frames: Int, val duplicates: Int? = null)

    fun process(
        uri: Uri,
        outputPath: String,
        params: Params,
        checkActive: () -> Unit = {},
        onProgress: (Int?) -> Unit = {},
    ): Result = Resources().use { resources ->
        val source = resources.extractor(context, uri)
        val videoTrack = source.firstTrack("video/")
        if (videoTrack < 0) throw ExportProblem(R.string.error_no_track)
        source.selectTrack(videoTrack)
        val input = source.getTrackFormat(videoTrack)
        val rotation = input.rotation()
        val durationUs = input.durationUs()
        val inputFps = input.nominalFps() ?: 30.0
        if (input.isHdr()) throw ExportProblem(R.string.error_hdr)
        val width = input.getInteger(MediaFormat.KEY_WIDTH)
        val height = input.getInteger(MediaFormat.KEY_HEIGHT)
        val audioTrack = source.firstTrack("audio/")
        val audioFormat = if (params.keepAudio && audioTrack >= 0) source.getTrackFormat(audioTrack) else null
        if (audioFormat != null && audioFormat.getString(MediaFormat.KEY_MIME) !in MP4_AUDIO) {
            throw ExportProblem(R.string.error_audio_codec)
        }
        val output = chooseOutput(width, height, inputFps * params.multiplier, params.maxShortEdge)
        checkActive()

        val encoder = MediaCodec.createByCodecName(output.codec).also { resources.defer(it::release) }
        val outputFormat = MediaFormat.createVideoFormat(AVC, output.width, output.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, output.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, output.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        encoder.configure(outputFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val encoderSurface = encoder.createInputSurface().also { resources.defer(it::release) }
        encoder.start()

        val egl = EglCore().also { resources.defer(it::release) }
        val window = WindowSurface(egl, encoderSurface).also { resources.defer(it::release) }
        window.makeCurrent()
        val copy = OesCopyProgram()
        val pass = PassProgram()
        val blend = BlendProgram()
        val history = FrameHistory(output.width, output.height).also { resources.defer(it::release) }
        val frameAnalysis = FrameAnalysis(output.width, output.height, params.duplicateSensitivity).also { resources.defer(it::release) }
        val motion = MotionField(output.width, output.height).also { resources.defer(it::release) }
        val timeline = InterpolationTimeline(params.multiplier)
        val decoderSurface = DecoderOutputSurface().also { resources.defer(it::release) }
        GlUtil.checkGlError("initialize renderer")

        val decoder = MediaCodec.createDecoderByType(checkNotNull(input.getString(MediaFormat.KEY_MIME)))
            .also { resources.defer(it::release) }
        // Keep the decoded pixels in coded orientation; write the original orientation exactly once.
        input.setInteger(MediaFormat.KEY_ROTATION, 0)
        if (Build.VERSION.SDK_INT >= 31) input.setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0)
        decoder.configure(input, decoderSurface.surface, null, 0)
        decoder.start()

        val muxer = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            .also { resources.defer(it::release) }
        muxer.setOrientationHint(rotation)
        val drain = EncoderDrain(encoder, muxer, audioFormat, checkActive)

        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var lastDecodedUs = -1L
        var lastInterval = 0L
        var progress = -1
        var lastActivity = SystemClock.elapsedRealtime()
        onProgress(if (durationUs > 0) 0 else null)

        fun submit(ptsUs: Long, draw: () -> Unit) {
            checkActive()
            drain.run()
            history.bindDefaultFramebuffer()
            draw()
            window.setPresentationTime(ptsUs * 1_000)
            window.swapBuffers()
        }

        fun hold(ptsUs: Long) = submit(ptsUs) { pass.draw(history.current()) }

        while (true) {
            checkActive()
            if (!inputDone) {
                val index = decoder.dequeueInputBuffer(0L)
                if (index >= 0) {
                    val size = source.readSampleData(checkNotNull(decoder.getInputBuffer(index)), 0)
                    if (size < 0) {
                        decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        if (source.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) {
                            throw ExportProblem(R.string.error_drm)
                        }
                        val flags = if (source.sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0)
                            MediaCodec.BUFFER_FLAG_PARTIAL_FRAME else 0
                        decoder.queueInputBuffer(index, 0, size, source.sampleTime, flags)
                        source.advance()
                    }
                    lastActivity = SystemClock.elapsedRealtime()
                }
            }
            val index = decoder.dequeueOutputBuffer(info, WAIT_US)
            if (index >= 0) {
                val ptsUs = info.presentationTimeUs
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                val render = info.size > 0 && ptsUs >= 0 && ptsUs > lastDecodedUs
                decoder.releaseOutputBuffer(index, render)
                if (render) {
                    decoderSurface.awaitNewImage(checkActive)
                    val candidate = history.candidate()
                    history.bindFboFor(candidate)
                    copy.draw(decoderSurface.textureId, decoderSurface.getTransformMatrix())
                    val anchor = history.current()
                    val change = if (timeline.hasAnchor) frameAnalysis.compare(anchor, candidate) else FrameChange.Motion
                    var vectors = 0
                    val accepted = timeline.accept(ptsUs, change) { timestamp, weight ->
                        if (weight == null) hold(timestamp) else {
                            if (vectors == 0) vectors = motion.estimate(anchor, candidate)
                            submit(timestamp) {
                                blend.draw(anchor, candidate, vectors, weight, 0.055f, 0.18f, params.motionStrength, 1)
                            }
                        }
                    }
                    if (accepted) {
                        history.promoteCandidate()
                        hold(ptsUs)
                    }
                    if (lastDecodedUs >= 0) lastInterval = ptsUs - lastDecodedUs
                    lastDecodedUs = ptsUs
                    if (durationUs > 0) {
                        val next = (ptsUs.toDouble() / durationUs * 100).toInt().coerceIn(0, 99)
                        if (next > progress) {
                            progress = next
                            onProgress(progress)
                        }
                    }
                }
                if (eos) break
                lastActivity = SystemClock.elapsedRealtime()
            }
            drain.run()
            if (SystemClock.elapsedRealtime() - lastActivity > STALL_MS) throw ExportProblem(R.string.error_timeout)
        }

        if (lastDecodedUs < 0) throw ExportProblem(R.string.error_no_frames)
        timeline.finish { ptsUs, _ -> hold(ptsUs) }
        encoder.signalEndOfInputStream()
        drain.run(endOfStream = true)
        if (drain.frames == 0) throw ExportProblem(R.string.error_no_frames)
        val endUs = ExportTiming.endUs(lastDecodedUs, durationUs, lastInterval, inputFps)
        drain.finishVideo(endUs)
        if (audioFormat != null) {
            val audio = resources.extractor(context, uri)
            audio.selectTrack(audioTrack)
            drain.copyAudio(audio)
        }
        checkActive()
        muxer.stop() // Publication is only allowed after the container is successfully finalized.
        Result(output.width, output.height, rotation, drain.frames, timeline.duplicates)
    }

    private class EncoderDrain(
        private val encoder: MediaCodec,
        private val muxer: MediaMuxer,
        private val audioFormat: MediaFormat?,
        private val checkActive: () -> Unit,
    ) {
        private val info = MediaCodec.BufferInfo()
        private var videoTrack = -1
        private var audioTrack = -1
        var frames = 0
            private set

        fun run(endOfStream: Boolean = false) {
            var lastActivity = SystemClock.elapsedRealtime()
            while (true) {
                checkActive()
                val index = encoder.dequeueOutputBuffer(info, if (endOfStream) WAIT_US else 0)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) return
                        if (SystemClock.elapsedRealtime() - lastActivity > STALL_MS) {
                            throw ExportProblem(R.string.error_timeout)
                        }
                    }
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        check(videoTrack < 0) { "encoder format changed twice" }
                        videoTrack = muxer.addTrack(encoder.outputFormat)
                        if (audioFormat != null) audioTrack = muxer.addTrack(audioFormat)
                        muxer.start()
                        lastActivity = SystemClock.elapsedRealtime()
                    }
                    index >= 0 -> {
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        try {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                check(videoTrack >= 0) { "encoder emitted data before its output format" }
                                info.flags = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()
                                muxer.writeSampleData(videoTrack, checkNotNull(encoder.getOutputBuffer(index)), info)
                                frames++
                            }
                        } finally {
                            encoder.releaseOutputBuffer(index, false)
                        }
                        lastActivity = SystemClock.elapsedRealtime()
                        if (eos) return
                    }
                }
            }
        }

        fun finishVideo(endUs: Long) {
            info.set(0, 0, endUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            muxer.writeSampleData(videoTrack, ByteBuffer.allocateDirect(0), info)
        }

        fun copyAudio(extractor: MediaExtractor) {
            var buffer = ByteBuffer.allocateDirect(256 * 1024)
            while (extractor.sampleTrackIndex >= 0) {
                checkActive()
                val ptsUs = extractor.sampleTime
                val flags = extractor.sampleFlags
                if (flags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) throw ExportProblem(R.string.error_drm)
                // MP4 edit lists can expose negative AAC priming timestamps. Those packets
                // precede the playback timeline; they do not mark the end of the track.
                if (ptsUs < 0) {
                    if (!extractor.advance()) break
                    continue
                }
                if (Build.VERSION.SDK_INT >= 28) {
                    val size = extractor.sampleSize
                    if (size > buffer.capacity()) {
                        require(size <= 16L * 1024 * 1024) { "oversized audio packet" }
                        buffer = ByteBuffer.allocateDirect(size.toInt())
                    }
                }
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                check(size <= buffer.capacity()) { "oversized audio packet" }
                val muxFlags = if (flags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, size, ptsUs, muxFlags)
                if (size > 0) muxer.writeSampleData(audioTrack, buffer, info)
                if (!extractor.advance()) break
            }
        }
    }

    private data class Output(val codec: String, val width: Int, val height: Int, val fps: Int, val bitrate: Int)

    private fun chooseOutput(width: Int, height: Int, rate: Double, limit: Int?): Output {
        val fps = rate.roundToInt().coerceAtLeast(1)
        val scale = if (limit != null) minOf(1.0, limit.toDouble() / minOf(width, height)) else 1.0
        val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
        for (codec in encoders) {
            val caps = runCatching { codec.getCapabilitiesForType(AVC) }.getOrNull() ?: continue
            if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) continue
            val video = caps.videoCapabilities ?: continue
            val w = ((width * scale).toInt() / video.widthAlignment) * video.widthAlignment
            val h = ((height * scale).toInt() / video.heightAlignment) * video.heightAlignment
            if (w <= 0 || h <= 0 || !video.areSizeAndRateSupported(w, h, rate) || !video.areSizeAndRateSupported(w, h, fps.toDouble())) continue
            val bitrate = (w.toLong() * h * fps / 10).coerceIn(600_000, 48_000_000).toInt()
            return Output(codec.name, w, h, fps, video.bitrateRange.clamp(bitrate))
        }
        throw ExportProblem(R.string.error_encoder_support, (width * scale).toInt(), (height * scale).toInt(), fps)
    }

    private class Resources : AutoCloseable {
        private val stack = ArrayDeque<() -> Unit>()
        fun defer(release: () -> Unit) { stack.addFirst(release) }
        fun extractor(context: Context, uri: Uri): MediaExtractor = MediaExtractor().also {
            defer(it::release)
            it.open(context, uri)
        }
        override fun close() {
            for (release in stack) runCatching(release).onFailure { Log.w("FrameInterpolator", "Cleanup failed", it) }
        }
    }

    private companion object {
        const val AVC = "video/avc"
        const val WAIT_US = 10_000L
        const val STALL_MS = 30_000L
    }
}
