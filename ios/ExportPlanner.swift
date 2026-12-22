import Foundation

struct VideoSource {
  let width: Double, height: Double, fps: Double, durationMs: Double, sizeBytes: Double
  let audioTracks: Int
  let extensionName: String?
  let mime: String, hdr: Bool, bitDepth: Int
  let bitrateKbps: Double?
  let audioChannels: Int, audioSampleRate: Double
  let colorPrimaries: String?, colorTransfer: String?, colorMatrix: String?
}
struct VideoPlan {
  let width: Int, height: Int
  let fps: Double, timing: FrameRatePolicy
  let mime: String, color: ColorPolicy
  let bitrateKbps: Int
  /// Requested rate. The encoder applies `AudioEncoding` limits once the actual track is known.
  let audioBitrateKbps: Int
  let audio: AudioPolicy
  let durationMs: Double, estimatedSizeBytes: Double
  let canCopy: Bool
}

/// What Apple's AAC-LC encoder accepts. Settings outside these limits fail only once writing starts.
enum AudioEncoding {
  private struct Limits {
    let sampleRate: Double
    let mono: ClosedRange<Double>, stereo: ClosedRange<Double>
    /// Per channel; valid for every 3–8 channel AAC layout.
    let surround: ClosedRange<Double>
  }
  private static let limits = [
    Limits(sampleRate: 8000, mono: 8...24, stereo: 16...48, surround: 8...18),
    Limits(sampleRate: 11025, mono: 8...32, stereo: 16...64, surround: 14...26),
    Limits(sampleRate: 12000, mono: 12...32, stereo: 24...64, surround: 14...26),
    Limits(sampleRate: 16000, mono: 12...48, stereo: 24...96, surround: 14...37),
    Limits(sampleRate: 22050, mono: 16...64, stereo: 32...128, surround: 16...53),
    Limits(sampleRate: 24000, mono: 16...64, stereo: 32...128, surround: 16...53),
    Limits(sampleRate: 32000, mono: 24...96, stereo: 48...192, surround: 26...74),
    Limits(sampleRate: 44100, mono: 32...256, stereo: 64...320, surround: 32...120),
    Limits(sampleRate: 48000, mono: 32...256, stereo: 64...320, surround: 32...120),
  ]

  /// The source rate when encodable, otherwise the nearest rate that keeps its bandwidth up to 48 kHz.
  static func sampleRate(_ source: Double) -> Double {
    guard source.isFinite, source > 0 else { return 48_000 }
    if let match = limits.first(where: { $0.sampleRate >= source }) { return match.sampleRate }
    return source.truncatingRemainder(dividingBy: 44_100) == 0 ? 44_100 : 48_000
  }

  static func bitrateKbps(_ requested: Double, sampleRate source: Double, channels: Int) -> Double {
    let rate = sampleRate(source)
    let limit = limits.first { $0.sampleRate == rate }!
    let range: ClosedRange<Double>
    switch channels {
    case 1: range = limit.mono
    case 3...:
      let count = Double(channels)
      range = limit.surround.lowerBound * count...limit.surround.upperBound * count
    default: range = limit.stereo
    }
    return min(range.upperBound, max(range.lowerBound, requested))
  }
}

