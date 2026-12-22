package com.margelo.nitro.nitromediakit

import androidx.media3.common.GlObjectsProvider
import androidx.media3.common.GlTextureInfo
import androidx.media3.effect.GlShaderProgram
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@android.annotation.SuppressLint("UnsafeOptInUsageError")
class CappedFrameRateEffectTest {
  private val provider =
    Proxy.newProxyInstance(
      GlObjectsProvider::class.java.classLoader,
      arrayOf(GlObjectsProvider::class.java),
    ) { _, _, _ -> error("Frame cap must not allocate GL objects") } as GlObjectsProvider

  @Test fun thirtyFpsIsActuallyReducedToTwentyFour() = checkCap(30.0, 24.0, 30, 24)

  @Test fun fractionalCapRetainsOriginalPresentationTimes() = checkCap(60.0, 23.5, 600, 235)

  /** Containers floor times to microseconds, and Media3 drops surplus frames in the decoder first. */
  @Test fun truncatedTimesAndEarlyDroppingKeepTheRequestedRate() {
    for ((sourceFps, cap) in listOf(
      60.0 to 30,
      60_000 / 1001.0 to 30,
      120.0 to 30,
      50.0 to 25,
      30.0 to 24,
      240.0 to 60,
    )) {
      val count = (sourceFps * 20).roundToInt()
      val expected = ceil(((count - 1) / sourceFps) * cap - 0.001).toInt()
      val source = (0 until count).map { floor(it * 1_000_000L / sourceFps).toLong() }
      checkCap(source, cap.toDouble(), expected, 1)
      checkCap(decoderDrops(source, cap), cap.toDouble(), expected, 1)
    }
  }

  /** The rule used by Media3's ExoAssetLoaderVideoRenderer for EditedMediaItem.setFrameRate. */
  private fun decoderDrops(
    times: List<Long>,
    fps: Int,
  ): List<Long> {
    var next = Long.MIN_VALUE
    return times.filter { time ->
      (time >= next).also { if (it) next = (if (next == Long.MIN_VALUE) time else next) + 1_000_000 / fps }
    }
  }

  private fun checkCap(
    sourceFps: Double,
    cap: Double,
    count: Int,
    expected: Int,
  ) = checkCap((0 until count).map { (it * 1_000_000 / sourceFps).roundToLong() }, cap, expected)

  private fun checkCap(
    source: List<Long>,
    cap: Double,
    expected: Int,
    tolerance: Int = 0,
  ) {
    val count = source.size
    val program = CappedFrameRateEffect.Program(cap)
    val times = mutableListOf<Long>()
    val released = mutableListOf<Int>()
    var ended = false
    program.setInputListener(
      object : GlShaderProgram.InputListener {
        override fun onInputFrameProcessed(texture: GlTextureInfo) {
          released.add(texture.texId)
        }
      },
    )
    program.setOutputListener(
      object : GlShaderProgram.OutputListener {
        override fun onOutputFrameAvailable(
          texture: GlTextureInfo,
          time: Long,
        ) {
          times.add(time)
          program.releaseOutputFrame(texture)
        }

        override fun onCurrentOutputStreamEnded() {
          ended = true
        }
      },
    )
    source.forEachIndexed {
      index,
      time,
      ->
      program.queueInputFrame(provider, GlTextureInfo(index + 1, -1, -1, 16, 16), time)
    }
    program.signalEndOfCurrentInputStream()
    assertEquals("$count frames at $cap", expected.toDouble(), times.size.toDouble(), tolerance.toDouble())
    assertTrue(source.containsAll(times))
    assertEquals(count, released.distinct().size)
    assertTrue(ended)
    program.flush()
    program.queueInputFrame(provider, GlTextureInfo(1000, -1, -1, 16, 16), 0)
    assertEquals(0L, times.last())
  }
}
