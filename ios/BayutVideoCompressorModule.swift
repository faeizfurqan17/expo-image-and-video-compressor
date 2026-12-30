import ExpoModulesCore
import AVFoundation
import ImageIO

public class BayutVideoCompressorModule: Module {
  private var backgroundTaskId: UIBackgroundTaskIdentifier = .invalid
  private let sessionsLock = NSLock()
  private var sessions: [String: VideoTranscoder] = [:]
  private var cancelledBeforeStart: Set<String> = []

  public func definition() -> ModuleDefinition {
    Name("BayutVideoCompressor")

    Events("onCompressProgress", "onBackgroundTaskExpired")

    // MARK: - Compress

    AsyncFunction("compress") { (fileUrl: String, options: [String: Any]) -> String in
      let uuid = options["uuid"] as? String ?? UUID().uuidString
      let input = try resolveFileURL(fileUrl)

      let transcoder = self.startSession(uuid)
      defer { self.endSession(uuid) }

      // `minimumFileSizeForCompress` is in MB
      let minimumFileSize = doubleOption(options, "minimumFileSizeForCompress") ?? 0
      if minimumFileSize > 0 && Double(fileSize(input)) / (1024 * 1024) <= minimumFileSize {
        return input.absoluteString
      }

      let output = try await transcoder.run(
        input: input,
        options: VideoTranscodeOptions(
          maxSize: positiveOption(options, "maxSize") ?? 1080,
          bitrate: positiveOption(options, "bitrate") ?? 0,
          codec: options["codec"] as? String ?? "h264",
          speed: options["speed"] as? String ?? "ultrafast",
          fps: positiveOption(options, "fps") ?? 0,
          progressDivider: positiveOption(options, "progressDivider") ?? 0
        ),
        onProgress: { [weak self] progress in
          self?.sendEvent("onCompressProgress", ["progress": progress, "uuid": uuid])
        }
      )
      return output.absoluteString
    }

    // MARK: - Cancel

    Function("cancel") { (uuid: String) in
      self.sessionsLock.lock()
      defer { self.sessionsLock.unlock() }
      if let session = self.sessions[uuid] {
        session.cancel()
      } else {
        // The compression has been requested, but has not started yet
        self.cancelledBeforeStart.insert(uuid)
      }
    }

    // MARK: - Image Compress

    AsyncFunction("image_compress") { (value: String, options: [String: Any]) -> String in
      let output = options["output"] as? String == "png" ? "png" : "jpg"
      let imageOptions = ImageCompressOptions(
        maxWidth: positiveOption(options, "maxWidth") ?? 1280,
        maxHeight: positiveOption(options, "maxHeight") ?? 1280,
        quality: doubleOption(options, "quality") ?? 0.8,
        output: output
      )

      var sourceURL: URL?
      let source: CGImageSource?
      if options["input"] as? String == "base64" {
        let base64 = value.replacingOccurrences(
          of: "^data:image/.*;(?:charset=.{3,5};)?base64,",
          with: "",
          options: .regularExpression
        )
        source = Data(base64Encoded: base64, options: .ignoreUnknownCharacters)
          .flatMap { CGImageSourceCreateWithData($0 as CFData, nil) }
      } else {
        let url = try resolveFileURL(value)
        sourceURL = url
        source = CGImageSourceCreateWithURL(url as CFURL, nil)
      }
      guard let source = source else {
        throw CompressorError.invalidImage("Failed to load image")
      }

      let data = try ImageCompressor.compress(source: source, options: imageOptions, keepMetadata: sourceURL != nil)

      // Return the original if compressing didn't help
      if let sourceURL = sourceURL, UInt64(data.count) >= fileSize(sourceURL) {
        return sourceURL.absoluteString
      }

      let outputURL = FileManager.default.temporaryDirectory
        .appendingPathComponent(ProcessInfo.processInfo.globallyUniqueString + "." + output)
      try data.write(to: outputURL, options: .atomic)
      return outputURL.absoluteString
    }

    // MARK: - Get Metadata

    AsyncFunction("getMetadata") { (fileUrl: String) -> [String: Any] in
      let url = try resolveFileURL(fileUrl)
      let asset = AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
      guard let track = asset.tracks(withMediaType: .video).first else {
        return [:]
      }

      let size = track.naturalSize
      return [
        "width": size.width,
        "height": size.height,
        "duration": CMTimeGetSeconds(asset.duration),
        "size": fileSize(url),
        "bitrate": track.estimatedDataRate,
        "extension": url.pathExtension,
      ]
    }

    // MARK: - Background Task

    AsyncFunction("activateBackgroundTask") { () -> String in
      guard self.backgroundTaskId == .invalid else {
        throw CompressorError.backgroundTask("Background task already active")
      }

      self.backgroundTaskId = UIApplication.shared.beginBackgroundTask(withName: "video-compress") {
        self.sendEvent("onBackgroundTaskExpired", [:])
        UIApplication.shared.endBackgroundTask(self.backgroundTaskId)
        self.backgroundTaskId = .invalid
      }

      return "\(self.backgroundTaskId.rawValue)"
    }

    AsyncFunction("deactivateBackgroundTask") { () in
      guard self.backgroundTaskId != .invalid else {
        throw CompressorError.backgroundTask("No active background task")
      }
      UIApplication.shared.endBackgroundTask(self.backgroundTaskId)
      self.backgroundTaskId = .invalid
    }
  }

