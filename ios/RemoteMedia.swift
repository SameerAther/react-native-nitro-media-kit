@preconcurrency import AVFoundation
import Foundation
import UniformTypeIdentifiers

/// Media opened for metadata or frames: a local file, or a remote one read in byte ranges.
struct MediaInput {
  let asset: AVURLAsset
  let sizeBytes: Double
  let format: String
  let isRemote: Bool
  static func local(path: String) -> MediaInput {
    let url = URL(fileURLWithPath: path)
    let size = (try? FileManager.default.attributesOfItem(atPath: path)[.size]) as? NSNumber
    return MediaInput(
      asset: AVURLAsset(url: url), sizeBytes: size?.doubleValue ?? 0,
      format: url.pathExtension.lowercased(), isRemote: false)
  }
}

/// Decides whether a URL can be read without downloading it first.
enum RemoteMedia {
  private static let extensions: Set<String> = ["mp4", "m4v", "mov", "m4a", "3gp", "mp3", "wav"]

  /// Nil when the input is local, is not audio or video, or its server ignores byte ranges.
  static func open(_ source: String, control: PipelineControl) async throws -> MediaInput? {
    guard let url = URL(string: source), ["http", "https"].contains(url.scheme?.lowercased() ?? "")
    else { return nil }
    try control.check()
    var request = URLRequest(url: url)
    request.timeoutInterval = 30
    request.setValue("bytes=0-1", forHTTPHeaderField: "Range")
    let session = URLSession(configuration: .ephemeral)
    defer { session.invalidateAndCancel() }
    let probe = Task { [request] in
      // Servers that ignore ranges answer with the whole file, so stop after the headers.
      let (bytes, response) = try await session.bytes(for: request)
      bytes.task.cancel()
      return response
    }
    let hook = control.onCancel { probe.cancel() }
    defer { control.removeHook(hook) }
    let response: URLResponse
    do { response = try await probe.value } catch {
      try control.check()
      // The download would wait for the same silent server again.
      if (error as? URLError)?.code == .timedOut { throw error }
      return nil
    }
    try control.check()
    guard let http = response as? HTTPURLResponse, http.statusCode == 206,
      let total = totalBytes(http.value(forHTTPHeaderField: "Content-Range")), total > 0,
      let format = mediaFormat(mimeType: http.mimeType, pathExtension: url.pathExtension)
    else { return nil }
    guard total <= control.maxInputBytes else {
      throw MediaJob.error("Input byte budget exceeded.")
    }
    let asset = AVURLAsset(
      url: url,
      options: [
        AVURLAssetReferenceRestrictionsKey: AVAssetReferenceRestrictions.forbidAll.rawValue
      ])
    return MediaInput(asset: asset, sizeBytes: Double(total), format: format, isRemote: true)
  }

  /// `bytes 0-1/12345`; an unknown total is `*`.
  static func totalBytes(_ contentRange: String?) -> Int64? {
    guard let contentRange, contentRange.lowercased().hasPrefix("bytes "),
      let total = contentRange.split(separator: "/").last
    else { return nil }
    return Int64(total.trimmingCharacters(in: .whitespaces))
  }

  /// Images and playlists are left to the download path.
  static func mediaFormat(mimeType: String?, pathExtension: String) -> String? {
    let mime = mimeType?.lowercased() ?? ""
    let path = pathExtension.lowercased()
    guard !mime.contains("mpegurl") else { return nil }
    if mime.hasPrefix("video/") || mime.hasPrefix("audio/") {
      return extensions.contains(path)
        ? path : UTType(mimeType: mime)?.preferredFilenameExtension ?? path
    }
    let untyped = ["", "application/octet-stream", "binary/octet-stream", "application/mp4"]
    return untyped.contains(mime) && extensions.contains(path) ? path : nil
  }
}
