@preconcurrency import AVFoundation
import CoreImage
import Foundation

/// Runs the copy, frame-dropping and rendering paths on the repository fixtures with the Mac's codecs.
enum MediaCopyTests {
  static func run() async throws {
    try planning()
    remoteResponses()
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let job = try MediaJob(control: try PipelineControl(), root: root)
    defer { job.finish(success: false) }
    // One run reports every group, because other macOS versions are only reachable through CI.
    let groups: [(String, (MediaJob) async throws -> Void)] = [
      ("keyframe lookup", { _ in try await keyframes() }), ("exact trim", exactTrim),
      ("trimmed audio in exports", exportedAudio), ("joining", joining),
      ("audio extraction", audio), ("frame routes", frameRoutes),
    ]
    await MediaJob.$current.withValue(job) {
      for (name, body) in groups {
        do { try await body(job) } catch { fail("\(name): \(error)") }
        reported = failures
      }
    }
    if failures > 0 {
      fputs("\(failures) media check(s) failed\n", stderr)
      exit(1)
    }
  }

  private static var failures = 0
  private static var reported = 0
  /// Prints a group's summary only when none of its checks failed.
  private static func passed(_ summary: String) {
    if failures == reported { print("\(summary) passed") }
    reported = failures
  }
  private static func fail(_ message: String, line: UInt = #line) {
    failures += 1
    fputs("MediaCopyTests.swift:\(line): \(message)\n", stderr)
  }
  /// Unlike `precondition`, accepts conditions that throw or suspend.
  private static func expect(
    _ condition: Bool, _ message: String = "Unexpected result", line: UInt = #line
  ) {
    if !condition { fail(message, line: line) }
  }
  private static func fixture(_ name: String) -> AVURLAsset {
    AVURLAsset(url: URL(fileURLWithPath: "test-fixtures/\(name).mp4"))
  }
  private static func video(_ asset: AVAsset) async throws -> AVAssetTrack {
    try await asset.loadTracks(withMediaType: .video)[0]
  }
  private static func seconds(_ value: Double) -> CMTime {
    CMTime(seconds: value, preferredTimescale: 1_000_000)
  }
  private static func range(_ start: Double, _ end: Double) -> CMTimeRange {
    CMTimeRange(start: seconds(start), end: seconds(end))
  }

  private static func planning() throws {
    let source = VideoSource(
      width: 1920, height: 1080, fps: 30, durationMs: 10000, sizeBytes: 10_000_000, audioTracks: 1,
      extensionName: "mp4", mime: "video/avc", hdr: false, bitDepth: 8, bitrateKbps: 8000,
      audioChannels: 2, audioSampleRate: 48000, colorPrimaries: nil, colorTransfer: nil,
      colorMatrix: nil)
    var options = ExportVideoOptions(
      trim: VideoSegment(startMs: 1234, endMs: 5678), trimMode: .exactCopy)
    let exact = try ExportPlanner.plan(source, options: options)
    expect(exact.canCopy && exact.durationMs == 4444)
    options.copyPolicy = .requireCopy
    expect(try ExportPlanner.plan(source, options: options).canCopy)
    options.speed = 2
    PipelineHostTests.rejects { _ = try ExportPlanner.plan(source, options: options) }
    options.copyPolicy = .auto
    expect(try !ExportPlanner.plan(source, options: options).canCopy)
    passed("Swift exact-copy planning: copies alone, encodes with other edits")
  }

  private static func remoteResponses() {
    expect(RemoteMedia.totalBytes("bytes 0-1/12345") == 12345)
    expect(RemoteMedia.totalBytes("bytes 0-1/*") == nil)
    expect(RemoteMedia.totalBytes(nil) == nil && RemoteMedia.totalBytes("12345") == nil)
    expect(RemoteMedia.mediaFormat(mimeType: "video/mp4", pathExtension: "MOV") == "mov")
    expect(RemoteMedia.mediaFormat(mimeType: "video/quicktime", pathExtension: "") == "mov")
    expect(
      RemoteMedia.mediaFormat(mimeType: "application/octet-stream", pathExtension: "mp4") == "mp4")
    expect(
      RemoteMedia.mediaFormat(mimeType: "application/octet-stream", pathExtension: "") == nil)
    expect(RemoteMedia.mediaFormat(mimeType: "image/jpeg", pathExtension: "mp4") == nil)
    expect(
      RemoteMedia.mediaFormat(mimeType: "audio/mpegurl", pathExtension: "m3u8") == nil)
    passed("Swift remote media: range totals and media types")
  }

