package com.margelo.nitro.nitromediakit

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class HttpRangeReaderTest {
  private enum class Mode { RANGES, NO_RANGES, CHANGES_SIZE, DROPS_AFTER_FIRST }

  private class Server(
    private val body: ByteArray,
    private val mode: Mode,
    private val type: String = "video/mp4",
  ) : Closeable {
    private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val requests = AtomicInteger()
    val sent = AtomicLong()
    val url = "http://127.0.0.1:${socket.localPort}/clip.mp4"

    init {
      thread(isDaemon = true) {
        while (!socket.isClosed) {
          val client = runCatching { socket.accept() }.getOrNull() ?: break
          thread(isDaemon = true) { runCatching { client.use { serve(it) } } }
        }
      }
    }

    private fun serve(client: Socket) {
      val input = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
      while (true) {
        val lines = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return
        val count = requests.incrementAndGet()
        if (mode == Mode.DROPS_AFTER_FIRST && count > 1) return
        val range =
          lines
            .first { it.startsWith("Range:", ignoreCase = true) }
            .substringAfter("bytes=")
            .trim()
            .split("-")
        val partial = mode != Mode.NO_RANGES
        val from = if (partial) range[0].toInt() else 0
        val to = if (partial) minOf(range[1].toInt(), body.size - 1) else body.size - 1
        val total = if (mode == Mode.CHANGES_SIZE && count > 1) body.size + 1 else body.size
        val head =
          listOfNotNull(
            if (partial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK",
            "Content-Type: $type",
            "Content-Length: ${to - from + 1}",
            if (partial) "Content-Range: bytes $from-$to/$total" else null,
          ).joinToString("\r\n", postfix = "\r\n\r\n")
        val output = client.getOutputStream()
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        for (start in from..to step 16_384) {
          val size = minOf(16_384, to - start + 1)
          output.write(body, start, size)
          sent.addAndGet(size.toLong())
        }
        output.flush()
      }
    }

    override fun close() = socket.close()
  }

  private val body = ByteArray(5 * 1024 * 1024 + 321) { (it * 31 + it / 257).toByte() }
  private var server: Server? = null

  private fun serve(
    mode: Mode,
    type: String = "video/mp4",
  ) = Server(body, mode, type).also { server = it }

  private fun open(
    server: Server,
    maxBytes: Long = Long.MAX_VALUE,
  ) = HttpRangeReader.open(server.url, maxBytes, {}, { Closeable {} })

  @After fun stop() {
    server?.close()
  }

  @Test fun readsAnywhereWithoutTransferringTheWholeFile() {
    val server = serve(Mode.RANGES)
    val reader = requireNotNull(open(server))
    assertEquals(body.size.toLong(), reader.length)
    assertEquals("mp4", reader.format)
    // The header, a read across a block edge, and the short tail.
    for ((position, size) in listOf(0 to 100, HttpRangeReader.BLOCK - 10 to 20, body.size - 50 to 50)) {
      val buffer = ByteArray(size + 4)
      assertEquals(size, reader.readAt(position.toLong(), buffer, 2, size))
      assertArrayEquals(body.copyOfRange(position, position + size), buffer.copyOfRange(2, size + 2))
    }
    val tail = ByteArray(100)
    assertEquals(10, reader.readAt(body.size - 10L, tail, 0, 100))
    assertEquals(-1, reader.readAt(body.size.toLong(), tail, 0, 100))
    assertEquals(0, reader.readAt(0, tail, 0, 0))
    // First, second and last block; repeated reads come from memory.
    assertEquals(3, server.requests.get())
    assertTrue(server.sent.get() < body.size / 4)
  }

  @Test fun leavesOtherResponsesToTheDownloadPath() {
    assertNull(open(serve(Mode.NO_RANGES)))
    server?.close()
    assertNull(open(serve(Mode.RANGES, "image/jpeg")))
    server?.close()
    assertNull(open(requireNotNull(server)))
  }

  @Test fun enforcesTheInputBudgetBeforeReading() {
    val server = serve(Mode.RANGES)
    assertNotNull(open(server, body.size.toLong()))
    try {
      open(server, body.size - 1L)
      fail("Expected the byte budget to be enforced")
    } catch (_: IllegalArgumentException) {
    }
  }

  @Test fun failsInsteadOfMixingVersionsOrReturningShortReads() {
    for (mode in listOf(Mode.CHANGES_SIZE, Mode.DROPS_AFTER_FIRST)) {
      val reader = requireNotNull(open(serve(mode)))
      try {
        reader.readAt(3L * HttpRangeReader.BLOCK, ByteArray(10), 0, 10)
        fail("Expected $mode to fail")
      } catch (_: IOException) {
      }
      server?.close()
    }
  }

  @Test fun parsesTotalsAndMediaTypes() {
    assertEquals(12345L, HttpRangeReader.totalBytes("bytes 0-1/12345"))
    assertNull(HttpRangeReader.totalBytes("bytes 0-1/*"))
    assertNull(HttpRangeReader.totalBytes("12345"))
    assertNull(HttpRangeReader.totalBytes(null))
    assertEquals("mov", HttpRangeReader.mediaFormat("video/mp4", "/a/clip.MOV"))
    assertEquals("mov", HttpRangeReader.mediaFormat("video/quicktime; x=1", "/a/clip"))
    assertEquals("mp4", HttpRangeReader.mediaFormat("application/octet-stream", "/clip.mp4"))
    assertNull(HttpRangeReader.mediaFormat("application/octet-stream", "/v1.2/clip"))
    assertNull(HttpRangeReader.mediaFormat("image/jpeg", "/clip.mp4"))
    assertNull(HttpRangeReader.mediaFormat("audio/mpegurl", "/live.m3u8"))
  }
}
