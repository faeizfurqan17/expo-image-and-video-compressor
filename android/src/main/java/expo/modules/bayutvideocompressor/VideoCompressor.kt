package expo.modules.bayutvideocompressor

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.util.Log
import android.view.Surface
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Hardware-accelerated video compressor using MediaCodec.
 *
 * Frames never leave the GPU: decoder → SurfaceTexture → GL → encoder input surface.
 * The GL step is also what puts the right presentation time on each frame, which the
 * encoder needs for correct bitrate control.
 */
class VideoCompressor(private val context: Context) {

    companion object {
        private const val TAG = "BayutCompressor"
        private const val KEYFRAME_INTERVAL_SECONDS = 1
        private const val DEFAULT_MAX_FPS = 30
        private const val MAX_AUTO_BITRATE = 5_000_000
        private const val MIN_AUTO_BITRATE = 500_000
        private const val IDLE_TIMEOUT_US = 2_500L
        private const val CODEC_SHUTDOWN_TIMEOUT_MS = 3_000L
        private const val WARM_UP_ROUNDS = 3
        private const val WARM_UP_TIMEOUT_US = 30_000L
        private const val STALL_TIMEOUT_NS = 10_000_000_000L
    }

    data class CompressConfig(
        val maxSize: Int = 1080,
        val bitrate: Int = 0,
        val codec: String = "h264",
        val speed: String = "ultrafast",
        val fps: Int = 0,
        val progressDivider: Int = 0,
    )

    fun interface ProgressListener {
        fun onProgress(progress: Float)
    }

    private class SourceInfo(
        val width: Int,
        val height: Int,
        val rotation: Int,
        val durationMs: Long,
        val bitrate: Int,
        val frameCount: Int,
        val mimeType: String?,
    )

    private class Encoder(val codec: MediaCodec, val inputSurface: Surface, val width: Int, val height: Int)

    fun compress(
        inputUri: Uri,
        outputFile: File,
        config: CompressConfig,
        cancelled: AtomicBoolean,
        listener: ProgressListener?,
    ): String {
        // A second attempt starts over, but the reported progress should never go back
        var highest = 0f
        val progress = ProgressListener {
            if (it > highest) {
                highest = it
                listener?.onProgress(it)
            }
        }
        try {
            try {
                transcode(inputUri, outputFile, config, cancelled, progress, softwareDecoder = false)
            } catch (e: IllegalStateException) {
                // Hardware decoders can fail halfway on videos they claim to support, such as 10-bit HDR
                Log.w(TAG, "Compression failed, trying again with the software decoder", e)
                try {
                    transcode(inputUri, outputFile, config, cancelled, progress, softwareDecoder = true)
                } catch (e: IllegalStateException) {
                    throw CompressionException("This device could not process the video (${e.message ?: "codec error"})", e)
                }
            }
            // MediaMuxer writes the index at the end. Move it to the front, so the video
            // can start playing before it has been downloaded completely.
            Mp4FastStart.apply(outputFile)
        } catch (e: Throwable) {
            outputFile.delete()
            throw e
        }
        progress.onProgress(1.0f)
        return outputFile.absolutePath
    }