  private static func keyframes() async throws {
    for name in ["landscape", "motion", "motion-vfr", "voice-low-bitrate"] {
      let asset = fixture(name)
      let track = try await video(asset)
      let duration = try await asset.load(.duration).seconds * 1000
      let requested = VideoSegment(startMs: 733, endMs: 1301)
      let indexed = try await StreamCopy.keyframeRange(
        asset: asset, range: requested, duration: duration)
      let scanned = try StreamCopy.expand(
        requested, duration: duration, segments: try await track.load(.segments),
        keyframes: try StreamCopy.ScannedKeyframes(asset: asset, track: track))
      // Every fixture is one group of pictures.
      expect(indexed.startMs == 0 && abs(indexed.endMs - duration) < 0.001, name)
      expect(
        abs(indexed.startMs - scanned.startMs) < 0.001
          && abs(indexed.endMs - scanned.endMs) < 0.001, name)
    }
    passed("Swift keyframe lookup: index and full scan agree")
  }

  private static func exactTrim(_ job: MediaJob) async throws {
    for name in ["motion", "motion-vfr", "voice-low-bitrate", "hdr-hlg"] {
      let asset = fixture(name)
      let cut = range(0.5, 1.5)
      let composition = AVMutableComposition()
      let track = composition.addMutableTrack(withMediaType: .video, preferredTrackID: 0)!
      try track.insertTimeRange(cut, of: try await video(asset), at: .zero)
      let output = try await copy(composition, track: track, duration: cut.duration, job)
      // The frame already on screen at the cut opens the result, even when it started earlier.
      let all = try decoded(asset, try await video(asset))
      let first = all.lastIndex { $0.time <= 0.5001 }!
      let source = all[first...].filter { $0.time < 1.4999 }
      let result = AVURLAsset(url: output)
      let frames = try decoded(result, try await video(result))
      expect(frames.map(\.hash) == source.map(\.hash), "\(name): wrong frames")
      expect(
        zip(frames, source).allSatisfy { abs($0.time + 0.5 - max($1.time, 0.5)) < 0.001 },
        "\(name): wrong times")
      expect(abs(try await result.load(.duration).seconds - 1) < 0.001, name)
    }
    passed("Swift exact trim: copied frames, times and duration match the source")
  }

  /// Exports copy compressed audio next to the video, so a lost trim would break lip sync.
  private static func exportedAudio(_ job: MediaJob) async throws {
    for name in ["landscape", "voice-low-bitrate"] {
      let asset = fixture(name)
      let cut = range(0.7, 1.7)
      let composition = AVMutableComposition()
      let track = composition.addMutableTrack(withMediaType: .video, preferredTrackID: 0)!
      let sound = composition.addMutableTrack(withMediaType: .audio, preferredTrackID: 0)!
      let source = try await asset.loadTracks(withMediaType: .audio)[0]
      try track.insertTimeRange(cut, of: try await video(asset), at: .zero)
      try sound.insertTimeRange(cut, of: source, at: .zero)
      let result = AVURLAsset(
        url: try await copy(composition, track: track, sound: sound, duration: cut.duration, job))
      let copied = try await result.loadTracks(withMediaType: .audio)[0]
      try compareAudio(result, copied, with: asset, source, from: cut.start.seconds, name)
      let length = try await copied.load(.timeRange).duration.seconds
      print("Swift exported audio: \(name) copied, \(cut.duration.seconds) s became \(length) s")
    }
    passed("Swift exported audio: trimmed packets stay in sync with the video")
  }

