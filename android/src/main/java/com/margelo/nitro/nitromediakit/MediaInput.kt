package com.margelo.nitro.nitromediakit

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Media opened for metadata or frames: a local file, or a remote one read in byte ranges. */
internal class MediaInput private constructor(
  val uri: Uri,
  val sizeBytes: Long,
  val format: String,
  val file: File?,
  private val remote: HttpRangeReader?,
) {
  val isRemote get() = remote != null

  fun attach(extractor: MediaExtractor) =
    if (remote != null) {
      extractor.setDataSource(RemoteDataSource(remote))
    } else {
      extractor.setDataSource(requireNotNull(file).path)
    }

  fun attach(retriever: MediaMetadataRetriever) =
    if (remote != null) {
      retriever.setDataSource(RemoteDataSource(remote))
    } else {
      retriever.setDataSource(requireNotNull(file).path)
    }

  /** The platform closes its source with each parser, while the block cache serves several. */
  private class RemoteDataSource(
    private val reader: HttpRangeReader,
  ) : MediaDataSource() {
    override fun getSize() = reader.length

    override fun readAt(
      position: Long,
      buffer: ByteArray,
      offset: Int,
      size: Int,
    ) = reader.readAt(position, buffer, offset, size)

    override fun close() = Unit
  }

  companion object {
    fun local(file: File) =
      MediaInput(Uri.fromFile(file), if (file.exists()) file.length() else 0, file.extension.lowercase(), file, null)

    /** Null when the input is local or has to be downloaded first. */
    suspend fun remote(
      source: String,
      control: PipelineControl,
    ): MediaInput? {
      val uri = Uri.parse(source)
      if (uri.scheme?.lowercase() !in listOf("http", "https")) return null
      return withContext(Dispatchers.IO) {
        HttpRangeReader
          .open(source, control.maxInputBytes, control::check, control::onCancel)
          ?.let { MediaInput(uri, it.length, it.format, null, it) }
      }
    }
  }
}