    private fun transcode(
        inputUri: Uri,
        outputFile: File,
        config: CompressConfig,
        cancelled: AtomicBoolean,
        listener: ProgressListener,
        softwareDecoder: Boolean,
    ) {
        if (cancelled.get()) throw CompressionCancelledException()

        val startTime = System.currentTimeMillis()
        val source = readSourceInfo(inputUri)

        val extractor = MediaExtractor()
        var audio: AudioSource? = null
        var decoder: MediaCodec? = null
        var encoder: Encoder? = null
        var outputSurface: OutputSurface? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            extractor.setDataSource(context, inputUri, null)
            val videoTrack = findTrack(extractor, "video/")
            if (videoTrack < 0) throw CompressionException("No video track found")
            extractor.selectTrack(videoTrack)
            val inputFormat = extractor.getTrackFormat(videoTrack)

            // Frame rate
            val sourceFps = readFps(inputFormat, source)
            val maxFps = if (config.fps > 0) config.fps else DEFAULT_MAX_FPS
            val limiter = FrameLimiter(sourceFps, maxFps)

            // Size and bitrate
            val (width, height) = calculateOutputSize(source.width, source.height, config.maxSize, source.rotation)
            val bitrate = if (config.bitrate > 0) {
                config.bitrate
            } else {
                calculateAutoBitrate(width, height, source.bitrate, config.speed)
            }
            val outputMime = if (config.codec == "hevc") MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val outputFps = if (sourceFps > 0) min(sourceFps.roundToInt(), maxFps).coerceAtLeast(1) else maxFps

            audio = AudioSource.create(context, inputUri)
            encoder = createEncoder(outputMime, width, height, bitrate, outputFps)
            outputSurface = OutputSurface(
                encoder.inputSurface, encoder.width, encoder.height,
                downscale = max(source.width, source.height).toFloat() / max(encoder.width, encoder.height),
            )
            decoder = createDecoder(inputFormat, outputSurface.surface!!, softwareDecoder)
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            // No orientation hint: SurfaceTexture's transform matrix already rotates the frames

            Log.i(TAG, "${source.width}x${source.height}@$sourceFps -> ${encoder.width}x${encoder.height}@$outputFps, " +
                "$bitrate bps, ${decoder.name} -> ${encoder.codec.name}")

            val progress = ProgressReporter(source.durationMs * 1000, config.progressDivider, listener)
            val damage = DamageDetector(source.frameCount)
            val bufferInfo = MediaCodec.BufferInfo()
            var videoMuxTrack = -1
            var audioMuxTrack = -1
            var inputDone = false
            var decoderDone = false
            var outputDone = false
            var rendered = 0
            var lastActivity = System.nanoTime()
            // A codec that doesn't support the video fails on its header or first sample. Its input buffers
            // are gone then, and writing to them would crash the app. So start slowly to let it fail first:
            // one round without a sample, then one sample per round.
            var warmUpRounds = if (inputFormat.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC) 0 else WARM_UP_ROUNDS

            while (!outputDone) {
                if (cancelled.get()) throw CompressionCancelledException()
                var busy = false

                // Keep every free decoder input buffer filled, so the codec never has to wait for us
                while (!inputDone && warmUpRounds < WARM_UP_ROUNDS) {
                    val index = decoder.dequeueInputBuffer(0)
                    if (index < 0) break
                    busy = true
                    val size = extractor.readSampleData(decoder.getInputBuffer(index)!!, 0)
                    if (size < 0) {
                        decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        val time = extractor.sampleTime
                        damage.onSampleRead(time)
                        decoder.queueInputBuffer(index, 0, size, time, 0)
                        extractor.advance()
                    }
                    if (warmUpRounds > 0) break
                }

                // Encoder → muxer
                while (!outputDone) {
                    // Once all frames have been submitted there is nothing else to do than wait
                    val index = encoder.codec.dequeueOutputBuffer(bufferInfo, if (decoderDone) IDLE_TIMEOUT_US else 0)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (muxerStarted) continue
                        videoMuxTrack = muxer.addTrack(encoder.codec.outputFormat)
                        audio?.let { audioMuxTrack = muxer.addTrack(it.format) }
                        muxer.start()
                        muxerStarted = true
                    } else if (index >= 0) {
                        busy = true
                        val isConfig = bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (bufferInfo.size > 0 && !isConfig && muxerStarted) {
                            val data = encoder.codec.getOutputBuffer(index)!!
                            data.position(bufferInfo.offset)
                            data.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(videoMuxTrack, data, bufferInfo)
                            // Interleave, so players don't have to seek between audio and video
                            audio?.writeUntil(bufferInfo.presentationTimeUs, muxer, audioMuxTrack)
                        }
                        encoder.codec.releaseOutputBuffer(index, false)
                        outputDone = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    } else {
                        break
                    }
                }

                // Decoder → GL → encoder
                if (!decoderDone) {
                    val timeout = if (warmUpRounds > 0) WARM_UP_TIMEOUT_US else if (busy) 0 else IDLE_TIMEOUT_US
                    if (warmUpRounds > 0) warmUpRounds--
                    val index = decoder.dequeueOutputBuffer(bufferInfo, timeout)
                    if (index >= 0) {
                        val isEos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val time = bufferInfo.presentationTimeUs
                        busy = true
                        // Note: bufferInfo.size can be 0 when decoding to a surface
                        val render = !isEos && limiter.shouldKeep(time)
                        decoder.releaseOutputBuffer(index, render)
                        if (render) {
                            outputSurface.awaitNewImage()
                            outputSurface.drawImage()
                            outputSurface.setPresentationTime(time * 1000)
                            outputSurface.swapBuffers()
                            rendered++
                        }
                        if (isEos) {
                            encoder.codec.signalEndOfInputStream()
                            decoderDone = true
                        } else {
                            damage.onFrameDecoded(time)
                            progress.update(time)
                        }
                    }
                }

                val now = System.nanoTime()
                if (busy) {
                    lastActivity = now
                } else if (now - lastActivity > STALL_TIMEOUT_NS) {
                    throw IllegalStateException("The video codec stopped responding")
                }
            }

