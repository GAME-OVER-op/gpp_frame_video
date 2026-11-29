package com.gppfrc.video

import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.VideoView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class MediaExportTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun exportsVariableRateRotatedVideoAndKeepsExactAacPackets() = withFixture { input, output ->
        val sourceVideo = track(input, "video/")
        val sourceAudio = track(input, "audio/").packets
        val playableAudio = sourceAudio.filter { it.pts >= 0 }
        assertEquals(9, sourceVideo.packets.size)
        assertTrue(sourceVideo.packets.zipWithNext { a, b -> b.pts - a.pts }.toSet().size > 2)
        assertTrue(sourceVideo.rotation in listOf(90, 270))

        for (factor in 2..4) {
            val keepAudio = factor != 3
            val result = FrameInterpolator(context).process(
                Uri.fromFile(input), output.absolutePath,
                FrameInterpolator.Params(multiplier = factor, keepAudio = keepAudio),
            )
            val actual = track(output, "video/")
            val times = sourceVideo.packets.map { it.pts }
            val expected = buildList {
                add(times.first())
                times.zipWithNext { previous, current ->
                    for (step in 1 until factor) add(previous + (current - previous) * step / factor)
                    add(current)
                }
            }
            assertEquals(expected.size, result.frames)
            assertEquals(expected.size, actual.packets.size)
            assertEquals(sourceVideo.rotation, actual.rotation)
            assertTrue("Duration: ${actual.duration}", abs(sourceVideo.duration - actual.duration) <= 1_000)
            expected.zip(actual.packets) { want, have ->
                assertTrue("PTS: expected $want, found ${have.pts}", abs(want - have.pts) <= 200)
            }
            val audio = track(output, "audio/")
            if (keepAudio) {
                assertTrue("Expected playable AAC after priming", playableAudio.isNotEmpty())
                assertEquals(playableAudio.size, audio.packets.size)
                playableAudio.zip(audio.packets) { want, have ->
                    assertTrue("Audio PTS: expected ${want.pts}, found ${have.pts}", abs(want.pts - have.pts) <= 50)
                    assertArrayEquals(want.bytes, have.bytes)
                }
            } else assertTrue(audio.packets.isEmpty())

            MediaMetadataRetriever().apply {
                try {
                    setDataSource(output.absolutePath)
                    val frame = checkNotNull(getFrameAtTime(expected[1], MediaMetadataRetriever.OPTION_CLOSEST))
                    try {
                        assertTrue("Expected a portrait frame", frame.height > frame.width)
                        val colors = (1..7).flatMap { x ->
                            (1..7).map { y -> frame.getPixel(x * frame.width / 8, y * frame.height / 8) }
                        }
                        assertTrue("Frame is monochrome", colors.any {
                            maxOf(Color.red(it), Color.green(it), Color.blue(it)) -
                                minOf(Color.red(it), Color.green(it), Color.blue(it)) > 50
                        })
                    } finally {
                        frame.recycle()
                    }
                } finally {
                    release()
                }
            }
        }
    }

    @Test fun downsizesTheShortEdgeWithoutChangingRotationOrAudio() = withFixture { input, output ->
        val result = FrameInterpolator(context).process(
            Uri.fromFile(input), output.absolutePath,
            FrameInterpolator.Params(maxShortEdge = 48),
        )
        assertEquals(48, minOf(result.width, result.height))
        assertEquals(80, maxOf(result.width, result.height))
        assertEquals(track(input, "video/").rotation, track(output, "video/").rotation)
        assertEquals(track(input, "audio/").packets.count { it.pts >= 0 }, track(output, "audio/").packets.size)
    }

    @Test fun sharedVideoIsImportedAndTheLocalPlayerSurvivesRecreation() = withFixture { input, _ ->
        if (Build.VERSION.SDK_INT < 29) return@withFixture
        val uri = ExportFiles(context).publish(input) {}
        try {
            ActivityScenario.launch<MainActivity>(shareIntent(uri)).use { scenario ->
                await { scenario.checkActivity { it.findViewById<View>(R.id.startButton).isEnabled } }
            }

            val playback = Intent(context, PlaybackActivity::class.java).setData(uri)
            ActivityScenario.launch<PlaybackActivity>(playback).use { scenario ->
                await { scenario.checkActivity { it.findViewById<VideoView>(R.id.video).duration > 0 } }
                scenario.recreate()
                await { scenario.checkActivity { it.findViewById<VideoView>(R.id.video).duration > 0 } }
            }
        } finally {
            context.contentResolver.delete(uri, null, null)
        }
    }

    @Test fun exportButtonStartsTheForegroundServiceAndPublishesAnMp4() = withFixture { input, _ ->
        if (Build.VERSION.SDK_INT < 29) return@withFixture
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val source = ExportFiles(context).publish(input) {}
        var saved: Uri? = null
        try {
            ActivityScenario.launch<MainActivity>(shareIntent(source)).use { scenario ->
                await { scenario.checkActivity { it.findViewById<View>(R.id.startButton).isEnabled } }
                scenario.onActivity { it.findViewById<View>(R.id.startButton).performClick() }
                await(timeoutMs = 45_000) { !ExportService.status.value.isBusy }
                val state = ExportService.status.value
                assertTrue("Expected the foreground export to finish, got $state", state is ExportState.Done)
                val result = state as ExportState.Done
                saved = result.uri
                assertTrue(result.video.frames > 9)
                assertEquals(result, ExportService.latest.value)
                val extractor = MediaExtractor()
                try {
                    extractor.open(context, result.uri)
                    assertTrue(extractor.firstTrack("video/") >= 0)
                    assertTrue(extractor.firstTrack("audio/") >= 0)
                } finally {
                    extractor.release()
                }
                scenario.recreate()
                await { scenario.checkActivity { it.findViewById<View>(R.id.openButton).isShown } }
            }
        } finally {
            saved?.let { context.contentResolver.delete(it, null, null) }
            context.contentResolver.delete(source, null, null)
        }
    }

    @Test fun cancellationReleasesCodecsForAnotherExport() = withFixture { input, output ->
        val engine = FrameInterpolator(context)
        var requested = false
        try {
            engine.process(Uri.fromFile(input), output.absolutePath, FrameInterpolator.Params(), {
                if (requested) throw CancellationException()
            }) { if ((it ?: 0) > 0) requested = true }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertTrue(requested)
        }
        assertTrue(engine.process(Uri.fromFile(input), output.absolutePath, FrameInterpolator.Params()).frames > 1)
    }

    @Test fun cancelledGalleryCopyLeavesNoPendingItem() = withFixture { input, _ ->
        if (Build.VERSION.SDK_INT < 29) return@withFixture
        val files = ExportFiles(context)
        try {
            files.publish(input) { throw CancellationException() }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            val journal = context.getSharedPreferences("export-journal", 0)
            assertTrue(!journal.contains("pending"))
        }
        val uri = files.publish(input) {}
        try {
            assertTrue(context.contentResolver.openInputStream(uri)?.use { it.read() >= 0 } == true)
        } finally {
            context.contentResolver.delete(uri, null, null)
        }
    }

    private data class Packet(val pts: Long, val bytes: ByteArray)
    private data class Track(val duration: Long = 0, val rotation: Int = 0, val packets: List<Packet> = emptyList())

    private fun <T : android.app.Activity> ActivityScenario<T>.checkActivity(check: (T) -> Boolean): Boolean {
        var condition = false
        onActivity { condition = check(it) }
        return condition
    }

    private fun shareIntent(uri: Uri) = Intent(context, MainActivity::class.java).apply {
        action = Intent.ACTION_SEND
        type = "video/mp4"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun await(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            assertTrue("Activity did not become ready", SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(50)
        }
    }

    private fun track(file: File, prefix: String): Track {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val index = extractor.firstTrack(prefix)
            if (index < 0) return Track()
            val format = extractor.getTrackFormat(index)
            extractor.selectTrack(index)
            val buffer = ByteBuffer.allocateDirect(128 * 1024)
            val packets = buildList {
                while (extractor.sampleTrackIndex >= 0) {
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    buffer.position(0)
                    add(Packet(extractor.sampleTime, ByteArray(size).also { buffer.get(it) }))
                    if (!extractor.advance()) break
                }
            }
            return Track(format.getLong(MediaFormat.KEY_DURATION), format.rotation(), packets)
        } finally {
            extractor.release()
        }
    }

    private fun withFixture(test: (File, File) -> Unit) {
        val input = File.createTempFile("fixture", ".mp4", context.cacheDir)
        val output = File.createTempFile("output", ".mp4", context.cacheDir)
        try {
            instrumentation.context.assets.open("rotated-vfr-avc-aac.mp4").use { from ->
                input.outputStream().use { from.copyTo(it) }
            }
            test(input, output)
        } finally {
            output.delete()
            input.delete()
        }
    }
}
