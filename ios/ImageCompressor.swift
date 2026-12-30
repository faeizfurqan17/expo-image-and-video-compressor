import CoreGraphics
import Foundation
import ImageIO

struct ImageCompressOptions {
  var maxWidth: Int
  var maxHeight: Int
  var quality: Double
  var output: String
}

enum ImageCompressor {
  /// Above this, decoding the full image takes over 100 MB of memory.
  private static let maxFullDecodePixels = 30_000_000.0

  /// Scales the image, encodes it once and copies the metadata.
  static func compress(source: CGImageSource, options: ImageCompressOptions, keepMetadata: Bool) throws -> Data {
    guard let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
      let pixelWidth = (properties[kCGImagePropertyPixelWidth] as? NSNumber)?.doubleValue,
      let pixelHeight = (properties[kCGImagePropertyPixelHeight] as? NSNumber)?.doubleValue,
      pixelWidth > 0, pixelHeight > 0
    else {
      throw CompressorError.invalidImage("Failed to read image")
    }

    // Orientations 5-8 are rotated by 90 degrees
    let orientation = (properties[kCGImagePropertyOrientation] as? NSNumber)?.intValue ?? 1
    let (width, height) = orientation >= 5 ? (pixelHeight, pixelWidth) : (pixelWidth, pixelHeight)
    let scale = min(1.0, Double(options.maxWidth) / width, Double(options.maxHeight) / height)

    // ImageIO's own scaler is fast, but clearly less sharp. So only use it for huge images, and
    // even then at twice the target size. "Thumbnail" also applies the orientation.
    let decodeScale = width * height > maxFullDecodePixels ? min(scale * 2, 1) : 1
    let isPNG = options.output == "png"
    guard let decoded = CGImageSourceCreateThumbnailAtIndex(source, 0, [
      kCGImageSourceCreateThumbnailFromImageAlways: true,
      kCGImageSourceCreateThumbnailWithTransform: true,
      kCGImageSourceThumbnailMaxPixelSize: max(Int((max(width, height) * decodeScale).rounded()), 1),
    ] as CFDictionary),
      let image = render(
        decoded,
        width: max(Int((width * scale).rounded()), 1),
        height: max(Int((height * scale).rounded()), 1),
        opaque: !isPNG
      )
    else {
      throw CompressorError.invalidImage("Failed to decode image")
    }

    var metadata = keepMetadata ? properties : [:]
    // The pixels are already upright and resized, so these would be wrong on the output
    metadata[kCGImagePropertyOrientation] = 1
    metadata[kCGImagePropertyPixelWidth] = nil
    metadata[kCGImagePropertyPixelHeight] = nil
    if var tiff = metadata[kCGImagePropertyTIFFDictionary] as? [CFString: Any] {
      tiff[kCGImagePropertyTIFFOrientation] = 1
      metadata[kCGImagePropertyTIFFDictionary] = tiff
    }
    if var exif = metadata[kCGImagePropertyExifDictionary] as? [CFString: Any] {
      exif[kCGImagePropertyExifPixelXDimension] = image.width
      exif[kCGImagePropertyExifPixelYDimension] = image.height
      metadata[kCGImagePropertyExifDictionary] = exif
    }
    // These describe the source, the output is always sRGB
    metadata[kCGImagePropertyProfileName] = nil
    metadata[kCGImagePropertyDepth] = nil
    if !isPNG {
      metadata[kCGImageDestinationLossyCompressionQuality] = min(max(options.quality, 0), 1)
    }

    let data = NSMutableData()
    let type = (isPNG ? "public.png" : "public.jpeg") as CFString
    guard let destination = CGImageDestinationCreateWithData(data, type, 1, nil) else {
      throw CompressorError.invalidImage("Failed to create image encoder")
    }
    CGImageDestinationAddImage(destination, image, metadata as CFDictionary)
    guard CGImageDestinationFinalize(destination) else {
      throw CompressorError.invalidImage("Failed to encode image")
    }
    return data as Data
  }

  /// Draws the image at the given size, converted to sRGB so that it looks right everywhere.
  private static func render(_ image: CGImage, width: Int, height: Int, opaque: Bool) -> CGImage? {
    guard let colorSpace = CGColorSpace(name: CGColorSpace.sRGB),
      let context = CGContext(
        data: nil,
        width: width,
        height: height,
        bitsPerComponent: 8,
        bytesPerRow: 0,
        space: colorSpace,
        bitmapInfo: (opaque ? CGImageAlphaInfo.noneSkipLast : .premultipliedLast).rawValue
      )
    else { return nil }

    let rect = CGRect(x: 0, y: 0, width: width, height: height)
    if opaque {
      // JPEG has no transparency, which would turn black
      context.setFillColor(red: 1, green: 1, blue: 1, alpha: 1)
      context.fill(rect)
    }
    context.interpolationQuality = .high
    context.draw(image, in: rect)
    return context.makeImage()
  }
}