            if (rendered == 0 || !muxerStarted || damage.isDamaged()) {
                throw CompressionException("Invalid video: the file is damaged or incomplete")
            }
            audio?.writeUntil(Long.MAX_VALUE, muxer, audioMuxTrack)
            // Writes the index. This can fail (e.g. disk full) and must not be ignored
            muxerStarted = false
            muxer.stop()

            val isUnchanged = encoder.width == rotatedWidth(source) && encoder.height == rotatedHeight(source) &&
                !limiter.isActive && config.fps <= 0
            if (isUnchanged && inputFormat.getString(MediaFormat.KEY_MIME) == outputMime) {
                keepSourceIfSmaller(inputUri, outputFile, source)
            }

            val elapsed = (System.currentTimeMillis() - startTime) / 1000.0
            Log.i(TAG, "Done: ${outputFile.length() / 1024} KB, $rendered frames in $elapsed s")
        } finally {
            shutDown(decoder)
            shutDown(encoder?.codec)
            quietly { outputSurface?.release() }
            quietly { encoder?.inputSurface?.release() }
            quietly { if (muxerStarted) muxer?.stop() }
            quietly { muxer?.release() }
            quietly { audio?.release() }
            quietly { extractor.release() }
        }
    }

    /** A codec driver that got stuck can block here forever, which must not hold up a finished video. */
    private fun shutDown(codec: MediaCodec?) {
        if (codec == null) return
        val thread = Thread {
            quietly { codec.stop() }
            quietly { codec.release() }
        }
        thread.isDaemon = true
        thread.start()
        thread.join(CODEC_SHUTDOWN_TIMEOUT_MS)
        if (thread.isAlive) Log.w(TAG, "A video codec did not shut down in time")
    }

    // MARK: - Source

    private fun readSourceInfo(uri: Uri): SourceInfo {
        val retriever = MediaMetadataRetriever()
        try {
            try {
                retriever.setDataSource(context, uri)
            } catch (e: Exception) {
                throw CompressionException("Cannot read video: ${e.message}", e)
            }
            fun value(key: Int) = retriever.extractMetadata(key)?.toLongOrNull()
            return SourceInfo(
                width = value(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: 1920,
                height = value(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: 1080,
                rotation = value(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0,
                durationMs = value(MediaMetadataRetriever.METADATA_KEY_DURATION) ?: 0L,
                bitrate = value(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toInt() ?: 0,
                frameCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    value(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toInt() ?: 0
                } else 0,
                mimeType = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE),
            )
        } finally {
            quietly { retriever.release() }
        }
    }

    private fun readFps(format: MediaFormat, source: SourceInfo): Float {
        if (source.frameCount > 1 && source.durationMs > 0) {
            return source.frameCount * 1000f / source.durationMs
        }
        if (!format.containsKey(MediaFormat.KEY_FRAME_RATE)) return 0f
        return try {
            format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
        } catch (_: ClassCastException) {
            format.getFloat(MediaFormat.KEY_FRAME_RATE)
        }
    }

    private fun rotatedWidth(source: SourceInfo) = if (source.rotation % 180 == 0) source.width else source.height

    private fun rotatedHeight(source: SourceInfo) = if (source.rotation % 180 == 0) source.height else source.width

    /**
     * Already well-compressed videos can grow when re-encoded. If nothing about the video had to
     * change, hand back a copy of the original instead of a bigger, lower quality file.
     */
    private fun keepSourceIfSmaller(uri: Uri, outputFile: File, source: SourceInfo) {
        if (source.mimeType != "video/mp4") return
        val sourceSize = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: return
        if (sourceSize <= 0 || outputFile.length() < sourceSize) return
        context.contentResolver.openInputStream(uri)?.use { input ->
            outputFile.outputStream().use { input.copyTo(it) }
        }
    }

    // MARK: - Codecs

    private fun createDecoder(format: MediaFormat, surface: Surface, software: Boolean): MediaCodec {
        // Ask for HDR to be tone-mapped. Without it, HDR videos come out grey and washed out.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && isHdr(format)) {
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        try {
            return startDecoder(format, surface, software)
        } catch (e: Exception) {
            // Few devices can decode Dolby Vision, but most such videos contain a regular HEVC stream
            if (format.getString(MediaFormat.KEY_MIME) != "video/dolby-vision") throw e
            val hevc = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_HEVC,
                format.getInteger(MediaFormat.KEY_WIDTH),
                format.getInteger(MediaFormat.KEY_HEIGHT),
            )
            for (key in listOf("csd-0", "csd-1", "csd-2")) {
                format.getByteBuffer(key)?.let { hevc.setByteBuffer(key, it) }
            }
            if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                hevc.setInteger(MediaFormat.KEY_ROTATION, format.getInteger(MediaFormat.KEY_ROTATION))
            }
            return startDecoder(hevc, surface, software)
        }
    }

    private fun startDecoder(format: MediaFormat, surface: Surface, software: Boolean): MediaCodec {
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val decoder = if (software) {
            val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
                !info.isEncoder && !isHardware(info) && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            } ?: throw CompressionException("This device cannot decode the video ($mime)")
            MediaCodec.createByCodecName(info.name)
        } else {
            // Unlike createDecoderByType, this takes the profile into account. A decoder without 10-bit
            // support would accept an HDR video, but then break while decoding it.
            val name = try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
            } catch (_: Exception) {
                null
            }
            if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createDecoderByType(mime)
        }
        try {
            decoder.configure(format, surface, null, 0)
            decoder.start()
            return decoder
        } catch (e: Exception) {
            decoder.release()
            throw e
        }
    }

    private fun isHdr(format: MediaFormat): Boolean {
        if (format.getString(MediaFormat.KEY_MIME) == "video/dolby-vision") return true
        if (!format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) return false
        val transfer = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
        return transfer == MediaFormat.COLOR_TRANSFER_HLG || transfer == MediaFormat.COLOR_TRANSFER_ST2084
    }

    /**
     * Tries the hardware encoders first, each with the best settings first. Support for the
     * optional settings varies a lot between devices, so every failure moves on to a simpler setup.
     */
    private fun createEncoder(mime: String, width: Int, height: Int, bitrate: Int, fps: Int): Encoder {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { info -> info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) } }
            .filterNot { it.name.contains("secure", ignoreCase = true) }
            .sortedByDescending { isHardware(it) }

        var lastError: Exception? = null
        for (info in candidates) {
            val capabilities = info.getCapabilitiesForType(mime)
            val (w, h) = fitSize(capabilities.videoCapabilities, width, height)
            for (level in EncoderTuning.values()) {
                val codec = try {
                    MediaCodec.createByCodecName(info.name)
                } catch (e: Exception) {
                    lastError = e
                    break
                }
                var surface: Surface? = null
                try {
                    val format = encoderFormat(mime, w, h, bitrate, fps, capabilities, level)
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    surface = codec.createInputSurface()
                    codec.start()
                    return Encoder(codec, surface, w, h)
                } catch (e: Exception) {
                    Log.w(TAG, "${info.name} rejected ${w}x$h with tuning $level: ${e.message}")
                    lastError = e
                    quietly { surface?.release() }
                    quietly { codec.release() }
                }
            }
        }
        throw CompressionException("No encoder on this device supports $mime at ${width}x$height", lastError)
    }

    private enum class EncoderTuning { FULL, NO_SPEED_HINTS, BASIC }

    private fun encoderFormat(
        mime: String, width: Int, height: Int, bitrate: Int, fps: Int,
        capabilities: MediaCodecInfo.CodecCapabilities, tuning: EncoderTuning,
    ) = MediaFormat.createVideoFormat(mime, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEYFRAME_INTERVAL_SECONDS)
        if (tuning == EncoderTuning.BASIC) return@apply

        val vbr = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        if (capabilities.encoderCapabilities?.isBitrateModeSupported(vbr) == true) {
            setInteger(MediaFormat.KEY_BITRATE_MODE, vbr)
        }
        // Most encoders default to H.264 Baseline, which needs clearly more bits for the same quality
        val high = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        if (mime == MediaFormat.MIMETYPE_VIDEO_AVC && capabilities.profileLevels.any { it.profile == high }) {
            setInteger(MediaFormat.KEY_PROFILE, high)
            setInteger(MediaFormat.KEY_LEVEL, avcLevel(width, height, fps))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
        if (tuning == EncoderTuning.FULL) {
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
        }
    }

    /** Lowest H.264 level that fits, for the widest playback support. */
    private fun avcLevel(width: Int, height: Int, fps: Int): Int {
        val blocks = ((width + 15) / 16) * ((height + 15) / 16)
        val rate = blocks * fps
        return when {
            blocks <= 3_600 && rate <= 108_000 -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
            blocks <= 8_192 && rate <= 245_760 -> MediaCodecInfo.CodecProfileLevel.AVCLevel4
            blocks <= 8_704 && rate <= 522_240 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
            rate <= 983_040 -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
            else -> MediaCodecInfo.CodecProfileLevel.AVCLevel52
        }
    }

    private fun fitSize(capabilities: MediaCodecInfo.VideoCapabilities?, width: Int, height: Int): Pair<Int, Int> {
        if (capabilities == null || capabilities.isSizeSupported(width, height)) return width to height
        val w = (width / capabilities.widthAlignment * capabilities.widthAlignment).coerceAtLeast(2)
        val h = (height / capabilities.heightAlignment * capabilities.heightAlignment).coerceAtLeast(2)
        return if (capabilities.isSizeSupported(w, h)) w to h else width to height
    }

    private fun isHardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return info.isHardwareAccelerated
        return listOf("OMX.google.", "c2.android.", "c2.google.").none { info.name.startsWith(it, ignoreCase = true) }
    }

    // MARK: - Sizing

    private fun calculateOutputSize(srcW: Int, srcH: Int, maxSize: Int, rotation: Int): Pair<Int, Int> {
        val w = if (rotation % 180 == 0) srcW else srcH
        val h = if (rotation % 180 == 0) srcH else srcW
        val scale = (maxSize.toFloat() / max(w, h)).coerceAtMost(1f)
        // Encoders need even dimensions
        return Pair(
            ((w * scale / 2f).roundToInt() * 2).coerceAtLeast(2),
            ((h * scale / 2f).roundToInt() * 2).coerceAtLeast(2),
        )
    }

    private fun calculateAutoBitrate(width: Int, height: Int, sourceBitrate: Int, speed: String): Int {
        val factor = when (speed) { "ultrafast" -> 0.9f; "fast" -> 0.8f; else -> 0.7f }
        val target = max((width * height * 1.5f * factor).toInt(), MIN_AUTO_BITRATE)
        // Never spend more bits than the source has. Some files don't report a bitrate.
        return minOf(target, if (sourceBitrate > 0) sourceBitrate else target, MAX_AUTO_BITRATE)
    }
}

