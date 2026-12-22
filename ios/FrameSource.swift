@preconcurrency import AVFoundation
import CoreImage
import Foundation

/// Video color description, using the AVVideoSettings keys and values.
struct VideoColor: Equatable {
  let primaries: String, transfer: String, matrix: String
  var settings: [String: Any] {
    [
      AVVideoColorPrimariesKey: primaries, AVVideoTransferFunctionKey: transfer,
      AVVideoYCbCrMatrixKey: matrix,
    ]
  }
  fileprivate var attachments: [CFString: CFString] {
    [
      kCVImageBufferColorPrimariesKey: primaries as CFString,
      kCVImageBufferTransferFunctionKey: transfer as CFString,
      kCVImageBufferYCbCrMatrixKey: matrix as CFString,
    ]
  }
  static let bt709 = VideoColor(
    primaries: AVVideoColorPrimaries_ITU_R_709_2, transfer: AVVideoTransferFunction_ITU_R_709_2,
    matrix: AVVideoYCbCrMatrix_ITU_R_709_2)
  static func of(_ source: VideoSource) -> VideoColor {
    VideoColor(
      primaries: source.colorPrimaries
        ?? (source.hdr ? AVVideoColorPrimaries_ITU_R_2020 : bt709.primaries),
      transfer: source.colorTransfer
        ?? (source.hdr ? AVVideoTransferFunction_ITU_R_2100_HLG : bt709.transfer),
      matrix: source.colorMatrix ?? (source.hdr ? AVVideoYCbCrMatrix_ITU_R_2020 : bt709.matrix))
  }
}

/// How decoded frames reach the encoder. A video composition renders every source frame and costs
/// far more than decoding, so it is reserved for the exports that need one.
enum FrameRoute: Equatable {
  /// Decoder to encoder, for frames that need no drawing.
  case direct
  /// Core Image draws each frame that survives the frame-rate cap.
  case rendered
  /// AVVideoComposition: HDR, high bit depth, tone mapping and constant timing.
  case composed

  static func choose(
    track: AVAssetTrack, source: VideoSource, plan: VideoPlan, options: ExportVideoOptions
  ) async throws -> FrameRoute {
    guard !source.hdr, source.bitDepth <= 8, plan.timing != .constant else { return .composed }
    let segments = try await track.load(.segments)
    let formats = try await track.load(.formatDescriptions)
    // Decoders return the full coded frame, including anything a clean aperture would crop.
    guard segments.count == 1, !segments[0].isEmpty, formats.count == 1,
      showsWholeFrame(formats[0])
    else { return .composed }
    // Encoders can scale too, but less sharply than Core Image and no faster.
    let plain =
      Double(plan.width) == source.width && Double(plan.height) == source.height
      && options.geometry == nil && options.overlays?.isEmpty != false && options.subtitles == nil
      && options.watermark == nil
      && (plan.color != .sdr || VideoColor.of(source) == .bt709)
    let upright = try await track.load(.preferredTransform).isIdentity
    return plain && upright ? .direct : .rendered
  }

  private static func showsWholeFrame(_ format: CMFormatDescription) -> Bool {
    let size = CMVideoFormatDescriptionGetDimensions(format)
    return CMVideoFormatDescriptionGetCleanAperture(format, originIsAtTopLeft: true)
      == CGRect(x: 0, y: 0, width: Int(size.width), height: Int(size.height))
  }
}

