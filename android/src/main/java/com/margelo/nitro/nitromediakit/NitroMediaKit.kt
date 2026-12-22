package com.margelo.nitro.nitromediakit

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.webkit.MimeTypeMap
import androidx.exifinterface.media.ExifInterface
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.inspector.frame.FrameExtractor
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.facebook.proguard.annotations.DoNotStrip
import com.google.common.util.concurrent.MoreExecutors
import com.margelo.nitro.NitroModules
import com.margelo.nitro.core.Promise
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** No codecs, bitmaps, Surfaces or per-call buffers survive an operation. */
@android.annotation.SuppressLint("UnsafeOptInUsageError")
@DoNotStrip
class NitroMediaKit constructor(
  private val applicationContext: Context,
) : HybridNitroMediaKitSpec() {
  constructor() : this(requireNotNull(NitroModules.applicationContext))

  private val editing by lazy { EditingEngine(this, applicationContext) }

  internal fun videoSource(info: DetectedVideoInfo) =
    VideoSource(
      info.displayWidth,
      info.displayHeight,
      info.fps,
      info.durationMs,
      info.mime,
      info.hdr,
      info.bitrateKbps,
      info.audioTracks,
      info.audioChannels,
      info.audioSampleRate,
      info.bitDepth,
    )

  override fun openMedia(
    uri: String,
    limits: ProcessingLimits?,
  ): Promise<HybridMediaAssetSpec> = editing.openMedia(uri, limits)

  override fun analyzeAudio(
    uri: String,
    options: AudioAnalysisOptions,
  ): Promise<LoudnessAnalysis> = editing.analyzeAudio(uri, options)

  override fun normalizeAudio(
    uri: String,
    options: NormalizeAudioOptions,
  ): Promise<NormalizedAudioResult> = editing.normalizeAudio(uri, options)

  override fun getCapabilities(): Promise<MediaCapabilities> = Promise.async(ioScope) { DeviceCapabilities.get() }

  override fun planExport(
    uri: String,
    options: ExportVideoOptions,
  ): Promise<ExportPlan> = editing.plan(uri, options)

  internal fun planCached(
    uri: String,
    options: ExportVideoOptions,
    source: VideoSource?,
  ): Promise<ExportPlan> = editing.plan(uri, options, source)

  internal fun planLocal(
    file: File,
    options: ExportVideoOptions,
    source: VideoSource? = null,
  ): ExportPlan = editing.planLocal(file, options, source)

  override fun createExport(
    uri: String,
    options: ExportVideoOptions,
    onProgress: ((ExportProgress) -> Unit)?,
  ): HybridExportJobSpec = startExport(uri, options, onProgress)

  internal fun startExport(
    uri: String,
    options: ExportVideoOptions,
    onProgress: ((ExportProgress) -> Unit)?,
    source: VideoSource? = null,
    lease: java.io.Closeable? = null,
    validate: (() -> Unit)? = null,
  ): HybridExportJobSpec = editing.startExport(uri, options, onProgress, source, lease, validate)

  override fun createTimeline(
    clips: Array<TimelineClip>,
    options: ExportVideoOptions,
    onProgress: (
      (ExportProgress) -> Unit
    )?,
  ): HybridExportJobSpec = editing.startTimeline(clips, options, onProgress)

  override fun extractThumbnails(
    uri: String,
    options: ThumbnailBatchOptions,
  ): Promise<ThumbnailBatchResult> = thumbnailBatch(uri, options)

  internal fun thumbnailBatch(
    uri: String,
    options: ThumbnailBatchOptions,
    source: VideoSource? = null,
  ): Promise<ThumbnailBatchResult> = editing.thumbnails(uri, options, source)

  override fun extractAudio(
    uri: String,
    options: ExtractAudioOptions,
  ): Promise<AudioExportResult> = editing.audio(uri, options)

  internal fun execute(
    operation: OperationType,
    input: String?,
    type: MediaType = MediaType.VIDEO,
    control: PipelineControl = PipelineControl(),
    block: suspend (MediaJob) -> MediaInfoResult,
  ): Promise<MediaInfoResult> =
    Promise.async(ioScope) {
      var job: MediaJob? = null
      var success = false
      val owner = currentCoroutineContext().job
      val cancellation = control.onCancel { owner.cancel(CancellationException("Media job interrupted.")) }
      try {
        PipelineControl.register(control)
        control.check()
        job = MediaJob(applicationContext, control)
        val result = block(job)
        control.emit(ExportStage.VALIDATING)
        val committed = job.commit(result)
        success = committed.ok
        if (success) control.emit(ExportStage.COMPLETED, 1.0)
        committed
      } catch (error: Exception) {
        val reason = runCatching { control.check() }.exceptionOrNull() as? Exception ?: error
        makeErrorResult(operation, type, input, error = reason)
      } finally {
        cancellation.close()
        job?.finish(success) ?: control.close()
        PipelineControl.jobs.remove(control.id, control)
      }
    }

  override fun exportVideo(
    video: String,
    options: ExportVideoOptions,
    jobId: String,
    onProgress: (
      (ExportProgress) -> Unit
    )?,
  ): Promise<MediaInfoResult> {
    require(jobId.isNotBlank() && jobId.length <= 128) { "Invalid job ID." }
    val control = PipelineControl(jobId, options.limits, onProgress)
    try {
      PipelineControl.register(control)
    } catch (e: Exception) {
      control.close()
      throw e
    }
    control.emit(ExportStage.QUEUED)
    return execute(OperationType.EXPORTVIDEO, video, control = control) { job ->
      exportResolved(job, job.resolve(video), video, options, OperationType.EXPORTVIDEO)
    }
  }

  override fun cancelJob(jobId: String): Promise<Boolean> =
    Promise.async(ioScope) {
      PipelineControl.jobs[jobId]?.cancel()
        ?: false
    }

  override fun getMediaInfo(inputUri: String): Promise<MediaInfoResult> =
    execute(OperationType.GETMEDIAINFO, inputUri) { job ->
      val (type, media) = reading(job, inputUri) { inspect(it) }
      makeResult(true, OperationType.GETMEDIAINFO, type, inputUri, media = media)
    }

  /** Reads remote media in byte ranges, downloading it only when the server or container needs that. */
  internal suspend fun <T> reading(
    job: MediaJob,
    source: String,
    body: (MediaInput) -> T,
  ): T {
    MediaInput.remote(source, job.control)?.let { remote ->
      try {
        return withContext(Dispatchers.IO) { body(remote) }
      } catch (error: Exception) {
        job.control.check()
        if (error is CancellationException) throw error
      }
    }
    return body(MediaInput.local(job.resolve(source)))
  }

  /** Runs on the remote URL when possible, then on a full copy if the connection or container fails. */
  internal suspend fun <T> withFrames(
    job: MediaJob,
    source: String,
    input: MediaInput,
    body: suspend (Uri) -> T,
  ): T {
    if (input.isRemote) {
      try {
        return body(input.uri)
      } catch (error: Exception) {
        job.control.check()
        if (error is CancellationException) throw error
      }
    }
    return body(Uri.fromFile(job.resolve(source)))
  }

  internal fun inspect(file: File): Pair<MediaType, MediaInfoMedia> = inspect(MediaInput.local(file))

  internal fun inspect(input: MediaInput): Pair<MediaType, MediaInfoMedia> {
    val image = input.file?.let { detectImageInfo(it.path) }
    if (image != null) {
      return MediaType.IMAGE to
        requireNotNull(
          buildMediaInfo(
            durationMs = null,
            width = image.displayWidth.toDouble(),
            height = image.displayHeight.toDouble(),
            fps = null,
            format = image.extension,
            sizeBytes = input.sizeBytes.toDouble(),
            audioTracks = 0.0,
            videoTracks = 0.0,
          ),
        )
    }
    val info =
      try {
        detectVideoInfo(input)
      } catch (videoError: Exception) {
        val (duration, format) = AudioEngine.probe(input)
        return MediaType.AUDIO to
          requireNotNull(
            buildMediaInfo(
              durationMs = duration,
              format = input.format,
              sizeBytes = input.sizeBytes.toDouble(),
              audioTracks = 1.0,
              videoTracks = 0.0,
              codec = format.getString(MediaFormat.KEY_MIME),
              audioChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).toDouble(),
              audioSampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).toDouble(),
            ),
          )
      }
    return MediaType.VIDEO to
      requireNotNull(
        buildMediaInfo(
          durationMs = info.durationMs,
          width = info.displayWidth.toDouble(),
          height = info.displayHeight.toDouble(),
          fps = info.fps.takeIf { it > 0 },
          format = input.format,
          sizeBytes = input.sizeBytes.toDouble(),
          audioTracks = info.audioTracks.toDouble(),
          videoTracks = 1.0,
          codec = info.mime,
          hdr = info.hdr,
          bitDepth =
            info.bitDepth.toDouble().takeIf {
              it >
                0
            },
          bitrateKbps = info.bitrateKbps,
          audioChannels = info.audioChannels.toDouble(),
          audioSampleRate = info.audioSampleRate.toDouble(),
        ),
      )
  }

  internal fun outputResult(
    operation: OperationType,
    input: String?,
    file: File,
    warnings: Array<MediaInfoWarning>? = null,
  ): MediaInfoResult {
    val (type, media) = inspect(file)
    return makeResult(true, operation, type, input, file.path, media = media, warnings = warnings)
  }

  override fun compressMedia(
    inputUri: String,
    options: CompressMediaOptions?,
  ): Promise<MediaInfoResult> =
    execute(OperationType.COMPRESSMEDIA, inputUri) { job ->
      val file = job.resolve(inputUri)
      val resolved = resolveCompressOptions(options)
      val image = detectImageInfo(file.path)
      if (image != null) {
        imagePermits.withPermit { compressImage(inputUri, file.path, image, resolved, job) }
      } else {
        exportResolved(
          job,
          file,
          inputUri,
          basicOptions(
            null,
            null,
            null,
            options?.preset ?: CompressionPreset.AUTO,
            options?.video,
            null,
            options?.preserveMetadata,
            null,
          ),
          OperationType.COMPRESSMEDIA,
        )
      }
    }

  override fun convertImageToVideo(
    image: String,
    duration: Double,
  ): Promise<MediaInfoResult> =
    execute(OperationType.CONVERTIMAGETOVIDEO, image) { job ->
      require(
        duration.isFinite() && duration > 0 && duration <= 86_400,
      ) { "Duration must be in (0, 86400] seconds." }
      val input = job.resolve(image)
      val info = detectImageInfo(input.path) ?: throw UnsupportedMediaException("Input must be an image.")
      val (width, height) = computeScaledDimensions(info.displayWidth, info.displayHeight, 1920)
      val item =
        EditedMediaItem
          .Builder(
            MediaItem
              .Builder()
              .setUri(
                Uri.fromFile(input),
              ).setMimeType("image/${info.extension ?: "jpeg"}")
              .setImageDurationMs(
                kotlin.math.ceil(kotlin.math.ceil(duration * 30) * 1000 / 30).toLong(),
              ).build(),
          ).setFrameRate(30)
          .setEffects(
            Effects(
              emptyList(),
              listOf(
                Presentation.createForWidthAndHeight(
                  width.coerceAtLeast(2) / 2 * 2,
                  height.coerceAtLeast(2) / 2 * 2,
                  Presentation.LAYOUT_SCALE_TO_FIT,
                ),
              ),
            ),
          ).build()
      val output = job.output("mp4")
      transform(listOf(item), output, control = job.control)
      outputResult(OperationType.CONVERTIMAGETOVIDEO, image, output)
    }

  override fun mergeVideos(videos: Array<String>): Promise<MediaInfoResult> =
    execute(OperationType.MERGEVIDEOS, videos.firstOrNull()) { job ->
      require(videos.isNotEmpty()) { "At least one video is required." }
      val files = videos.map { job.resolve(it) }
      val infos = files.map { detectVideoInfo(it.path) }
      val first = infos.first()
      require(
        infos.none {
          it.bitDepth > 8 && !it.hdr
        },
      ) {
        "Merging high-bit-depth SDR cannot guarantee precision on this pipeline; convert inputs with an explicit SDR policy first."
      }
      val audioSource = infos.firstOrNull { it.audioTracks > 0 }
      require(
        infos
          .filter {
            it.audioTracks > 0
          }.all {
            it.audioChannels == audioSource?.audioChannels
          },
      ) { "Merge audio layouts differ; normalize inputs with an explicit stereo policy first." }
      val (width, height) =
        computeScaledDimensions(
          first.displayWidth,
          first.displayHeight,
          maxOf(first.displayWidth, first.displayHeight),
        )
      val presentation =
        Presentation.createForWidthAndHeight(
          width.coerceAtLeast(2) / 2 * 2,
          height.coerceAtLeast(2) / 2 * 2,
          Presentation.LAYOUT_SCALE_TO_FIT,
        )
      val items =
        files.map { file ->
          EditedMediaItem
            .Builder(MediaItem.fromUri(Uri.fromFile(file)))
            .setEffects(Effects(emptyList(), listOf(presentation)))
            .build()
        }
      val hdr = infos.any { it.hdr }
      val mergedSource =
        VideoSource(
          first.displayWidth,
          first.displayHeight,
          infos.maxOf { it.fps },
          infos.sumOf { it.durationMs },
          if (hdr) "video/hevc" else first.mime,
          hdr,
          infos.mapNotNull { it.bitrateKbps }.maxOrNull(),
          infos.maxOf { it.audioTracks },
          infos.maxOf { it.audioChannels },
          first.audioSampleRate,
        )
      val plan =
        ExportPlanner.plan(
          mergedSource,
          basicOptions(null, null, null, CompressionPreset.PRESERVE, null, null, false, null),
          forceEncode = true,
        )
      var output = job.output("mp4")
      val joined =
        if (StreamCopy.canJoin(files)) {
          try {
            transform(
              items,
              output,
              includeAudio = audioSource != null,
              control = job.control,
              plan = plan,
              transmuxVideo = true,
            ).takeIf {
              val actual = detectVideoInfo(output.path)
              kotlin.math.abs(actual.durationMs - mergedSource.durationMs) < 500 &&
                actual.displayWidth == first.displayWidth &&
                actual.displayHeight == first.displayHeight
            }
          } catch (error: Exception) {
            // Unusual timestamps can still defeat a copy; encoding handles them.
            job.control.check()
            if (error is CancellationException) throw error
            null
          }
        } else {
          null
        }
      val exported =
        joined ?: run {
          output = job.output("mp4")
          transform(
            items,
            output,
            videoKbps = plan.bitrateKbps,
            includeAudio = audioSource != null,
            control = job.control,
            plan = plan,
          )
        }
      outputResult(OperationType.MERGEVIDEOS, videos.first(), output)
        .also {
          require(!hdr || it.media?.hdr == true) { "Encoder could not preserve merged HDR output." }
          require(audioSource == null || it.media?.audioChannels == audioSource.audioChannels.toDouble()) {
            "Encoder changed the merged audio channel layout."
          }
        }.copy(
          diagnostics =
            ExportDiagnostics(
              (SystemClock.elapsedRealtime() - job.control.started).toDouble(),
              output.length().toDouble(),
              job.control.peakMemoryBytes,
              if (joined != null) VideoProcessingPath.COPIED else VideoProcessingPath.ENCODED,
              if (audioSource ==
                null
              ) {
                AudioProcessingPath.ABSENT
              } else if (exported.audioConversionProcess ==
                ExportResult.CONVERSION_PROCESS_TRANSMUXED
              ) {
                AudioProcessingPath.COPIED
              } else {
                AudioProcessingPath.ENCODED
              },
              exported.videoMimeType ?: mergedSource.mime,
              plan.estimatedSizeBytes,
              exported.videoFrameCount.toDouble().takeIf { it > 0 && joined == null },
            ),
        )
    }

  override fun splitVideo(
    video: String,
    segments: Array<VideoSegment>,
  ): Promise<MediaInfoResult> =
    execute(OperationType.SPLITVIDEO, video) { job ->
      require(segments.isNotEmpty()) { "At least one segment is required." }
      val file = job.resolve(video)
      val info = detectVideoInfo(file.path)
      segments.forEach { validateSegment(it, info.durationMs) }
      val outputs =
        segments.map { segment ->
          requireNotNull(
            exportResolved(
              job,
              file,
              video,
              basicOptions(segment, null, null, CompressionPreset.PRESERVE, null, null, false, null),
              OperationType.TRIMVIDEO,
              videoSource(info),
            ).outputUri,
          )
        }
      makeResult(true, OperationType.SPLITVIDEO, MediaType.VIDEO, video, segments = outputs.toTypedArray())
    }

  override fun trimVideo(
    video: String,
    segment: VideoSegment,
  ): Promise<MediaInfoResult> =
    execute(OperationType.TRIMVIDEO, video) { job ->
      val file = job.resolve(video)
      exportResolved(
        job,
        file,
        video,
        basicOptions(segment, null, null, CompressionPreset.PRESERVE, null, null, false, null),
        OperationType.TRIMVIDEO,
      )
    }

  private fun validateSegment(
    segment: VideoSegment,
    durationMs: Double,
  ) {
    require(
      segment.startMs.isFinite() &&
        segment.endMs.isFinite() &&
        segment.startMs >= 0 &&
        segment.endMs > segment.startMs &&
        segment.endMs <= durationMs,
    ) {
      "Segments must satisfy 0 <= startMs < endMs <= video duration."
    }
  }

  override fun removeAudio(video: String): Promise<MediaInfoResult> =
    execute(OperationType.REMOVEAUDIO, video) { job ->
      exportResolved(
        job,
        job.resolve(video),
        video,
        basicOptions(null, null, null, CompressionPreset.PRESERVE, null, AudioPolicy.MUTE, false, null),
        OperationType.REMOVEAUDIO,
      )
    }

  override fun extractThumbnail(
    video: String,
    options: ThumbnailOptions?,
  ): Promise<MediaInfoResult> =
    execute(OperationType.EXTRACTTHUMBNAIL, video, MediaType.IMAGE) { job ->
      val timeMs = options?.timeMs ?: 0.0
      val edge = options?.maxLongEdge ?: 1280.0
      val quality = options?.quality ?: 0.9
      require(timeMs.isFinite() && timeMs >= 0) { "timeMs must be finite and nonnegative." }
      require(edge.isFinite() && edge >= 1 && edge <= 8192) { "maxLongEdge must be in [1, 8192]." }
      require(quality.isFinite() && quality in 0.0..1.0) { "quality must be in [0, 1]." }
      val (media, info) = reading(job, video) { it to detectVideoInfo(it) }
      require(timeMs < info.durationMs) { "timeMs must be less than the video duration." }
      val boundedEdge =
        ExportPlanner.imageEdge(
          info.displayWidth,
          info.displayHeight,
          edge.toInt(),
          options?.maxLongEdge != null,
          Runtime.getRuntime().maxMemory(),
        )
      val (width, height) = computeScaledDimensions(info.displayWidth, info.displayHeight, boundedEdge)
      withFrames(job, video, media) { frames ->
        imagePermits.withPermit {
          withContext(frameDispatcher) {
            val extractor =
              FrameExtractor
                .Builder(applicationContext, MediaItem.fromUri(frames))
                .setSeekParameters(
                  if ((options?.precision ?: ThumbnailPrecision.PRECISE) ==
                    ThumbnailPrecision.PRECISE
                  ) {
                    SeekParameters.EXACT
                  } else {
                    SeekParameters.CLOSEST_SYNC
                  },
                ).setEffects(
                  listOf(Presentation.createForWidthAndHeight(width, height, Presentation.LAYOUT_SCALE_TO_FIT)),
                ).build()
            try {
              val future = extractor.getFrame(timeMs.toLong())
              val hook = job.control.onCancel { future.cancel(true) }
              val frame =
                try {
                  suspendCancellableCoroutine<FrameExtractor.Frame> { continuation ->
                    future.addListener({
                      runCatching { future.get() }
                        .onSuccess {
                          if (continuation.isActive) {
                            continuation.resume(
                              it,
                            )
                          }
                        }.onFailure { if (continuation.isActive) continuation.resumeWithException(it) }
                    }, MoreExecutors.directExecutor())
                    continuation.invokeOnCancellation { future.cancel(true) }
                  }
                } finally {
                  hook.close()
                }
              // Keep SDK-owned frames valid for Media3's deduplicated seeks.
              run {
                job.control.check()
                val output = job.output("jpg")
                output.outputStream().use {
                  check(
                    frame.bitmap.compress(
                      Bitmap.CompressFormat.JPEG,
                      (
                        quality *
                          100
                      ).roundToInt(),
                      it,
                    ),
                  )
                }
                outputResult(
                  OperationType.EXTRACTTHUMBNAIL,
                  video,
                  output,
                ).copy(actualTimeMs = frame.presentationTimeMs.toDouble())
              }
            } finally {
              extractor.close()
            }
          }
        }
      }
    }

  override fun deleteGeneratedFile(uri: String): Promise<Boolean> =
    Promise.async(ioScope) {
      MediaJob.deleteOutput(applicationContext, uri)
    }

  override fun watermarkVideo(
    video: String,
    watermark: String,
    options: WatermarkOptions?,
  ): Promise<MediaInfoResult> =
    execute(OperationType.WATERMARKVIDEO, video) { job ->
      exportResolved(
        job,
        job.resolve(video),
        video,
        basicOptions(null, watermark, options, CompressionPreset.PRESERVE, null, null, false, null),
        OperationType.WATERMARKVIDEO,
      )
    }

  internal fun parseColor(value: String): Int {
    require(value.matches(Regex("#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?"))) { "color must be #RRGGBB or #RRGGBBAA." }
    val rgba = value.drop(1).toLong(16)
    return if (value.length ==
      7
    ) {
      (0xFF000000L or rgba).toInt()
    } else {
      ((rgba ushr 8) or ((rgba and 255) shl 24)).toInt()
    }
  }

  internal fun textBitmap(
    text: String,
    fontSize: Float,
    color: Int,
    width: Int,
    height: Int,
  ): Bitmap {
    val paint =
      TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        textSize = fontSize
        typeface =
          android.graphics.Typeface.DEFAULT_BOLD
      }
    var layout: StaticLayout
    do {
      layout =
        StaticLayout.Builder
          .obtain(text, 0, text.length, paint, width.coerceAtLeast(1))
          .setAlignment(Layout.Alignment.ALIGN_NORMAL)
          .setIncludePad(true)
          .build()
      if (layout.height <= height || paint.textSize <= 1f) break
      paint.textSize = (paint.textSize * 0.85f).coerceAtLeast(1f)
    } while (true)
    require(layout.height <= height) { "Watermark cannot fit inside the video." }
    val bitmapWidth =
      kotlin.math
        .ceil(
          (0 until layout.lineCount)
            .maxOf {
              layout.getLineWidth(it)
            }.toDouble(),
        ).toInt()
        .coerceIn(1, width)
    require(bitmapWidth.toLong() * layout.height <= minOf(16_777_216L, Runtime.getRuntime().maxMemory() / 32)) {
      "Watermark exceeds the image memory budget."
    }
    val bitmap = Bitmap.createBitmap(bitmapWidth, layout.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    layout.draw(Canvas(bitmap))
    return bitmap
  }

  /** Media3 owns codec backpressure, frame transforms, timestamps, audio and muxing. */
  internal suspend fun exportResolved(
    job: MediaJob,
    input: File,
    inputUri: String,
    options: ExportVideoOptions,
    operation: OperationType,
    sourceInfo: VideoSource? = null,
  ): MediaInfoResult =
    exportPermits.withPermit {
      exportResolvedOwned(job, input, inputUri, options, operation, sourceInfo)
    }

  private suspend fun exportResolvedOwned(
    job: MediaJob,
    input: File,
    inputUri: String,
    options: ExportVideoOptions,
    operation: OperationType,
    sourceInfo: VideoSource? = null,
  ): MediaInfoResult {
    val info = sourceInfo ?: videoSource(detectVideoInfo(input.path))
    val source = info
    val actualTrim =
      if (options.trim != null &&
        options.trimMode == TrimMode.KEYFRAME
      ) {
        StreamCopy.keyframeRange(input, options.trim, source.durationMs)
      } else {
        options.trim
      }
    val effective = options.copy(trim = actualTrim)
    val plan = ExportPlanner.plan(source, effective)
    DeviceCapabilities.check(plan)
    require(!(source.bitDepth > 8 && !source.hdr && plan.color != ColorPolicy.SDR && !plan.canCopy)) {
      "This device pipeline cannot guarantee high-bit-depth SDR re-encoding; choose sdr conversion explicitly."
    }
    val hidesTrimmedFrames = plan.canCopy && actualTrim != null && options.trimMode == TrimMode.EXACT_COPY
    if ((options.copyPolicy == CopyPolicy.REQUIRE_COPY && !hidesTrimmedFrames) ||
      (
        plan.canCopy &&
          options.audioEdit == null &&
          options.trimMode == TrimMode.KEYFRAME &&
          plan.audio != AudioPolicy.STEREO &&
          options.video?.audioBitrateKbps == null
      )
    ) {
      val output = job.output("mp4")
      StreamCopy.remux(
        input,
        output,
        job.control,
        actualTrim,
        detectVideoInfo(input.path).rotationDegrees,
        audioIndex =
          if (plan.audio ==
            AudioPolicy.MUTE ||
            source.audioTracks == 0
          ) {
            null
          } else {
            0
          },
      )
      return outputResult(operation, inputUri, output).copy(
        actualTrim = actualTrim,
        diagnostics =
          ExportDiagnostics(
            (
              SystemClock.elapsedRealtime() -
                job.control.started
            ).toDouble(),
            output.length().toDouble(),
            job.control.peakMemoryBytes,
            VideoProcessingPath.COPIED,
            if (plan.audio ==
              AudioPolicy.MUTE ||
              source.audioTracks == 0
            ) {
              AudioProcessingPath.ABSENT
            } else {
              AudioProcessingPath.COPIED
            },
            source.mime,
            plan.estimatedSizeBytes,
            null,
          ),
      )
    }
    val videoEffects = mutableListOf<androidx.media3.common.Effect>()
    // Dropped frames should not pay for cropping and scaling.
    if (plan.timing == FrameRatePolicy.CAP) videoEffects.add(CappedFrameRateEffect(plan.fps))
    videoEffects.addAll(OverlayEngine.geometry(source, plan, options.geometry))
    val prepared = OverlayEngine.prepare(this, job, options, plan, includeLegacyWatermark = true)
    when (plan.timing) {
      FrameRatePolicy.PRESERVE, FrameRatePolicy.CAP -> Unit
      FrameRatePolicy.CONSTANT ->
        videoEffects.addAll(
          ConstantFrameRateEffect.create(
            plan.fps,
            (
              plan.durationMs *
                1000
            ).toLong(),
          ),
        )
    }
    try {
      videoEffects.addAll(prepared.effects)
      val audioEffects: List<androidx.media3.common.audio.AudioProcessor> =
        AudioEngine.envelope(options.audioEdit, plan.durationMs) +
          if (plan.audio == AudioPolicy.STEREO && info.audioTracks > 0) {
            listOf(
              ChannelMixingAudioProcessor().apply {
                putChannelMixingMatrix(ChannelMixingMatrix.createForConstantPower(info.audioChannels, 2))
              },
            )
          } else {
            emptyList()
          }
      val media = MediaItem.Builder().setUri(Uri.fromFile(input))
      actualTrim?.let {
        media.setClippingConfiguration(
          MediaItem.ClippingConfiguration
            .Builder()
            .setStartPositionUs((it.startMs * 1000).roundToLong())
            .setEndPositionUs((it.endMs * 1000).roundToLong())
            .setStartsAtKeyFrame(plan.canCopy && options.trimMode == TrimMode.KEYFRAME)
            .build(),
        )
      }
      val item =
        EditedMediaItem
          .Builder(
            media.build(),
          ).setSpeed(
            AudioEngine.speed(options.speed ?: 1.0),
          ).setRemoveAudio(plan.audio == AudioPolicy.MUTE || (options.audioEdit?.trackIndex ?: 0.0) > 0)
          .setEffects(Effects(audioEffects, videoEffects))
          .apply {
            // The decoder discards surplus frames before they reach the GPU. It takes whole rates only.
            if (plan.timing == FrameRatePolicy.CAP && plan.fps % 1 == 0.0) setFrameRate(plan.fps.toInt())
          }.build()
      val output = job.output("mp4")
      val exported =
        try {
          transform(
            listOf(item),
            output,
            videoKbps = if (plan.canCopy) null else plan.bitrateKbps,
            audioKbps =
              if (plan.audio == AudioPolicy.STEREO ||
                options.video?.audioBitrateKbps != null
              ) {
                plan.audioBitrateKbps
              } else {
                null
              },
            includeAudio = plan.audio != AudioPolicy.MUTE && info.audioTracks > 0,
            preserveMetadata =
              options.preserveMetadata ?: false,
            control = job.control,
            plan = plan,
            compositionOverride = AudioEngine.composition(job, item, input, source, effective, plan),
            hideTrimmedFrames = hidesTrimmedFrames,
          )
        } catch (error: ExportException) {
          job.control.check()
          if (!hidesTrimmedFrames || options.copyPolicy == CopyPolicy.REQUIRE_COPY) throw error
          // Media3 refuses to copy some tracks, such as those with non-square pixels.
          return exportResolvedOwned(
            job,
            input,
            inputUri,
            options.copy(trimMode = TrimMode.ACCURATE),
            operation,
            source,
          )
        }
      job.control.emit(ExportStage.VALIDATING)
      val result = outputResult(operation, inputUri, output)
      val warnings = mutableListOf<MediaInfoWarning>()
      options.audioEdit?.let {
        if (it.musicUri != null &&
          (it.volume ?: 1.0) + (it.musicVolume ?: 1.0) > 1.0
        ) {
          warnings.add(
            warning("AUDIO_MIX_HEADROOM", "Combined gains exceed unity; lower levels to avoid clipping."),
          )
        }
      }
      if (result.media?.width != plan.width.toDouble() ||
        result.media.height != plan.height.toDouble()
      ) {
        warnings.add(warning("ENCODER_SIZE_FALLBACK", "Encoder changed the requested output dimensions."))
      }
      if (exported.videoMimeType != null &&
        exported.videoMimeType != plan.mime
      ) {
        warnings.add(warning("ENCODER_CODEC_FALLBACK", "Encoder changed the requested output codec."))
      }
      require(!(info.hdr && plan.color == ColorPolicy.PRESERVE && result.media?.hdr != true)) {
        "Encoder did not preserve HDR; choose sdr conversion explicitly."
      }
      if ((result.media?.audioTracks ?: 0.0) > 0) {
        val expectedChannels =
          if (plan.audio ==
            AudioPolicy.STEREO
          ) {
            2
          } else if (info.audioTracks >
            0
          ) {
            AudioEngine
              .trackFormat(
                input,
                (options.audioEdit?.trackIndex ?: 0.0).toInt(),
              ).getInteger(MediaFormat.KEY_CHANNEL_COUNT)
          } else {
            options.audioEdit?.musicUri?.let {
              AudioEngine
                .probe(
                  job.resolve(it),
                ).second
                .getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            }
              ?: 0
          }
        require(expectedChannels == 0 || result.media?.audioChannels == expectedChannels.toDouble()) {
          "Encoder changed the requested audio channel layout."
        }
      }
      require(plan.color == ColorPolicy.SDR || info.bitDepth <= (result.media?.bitDepth ?: 0.0)) {
        "Encoder reduced the source bit depth; choose SDR explicitly."
      }
      require(plan.color != ColorPolicy.SDR || result.media?.hdr != true) {
        "Export did not produce the requested SDR output."
      }
      require(
        options.trim != null ||
          plan.audio == AudioPolicy.MUTE ||
          info.audioTracks == 0 ||
          (result.media?.audioTracks ?: 0.0) > 0,
      ) { "Export unexpectedly lost the primary audio track." }
      if (options.video?.targetSizeBytes != null &&
        output.length() > options.video.targetSizeBytes
      ) {
        warnings.add(
          warning("TARGET_SIZE_EXCEEDED", "Target size is an estimate; actual encoded output is larger."),
        )
      }
      if (operation == OperationType.COMPRESSMEDIA &&
        output.length() >= input.length()
      ) {
        warnings.add(warning("LIMITED_SAVINGS", "Output is not smaller than the input."))
      }
      if (options.preserveMetadata ==
        true
      ) {
        warnings.add(warning("METADATA_PRESERVE_PARTIAL", "Only supported container metadata is retained."))
      }
      return result.copy(
        actualTrim = actualTrim,
        warnings = warnings.takeIf { it.isNotEmpty() }?.toTypedArray(),
        diagnostics =
          ExportDiagnostics(
            (SystemClock.elapsedRealtime() - job.control.started).toDouble(),
            output.length().toDouble(),
            job.control.peakMemoryBytes,
            when (exported.videoConversionProcess) {
              ExportResult.CONVERSION_PROCESS_TRANSMUXED -> VideoProcessingPath.COPIED
              ExportResult.CONVERSION_PROCESS_TRANSMUXED_AND_TRANSCODED -> VideoProcessingPath.MIXED
              else -> VideoProcessingPath.ENCODED
            },
            if (plan.audio == AudioPolicy.MUTE ||
              info.audioTracks == 0
            ) {
              AudioProcessingPath.ABSENT
            } else if (exported.audioConversionProcess ==
              ExportResult.CONVERSION_PROCESS_TRANSMUXED
            ) {
              AudioProcessingPath.COPIED
            } else {
              AudioProcessingPath.ENCODED
            },
            exported.videoMimeType,
            plan.estimatedSizeBytes,
            exported.videoFrameCount.toDouble().takeIf { it > 0 },
          ),
      )
    } finally {
      prepared.close()
    }
  }

  /** Control stays on Transformer's application looper; the encoder permit excludes I/O/probing. */
  internal suspend fun transform(
    items: List<EditedMediaItem>,
    output: File,
    videoKbps: Int? = null,
    audioKbps: Int? = null,
    includeAudio: Boolean = false,
    preserveMetadata: Boolean = false,
    control: PipelineControl,
    plan: VideoPlan? = null,
    compositionOverride: Composition? = null,
    transmuxVideo: Boolean = false,
    hideTrimmedFrames: Boolean = false,
  ): ExportResult =
    workMutex.withLock {
      control.check()
      withContext(Dispatchers.Main.immediate) {
        var active: Transformer? = null
        val handler = Handler(Looper.getMainLooper())
        var progressTask: Runnable? = null
        var cancellation: java.io.Closeable? = null
        try {
          suspendCancellableCoroutine { continuation ->
            val factory =
              DefaultEncoderFactory
                .Builder(
                  applicationContext,
                ).setEnableFallback(true)
                .setEnableCodecDbLite(true)
            videoKbps?.let {
              factory.setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder().setBitrate(it * 1000).build(),
              )
            }
            audioKbps?.let {
              factory.setRequestedAudioEncoderSettings(
                AudioEncoderSettings.Builder().setBitrate(it * 1000).build(),
              )
            }
            val builder =
              Transformer
                .Builder(
                  applicationContext,
                ).setLooper(Looper.getMainLooper())
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setEncoderFactory(factory.build())
                .setMuxerFactory(MetadataMuxerFactory(preserveMetadata))
                .experimentalSetMp4EditListTrimEnabled(hideTrimmedFrames)
                .setAssetLoaderFactory(
                  DefaultAssetLoaderFactory(
                    applicationContext,
                    DataSourceBitmapLoader
                      .Builder(
                        applicationContext,
                      ).setExecutorService(bitmapExecutor)
                      .setMaximumOutputDimension(1920)
                      .build(),
                  ),
                ).addListener(
                  object : Transformer.Listener {
                    override fun onCompleted(
                      composition: Composition,
                      exportResult: ExportResult,
                    ) {
                      if (continuation.isActive) continuation.resume(exportResult)
                    }

                    override fun onError(
                      composition: Composition,
                      exportResult: ExportResult,
                      exportException: ExportException,
                    ) {
                      if (continuation.isActive) continuation.resumeWithException(exportException)
                    }
                  },
                )
            plan?.let { builder.setVideoMimeType(it.mime) }
            val transformer = builder.build()
            active = transformer
            val poll =
              object : Runnable {
                override fun run() {
                  if (!continuation.isActive) return
                  val holder = ProgressHolder()
                  val state = transformer.getProgress(holder)
                  control.emit(
                    ExportStage.PROCESSING,
                    if (state ==
                      Transformer.PROGRESS_STATE_AVAILABLE
                    ) {
                      holder.progress / 100.0
                    } else {
                      null
                    },
                  )
                  handler.postDelayed(this, 200)
                }
              }
            progressTask = poll
            cancellation =
              control.onCancel {
                handler.post {
                  transformer.cancel()
                  if (continuation.isActive) {
                    continuation.resumeWithException(
                      runCatching { control.check() }.exceptionOrNull()
                        ?: PipelineFailure("CANCELLED", "Media job cancelled."),
                    )
                  }
                }
              }
            try {
              control.check()
              val sequence =
                if (items.isEmpty()) {
                  null
                } else if (includeAudio) {
                  EditedMediaItemSequence.withAudioAndVideoFrom(items)
                } else {
                  EditedMediaItemSequence.withVideoFrom(items)
                }
              val composition =
                compositionOverride
                  ?: Composition
                    .Builder(requireNotNull(sequence))
                    .setHdrMode(
                      if (plan?.color ==
                        ColorPolicy.SDR
                      ) {
                        Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
                      } else {
                        Composition.HDR_MODE_KEEP_HDR
                      },
                    ).setTransmuxVideo(transmuxVideo)
                    .build()
              transformer.start(composition, output.path)
              handler.post(poll)
            } catch (
              e: Exception,
            ) {
              transformer.cancel()
              if (continuation.isActive) continuation.resumeWithException(e)
            }
          }
        } finally {
          cancellation?.close()
          progressTask?.let { handler.removeCallbacks(it) }
          withContext(NonCancellable + Dispatchers.Main.immediate) { active?.cancel() }
        }
      }.also {
        control.check()
        check(output.isFile && output.length() > 0) { "Export produced no media." }
      }
    }

  companion object {
    internal val ioScope = CoroutineScope(Dispatchers.IO)

    // Serial across HybridObject instances: device hardware encoders are scarce.
    private val workMutex = Mutex()

    // Held for a whole export so queued jobs do not all keep decoded overlays in memory.
    internal val exportPermits = Semaphore(1)
    internal val imagePermits = Semaphore(1)
    internal val frameDispatcher by lazy { bitmapExecutor.asCoroutineDispatcher() }
    private val bitmapExecutor =
      MoreExecutors.listeningDecorator(
        Executors.newSingleThreadExecutor { task ->
          Thread(task, "NitroMediaKit.bitmap").apply { isDaemon = true }
        },
      )
  }

  internal fun buildMediaInfo(
    durationMs: Double? = null,
    width: Double? = null,
    height: Double? = null,
    fps: Double? = null,
    format: String? = null,
    sizeBytes: Double? = null,
    audioTracks: Double? = null,
    videoTracks: Double? = null,
    codec: String? = null,
    hdr: Boolean? = null,
    bitDepth: Double? = null,
    bitrateKbps: Double? = null,
    audioChannels: Double? = null,
    audioSampleRate: Double? = null,
  ): MediaInfoMedia? {
    if (
      durationMs == null &&
      width == null &&
      height == null &&
      fps == null &&
      format == null &&
      sizeBytes == null &&
      audioTracks == null &&
      videoTracks == null
    ) {
      return null
    }
    return MediaInfoMedia(
      durationMs = durationMs,
      width = width,
      height = height,
      fps = fps,
      format = format,
      sizeBytes = sizeBytes,
      audioTracks = audioTracks,
      videoTracks = videoTracks,
      codec = codec,
      hdr = hdr,
      bitDepth = bitDepth,
      bitrateKbps = bitrateKbps,
      audioChannels = audioChannels,
      audioSampleRate = audioSampleRate,
    )
  }

  internal fun makeResult(
    ok: Boolean,
    operation: OperationType,
    type: MediaType,
    inputUri: String? = null,
    outputUri: String? = null,
    segments: Array<String>? = null,
    media: MediaInfoMedia? = null,
    warnings: Array<MediaInfoWarning>? = null,
    error: MediaInfoError? = null,
    actualTimeMs: Double? = null,
    diagnostics: ExportDiagnostics? = null,
  ): MediaInfoResult =
    MediaInfoResult(
      ok = ok,
      operation = operation,
      type = type,
      inputUri = inputUri,
      outputUri = outputUri,
      segments = segments,
      media = media,
      warnings = warnings,
      error = error,
      actualTimeMs = actualTimeMs,
      actualTrim = null,
      diagnostics = diagnostics,
    )

  internal fun makeErrorResult(
    operation: OperationType,
    type: MediaType,
    inputUri: String? = null,
    outputUri: String? = null,
    error: Exception,
  ): MediaInfoResult {
    val failure =
      if (error is UnsupportedMediaException) {
        PipelineFailure(
          "UNSUPPORTED_MEDIA",
          error.message ?: "Unsupported media.",
        )
      } else {
        MediaErrors.normalize(error)
      }
    val errorInfo =
      MediaInfoError(
        code = failure.code,
        message = failure.message ?: "Unknown error",
      )
    return makeResult(
      ok = false,
      operation = operation,
      type = type,
      inputUri = inputUri,
      outputUri = outputUri,
      error = errorInfo,
    )
  }

  private class ValidationException(
    message: String,
  ) : IllegalArgumentException(message)

  private class UnsupportedMediaException(
    message: String,
  ) : IllegalArgumentException(message)

  internal data class DetectedImageInfo(
    val width: Int,
    val height: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val rotationDegrees: Int,
    val sizeBytes: Long,
    val extension: String?,
  )

  internal data class DetectedVideoInfo(
    val width: Int,
    val height: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val rotationDegrees: Int,
    val durationMs: Double,
    val fps: Double,
    val sizeBytes: Long,
    val audioTracks: Int,
    val extension: String?,
    val mime: String,
    val hdr: Boolean,
    val bitDepth: Int,
    val bitrateKbps: Double?,
    val audioChannels: Int,
    val audioSampleRate: Int,
  )

  private data class ResolvedCompressOptions(
    val preset: CompressionPreset,
    val preserveMetadata: Boolean,
    val image: CompressImageOptions?,
    val video: CompressVideoOptions?,
  )

  private data class ImageCompressionPlan(
    /** AUTO is resolved from the decoded pixels. */
    val format: CompressImageFormat,
    val jpegQuality: Double,
    val maxLongEdge: Int,
  )

  private fun warning(
    code: String,
    message: String,
  ): MediaInfoWarning = MediaInfoWarning(code = code, message = message)

  private fun resolveCompressOptions(options: CompressMediaOptions?): ResolvedCompressOptions =
    ResolvedCompressOptions(
      preset = options?.preset ?: CompressionPreset.AUTO,
      preserveMetadata = options?.preserveMetadata ?: false,
      image = options?.image,
      video = options?.video,
    )

  internal fun detectImageInfo(localPath: String): DetectedImageInfo? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(localPath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
      return null
    }

    val file = File(localPath)
    val rotationDegrees = readImageRotationDegrees(localPath)
    val isRotated = rotationDegrees == 90 || rotationDegrees == 270
    val displayWidth = if (isRotated) bounds.outHeight else bounds.outWidth
    val displayHeight = if (isRotated) bounds.outWidth else bounds.outHeight

    return DetectedImageInfo(
      width = bounds.outWidth,
      height = bounds.outHeight,
      displayWidth = displayWidth,
      displayHeight = displayHeight,
      rotationDegrees = rotationDegrees,
      sizeBytes = if (file.exists()) file.length() else 0L,
      extension =
        bounds.outMimeType?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
          ?: file.extension.lowercase().takeIf { it.isNotEmpty() && it != "bin" },
    )
  }

  internal fun detectVideoInfo(localPath: String): DetectedVideoInfo =
    detectVideoInfo(MediaInput.local(File(localPath)))

  internal fun detectVideoInfo(input: MediaInput): DetectedVideoInfo {
    var extractor: MediaExtractor? = null
    var retriever: MediaMetadataRetriever? = null
    try {
      val extension = input.format.ifEmpty { null }
      val sizeBytes = input.sizeBytes

      retriever = MediaMetadataRetriever().also { input.attach(it) }
      val durationMs =
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toDoubleOrNull()
          ?: throw UnsupportedMediaException("Unable to read video duration.")
      val rotationDegrees =
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
          ?: 0

      var width =
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
      var height =
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
      var fps: Double? = null
      var mimeType = "video/avc"
      var hdr = false
      var bitDepth = 0
      var bitrate: Double? = null
      var channels = 0
      var sampleRate = 0

      extractor = MediaExtractor().also { input.attach(it) }
      var audioTracks = 0
      var audioBitrate = 0.0
      var hasVideoTrack = false
      for (i in 0 until extractor.trackCount) {
        val format = extractor.getTrackFormat(i)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
        if (mime.startsWith("video/")) {
          if (hasVideoTrack) continue
          hasVideoTrack = true
          mimeType = mime
          val transfer =
            if (format.containsKey(
                MediaFormat.KEY_COLOR_TRANSFER,
              )
            ) {
              format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
            } else {
              0
            }
          hdr = transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG
          val profile =
            if (format.containsKey(
                MediaFormat.KEY_PROFILE,
              )
            ) {
              format.getInteger(MediaFormat.KEY_PROFILE)
            } else {
              0
            }
          bitDepth =
            when {
              hdr -> 10
              mime == "video/hevc" && profile in listOf(2, 4096, 8192) -> 10
              mime == "video/hevc" && profile == 1 -> 8
              mime == "video/avc" && profile == 16 -> 10
              mime == "video/avc" && profile in listOf(1, 2, 4, 8, 65536, 524288) -> 8
              else -> 0
            }
          bitrate =
            if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
              format.getInteger(MediaFormat.KEY_BIT_RATE) /
                1000.0
            } else {
              null
            }
          if ((width ?: 0) <= 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
            width = format.getInteger(MediaFormat.KEY_WIDTH)
          }
          if ((height ?: 0) <= 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
            height = format.getInteger(MediaFormat.KEY_HEIGHT)
          }
          if (fps == null && format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            fps =
              runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() }
                .getOrElse {
                  runCatching {
                    format
                      .getFloat(
                        MediaFormat.KEY_FRAME_RATE,
                      ).toDouble()
                  }.getOrNull()
                }
          }
        } else if (mime.startsWith("audio/")) {
          audioTracks++
          if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
            audioBitrate += format.getInteger(MediaFormat.KEY_BIT_RATE) / 1000.0
          }
          if (audioTracks == 1) {
            channels =
              if (format.containsKey(
                  MediaFormat.KEY_CHANNEL_COUNT,
                )
              ) {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
              } else {
                2
              }
            sampleRate =
              if (format.containsKey(
                  MediaFormat.KEY_SAMPLE_RATE,
                )
              ) {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
              } else {
                44100
              }
          }
        }
      }

      if (!hasVideoTrack) {
        throw UnsupportedMediaException("No video track found in input.")
      }

      if (fps == null || !fps.isFinite() || fps <= 0) {
        val videoIndex =
          (0 until extractor.trackCount).first {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") ==
              true
          }
        extractor.selectTrack(videoIndex)
        val times = mutableListOf<Long>()
        repeat(120) {
          if (extractor.sampleTime >= 0) {
            times.add(extractor.sampleTime)
            extractor.advance()
          }
        }
        val sorted = times.distinct().sorted()
        val gaps = sorted.zipWithNext { x, y -> y - x }.filter { it > 0 }.sorted()
        if (gaps.isNotEmpty()) fps = 1_000_000.0 / gaps[gaps.size / 2]
      }
      require(durationMs.isFinite() && durationMs > 0) { "Invalid video duration." }
      // Many recorders omit the track bitrate; the rest of the file bounds it.
      val averageBitrate = (sizeBytes * 8 / durationMs - audioBitrate).takeIf { it > 0 }
      val safeWidth = requireNotNull(width).also { require(it > 0) { "Invalid video width." } }
      val safeHeight = requireNotNull(height).also { require(it > 0) { "Invalid video height." } }
      val safeFps = fps?.takeIf { it.isFinite() && it > 0 } ?: 0.0
      val normalizedRotation = normalizeRotationDegrees(rotationDegrees)
      val isRotated = normalizedRotation == 90 || normalizedRotation == 270
      val displayWidth = if (isRotated) safeHeight else safeWidth
      val displayHeight = if (isRotated) safeWidth else safeHeight

      return DetectedVideoInfo(
        width = safeWidth,
        height = safeHeight,
        displayWidth = displayWidth,
        displayHeight = displayHeight,
        rotationDegrees = normalizedRotation,
        durationMs = durationMs,
        fps = safeFps,
        sizeBytes = sizeBytes,
        audioTracks = audioTracks,
        extension = extension,
        mime = mimeType,
        hdr = hdr,
        bitDepth = bitDepth,
        bitrateKbps = bitrate?.takeIf { it > 0 } ?: averageBitrate,
        audioChannels = channels,
        audioSampleRate = sampleRate,
      )
    } finally {
      runCatching { extractor?.release() }
      runCatching { retriever?.release() }
    }
  }

  private fun compressImage(
    inputUri: String,
    localPath: String,
    imageInfo: DetectedImageInfo,
    options: ResolvedCompressOptions,
    job: MediaJob,
  ): MediaInfoResult {
    val warnings = mutableListOf<MediaInfoWarning>()
    val plan = resolveImageCompressionPlan(imageInfo, options)
    val imageOptions = options.image
    if (plan.maxLongEdge <
      (imageOptions?.maxLongEdge?.toInt() ?: maxOf(imageInfo.displayWidth, imageInfo.displayHeight))
    ) {
      warnings +=
        warning("IMAGE_SIZE_LIMIT", "Output dimensions are bounded by the preset and image memory budget.")
    }

    if (imageInfo.sizeBytes in 1..(400 * 1024L) &&
      plan.maxLongEdge >= maxOf(imageInfo.displayWidth, imageInfo.displayHeight)
    ) {
      warnings +=
        warning(
          code = "ALREADY_SMALL",
          message = "Input image is already small; compression savings may be limited.",
        )
    }

    val decodeSampleSize =
      ExportPlanner.sampleSize(
        width = imageInfo.width,
        height = imageInfo.height,
        targetLongEdge = plan.maxLongEdge,
      )
    val decodedBitmap =
      if (Build.VERSION.SDK_INT >= 28) {
        val (w, h) = computeScaledDimensions(imageInfo.displayWidth, imageInfo.displayHeight, plan.maxLongEdge)
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(localPath))) { decoder, _, _ ->
          decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
          decoder.setTargetSize(w, h)
        }
      } else {
        BitmapFactory.decodeFile(
          localPath,
          BitmapFactory.Options().apply {
            inSampleSize = decodeSampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
          },
        ) ?: throw UnsupportedMediaException("Unable to decode image input.")
      }

    var orientedBitmap: Bitmap? = null
    var resizedBitmap: Bitmap? = null
    try {
      orientedBitmap =
        if (Build.VERSION.SDK_INT >= 28) {
          decodedBitmap
        } else {
          applyExifOrientation(
            bitmap = decodedBitmap,
            orientation = readImageExifOrientation(localPath),
          )
        }

      val (targetWidth, targetHeight) =
        computeScaledDimensions(
          width = orientedBitmap.width,
          height = orientedBitmap.height,
          maxLongEdge = plan.maxLongEdge,
        )

      resizedBitmap =
        if (
          orientedBitmap.width == targetWidth &&
          orientedBitmap.height == targetHeight
        ) {
          orientedBitmap
        } else {
          Bitmap.createScaledBitmap(orientedBitmap, targetWidth, targetHeight, true)
        }

      val format =
        when {
          plan.format != CompressImageFormat.AUTO -> plan.format
          hasTransparentPixels(resizedBitmap) -> CompressImageFormat.PNG
          else -> CompressImageFormat.JPEG
        }
      if (format == CompressImageFormat.PNG && imageOptions?.quality != null) {
        warnings +=
          warning(
            code = "IMAGE_QUALITY_IGNORED",
            message = "`image.quality` is ignored for PNG output.",
          )
      }

      val outputExt = if (format == CompressImageFormat.PNG) "png" else "jpg"
      val outputFile = job.output(outputExt)

      val encoded =
        FileOutputStream(outputFile).use { output ->
          when (format) {
            CompressImageFormat.PNG ->
              resizedBitmap.compress(
                Bitmap.CompressFormat.PNG,
                100,
                output,
              )

            else -> {
              val qualityInt = (plan.jpegQuality * 100.0).roundToInt().coerceIn(0, 100)
              resizedBitmap.compress(Bitmap.CompressFormat.JPEG, qualityInt, output)
            }
          }
        }

      if (!encoded) {
        throw IOException("Failed to encode compressed image.")
      }

      if (options.preserveMetadata) {
        if (format == CompressImageFormat.PNG) {
          warnings +=
            warning(
              code = "METADATA_PRESERVE_PARTIAL",
              message = "PNG metadata passthrough is not supported on Android; output keeps visual orientation only.",
            )
        } else {
          runCatching { copyExifMetadata(sourcePath = localPath, targetPath = outputFile.absolutePath) }
            .onFailure {
              warnings +=
                warning(
                  code = "METADATA_PRESERVE_FAILED",
                  message = "Unable to preserve EXIF metadata: ${it.message ?: "unknown error"}",
                )
            }
        }
      }

      val outputSizeBytes = if (outputFile.exists()) outputFile.length().toDouble() else null
      val sourceSizeBytes = imageInfo.sizeBytes.toDouble()
      if (sourceSizeBytes > 0.0 && outputSizeBytes != null && outputSizeBytes >= sourceSizeBytes * 0.95) {
        warnings +=
          warning(
            code = "LIMITED_SAVINGS",
            message = "Compressed output is close to source size.",
          )
      }

      val media =
        buildMediaInfo(
          width = targetWidth.toDouble(),
          height = targetHeight.toDouble(),
          format = outputExt,
          sizeBytes = outputSizeBytes,
          audioTracks = 0.0,
          videoTracks = 0.0,
        )

      return makeResult(
        ok = true,
        operation = OperationType.COMPRESSMEDIA,
        type = MediaType.IMAGE,
        inputUri = inputUri,
        outputUri = outputFile.absolutePath,
        media = media,
        warnings = warnings.takeIf { it.isNotEmpty() }?.toTypedArray(),
      )
    } finally {
      if (resizedBitmap != null && resizedBitmap !== orientedBitmap) {
        resizedBitmap.recycle()
      }
      if (orientedBitmap != null && orientedBitmap !== decodedBitmap) {
        orientedBitmap.recycle()
      }
      decodedBitmap.recycle()
    }
  }

  private fun resolveImageCompressionPlan(
    info: DetectedImageInfo,
    options: ResolvedCompressOptions,
  ): ImageCompressionPlan {
    val imageOptions = options.image
    val sourceLongEdge = maxOf(info.displayWidth, info.displayHeight)
    val sizeBytes = info.sizeBytes
    val presetLongEdge =
      when (options.preset) {
        CompressionPreset.AUTO ->
          when {
            sizeBytes <= 1_500_000L -> minOf(sourceLongEdge, 4096)
            sizeBytes <= 5_000_000L -> minOf(sourceLongEdge, 2048)
            else -> minOf(sourceLongEdge, 1600)
          }

        CompressionPreset.PRESERVE -> sourceLongEdge
        CompressionPreset.HIGH -> minOf(sourceLongEdge, 4096)
        CompressionPreset.BALANCED -> minOf(sourceLongEdge, 1920)
        CompressionPreset.SMALL -> minOf(sourceLongEdge, 1280)
      }

    val manualLongEdge =
      imageOptions?.maxLongEdge?.let { value ->
        requirePositiveFinite(value, "image.maxLongEdge")
        require(value <= 8192) { "image.maxLongEdge must not exceed 8192." }
        value.roundToInt()
      }
    val targetLongEdge =
      ExportPlanner.imageEdge(
        info.displayWidth,
        info.displayHeight,
        minOf(
          sourceLongEdge,
          (manualLongEdge ?: presetLongEdge).coerceAtLeast(2),
        ),
        manualLongEdge != null,
        Runtime.getRuntime().maxMemory() / if (Build.VERSION.SDK_INT < 28) 2 else 1,
      )

    val manualQuality =
      imageOptions?.quality?.also { quality ->
        requireFinite(quality, "image.quality")
        if (quality < 0.0 || quality > 1.0) {
          throw ValidationException("`image.quality` must be between 0 and 1.")
        }
      }
    val megapixels = (info.displayWidth.toDouble() * info.displayHeight.toDouble()) / 1_000_000.0
    val presetQuality =
      when (options.preset) {
        CompressionPreset.AUTO ->
          when {
            megapixels <= 2.0 -> 0.86
            megapixels <= 8.0 -> 0.80
            else -> 0.74
          }

        CompressionPreset.PRESERVE -> 1.0
        CompressionPreset.HIGH -> 0.94
        CompressionPreset.BALANCED -> 0.82
        CompressionPreset.SMALL -> 0.72
      }

    return ImageCompressionPlan(
      format = imageOptions?.format ?: CompressImageFormat.AUTO,
      jpegQuality = manualQuality ?: presetQuality,
      maxLongEdge = targetLongEdge,
    )
  }

  private fun computeScaledDimensions(
    width: Int,
    height: Int,
    maxLongEdge: Int,
  ): Pair<Int, Int> {
    val safeWidth = width.coerceAtLeast(1)
    val safeHeight = height.coerceAtLeast(1)
    val sourceLong = maxOf(safeWidth, safeHeight).toDouble()
    val targetLong = maxLongEdge.coerceAtLeast(2).toDouble()
    if (sourceLong <= targetLong) {
      return safeWidth to safeHeight
    }

    val scale = targetLong / sourceLong
    val scaledWidth = maxOf(1, (safeWidth * scale).roundToInt())
    val scaledHeight = maxOf(1, (safeHeight * scale).roundToInt())
    return scaledWidth to scaledHeight
  }

  private fun requireFinite(
    value: Double,
    name: String,
  ) {
    if (!value.isFinite()) {
      throw ValidationException("`$name` must be a finite number.")
    }
  }

  private fun requirePositiveFinite(
    value: Double,
    name: String,
  ) {
    requireFinite(value, name)
    if (value <= 0.0) {
      throw ValidationException("`$name` must be greater than 0.")
    }
  }

  private fun normalizeRotationDegrees(rotation: Int): Int {
    val normalized = ((rotation % 360) + 360) % 360
    return when (normalized) {
      90, 180, 270 -> normalized
      else -> 0
    }
  }

  internal fun readImageExifOrientation(path: String): Int =
    runCatching {
      ExifInterface(path).getAttributeInt(
        ExifInterface.TAG_ORIENTATION,
        ExifInterface.ORIENTATION_NORMAL,
      )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

  private fun readImageRotationDegrees(path: String): Int =
    when (readImageExifOrientation(path)) {
      ExifInterface.ORIENTATION_ROTATE_90,
      ExifInterface.ORIENTATION_TRANSPOSE,
      -> 90

      ExifInterface.ORIENTATION_ROTATE_180,
      ExifInterface.ORIENTATION_FLIP_VERTICAL,
      -> 180

      ExifInterface.ORIENTATION_ROTATE_270,
      ExifInterface.ORIENTATION_TRANSVERSE,
      -> 270

      else -> 0
    }

  internal fun applyExifOrientation(
    bitmap: Bitmap,
    orientation: Int,
  ): Bitmap {
    if (orientation == ExifInterface.ORIENTATION_NORMAL || orientation == ExifInterface.ORIENTATION_UNDEFINED) {
      return bitmap
    }

    val matrix =
      Matrix().apply {
        when (orientation) {
          ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> preScale(-1f, 1f)
          ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
          ExifInterface.ORIENTATION_FLIP_VERTICAL -> preScale(1f, -1f)
          ExifInterface.ORIENTATION_TRANSPOSE -> {
            preScale(-1f, 1f)
            postRotate(270f)
          }

          ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
          ExifInterface.ORIENTATION_TRANSVERSE -> {
            preScale(-1f, 1f)
            postRotate(90f)
          }

          ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
        }
      }

    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
  }

  /** Many opaque images carry an alpha channel, so its presence alone says nothing about content. */
  private fun hasTransparentPixels(bitmap: Bitmap): Boolean {
    if (!bitmap.hasAlpha()) return false
    val row = IntArray(bitmap.width)
    return (0 until bitmap.height).any { y ->
      bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
      row.any { it ushr 24 != 255 }
    }
  }

  private fun copyExifMetadata(
    sourcePath: String,
    targetPath: String,
  ) {
    val sourceExif = ExifInterface(sourcePath)
    val targetExif = ExifInterface(targetPath)
    val tags =
      arrayOf(
        "ApertureValue",
        "Artist",
        "DateTime",
        "DateTimeDigitized",
        "ExposureBiasValue",
        "ExposureMode",
        "ExposureProgram",
        "ExposureTime",
        "Flash",
        "FocalLength",
        "FNumber",
        "GPSAltitude",
        "GPSAltitudeRef",
        "GPSDateStamp",
        "GPSLatitude",
        "GPSLatitudeRef",
        "GPSLongitude",
        "GPSLongitudeRef",
        "GPSProcessingMethod",
        "GPSTimeStamp",
        "ISOSpeedRatings",
        "Make",
        "Model",
        "WhiteBalance",
      )
    for (tag in tags) {
      val value = sourceExif.getAttribute(tag)
      if (!value.isNullOrEmpty()) {
        targetExif.setAttribute(tag, value)
      }
    }
    // Pixel data is already transformed to upright orientation.
    targetExif.setAttribute(
      ExifInterface.TAG_ORIENTATION,
      ExifInterface.ORIENTATION_NORMAL.toString(),
    )
    targetExif.saveAttributes()
  }
}
