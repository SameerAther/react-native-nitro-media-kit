@preconcurrency import AVFoundation
import Foundation

/// Compressed-sample lookups, compatibility checks and retiming. Nothing here decodes video.
enum StreamCopy {
  // MARK: Keyframes

  /// Expands a range to the surrounding keyframes, using the sample index when the container has one.
  static func keyframeRange(asset: AVAsset, range: VideoSegment, duration: Double) async throws
    -> VideoSegment
  {
    guard range.startMs.isFinite, range.endMs.isFinite, range.startMs >= 0,
      range.endMs > range.startMs, range.endMs <= duration
    else { throw MediaJob.error("Invalid trim range.") }
    guard let track = try await asset.loadTracks(withMediaType: .video).first else {
      throw MediaJob.error("No video track.")
    }
    let keyframes: Keyframes
    if #available(iOS 16, macOS 13, *), try await track.load(.canProvideSampleCursors) {
      keyframes = IndexedKeyframes(track: track)
    } else {
      keyframes = try ScannedKeyframes(asset: asset, track: track)
    }
    return try expand(
      range, duration: duration, segments: try await track.load(.segments), keyframes: keyframes)
  }

  /// Samples carry the file's own clock. Edit lists map it to the visible timeline used by callers.
  static func expand(
    _ range: VideoSegment, duration: Double, segments: [AVAssetTrackSegment], keyframes: Keyframes
  ) throws -> VideoSegment {
    let visible = segments.filter { !$0.isEmpty && $0.timeMapping.source.duration > .zero }
    var start = 0.0
    var end = duration
    for segment in visible.reversed() {
      let map = SegmentClock(segment)
      guard map.targetStart <= range.startMs else { continue }
      let limit = map.source(min(range.startMs, map.targetEnd))
      if let time = try keyframes.last(atOrBefore: limit), time >= map.sourceStart - 0.001 {
        start = max(0, map.target(time))
        break
      }
    }
    for segment in visible {
      let map = SegmentClock(segment)
      guard map.targetEnd > range.endMs else { continue }
      let limit = map.source(max(range.endMs, map.targetStart))
      if let time = try keyframes.first(atOrAfter: limit), time < map.sourceEnd {
        end = min(duration, map.target(time))
        break
      }
    }
    return VideoSegment(startMs: min(start, range.startMs), endMs: max(end, range.endMs))
  }

  private struct SegmentClock {
    let sourceStart: Double, sourceEnd: Double, targetStart: Double, targetEnd: Double
    init(_ segment: AVAssetTrackSegment) {
      let mapping = segment.timeMapping
      sourceStart = mapping.source.start.seconds * 1000
      sourceEnd = CMTimeRangeGetEnd(mapping.source).seconds * 1000
      targetStart = mapping.target.start.seconds * 1000
      targetEnd = CMTimeRangeGetEnd(mapping.target).seconds * 1000
    }
    private var rate: Double { (targetEnd - targetStart) / (sourceEnd - sourceStart) }
    func target(_ time: Double) -> Double { targetStart + (time - sourceStart) * rate }
    func source(_ time: Double) -> Double { sourceStart + (time - targetStart) / rate }
  }

  /// Times are milliseconds on the file's own clock.
  protocol Keyframes {
    func last(atOrBefore time: Double) throws -> Double?
    func first(atOrAfter time: Double) throws -> Double?
  }

  @available(iOS 16, macOS 13, *)
  struct IndexedKeyframes: Keyframes {
    let track: AVAssetTrack
    private func cursor(_ time: Double) -> AVSampleCursor? {
      track.makeSampleCursor(
        presentationTimeStamp: CMTime(seconds: time / 1000, preferredTimescale: 1_000_000))
    }
    private func isSync(_ cursor: AVSampleCursor) -> Bool {
      cursor.currentSampleSyncInfo.sampleIsFullSync.boolValue
    }
    func last(atOrBefore time: Double) throws -> Double? {
      guard let cursor = cursor(time) else { return nil }
      // Leading pictures follow their keyframe in decode order but precede it on screen.
      while !isSync(cursor) || cursor.presentationTimeStamp.seconds * 1000 > time + 0.001 {
        try MediaJob.current?.control.check()
        guard cursor.stepInDecodeOrder(byCount: -1) != 0 else { return nil }
      }
      return cursor.presentationTimeStamp.seconds * 1000
    }
    func first(atOrAfter time: Double) throws -> Double? {
      guard let cursor = cursor(time) else { return nil }
      // A leading picture at this time belongs to a keyframe that was decoded before it.
      while !isSync(cursor), cursor.stepInDecodeOrder(byCount: -1) != 0 {
        try MediaJob.current?.control.check()
      }
      while !isSync(cursor) || cursor.presentationTimeStamp.seconds * 1000 < time - 0.001 {
        try MediaJob.current?.control.check()
        guard cursor.stepInDecodeOrder(byCount: 1) != 0 else { return nil }
      }
      return cursor.presentationTimeStamp.seconds * 1000
    }
  }

  /// Fallback for containers without a sample index.
  struct ScannedKeyframes: Keyframes {
    let times: [Double]
    init(asset: AVAsset, track: AVAssetTrack) throws {
      let reader = try AVAssetReader(asset: asset)
      let output = AVAssetReaderTrackOutput(track: track, outputSettings: nil)
      output.alwaysCopiesSampleData = false
      reader.add(output)
      guard reader.startReading() else {
        throw reader.error ?? MediaJob.error("Cannot read keyframes.")
      }
      defer { reader.cancelReading() }
      var times: [Double] = []
      while let sample = output.copyNextSampleBuffer() {
        try MediaJob.current?.control.check()
        // Edit boundaries arrive as buffers without samples.
        guard CMSampleBufferGetNumSamples(sample) > 0 else { continue }
        let attachments =
          CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false)
          as? [[CFString: Any]]
        if !(attachments?.first?[kCMSampleAttachmentKey_NotSync] as? Bool ?? false) {
          times.append(CMSampleBufferGetPresentationTimeStamp(sample).seconds * 1000)
        }
      }
      if reader.status == .failed {
        throw reader.error ?? MediaJob.error("Cannot inspect keyframes.")
      }
      self.times = times.sorted()
    }
    func last(atOrBefore time: Double) -> Double? { times.last { $0 <= time + 0.001 } }
    func first(atOrAfter time: Double) -> Double? { times.first { $0 >= time - 0.001 } }
  }

  // MARK: Joining

  /// Players expect one decoder configuration per track, so clips join only when theirs match.
  static func canJoin(_ assets: [AVAsset]) async throws -> Bool {
    var shared: (format: CMFormatDescription, size: CGSize, transform: CGAffineTransform)?
    for asset in assets {
      guard let track = try await asset.loadTracks(withMediaType: .video).first else {
        return false
      }
      let formats = try await track.load(.formatDescriptions)
      let size = try await track.load(.naturalSize)
      let transform = try await track.load(.preferredTransform)
      let end = CMTimeRangeGetEnd(try await track.load(.timeRange))
      guard formats.count == 1,
        try await showsEverySample(track),
        // A copied track holds its last frame through longer audio; encoding shows black instead.
        (try await asset.load(.duration) - end).seconds < 0.1
      else { return false }
      if let shared {
        guard matches(formats[0], shared.format), size == shared.size,
          transform == shared.transform
        else { return false }
      } else {
        shared = (formats[0], size, transform)
      }
    }
    return shared != nil
  }

  /// Per-file bitrate notes do not affect decoding.
  static func matches(_ first: CMFormatDescription, _ second: CMFormatDescription) -> Bool {
    CMFormatDescriptionEqualIgnoringExtensionKeys(
      first, otherFormatDescription: second,
      extensionKeysToIgnore: [
        kCMFormatDescriptionExtension_VerbatimSampleDescription,
        kCMFormatDescriptionExtension_VerbatimISOSampleEntry,
      ] as CFArray,
      sampleDescriptionExtensionAtomKeysToIgnore: ["btrt"] as CFArray)
  }

  /// Frames hidden by an edit list would reappear, or overlap the neighbouring clip, once joined.
  /// Before iOS 16 the sample index is not available, so those clips are encoded.
  static func showsEverySample(_ track: AVAssetTrack) async throws -> Bool {
    let segments = try await track.load(.segments)
    guard #available(iOS 16, macOS 13, *), try await track.load(.canProvideSampleCursors),
      segments.count == 1, let segment = segments.first, !segment.isEmpty,
      segment.timeMapping.source.duration == segment.timeMapping.target.duration,
      let head = track.makeSampleCursorAtFirstSampleInDecodeOrder(),
      let tail = track.makeSampleCursorAtLastSampleInDecodeOrder(),
      head.currentSampleSyncInfo.sampleIsFullSync.boolValue
    else { return false }
    let tolerance = CMTime(value: 1, timescale: 2000)
    let start = head.presentationTimeStamp
    guard start >= segment.timeMapping.source.start - tolerance else { return false }
    let end = CMTimeRangeGetEnd(segment.timeMapping.source) - tolerance
    // Reordering never spans more than 16 frames.
    for _ in 0..<16 {
      guard head.presentationTimeStamp >= start, tail.presentationTimeStamp < end else {
        return false
      }
      _ = head.stepInDecodeOrder(byCount: 1)
      _ = tail.stepInDecodeOrder(byCount: -1)
    }
    return true
  }

  // MARK: Audio

  /// Whether part of a track can move to an M4A file unchanged. Silence before or between packets
  /// has no compressed form, so tracks with gaps are encoded.
  static func canCopyAudio(_ track: AVAssetTrack, range: CMTimeRange) async throws -> Bool {
    let formats = try await track.load(.formatDescriptions)
    guard formats.count == 1,
      let stream = CMAudioFormatDescriptionGetStreamBasicDescription(formats[0])?.pointee,
      [kAudioFormatMPEG4AAC, kAudioFormatMPEG4AAC_HE, kAudioFormatMPEG4AAC_HE_V2]
        .contains(stream.mFormatID)
    else { return false }
    let used = try await track.load(.segments).filter {
      CMTimeRangeGetIntersection($0.timeMapping.target, otherRange: range).duration > .zero
    }
    guard let first = used.first, first.timeMapping.target.start <= range.start else {
      return false
    }
    for segment in used {
      let mapping = segment.timeMapping
      let change = CMTimeSubtract(mapping.source.duration, mapping.target.duration).seconds
      if segment.isEmpty || change.magnitude >= 0.01 { return false }
    }
    return true
  }

  // MARK: Retiming

  /// Moves a compressed sample from its file's clock to the output timeline, so that several source
  /// ranges become one continuous track. Returns nil for edit boundaries, which hold no samples.
  static func rebased(_ sample: CMSampleBuffer, format: CMFormatDescription) throws
    -> CMSampleBuffer?
  {
    let count = CMSampleBufferGetNumSamples(sample)
    guard count > 0, let data = CMSampleBufferGetDataBuffer(sample) else { return nil }
    let shift = CMTimeSubtract(
      CMSampleBufferGetOutputPresentationTimeStamp(sample),
      CMSampleBufferGetPresentationTimeStamp(sample))
    var timings = try sample.sampleTimingInfos()
    for index in timings.indices {
      timings[index].presentationTimeStamp = timings[index].presentationTimeStamp + shift
      if timings[index].decodeTimeStamp.isValid {
        timings[index].decodeTimeStamp = timings[index].decodeTimeStamp + shift
      }
    }
    var sizeCount = 0
    CMSampleBufferGetSampleSizeArray(
      sample, entryCount: 0, arrayToFill: nil, entriesNeededOut: &sizeCount)
    var sizes = [Int](repeating: 0, count: sizeCount)
    CMSampleBufferGetSampleSizeArray(
      sample, entryCount: sizeCount, arrayToFill: &sizes, entriesNeededOut: nil)
    var output: CMSampleBuffer?
    let status = CMSampleBufferCreateReady(
      allocator: nil, dataBuffer: data, formatDescription: format, sampleCount: count,
      sampleTimingEntryCount: timings.count, sampleTimingArray: timings,
      sampleSizeEntryCount: sizeCount, sampleSizeArray: sizes, sampleBufferOut: &output)
    guard status == noErr, let output else {
      throw MediaJob.error("Cannot retime compressed sample (\(status)).")
    }
    // Sync and dependency flags live in per-sample attachments.
    if let source = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false)
      as? [NSDictionary],
      let target = CMSampleBufferGetSampleAttachmentsArray(output, createIfNecessary: true)
        as? [NSMutableDictionary]
    {
      for (from, to) in zip(source, target) {
        to.addEntries(from: from as? [AnyHashable: Any] ?? [:])
      }
    }
    return output
  }
}

