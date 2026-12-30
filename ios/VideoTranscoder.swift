import AVFoundation
import VideoToolbox

struct VideoTranscodeOptions {
  var maxSize: Int
  var bitrate: Int
  var codec: String
  var speed: String
  var fps: Int
  var progressDivider: Int
}

/// Runs a single video compression. Create one instance per call.
final class VideoTranscoder {
  /// Without an explicit `fps`, slow-motion clips are capped here. Regular 24/30/60 fps video is untouched.
  private static let defaultFpsCap = 60
  /// AAC tracks up to this bitrate are copied as they are instead of being re-encoded.
  private static let maxPassthroughAudioBitrate: Float = 200_000

  private static let keyframeIntervalSeconds = 3

  private let lock = NSLock()
  private var cancelled = false

  func cancel() {
    lock.lock()
    cancelled = true
    lock.unlock()
  }

  private var isCancelled: Bool {
    lock.lock()
    defer { lock.unlock() }
    return cancelled
  }

  func run(input: URL, options: VideoTranscodeOptions, onProgress: @escaping (Float) -> Void) async throws -> URL {
    let asset = AVURLAsset(url: input, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
    guard let videoTrack = asset.tracks(withMediaType: .video).first else {
      throw CompressorError.invalidVideo("No video track found")
    }
    if isCancelled {
      throw CompressorError.cancelled
    }

    let sourceSize = videoTrack.naturalSize
    let size = Self.outputSize(
      width: abs(sourceSize.width),
      height: abs(sourceSize.height),
      maxSize: CGFloat(options.maxSize)
    )
    let bitrate = options.bitrate > 0
      ? options.bitrate
      : Self.autoBitrate(
        width: size.width,
        height: size.height,
        sourceBitrate: Int(videoTrack.estimatedDataRate),
        speed: options.speed
      )

    let output = FileManager.default.temporaryDirectory
      .appendingPathComponent(ProcessInfo.processInfo.globallyUniqueString + ".mp4")

    do {
      try await transcode(
        asset: asset,
        videoTrack: videoTrack,
        output: output,
        width: size.width,
        height: size.height,
        bitrate: bitrate,
        options: options,
        onProgress: onProgress
      )
      try keepSourceIfSmaller(
        input: input,
        output: output,
        videoTrack: videoTrack,
        resized: size.width < Int(abs(sourceSize.width)) || size.height < Int(abs(sourceSize.height)),
        options: options
      )
    } catch {
      try? FileManager.default.removeItem(at: output)
      throw error
    }

    onProgress(1.0)
    return output
  }

  // MARK: - Transcoding

  private func transcode(
    asset: AVURLAsset,
    videoTrack: AVAssetTrack,
    output: URL,
    width: Int,
    height: Int,
    bitrate: Int,
    options: VideoTranscodeOptions,
    onProgress: @escaping (Float) -> Void
  ) async throws {
    let reader = try AVAssetReader(asset: asset)
    // Bi-planar YUV is what the hardware decoder and encoder use natively. Asking for BGRA instead
    // would convert every frame twice and use more than twice the memory.
    let videoOutput = AVAssetReaderTrackOutput(track: videoTrack, outputSettings: [
      kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
    ])
    videoOutput.alwaysCopiesSampleData = false
    guard reader.canAdd(videoOutput) else {
      throw CompressorError.invalidVideo("The video track cannot be decoded")
    }
    reader.add(videoOutput)

    let isHevc = options.codec == "hevc"
    let compression: [String: Any] = [
      AVVideoAverageBitRateKey: bitrate,
      // Both give better quality at the same size, and don't cost any time on a hardware encoder
      AVVideoAllowFrameReorderingKey: true,
      AVVideoMaxKeyFrameIntervalDurationKey: Self.keyframeIntervalSeconds,
      AVVideoProfileLevelKey: isHevc
        ? kVTProfileLevel_HEVC_Main_AutoLevel as String
        : AVVideoProfileLevelH264HighAutoLevel,
    ]

    let videoInput = AVAssetWriterInput(mediaType: .video, outputSettings: [
      AVVideoCodecKey: isHevc ? AVVideoCodecType.hevc : AVVideoCodecType.h264,
      AVVideoWidthKey: width,
      AVVideoHeightKey: height,
      AVVideoScalingModeKey: AVVideoScalingModeResizeAspectFill,
      AVVideoCompressionPropertiesKey: compression,
    ])
    // This is an offline job: the writer should pull frames as fast as it can encode them.
    videoInput.expectsMediaDataInRealTime = false
    videoInput.transform = videoTrack.preferredTransform

    let writer = try AVAssetWriter(outputURL: output, fileType: .mp4)
    writer.shouldOptimizeForNetworkUse = true
    guard writer.canAdd(videoInput) else {
      throw CompressorError.invalidVideo("The video cannot be encoded as \(options.codec) at \(width)x\(height)")
    }
    writer.add(videoInput)

    var audio: (output: AVAssetReaderTrackOutput, input: AVAssetWriterInput)?
    if let audioTrack = asset.tracks(withMediaType: .audio).first {
      let pair = makeAudioPair(for: audioTrack)
      guard reader.canAdd(pair.output) && writer.canAdd(pair.input) else {
        throw CompressorError.invalidVideo("The audio track cannot be converted")
      }
      reader.add(pair.output)
      writer.add(pair.input)
      audio = pair
    }

    guard reader.startReading() else {
      throw reader.error ?? CompressorError.invalidVideo("The video cannot be read")
    }
    guard writer.startWriting() else {
      reader.cancelReading()
      throw writer.error ?? CompressorError.unknown
    }
    writer.startSession(atSourceTime: .zero)

    let progress = ProgressReporter(
      duration: CMTimeGetSeconds(asset.duration),
      divider: options.progressDivider,
      report: onProgress
    )
    let limiter = FrameLimiter(
      sourceFps: Double(videoTrack.nominalFrameRate),
      targetFps: Double(options.fps > 0 ? options.fps : Self.defaultFpsCap)
    )

    await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
      let group = DispatchGroup()

      group.enter()
      pump(videoOutput, into: videoInput, writer: writer, label: "video", group: group) { sample in
        let time = CMTimeGetSeconds(CMSampleBufferGetPresentationTimeStamp(sample))
        progress.update(time)
        return limiter.shouldKeep(time)
      }
      if let audio = audio {
        group.enter()
        pump(audio.output, into: audio.input, writer: writer, label: "audio", group: group) { _ in true }
      }

      group.notify(queue: .global(qos: .userInitiated)) {
        continuation.resume()
      }
    }

    if isCancelled {
      reader.cancelReading()
      writer.cancelWriting()
      throw CompressorError.cancelled
    }
    if writer.status == .failed {
      reader.cancelReading()
      throw writer.error ?? CompressorError.unknown
    }
    // The reader also returns nil when it hits an error, so without this check a damaged
    // or half-downloaded file would come back as a "successful" but truncated video.
    if reader.status != .completed {
      let error = reader.error
      reader.cancelReading()
      writer.cancelWriting()
      throw CompressorError.invalidVideo(
        "The file is damaged or incomplete (\(error?.localizedDescription ?? "read error"))"
      )
    }

    await writer.finishWriting()
    if writer.status != .completed {
      throw writer.error ?? CompressorError.unknown
    }
  }