  private static func joining(_ job: MediaJob) async throws {
    let clip = fixture("motion")
    expect(try await StreamCopy.canJoin([clip, fixture("motion")]))
    expect(try await !StreamCopy.canJoin([clip, fixture("landscape")]))
    expect(try await !StreamCopy.canJoin([fixture("landscape"), fixture("portrait")]))
    expect(try await !StreamCopy.canJoin([]))
    let duration = try await clip.load(.duration)
    let composition = AVMutableComposition()
    let track = composition.addMutableTrack(withMediaType: .video, preferredTrackID: 0)!
    let source = try await video(clip)
    for index in 0..<2 {
      try track.insertTimeRange(
        CMTimeRange(start: .zero, duration: duration), of: source,
        at: CMTimeMultiply(duration, multiplier: Int32(index)))
    }
    let output = AVURLAsset(
      url: try await copy(composition, track: track, duration: duration + duration, job))
    let joined = try await video(output)
    let frames = try decoded(output, joined).map(\.hash)
    let once = try decoded(clip, source).map(\.hash)
    expect(frames == once + once)
    expect(try await joined.load(.formatDescriptions).count == 1)
    expect(try await joined.load(.segments).count == 1)
    // Hidden frames before a trimmed clip's start would reappear inside a joined file.
    let trimmed = AVMutableComposition()
    let part = trimmed.addMutableTrack(withMediaType: .video, preferredTrackID: 0)!
    try part.insertTimeRange(range(0.5, 1.5), of: source, at: .zero)
    let hidden = AVURLAsset(
      url: try await copy(trimmed, track: part, duration: seconds(1), job))
    expect(try await !StreamCopy.canJoin([hidden, hidden]))
    passed("Swift joining: compatible clips copy into one continuous track")
  }

  private static func audio(_ job: MediaJob) async throws {
    let landscape = fixture("landscape")
    let source = try await landscape.loadTracks(withMediaType: .audio)[0]
    let cut = range(0.25, 1.25)
    expect(try await StreamCopy.canCopyAudio(source, range: cut))
    let delayed = fixture("delayed-audio")
    let late = try await delayed.loadTracks(withMediaType: .audio)[0]
    expect(try await !StreamCopy.canCopyAudio(late, range: range(0, 1)))
    expect(try await StreamCopy.canCopyAudio(late, range: range(0.5, 1)))
    // A clip from the very start has the shortest lead-in: the encoder's own priming.
    for (name, cut) in [
      ("landscape", cut), ("landscape", range(0, 1)), ("voice-low-bitrate", range(0.7, 2.3)),
      ("voice-low-bitrate", range(0, 1)),
    ] {
      let asset = fixture(name)
      let source = try await asset.loadTracks(withMediaType: .audio)[0]
      let composition = AVMutableComposition()
      let track = composition.addMutableTrack(withMediaType: .audio, preferredTrackID: 0)!
      try track.insertTimeRange(cut, of: source, at: .zero)
      let output = try job.output("m4a")
      do {
        try await copyAudio(
          from: composition, track: track, format: try await source.load(.formatDescriptions)[0],
          duration: cut.duration, to: output)
      } catch {
        // The library encodes in this case. Current systems must not need that.
        if #available(macOS 26, *) { throw error }
        print("Swift audio extraction: \(name) needs encoding here: \(error.localizedDescription)")
        continue
      }
      let copied = AVURLAsset(url: output)
      let result = try await copied.loadTracks(withMediaType: .audio)[0]
      let format = try await result.load(.formatDescriptions)[0]
      expect(CMFormatDescriptionGetMediaSubType(format) == kAudioFormatMPEG4AAC, name)
      try compareAudio(copied, result, with: asset, source, from: cut.start.seconds, name)
      let duration = try await copied.load(.duration).seconds
      print(
        "Swift audio extraction: \(name) copied, \(cut.duration.seconds) s became \(duration) s")
    }
    passed("Swift audio extraction: AAC copies keep their timing or are refused")
  }