/// Writes one compressed audio track to an M4A file. Priming and trimming stay in the edit list.
func copyAudio(
  from asset: AVAsset, track: AVAssetTrack, format: CMFormatDescription, duration: CMTime,
  to url: URL
) async throws {
  let reader = try AVAssetReader(asset: asset)
  let writer = try AVAssetWriter(outputURL: url, fileType: .m4a)
  var finished = false
  defer {
    if !finished {
      reader.cancelReading()
      writer.cancelWriting()
    }
  }
  let packets = AVAssetReaderTrackOutput(track: track, outputSettings: nil)
  packets.alwaysCopiesSampleData = false
  let input = AVAssetWriterInput(mediaType: .audio, outputSettings: nil, sourceFormatHint: format)
  guard reader.canAdd(packets), writer.canAdd(input) else {
    throw MediaJob.error("Cannot configure audio copy.")
  }
  reader.add(packets)
  writer.add(input)
  guard reader.startReading(), writer.startWriting() else {
    throw reader.error ?? writer.error ?? MediaJob.error("Cannot start audio copy.")
  }
  writer.startSession(atSourceTime: .zero)
  try await transferSamples(
    reader: reader, writer: writer, pairs: [(packets, input)], duration: duration.seconds,
    endTime: duration)
  finished = true
  // Losing the trim at the start would delay the audio by at least one packet. Callers encode then.
  let stream = CMAudioFormatDescriptionGetStreamBasicDescription(format)?.pointee
  let packet =
    Double(max(1024, stream?.mFramesPerPacket ?? 0)) / max(8000, stream?.mSampleRate ?? 44_100)
  let expected = min(CMTimeRangeGetEnd(try await track.load(.timeRange)), duration).seconds
  let written = try await AVURLAsset(url: url).load(.duration).seconds
  guard (written - expected).magnitude < packet else {
    throw MediaJob.error("Copied audio lasts \(written) s instead of \(expected) s.")
  }
}