/// Draws decoded frames upright into encoder-ready buffers. Used on one serial queue.
final class FrameRenderer {
  /// Receives an upright image at the source display size and the output time.
  typealias Draw = (CIImage, CMTime) throws -> CIImage
  static let decodedSettings: [String: Any] = [
    kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
    kCVPixelBufferMetalCompatibilityKey as String: true,
    kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any](),
  ]
  private let context: CIContext
  private let transform: CGAffineTransform
  private let naturalSize: CGSize
  private let canvas: CGRect
  private let input: VideoColor, output: VideoColor
  private let inputSpace: CGColorSpace, outputSpace: CGColorSpace
  private let pool: CVPixelBufferPool
  private let draw: Draw
  private var format: CMFormatDescription?

  init(
    context: CIContext, transform: CGAffineTransform, naturalSize: CGSize, width: Int, height: Int,
    input: VideoColor, output: VideoColor, draw: @escaping Draw
  ) throws {
    var attributes = Self.decodedSettings
    attributes[kCVPixelBufferWidthKey as String] = width
    attributes[kCVPixelBufferHeightKey as String] = height
    var pool: CVPixelBufferPool?
    guard
      CVPixelBufferPoolCreate(nil, nil, attributes as CFDictionary, &pool) == kCVReturnSuccess,
      let pool,
      let inputSpace = Self.colorSpace(input), let outputSpace = Self.colorSpace(output)
    else { throw MediaJob.error("Cannot prepare video rendering.") }
    self.context = context; self.transform = transform; self.naturalSize = naturalSize
    canvas = CGRect(x: 0, y: 0, width: width, height: height)
    self.input = input; self.output = output
    self.inputSpace = inputSpace; self.outputSpace = outputSpace
    self.pool = pool; self.draw = draw
  }

  private static func colorSpace(_ color: VideoColor) -> CGColorSpace? {
    CVImageBufferCreateColorSpaceFromAttachments(color.attachments as CFDictionary)?
      .takeRetainedValue()
  }

  private static func tag(_ buffer: CVPixelBuffer, _ color: VideoColor) {
    for (key, value) in color.attachments
    where CVBufferCopyAttachment(buffer, key, nil) as? String != value as String {
      CVBufferSetAttachment(buffer, key, value, .shouldPropagate)
    }
  }

  func render(_ sample: CMSampleBuffer) throws -> CMSampleBuffer? {
    guard let source = CMSampleBufferGetImageBuffer(sample) else { return nil }
    var buffer: CVPixelBuffer?
    guard CVPixelBufferPoolCreatePixelBuffer(nil, pool, &buffer) == kCVReturnSuccess, let buffer
    else { throw MediaJob.error("Cannot allocate video frame.") }
    // Decoders guess tags for untagged SD video, which would shift its colors here.
    Self.tag(source, input); Self.tag(buffer, output)
    let time = CMSampleBufferGetPresentationTimeStamp(sample)
    let upright = Self.upright(
      CIImage(cvPixelBuffer: source, options: [.colorSpace: inputSpace]), size: naturalSize,
      transform: transform)
    let destination = CIRenderDestination(pixelBuffer: buffer)
    destination.colorSpace = outputSpace
    let image = try draw(upright, time).cropped(to: canvas)
    _ = try context.startTask(toRender: image, from: canvas, to: destination, at: .zero)
      .waitUntilCompleted()
    if format == nil {
      CMVideoFormatDescriptionCreateForImageBuffer(
        allocator: nil, imageBuffer: buffer, formatDescriptionOut: &format)
    }
    guard let format else { throw MediaJob.error("Cannot describe video frame.") }
    return try CMSampleBuffer(
      imageBuffer: buffer, formatDescription: format,
      sampleTiming: CMSampleTimingInfo(
        duration: CMSampleBufferGetDuration(sample), presentationTimeStamp: time,
        decodeTimeStamp: .invalid))
  }

  /// Track transforms use a top-left origin; Core Image uses bottom-left.
  static func upright(_ image: CIImage, size: CGSize, transform: CGAffineTransform) -> CIImage {
    let flip = CGAffineTransform(scaleX: 1, y: -1)
    let square = CGAffineTransform(
      scaleX: size.width / image.extent.width, y: size.height / image.extent.height)
    let turned = image.transformed(
      by: square.concatenating(flip).concatenating(transform).concatenating(flip))
    return turned.transformed(
      by: CGAffineTransform(translationX: -turned.extent.minX, y: -turned.extent.minY))
  }
}