  private static func frameRoutes(_ job: MediaJob) async throws {
    let asset = fixture("motion")
    let track = try await video(asset)
    let size = try await track.load(.naturalSize)
    func source(hdr: Bool = false) -> VideoSource {
      VideoSource(
        width: size.width, height: size.height, fps: 30, durationMs: 2000, sizeBytes: 7637,
        audioTracks: 0, extensionName: "mp4", mime: "video/avc", hdr: hdr, bitDepth: hdr ? 10 : 8,
        bitrateKbps: 30, audioChannels: 0, audioSampleRate: 0, colorPrimaries: nil,
        colorTransfer: nil, colorMatrix: nil)
    }
    func route(_ options: ExportVideoOptions, hdr: Bool = false) async throws -> FrameRoute {
      try await FrameRoute.choose(
        track: track, source: source(hdr: hdr),
        plan: try ExportPlanner.plan(source(hdr: hdr), options: options), options: options)
    }
    var options = ExportVideoOptions(video: CompressVideoOptions(maxFps: 12))
    expect(try await route(options) == .direct)
    options.video?.maxLongEdge = 96
    expect(try await route(options) == .rendered)
    expect(try await route(options, hdr: true) == .composed)
    options.geometry = VideoGeometry(rotation: 90)
    expect(try await route(options) == .rendered)
    options.video?.frameRatePolicy = .constant
    expect(try await route(options) == .composed)

    // Only frames that survive the cap may be drawn.
    let reader = try AVAssetReader(asset: asset)
    let frames = AVAssetReaderTrackOutput(
      track: track, outputSettings: FrameRenderer.decodedSettings)
    reader.add(frames)
    let url = try job.output("mp4")
    let writer = try AVAssetWriter(outputURL: url, fileType: .mp4)
    let input = AVAssetWriterInput(
      mediaType: .video,
      outputSettings: [
        AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 96, AVVideoHeightKey: 160,
      ])
    writer.add(input)
    var drawn = 0
    let renderer = try FrameRenderer(
      context: CIContext(),
      transform: CGAffineTransform(a: 0, b: 1, c: -1, d: 0, tx: size.height, ty: 0),
      naturalSize: size, width: 96, height: 160, input: .bt709, output: .bt709
    ) { image, _ in
      expect(image.extent == CGRect(x: 0, y: 0, width: size.height, height: size.width))
      drawn += 1
      return image
    }
    expect(reader.startReading() && writer.startWriting())
    writer.startSession(atSourceTime: .zero)
    try await transferSamples(
      reader: reader, writer: writer, pairs: [(frames, input)], duration: 2, maxFps: 12,
      prepareVideo: renderer.render)
    let result = AVURLAsset(url: url)
    let times = try decoded(result, try await video(result)).map(\.time)
    expect(drawn == 24 && times.count == 24, "drew \(drawn), wrote \(times.count)")
    passed("Swift frame routes: selection and capping before drawing")
  }

  /// The copy path used by exports: retimed compressed samples and an explicit session end.
  private static func copy(
    _ asset: AVAsset, track: AVAssetTrack, sound: AVAssetTrack? = nil, duration: CMTime,
    _ job: MediaJob
  ) async throws -> URL {
    let url = try job.output("mp4")
    let reader = try AVAssetReader(asset: asset)
    let writer = try AVAssetWriter(outputURL: url, fileType: .mp4)
    let format = try await track.load(.formatDescriptions)[0]
    let samples = AVAssetReaderTrackOutput(track: track, outputSettings: nil)
    let input = AVAssetWriterInput(mediaType: .video, outputSettings: nil, sourceFormatHint: format)
    reader.add(samples)
    writer.add(input)
    var pairs: [(AVAssetReaderOutput, AVAssetWriterInput)] = [(samples, input)]
    if let sound {
      let packets = AVAssetReaderTrackOutput(track: sound, outputSettings: nil)
      let audio = AVAssetWriterInput(
        mediaType: .audio, outputSettings: nil,
        sourceFormatHint: try await sound.load(.formatDescriptions)[0])
      reader.add(packets)
      writer.add(audio)
      pairs.append((packets, audio))
    }
    expect(reader.startReading() && writer.startWriting())
    writer.startSession(atSourceTime: .zero)
    try await transferSamples(
      reader: reader, writer: writer, pairs: pairs, duration: duration.seconds,
      prepareVideo: { try StreamCopy.rebased($0, format: format) }, endTime: duration)
    return url
  }

