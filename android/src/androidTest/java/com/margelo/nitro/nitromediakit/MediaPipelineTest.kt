package com.margelo.nitro.nitromediakit

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.margelo.nitro.JNIOnLoad
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MediaPipelineTest {
  private lateinit var kit: NitroMediaKit
  private val generated = mutableListOf<String>()
  private val inputs = mutableListOf<File>()

  @Before fun initializeNitro() {
    JNIOnLoad.initializeNativeNitro()
    kit = NitroMediaKit(InstrumentationRegistry.getInstrumentation().targetContext)
  }

  private fun fixture(name: String): String {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val file = File(instrumentation.targetContext.cacheDir, "fixture-$name.mp4")
    instrumentation.context.assets
      .open("$name.mp4")
      .use { input -> file.outputStream().use { input.copyTo(it) } }
    inputs.add(file)
    return file.path
  }

  /** The library's own helper is internal, and these tests build in the example app's module. */
  private fun options(
    trim: VideoSegment? = null,
    watermark: String? = null,
    watermarkOptions: WatermarkOptions? = null,
    preset: CompressionPreset? = null,
    video: CompressVideoOptions? = null,
    audio: AudioPolicy? = null,
    preserveMetadata: Boolean? = null,
    limits: ProcessingLimits? = null,
  ) = ExportVideoOptions(
    trim = trim,
    trimMode = null,
    copyPolicy = null,
    geometry = null,
    overlays = null,
    subtitles = null,
    audioEdit = null,
    speed = null,
    watermark = watermark,
    watermarkOptions = watermarkOptions,
    preset = preset,
    video = video,
    audio = audio,
    preserveMetadata = preserveMetadata,
    limits = limits,
  )

  private fun output(result: MediaInfoResult): String {
    assertTrue(result.error?.message, result.ok)
    return requireNotNull(result.outputUri).also { generated.add(it) }
  }

  @After fun clean() =
    runBlocking {
      if (!::kit.isInitialized) return@runBlocking
      generated.forEach { kit.deleteGeneratedFile(it).await() }
      inputs.forEach { it.delete() }
    }

  @Test fun watermarkChangesFramesAndPreservesAudioAndRotation() =
    runBlocking {
      for (name in listOf("landscape", "portrait")) {
        val result =
          kit
            .watermarkVideo(
              fixture(name),
              "VISIBLE",
              WatermarkOptions(WatermarkPosition.TOP_LEFT, 20.0, "#FFFFFFFF", 1.0, 8.0),
            ).await()
        val path = output(result)
        assertEquals(1.0, result.media?.audioTracks)
        assertEquals(if (name == "portrait") 180.0 else 320.0, result.media?.width)
        assertEquals(if (name == "portrait") 320.0 else 180.0, result.media?.height)
        assertEquals(10.0, requireNotNull(result.media?.fps), 0.05)
        for (index in 0 until 20) {
          val extracted =
            kit
              .extractThumbnail(
                path,
                ThumbnailOptions(index * 100.0, null, 1.0, ThumbnailPrecision.PRECISE),
              ).await()
          val thumbnail = output(extracted)
          assertEquals(index * 100.0, requireNotNull(extracted.actualTimeMs), 1.0)
          val bitmap = requireNotNull(BitmapFactory.decodeFile(thumbnail))
          try {
            var whitePixels = 0
            for (y in 0 until bitmap.height) {
              for (x in 0 until bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                if (android.graphics.Color.red(pixel) > 180 &&
                  android.graphics.Color.green(pixel) > 180 &&
                  android.graphics.Color.blue(pixel) > 180
                ) {
                  whitePixels++
                }
              }
            }
            assertTrue("Watermark missing at frame $index", whitePixels > 50)
          } finally {
            bitmap.recycle()
          }
        }
      }
    }

  private fun videoTimes(path: String): List<Long> {
    val extractor = android.media.MediaExtractor()
    return try {
      extractor.setDataSource(path)
      val track =
        (0 until extractor.trackCount).first {
          extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") ==
            true
        }
      extractor.selectTrack(track)
      buildList {
        while (extractor.sampleTime >= 0) {
          add(extractor.sampleTime)
          extractor.advance()
        }
      }.sorted()
    } finally {
      extractor.release()
    }
  }

  @Test fun combinedExportHasConstantTimingAndPreservesMonoAudio() =
    runBlocking {
      val result =
        kit
          .exportVideo(
            fixture("landscape"),
            options(
              VideoSegment(500.0, 1500.0),
              "VISIBLE",
              WatermarkOptions(WatermarkPosition.TOP_LEFT, 12.0, "#FFFFFFFF", 1.0, 4.0),
              CompressionPreset.HIGH,
              CompressVideoOptions(
                160.0,
                20.0,
                null,
                null,
                null,
                VideoCodec.H264,
                ColorPolicy.SDR,
                FrameRatePolicy.CONSTANT,
                null,
              ),
              AudioPolicy.PRESERVE,
              false,
              null,
            ),
            "combined-regression",
            null,
          ).await()
      val path = output(result)
      assertEquals(160.0, result.media?.width)
      assertEquals(1.0, result.media?.audioChannels)
      assertEquals(VideoProcessingPath.ENCODED, result.diagnostics?.videoPath)
      val times = videoTimes(path)
      assertEquals(20, times.size)
      times.forEachIndexed { index, time -> assertEquals(index * 50_000.0, (time - times.first()).toDouble(), 100.0) }
    }

  @Test fun watermarkPreservesVariablePresentationTimes() =
    runBlocking {
      val source = fixture("motion-vfr")
      val result = output(kit.watermarkVideo(source, "VFR", null).await())
      val before = videoTimes(source)
      val after = videoTimes(result)
      assertEquals(before.size, after.size)
      before.zip(after).forEach { (a, b) ->
        assertEquals((a - before.first()).toDouble(), (b - after.first()).toDouble(), 100.0)
      }
    }

  @Test fun compressionStripsLocationUnlessExplicitlyPreserved() =
    runBlocking {
      fun location(path: String): String? {
        val reader = android.media.MediaMetadataRetriever()
        try {
          reader.setDataSource(path)
          return reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_LOCATION)
        } finally {
          reader.release()
        }
      }
      val source = fixture("landscape")
      assertNotNull("Fixture must contain GPS metadata", location(source))
      val stripped = output(kit.compressMedia(source, null).await())
      assertNull("Default export must strip GPS metadata", location(stripped))
      val preserved = output(kit.compressMedia(source, CompressMediaOptions(null, true, null, null)).await())
      assertNotNull("Explicit metadata preservation must retain supported GPS metadata", location(preserved))
    }

  @Test fun imageVideoAndMixedOrientationMerge() =
    runBlocking {
      val instrumentation = InstrumentationRegistry.getInstrumentation()
      val image = File(instrumentation.targetContext.cacheDir, "fixture-photo.png")
      instrumentation.context.assets
        .open("photo.png")
        .use { input -> image.outputStream().use { input.copyTo(it) } }
      inputs.add(image)
      val converted = kit.convertImageToVideo(image.path, 0.01).await()
      val path = output(converted)
      assertTrue(requireNotNull(converted.media?.durationMs) > 0)
      assertEquals(0.0, converted.media?.audioTracks)
      val merged = kit.mergeVideos(arrayOf(fixture("landscape"), fixture("portrait"), path)).await()
      output(merged)
      assertEquals(320.0, merged.media?.width)
      assertEquals(180.0, merged.media?.height)
      assertEquals(1.0, merged.media?.audioTracks)
      assertEquals(4033.0, requireNotNull(merged.media?.durationMs), 150.0)
      assertTrue(
        kit
          .getMediaInfo(
            android.net.Uri
              .fromFile(File(path))
              .toString(),
          ).await()
          .ok,
      )
    }

  @Test fun compressionStaysWithinSourceBitrate() =
    runBlocking {
      val source = fixture("voice-low-bitrate")
      val sourceKbps =
        requireNotNull(
          kit
            .getMediaInfo(source)
            .await()
            .media
            ?.bitrateKbps,
        )
      for (preset in listOf(CompressionPreset.AUTO, CompressionPreset.HIGH, CompressionPreset.BALANCED)) {
        val result = kit.compressMedia(source, CompressMediaOptions(preset, null, null, null)).await()
        output(result)
        // Rate control needs some room on a three-second clip.
        assertTrue("$preset", requireNotNull(result.media?.bitrateKbps) < sourceKbps * 1.25)
        assertEquals(16_000.0, result.media?.audioSampleRate)
      }
    }

  @Test fun lowRateAudioEncodesAtTheDefaultBitrate() =
    runBlocking {
      val source = fixture("voice-low-bitrate")
      val audio = kit.extractAudio(source, ExtractAudioOptions(null, null, 192.0)).await()
      generated.add(audio.outputUri)
      assertEquals(16_000.0, audio.sampleRate, 0.0)
      assertEquals(1.0, audio.channels, 0.0)
      val stereo = kit.exportVideo(source, options(audio = AudioPolicy.STEREO), "low-rate-stereo", null).await()
      output(stereo)
      assertEquals(2.0, stereo.media?.audioChannels)
    }

  @Test fun exactCopyTrimsHideExtraFramesWithoutEncoding() =
    runBlocking {
      val exact =
        options(trim = VideoSegment(500.0, 1500.0))
          .copy(trimMode = TrimMode.EXACT_COPY, copyPolicy = CopyPolicy.REQUIRE_COPY)
      val result = kit.exportVideo(fixture("landscape"), exact, "exact-copy", null).await()
      output(result)
      assertEquals(VideoProcessingPath.COPIED, result.diagnostics?.videoPath)
      assertEquals(1000.0, requireNotNull(result.media?.durationMs), 60.0)
    }

  @Test fun matchingClipsJoinWithoutEncoding() =
    runBlocking {
      val clip = fixture("landscape")
      val joined = kit.mergeVideos(arrayOf(clip, clip)).await()
      output(joined)
      assertEquals(VideoProcessingPath.COPIED, joined.diagnostics?.videoPath)
      assertEquals(4000.0, requireNotNull(joined.media?.durationMs), 150.0)
      val mixed = kit.mergeVideos(arrayOf(clip, fixture("portrait"))).await()
      output(mixed)
      assertEquals(VideoProcessingPath.ENCODED, mixed.diagnostics?.videoPath)
    }

  @Test fun aacExtractionKeepsTheSourceBitrate() =
    runBlocking {
      val source = fixture("voice-low-bitrate")
      val trim = VideoSegment(500.0, 2500.0)
      val copied = kit.extractAudio(source, ExtractAudioOptions(null, trim, null)).await()
      generated.add(copied.outputUri)
      val encoded = kit.extractAudio(source, ExtractAudioOptions(null, trim, 192.0)).await()
      generated.add(encoded.outputUri)
      assertEquals(2000.0, copied.durationMs, 70.0)
      assertEquals(16_000.0, copied.sampleRate, 0.0)
      assertTrue(copied.sizeBytes < encoded.sizeBytes)
    }

  @Test fun imageWorkFinishesWhileAnExportIsRunning() =
    runBlocking {
      val source = fixture("voice-low-bitrate")
      val started = CompletableDeferred<Unit>()
      val export =
        kit.exportVideo(source, options(watermark = "BUSY"), "busy-export") { progress ->
          if (progress.stage == ExportStage.PROCESSING) started.complete(Unit)
        }
      val exported = async(Dispatchers.IO) { export.await() }
      withTimeout(60_000) { started.await() }
      val photo = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "busy.png")
      inputs.add(photo)
      val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
      photo.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
      output(withTimeout(60_000) { kit.compressMedia(photo.path, null).await() })
      assertFalse("Image compression waited for the export", exported.isCompleted)
      output(exported.await())
    }

  @Test fun autoImageFormatFollowsPixelsNotTheAlphaChannel() =
    runBlocking {
      for (hasHole in listOf(false, true)) {
        val bitmap = Bitmap.createBitmap(301, 301, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(200, 50, 25))
        if (hasHole) for (x in 290 until 294) for (y in 5 until 9) bitmap.setPixel(x, y, Color.TRANSPARENT)
        val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "alpha-$hasHole.png")
        inputs.add(file)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue("Input needs an alpha channel", BitmapFactory.decodeFile(file.path).hasAlpha())
        // An uneven reduction must not turn opaque edges translucent.
        for (edge in listOf(null, 97.0)) {
          val options = CompressMediaOptions(null, null, CompressImageOptions(null, null, edge), null)
          val result = kit.compressMedia(file.path, options).await()
          output(result)
          assertEquals(if (hasHole) "png" else "jpg", result.media?.format)
        }
      }
    }

  @Test fun trimMuteCompressAndInvalidRange() =
    runBlocking {
      val source = fixture("landscape")
      val trim = kit.trimVideo(source, VideoSegment(250.0, 1250.0)).await()
      output(trim)
      assertEquals(1000.0, requireNotNull(trim.media?.durationMs), 150.0)
      val mute = kit.removeAudio(source).await()
      output(mute)
      assertEquals(0.0, mute.media?.audioTracks)
      val compressed = kit.compressMedia(source, null).await()
      output(compressed)
      assertEquals(1.0, compressed.media?.audioTracks)
      assertFalse(kit.trimVideo(source, VideoSegment(Double.NaN, 1000.0)).await().ok)
      try {
        kit.deleteGeneratedFile(source).await()
        fail("Input must not be deletable")
      } catch (
        _: IllegalArgumentException,
      ) {
        assertTrue(File(source).exists())
      }
    }
}