/** Reports whole-percent steps, or multiples of [divider] percent. */
private class ProgressReporter(
    private val durationUs: Long,
    divider: Int,
    private val listener: VideoCompressor.ProgressListener,
) {
    private val step = divider.coerceAtLeast(1)
    private var lastStep = 0

    fun update(timeUs: Long) {
        if (durationUs <= 0) return
        val fraction = (timeUs.toFloat() / durationUs).coerceIn(0f, 1f)
        val current = (fraction * 100).toInt() / step
        // 100% is reported once the file has been written
        if (current > lastStep && fraction < 1f) {
            lastStep = current
            listener.onProgress(fraction)
        }
    }
}

/** Drops frames when the source runs faster than the target frame rate. */
private class FrameLimiter(sourceFps: Float, targetFps: Int) {
    val isActive = sourceFps > targetFps * 1.05f
    private val intervalUs = 1_000_000L / targetFps
    // Absorbs timestamp jitter, so evenly spaced frames aren't dropped by accident
    private val toleranceUs = if (isActive) (500_000 / sourceFps).toLong() else 0L
    private var nextUs = Long.MIN_VALUE

    fun shouldKeep(timeUs: Long): Boolean {
        if (!isActive) return true
        if (nextUs == Long.MIN_VALUE) {
            nextUs = timeUs + intervalUs
            return true
        }
        if (timeUs + toleranceUs < nextUs) return false
        // Stay on the ideal grid, unless the source skipped ahead
        nextUs = max(nextUs + intervalUs, timeUs + intervalUs / 2)
        return true
    }
}