  private func pump(
    _ output: AVAssetReaderTrackOutput,
    into input: AVAssetWriterInput,
    writer: AVAssetWriter,
    label: String,
    group: DispatchGroup,
    keep: @escaping (CMSampleBuffer) -> Bool
  ) {
    let queue = DispatchQueue(label: "com.bayut.videocompressor.\(label)", qos: .userInitiated)
    input.requestMediaDataWhenReady(on: queue) {
      while input.isReadyForMoreMediaData {
        let finished: Bool = autoreleasepool {
          guard writer.status == .writing, !self.isCancelled, let sample = output.copyNextSampleBuffer() else {
            return true
          }
          return keep(sample) && !input.append(sample)
        }
        if finished {
          input.markAsFinished()
          group.leave()
          return
        }
      }
    }
  }

  private func makeAudioPair(for track: AVAssetTrack) -> (output: AVAssetReaderTrackOutput, input: AVAssetWriterInput) {
    var formatHint: CMFormatDescription?
    var channels = 2
    if let first = track.formatDescriptions.first {
      let description = first as! CMFormatDescription
      formatHint = description
      if let stream = CMAudioFormatDescriptionGetStreamBasicDescription(description)?.pointee {
        channels = Int(stream.mChannelsPerFrame)
      }
    }

    if let hint = formatHint,
      CMFormatDescriptionGetMediaSubType(hint) == kAudioFormatMPEG4AAC,
      track.estimatedDataRate <= Self.maxPassthroughAudioBitrate {
      let output = AVAssetReaderTrackOutput(track: track, outputSettings: nil)
      output.alwaysCopiesSampleData = false
      return (output, AVAssetWriterInput(mediaType: .audio, outputSettings: nil, sourceFormatHint: hint))
    }

    let outputChannels = channels == 1 ? 1 : 2
    let output = AVAssetReaderTrackOutput(track: track, outputSettings: [
      AVFormatIDKey: kAudioFormatLinearPCM,
      AVLinearPCMIsBigEndianKey: false,
      AVLinearPCMIsFloatKey: false,
      AVLinearPCMBitDepthKey: 16,
      AVLinearPCMIsNonInterleaved: false,
    ])
    output.alwaysCopiesSampleData = false
    let input = AVAssetWriterInput(mediaType: .audio, outputSettings: [
      AVFormatIDKey: kAudioFormatMPEG4AAC,
      AVEncoderBitRateKey: outputChannels == 1 ? 96_000 : 128_000,
      AVNumberOfChannelsKey: outputChannels,
      AVSampleRateKey: 44_100.0,
    ])
    return (output, input)
  }