  /// Checks that copied audio starts at the cut and matches the source sample for sample.
  private static func compareAudio(
    _ asset: AVAsset, _ track: AVAssetTrack, with original: AVAsset, _ source: AVAssetTrack,
    from start: Double, _ name: String, line: UInt = #line
  ) throws {
    let (copy, rate) = try pcm(asset, track)
    let (all, _) = try pcm(original, source)
    let first = Int((start * rate).rounded())
    let count = min(copy.count, all.count - first)
    guard count > Int(rate / 2) else {
      return fail("\(name): only \(copy.count) samples were copied", line: line)
    }
    func difference(_ shift: Int) -> Float {
      stride(from: 4096, to: count - 4096, by: 7).reduce(0) {
        max($0, abs(copy[$1] - all[first + $1 + shift]))
      }
    }
    guard difference(0) >= 0.005 else { return }
    let shift = (-4096...4096).filter { first + $0 >= 0 }.min { difference($0) < difference($1) }!
    fail(
      "\(name): audio is off by \(difference(0)); \(shift) samples fits best "
        + "(\(difference(shift)))", line: line)
  }

  /// The first channel as presented, after the container's trims.
  private static func pcm(_ asset: AVAsset, _ track: AVAssetTrack) throws -> ([Float], Double) {
    let reader = try AVAssetReader(asset: asset)
    let output = AVAssetReaderTrackOutput(
      track: track,
      outputSettings: [
        AVFormatIDKey: kAudioFormatLinearPCM, AVLinearPCMBitDepthKey: 32,
        AVLinearPCMIsFloatKey: true, AVLinearPCMIsNonInterleaved: false,
      ])
    reader.add(output)
    expect(reader.startReading())
    var samples: [Float] = []
    var rate = 0.0
    while let sample = output.copyNextSampleBuffer() {
      guard let block = CMSampleBufferGetDataBuffer(sample),
        let format = CMSampleBufferGetFormatDescription(sample),
        let stream = CMAudioFormatDescriptionGetStreamBasicDescription(format)?.pointee
      else { continue }
      rate = stream.mSampleRate
      let channels = Int(stream.mChannelsPerFrame)
      var values = [Float](repeating: 0, count: CMBlockBufferGetDataLength(block) / 4)
      _ = values.withUnsafeMutableBytes {
        CMBlockBufferCopyDataBytes(
          block, atOffset: 0, dataLength: $0.count, destination: $0.baseAddress!)
      }
      samples += stride(from: 0, to: values.count, by: channels).map { values[$0] }
    }
    expect(reader.status == .completed)
    return (samples, rate)
  }

  private static func decoded(_ asset: AVAsset, _ track: AVAssetTrack) throws -> [(
    time: Double, hash: Int
  )] {
    let reader = try AVAssetReader(asset: asset)
    let output = AVAssetReaderTrackOutput(
      track: track,
      outputSettings: [
        kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
      ])
    reader.add(output)
    expect(reader.startReading())
    var frames: [(time: Double, hash: Int)] = []
    while let sample = output.copyNextSampleBuffer() {
      guard let image = CMSampleBufferGetImageBuffer(sample) else { continue }
      CVPixelBufferLockBaseAddress(image, .readOnly)
      defer { CVPixelBufferUnlockBaseAddress(image, .readOnly) }
      var hasher = Hasher()
      for plane in 0..<2 {
        let base = CVPixelBufferGetBaseAddressOfPlane(image, plane)!
        for row in 0..<CVPixelBufferGetHeightOfPlane(image, plane) {
          hasher.combine(
            bytes: UnsafeRawBufferPointer(
              start: base + row * CVPixelBufferGetBytesPerRowOfPlane(image, plane),
              count: CVPixelBufferGetWidthOfPlane(image, plane) * (plane + 1)))
        }
      }
      frames.append(
        (CMSampleBufferGetPresentationTimeStamp(sample).seconds, hasher.finalize()))
    }
    expect(reader.status == .completed)
    return frames
  }
}