/**
 * Android's decoders skip over broken data without reporting an error, so a damaged file would come
 * back as a "successful" video with parts missing. Detects samples that never became a frame.
 */
private class DamageDetector(private val expectedSamples: Int) {
    private var samples = LongArray(1024)
    private var sampleCount = 0
    private var previousFrameUs = Long.MIN_VALUE
    private var gaps = mutableListOf<LongRange>()

    fun onSampleRead(timeUs: Long) {
        if (sampleCount == samples.size) samples = samples.copyOf(samples.size * 2)
        samples[sampleCount++] = timeUs
    }

    fun onFrameDecoded(timeUs: Long) {
        if (previousFrameUs != Long.MIN_VALUE && timeUs - previousFrameUs > THRESHOLD_US) {
            gaps.add(previousFrameUs..timeUs)
        }
        previousFrameUs = timeUs
    }

    fun isDamaged(): Boolean {
        if (sampleCount == 0 || previousFrameUs == Long.MIN_VALUE) return true
        // The file ended before all of its samples were read
        if (sampleCount < expectedSamples * 0.9) return true
        val times = samples.copyOf(sampleCount).also { it.sort() }
        if (times.last() - previousFrameUs > THRESHOLD_US) return true
        // A gap is fine if the source has it too (e.g. screen recordings of a still screen)
        return gaps.any { gap -> times.any { it > gap.first + THRESHOLD_US / 4 && it < gap.last - THRESHOLD_US / 4 } }
    }

    private companion object {
        const val THRESHOLD_US = 1_000_000L
    }
}

internal fun findTrack(extractor: MediaExtractor, mimePrefix: String): Int =
    (0 until extractor.trackCount).firstOrNull {
        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(mimePrefix) == true
    } ?: -1

internal inline fun quietly(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
    }
}
