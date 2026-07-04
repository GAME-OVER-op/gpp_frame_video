package com.gppfrc.video

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.GLES30
import com.gppfrc.video.gl.BlendProgram
import com.gppfrc.video.gl.DecoderOutputSurface
import com.gppfrc.video.gl.EglCore
import com.gppfrc.video.gl.FrameHistory
import com.gppfrc.video.gl.OesCopyProgram
import com.gppfrc.video.gl.PassProgram
import com.gppfrc.video.gl.WindowSurface
import java.io.File
import java.nio.ByteBuffer

/**
 * Offline video frame-rate up-conversion.
 *
 * Pipeline (all on the GPU, no CPU pixel readback):
 *   MediaExtractor -> MediaCodec decoder -> SurfaceTexture (OES texture)
 *     -> copy into a 2D history texture
 *     -> BlendProgram synthesizes (multiplier-1) intermediate frames
 *     -> real + generated frames rendered into the encoder input surface
 *   MediaCodec encoder -> MediaMuxer (mp4)
 *
 * The intermediate-frame math is the gpp_frc_repo adaptive temporal blend,
 * ported verbatim in [BlendProgram].
 */
class FrameInterpolator(
    private val context: Context,
    private val params: Params,
) {
    data class Params(
        val multiplier: Int = 2,
        val diffThreshold: Float = 0.055f,
        val diffSoftness: Float = 0.18f,
        val motionStrength: Float = 0.85f,
        val blurRadius: Int = 1,
    )

    fun interface ProgressListener {
        fun onProgress(fraction: Float)
    }

    private val timeoutUs = 10_000L

    // Encoder muxing state.
    private lateinit var muxer: MediaMuxer
    private var muxerVideoTrack = -1
    private var muxerAudioTrack = -1
    private var muxerStarted = false

    fun process(inputUri: Uri, outputPath: String, listener: ProgressListener?) {
        val extractor = MediaExtractor()
        context.contentResolver.openFileDescriptor(inputUri, "r").use { pfd ->
            checkNotNull(pfd) { "cannot open input" }
            extractor.setDataSource(pfd.fileDescriptor)
        }

        val videoTrack = selectTrack(extractor, "video/")
        require(videoTrack >= 0) { "no video track found" }
        extractor.selectTrack(videoTrack)
        val inFormat = extractor.getTrackFormat(videoTrack)

        val width = inFormat.getInteger(MediaFormat.KEY_WIDTH)
        val height = inFormat.getInteger(MediaFormat.KEY_HEIGHT)
        val rotation =
            if (inFormat.containsKey(MediaFormat.KEY_ROTATION)) inFormat.getInteger(MediaFormat.KEY_ROTATION) else 0
        val inFps =
            if (inFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) inFormat.getInteger(MediaFormat.KEY_FRAME_RATE) else 30
        val durationUs =
            if (inFormat.containsKey(MediaFormat.KEY_DURATION)) inFormat.getLong(MediaFormat.KEY_DURATION) else 0L
        val outFps = inFps * params.multiplier
        val mime = inFormat.getString(MediaFormat.KEY_MIME) ?: "video/avc"

        // ---- Encoder ----
        val outFormat = MediaFormat.createVideoFormat("video/avc", width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, estimateBitrate(width, height, outFps))
            setInteger(MediaFormat.KEY_FRAME_RATE, outFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        val encoder = MediaCodec.createEncoderByType("video/avc")
        encoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = encoder.createInputSurface()
        encoder.start()

        // ---- EGL / GL ----
        val eglCore = EglCore()
        val windowSurface = WindowSurface(eglCore, inputSurface)
        windowSurface.makeCurrent()

        val copyProgram = OesCopyProgram()
        val passProgram = PassProgram()
        val blendProgram = BlendProgram()
        val decoderOut = DecoderOutputSurface()
        val history = FrameHistory(width, height)

        // ---- Decoder ----
        val decoder = MediaCodec.createDecoderByType(mime)
        decoder.configure(inFormat, decoderOut.surface, null, 0)
        decoder.start()

        // ---- Muxer + optional audio passthrough ----
        muxer = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        if (rotation != 0) muxer.setOrientationHint(rotation)

        val audioExtractor = MediaExtractor()
        var audioFormat: MediaFormat? = null
        context.contentResolver.openFileDescriptor(inputUri, "r").use { pfd ->
            if (pfd != null) {
                audioExtractor.setDataSource(pfd.fileDescriptor)
                val at = selectTrack(audioExtractor, "audio/")
                if (at >= 0) {
                    audioExtractor.selectTrack(at)
                    audioFormat = audioExtractor.getTrackFormat(at)
                }
            }
        }

        val encInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var decoderDone = false
        var prevValid = false
        var prevPtsUs = 0L

        try {
            while (!decoderDone) {
                // Feed compressed samples into the decoder.
                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(timeoutUs)
                    if (inIndex >= 0) {
                        val inBuf = decoder.getInputBuffer(inIndex)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                // Drain decoded frames.
                val outIndex = decoder.dequeueOutputBuffer(encInfo, timeoutUs)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                    outIndex >= 0 -> {
                        val eos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val render = encInfo.size != 0
                        val ptsUs = encInfo.presentationTimeUs
                        decoder.releaseOutputBuffer(outIndex, render)

                        if (render) {
                            decoderOut.awaitNewImage()

                            val curTex = history.pushNew()
                            history.bindFboFor(curTex)
                            copyProgram.draw(decoderOut.textureId, decoderOut.getTransformMatrix())
                            GLES30.glFinish()

                            if (!prevValid) {
                                drainEncoder(encoder, audioFormat, endOfStream = false)
                                history.bindDefaultFramebuffer()
                                passProgram.draw(curTex)
                                windowSurface.setPresentationTime(ptsUs * 1000)
                                windowSurface.swapBuffers()
                                prevValid = true
                            } else {
                                val prevTex = history.previous()
                                for (k in 1 until params.multiplier) {
                                    val t = k.toFloat() / params.multiplier
                                    val midPts = prevPtsUs + ((ptsUs - prevPtsUs) * t).toLong()
                                    drainEncoder(encoder, audioFormat, endOfStream = false)
                                    history.bindDefaultFramebuffer()
                                    blendProgram.draw(
                                        prevTex, curTex, t,
                                        params.diffThreshold, params.diffSoftness,
                                        params.motionStrength, params.blurRadius
                                    )
                                    windowSurface.setPresentationTime(midPts * 1000)
                                    windowSurface.swapBuffers()
                                }
                                drainEncoder(encoder, audioFormat, endOfStream = false)
                                history.bindDefaultFramebuffer()
                                passProgram.draw(curTex)
                                windowSurface.setPresentationTime(ptsUs * 1000)
                                windowSurface.swapBuffers()
                            }

                            prevPtsUs = ptsUs
                            if (durationUs > 0) {
                                listener?.onProgress((ptsUs.toFloat() / durationUs).coerceIn(0f, 1f))
                            }
                        }

                        if (eos) {
                            decoderDone = true
                            encoder.signalEndOfInputStream()
                            drainEncoder(encoder, audioFormat, endOfStream = true)
                        }
                    }
                }
            }

            // Copy the original audio track unchanged (duration is unchanged).
            if (audioFormat != null && muxerAudioTrack >= 0) {
                copyAudio(audioExtractor)
            }
            listener?.onProgress(1f)
        } finally {
            try { decoder.stop() } catch (_: Exception) {}
            decoder.release()
            try { encoder.stop() } catch (_: Exception) {}
            encoder.release()
            history.release()
            decoderOut.release()
            windowSurface.release()
            eglCore.release()
            extractor.release()
            audioExtractor.release()
            if (muxerStarted) {
                try { muxer.stop() } catch (_: Exception) {}
            }
            muxer.release()
        }
    }

    /** Pulls encoded output and writes it to the muxer, starting the muxer when the format is known. */
    private fun drainEncoder(encoder: MediaCodec, audioFormat: MediaFormat?, endOfStream: Boolean) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = encoder.dequeueOutputBuffer(info, if (endOfStream) timeoutUs else 0L)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) return else continue
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                check(!muxerStarted) { "format changed twice" }
                muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                if (audioFormat != null) {
                    muxerAudioTrack = muxer.addTrack(audioFormat)
                }
                muxer.start()
                muxerStarted = true
            } else if (index >= 0) {
                val encoded = encoder.getOutputBuffer(index)!!
                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    info.size = 0
                }
                if (info.size != 0 && muxerStarted) {
                    encoded.position(info.offset)
                    encoded.limit(info.offset + info.size)
                    muxer.writeSampleData(muxerVideoTrack, encoded, info)
                }
                encoder.releaseOutputBuffer(index, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
            }
        }
    }

    private fun copyAudio(audioExtractor: MediaExtractor) {
        audioExtractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        val maxChunk = 256 * 1024
        val buffer = ByteBuffer.allocate(maxChunk)
        val info = MediaCodec.BufferInfo()
        while (true) {
            val size = audioExtractor.readSampleData(buffer, 0)
            if (size < 0) break
            info.offset = 0
            info.size = size
            info.presentationTimeUs = audioExtractor.sampleTime
            info.flags = if ((audioExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0)
                MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            muxer.writeSampleData(muxerAudioTrack, buffer, info)
            audioExtractor.advance()
        }
    }

    private fun selectTrack(extractor: MediaExtractor, prefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) return i
        }
        return -1
    }

    private fun estimateBitrate(width: Int, height: Int, fps: Int): Int {
        val raw = width.toLong() * height.toLong() * fps.toLong()
        val bits = (raw * 0.10).toLong()
        return bits.coerceIn(2_000_000L, 24_000_000L).toInt()
    }
}