  // MARK: - Sessions

  private func startSession(_ uuid: String) -> VideoTranscoder {
    let transcoder = VideoTranscoder()
    sessionsLock.lock()
    defer { sessionsLock.unlock() }
    if cancelledBeforeStart.remove(uuid) != nil {
      transcoder.cancel()
    }
    sessions[uuid] = transcoder
    return transcoder
  }

  private func endSession(_ uuid: String) {
    sessionsLock.lock()
    defer { sessionsLock.unlock() }
    sessions[uuid] = nil
  }
}

// MARK: - Arguments

/// Expo SDK 55 and older pass JS numbers as `NSNumber`, SDK 56 and newer as `Double`.
/// `as? Int` only works for the first, a cast to `NSNumber` works for both.
private func doubleOption(_ options: [String: Any], _ key: String) -> Double? {
  guard let value = (options[key] as? NSNumber)?.doubleValue, value.isFinite else {
    return nil
  }
  return value
}

private func positiveOption(_ options: [String: Any], _ key: String) -> Int? {
  guard let value = doubleOption(options, key), value >= 1 else {
    return nil
  }
  return Int(min(value, Double(Int32.max)))
}

private func resolveFileURL(_ value: String) throws -> URL {
  if value.hasPrefix("/") {
    return URL(fileURLWithPath: value)
  }
  if let url = URL(string: value), url.scheme != nil {
    return url
  }
  // Before iOS 17, URL(string:) rejects paths with unescaped characters such as spaces
  if value.hasPrefix("file://") {
    return URL(fileURLWithPath: String(value.dropFirst("file://".count)))
  }
  throw CompressorError.invalidURL(value)
}

// MARK: - Errors

enum CompressorError: Error, LocalizedError {
  case invalidVideo(String)
  case invalidImage(String)
  case invalidURL(String)
  case cancelled
  case backgroundTask(String)
  case unknown

  var errorDescription: String? {
    switch self {
    case .invalidVideo(let msg): return "Invalid video: \(msg)"
    case .invalidImage(let msg): return "Invalid image: \(msg)"
    case .invalidURL(let url): return url.isEmpty ? "The file URI is empty" : "Invalid file URI: \(url)"
    case .cancelled: return "Compression was cancelled"
    case .backgroundTask(let msg): return msg
    case .unknown: return "Unknown compression error"
    }
  }
}