  /// Already well-compressed videos can grow when re-encoded. If nothing about the video had to
  /// change, hand back a copy of the original instead of a bigger, lower quality file.
  private func keepSourceIfSmaller(
    input: URL,
    output: URL,
    videoTrack: AVAssetTrack,
    resized: Bool,
    options: VideoTranscodeOptions
  ) throws {
    let inputSize = fileSize(input)
    guard !resized, options.fps <= 0, inputSize > 0, fileSize(output) >= inputSize,
      input.pathExtension.lowercased() == "mp4",
      let first = videoTrack.formatDescriptions.first
    else { return }

    let subType = CMFormatDescriptionGetMediaSubType(first as! CMFormatDescription)
    let sameCodec = options.codec == "hevc"
      ? subType == kCMVideoCodecType_HEVC
      : subType == kCMVideoCodecType_H264
    guard sameCodec else { return }

    try FileManager.default.removeItem(at: output)
    try FileManager.default.copyItem(at: input, to: output)
  }

  // MARK: - Sizing

  static func outputSize(width: CGFloat, height: CGFloat, maxSize: CGFloat) -> (width: Int, height: Int) {
    let scale = min(maxSize / max(width, height, 1), 1.0)
    // Encoders need even dimensions
    return (
      max(Int((width * scale / 2.0).rounded()) * 2, 2),
      max(Int((height * scale / 2.0).rounded()) * 2, 2)
    )
  }

  static func autoBitrate(width: Int, height: Int, sourceBitrate: Int, speed: String) -> Int {
    let factor: Double
    switch speed {
    case "ultrafast": factor = 0.9
    case "fast": factor = 0.8
    default: factor = 0.7
    }
    let target = max(Int(Double(width * height) * 1.5 * factor), 500_000)
    // Never spend more bits than the source has. Some files don't report a bitrate.
    return min(target, sourceBitrate > 0 ? sourceBitrate : target, 5_000_000)
  }
}

func fileSize(_ url: URL) -> UInt64 {
  let attributes = try? FileManager.default.attributesOfItem(atPath: url.path)
  return (attributes?[.size] as? NSNumber)?.uint64Value ?? 0
}

/// Reports whole-percent steps, or multiples of `divider` percent.
private final class ProgressReporter {
  private let duration: Double
  private let step: Int
  private let report: (Float) -> Void
  private var lastStep = 0

  init(duration: Double, divider: Int, report: @escaping (Float) -> Void) {
    self.duration = duration
    self.step = max(divider, 1)
    self.report = report
  }

  func update(_ time: Double) {
    guard duration > 0, time.isFinite else { return }
    let fraction = min(max(time / duration, 0), 1)
    let current = Int(fraction * 100) / step
    // 100% is reported once the file has been written
    if current > lastStep && fraction < 1 {
      lastStep = current
      report(Float(fraction))
    }
  }
}

/// Drops frames when the source runs faster than the target frame rate.
private final class FrameLimiter {
  private let interval: Double
  private let tolerance: Double
  private var nextTime: Double?

  init(sourceFps: Double, targetFps: Double) {
    let needed = targetFps > 0 && sourceFps > targetFps * 1.05
    interval = needed ? 1.0 / targetFps : 0
    // Absorbs timestamp jitter, so evenly spaced frames aren't dropped by accident
    tolerance = needed ? 0.5 / sourceFps : 0
  }

  func shouldKeep(_ time: Double) -> Bool {
    guard interval > 0 else { return true }
    guard let next = nextTime else {
      nextTime = time + interval
      return true
    }
    if time + tolerance < next { return false }
    // Stay on the ideal grid, unless the source skipped ahead
    nextTime = max(next + interval, time + interval / 2)
    return true
  }
}
