package com.margelo.nitro.nitromediakit

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamCopyTest {
  @Test fun joinsOnlyClipsWhoseFirstFrameIsVisible() {
    assertTrue(StreamCopy.startsVisibly(listOf(0, 133_333, 66_666, 33_333, 100_000)))
    assertFalse("Frames before the edit", StreamCopy.startsVisibly(listOf(-500_000, -466_667, 0)))
    assertFalse("Hidden frames stacked at zero", StreamCopy.startsVisibly(listOf(0, 0, 0, 33_333)))
    assertFalse("Leading frames", StreamCopy.startsVisibly(listOf(0, -33_333, 33_333)))
    assertFalse("Late start", StreamCopy.startsVisibly(listOf(500_000, 533_333)))
    assertFalse(StreamCopy.startsVisibly(emptyList()))
  }
}