enum ExportPlanner {
  static func plan(_ source: VideoSource, options: ExportVideoOptions, forceEncode: Bool = false)
    throws -> VideoPlan
  {
    guard source.width.isFinite, source.height.isFinite, source.width > 0, source.height > 0,
      source.width <= Double(Int32.max), source.height <= Double(Int32.max),
      source.durationMs.isFinite, source.durationMs > 0
    else { throw MediaJob.error("Invalid source dimensions or duration.") }
    let speed = try finite(options.speed ?? 1, min: 0.25, max: 4, name: "speed")
    let sourceFps = (source.fps.isFinite && source.fps > 0 ? source.fps : 30) * speed
    let geometry = try GeometryPlan.make(
      width: source.width, height: source.height, options: options.geometry)
    let video = options.video
    let preset = options.preset ?? .preserve
    let color = video?.colorPolicy ?? .preserve
    guard !(source.hdr && color == .rejectHdr) else {
      throw MediaJob.error("HDR input is rejected by colorPolicy.")
    }
    let mime: String
    switch video?.codec ?? .auto {
    case .auto:
      mime =
        ((source.hdr || source.bitDepth > 8) && color != .sdr) || source.mime == "video/hevc"
        ? "video/hevc" : "video/avc"
    case .h264: mime = "video/avc"
    case .hevc: mime = "video/hevc"
    }
    guard !((source.hdr || source.bitDepth > 8) && color != .sdr && mime != "video/hevc") else {
      throw MediaJob.error("HDR preservation requires HEVC output.")
    }
    let sourceEdge = max(geometry.width, geometry.height)
    let presetEdge: Double
    switch preset {
    case .preserve, .high: presetEdge = sourceEdge
    case .auto, .balanced: presetEdge = min(sourceEdge, 1920)
    case .small: presetEdge = min(sourceEdge, 1280)
    }
    let edge =
      try video?.maxLongEdge.map { try finite($0, min: 2, max: 8192, name: "maxLongEdge") }
      ?? presetEdge
    let scale = min(1, edge / sourceEdge)
    let width = max(2, Int((geometry.width * scale).rounded())) / 2 * 2
    let height = max(2, Int((geometry.height * scale).rounded())) / 2 * 2
    let timing =
      video?.frameRatePolicy
      ?? ((video?.maxFps != nil || [.auto, .balanced, .small].contains(preset)) ? .cap : .preserve)
    guard !(timing == .preserve && video?.maxFps != nil) else {
      throw MediaJob.error("maxFps conflicts with preserve timing.")
    }
    let requestedFps = try video?.maxFps.map { try finite($0, min: 1, max: 240, name: "maxFps") }
    guard timing != .constant || requestedFps != nil else {
      throw MediaJob.error("Constant timing requires maxFps.")
    }
    let fps: Double
    switch timing {
    case .preserve: fps = sourceFps
    case .cap: fps = min(sourceFps, requestedFps ?? (preset == .small ? 24 : 30))
    case .constant: fps = requestedFps!
    }
    var duration = source.durationMs
    if let trim = options.trim {
      guard trim.startMs.isFinite, trim.endMs.isFinite, trim.startMs >= 0,
        trim.endMs > trim.startMs, trim.endMs <= source.durationMs
      else { throw MediaJob.error("Invalid trim range.") }
      duration = trim.endMs - trim.startMs
    }
    duration /= speed
    try EditingValidation.validate(options, duration: duration, width: width, height: height)
    let audio = options.audio ?? (video?.keepAudio == false ? .mute : .preserve)
    guard !(video?.keepAudio == false && options.audio != nil && options.audio != .mute) else {
      throw MediaJob.error("Conflicting audio policies.")
    }
    let audioKbps =
      try video?.audioBitrateKbps.map {
        try finite($0, min: 32, max: 512, name: "audioBitrateKbps")
      } ?? (source.audioChannels > 2 && audio == .preserve ? 384 : 192)
    let bpp: Double
    switch preset {
    case .preserve: bpp = 0.14;
    case .high: bpp = 0.12;
    case .auto, .balanced: bpp = 0.085;
    case .small: bpp = 0.065
    }
    let estimate = min(
      160_000,
      max(300, Double(width * height) * fps * bpp * (mime == "video/hevc" ? 0.65 : 1) / 1000))
    var budget = estimate
    if preset == .preserve {
      budget = min(160_000, max(estimate, source.bitrateKbps ?? 0))
    } else if !forceEncode, let sourceKbps = source.bitrateKbps {
      // Re-encoding cannot add detail, so stay within the source's own bitrate. Speed packs the
      // same frames into less time, a larger canvas needs more bits, and H.264 needs more than the
      // newer codecs. Merges and timelines are exempt: no single source describes their content.
      let enlargement = max(1, Double(width * height) / (source.width * source.height))
      let codecCost = mime == "video/avc" && source.mime != "video/avc" ? 1 / 0.65 : 1
      budget = min(estimate, max(300, sourceKbps * speed * enlargement * codecCost))
    }
    var bitrate =
      try video?.videoBitrateKbps.map {
        try finite($0, min: 300, max: 160_000, name: "videoBitrateKbps")
      } ?? budget
    let audioRate =
      source.audioTracks > 0 && audio != .mute
      ? AudioEncoding.bitrateKbps(
        audioKbps, sampleRate: source.audioSampleRate,
        channels: audio == .stereo ? 2 : source.audioChannels) : 0
    if let bytes = video?.targetSizeBytes {
      _ = try finite(bytes, min: 1024, max: 68_719_476_736, name: "targetSizeBytes")
      guard video?.videoBitrateKbps == nil else {
        throw MediaJob.error("Specify targetSizeBytes or videoBitrateKbps, not both.")
      }
      bitrate = bytes * 8 * 0.97 / duration - audioRate
      _ = try finite(bitrate, min: 300, max: 160_000, name: "target video bitrate")
    }
    let copy =
      !forceEncode && options.copyPolicy != .encode
      && (options.trim == nil || options.trimMode == .keyframe || options.trimMode == .exactCopy)
      && options.geometry == nil
      && options.overlays?.isEmpty != false && options.subtitles == nil && speed == 1
      && options.watermark == nil && Double(width) == source.width
      && Double(height) == source.height && timing == .preserve && mime == source.mime
      && color != .sdr && video?.videoBitrateKbps == nil && video?.targetSizeBytes == nil
      && preset == .preserve
    guard
      options.copyPolicy != .requireCopy
        || (copy && options.audioEdit == nil && audio != .stereo && video?.audioBitrateKbps == nil)
    else {
      throw MediaJob.error("Requested edits require encoding; require-copy cannot be honored.")
    }
    return VideoPlan(
      width: width, height: height, fps: fps, timing: timing, mime: mime, color: color,
      bitrateKbps: Int(bitrate.rounded()), audioBitrateKbps: Int(audioKbps.rounded()), audio: audio,
      durationMs: duration,
      estimatedSizeBytes: (bitrate + audioRate) * duration / 8 / 0.97, canCopy: copy)
  }
  @discardableResult static func finite(
    _ value: Double, min lower: Double, max upper: Double, name: String
  ) throws -> Double {
    guard value.isFinite, value >= lower, value <= upper else {
      throw MediaJob.error("\(name) must be finite and in [\(lower), \(upper)].")
    }
    return value
  }
}
