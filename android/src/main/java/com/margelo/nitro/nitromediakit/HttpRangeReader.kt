package com.margelo.nitro.nitromediakit

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/** Random access to a remote file in cached blocks, so probing transfers only the parts it needs. */
internal class HttpRangeReader private constructor(
  private val url: URL,
  val length: Long,
  val format: String,
  private val check: () -> Unit,
  private val onCancel: (() -> Unit) -> Closeable,
) {
  private val blocks =
    object : LinkedHashMap<Long, ByteArray>(MAX_BLOCKS, 0.75f, true) {
      override fun removeEldestEntry(eldest: Map.Entry<Long, ByteArray>) = size > MAX_BLOCKS
    }

  /** Fills [size] bytes unless the file ends first; -1 at the end. Native parsers reject short reads. */
  @Synchronized fun readAt(
    position: Long,
    buffer: ByteArray,
    offset: Int,
    size: Int,
  ): Int {
    if (size == 0) return 0
    if (position < 0 || position >= length) return -1
    var copied = 0
    while (copied < size && position + copied < length) {
      val at = position + copied
      val block = blocks.getOrPut(at / BLOCK) { fetch(at / BLOCK) }
      val from = (at % BLOCK).toInt()
      val count = minOf(size - copied, block.size - from)
      block.copyInto(buffer, offset + copied, from, from + count)
      copied += count
    }
    return copied
  }

  private fun fetch(index: Long): ByteArray =
    request(url, index, check, onCancel) { connection ->
      if (connection.responseCode != 206 || totalBytes(connection.getHeaderField("Content-Range")) != length) {
        throw IOException("Remote media changed while it was being read.")
      }
      readBlock(connection, index, length)
    }

  companion object {
    const val BLOCK = 256 * 1024
    private const val MAX_BLOCKS = 16
    private val extensions =
      setOf("mp4", "m4v", "mov", "m4a", "3gp", "mp3", "wav", "aac", "webm", "mkv", "ogg", "flac")
    private val mimeFormats =
      mapOf(
        "video/mp4" to "mp4",
        "video/quicktime" to "mov",
        "video/3gpp" to "3gp",
        "video/webm" to "webm",
        "video/x-matroska" to "mkv",
        "audio/mp4" to "m4a",
        "audio/x-m4a" to "m4a",
        "audio/mpeg" to "mp3",
        "audio/aac" to "aac",
        "audio/wav" to "wav",
        "audio/x-wav" to "wav",
        "audio/ogg" to "ogg",
        "audio/flac" to "flac",
      )

    /** Null when the file is not audio or video, or its server ignores byte ranges. */
    fun open(
      source: String,
      maxBytes: Long,
      check: () -> Unit,
      onCancel: (() -> Unit) -> Closeable,
    ): HttpRangeReader? {
      val url = URL(source)
      val reader =
        try {
          request(url, 0, check, onCancel) { connection ->
            val total = totalBytes(connection.getHeaderField("Content-Range"))
            val format = mediaFormat(connection.contentType, url.path)
            if (connection.responseCode != 206 || total == null || total <= 0 || format == null) {
              null
            } else {
              require(total <= maxBytes) { "Input byte budget exceeded." }
              HttpRangeReader(url, total, format, check, onCancel).also {
                it.blocks[0L] = readBlock(connection, 0, total)
              }
            }
          }
        } catch (error: SocketTimeoutException) {
          // A download would wait for the same silent server again.
          throw error
        } catch (_: IOException) {
          null
        }
      check()
      return reader
    }

    /** `bytes 0-1/12345`; an unknown total is `*`. */
    fun totalBytes(contentRange: String?): Long? =
      contentRange
        ?.takeIf { it.startsWith("bytes ", ignoreCase = true) }
        ?.substringAfterLast('/', "")
        ?.trim()
        ?.toLongOrNull()

    /** Images and playlists are left to the download path. */
    fun mediaFormat(
      contentType: String?,
      path: String?,
    ): String? {
      val mime =
        contentType
          .orEmpty()
          .substringBefore(';')
          .trim()
          .lowercase()
      val extension =
        path
          .orEmpty()
          .substringAfterLast('/')
          .substringAfterLast('.', "")
          .lowercase()
      val known = extension.takeIf { it in extensions }
      return when {
        "mpegurl" in mime -> null
        mime.startsWith("video/") || mime.startsWith("audio/") -> known ?: mimeFormats[mime] ?: extension
        mime in listOf("", "application/octet-stream", "binary/octet-stream", "application/mp4") -> known
        else -> null
      }
    }

    private fun <T> request(
      url: URL,
      index: Long,
      check: () -> Unit,
      onCancel: (() -> Unit) -> Closeable,
      read: (HttpURLConnection) -> T,
    ): T {
      check()
      val connection = url.openConnection() as HttpURLConnection
      connection.connectTimeout = 30_000
      connection.readTimeout = 30_000
      connection.setRequestProperty("Range", "bytes=${index * BLOCK}-${(index + 1) * BLOCK - 1}")
      connection.setRequestProperty("Accept-Encoding", "identity")
      val hook = onCancel { connection.disconnect() }
      var reusable = false
      try {
        return read(connection).also { reusable = it != null }
      } finally {
        hook.close()
        // Servers that ignore ranges answer with the whole file; never drain it.
        if (!reusable) connection.disconnect()
      }
    }

    private fun readBlock(
      connection: HttpURLConnection,
      index: Long,
      length: Long,
    ): ByteArray {
      val bytes = ByteArray(minOf(BLOCK.toLong(), length - index * BLOCK).toInt())
      connection.inputStream.use { input ->
        var count = 0
        while (count < bytes.size) {
          val read = input.read(bytes, count, bytes.size - count)
          if (read < 0) throw EOFException("Remote media ended early.")
          count += read
        }
      }
      return bytes
    }
  }
}
