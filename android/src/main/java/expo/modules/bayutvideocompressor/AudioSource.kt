package expo.modules.bayutvideocompressor

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Provides the audio track for the output file. Has its own extractor, so it can be interleaved with the video. */
internal interface AudioSource {
    val format: MediaFormat

    /** Writes all samples up to the given time. */
    fun writeUntil(timeUs: Long, muxer: MediaMuxer, track: Int)

    fun release()

    companion object {
        /** Formats that MediaMuxer can store in an MP4 file on every supported Android version. */
        private val MP4_FORMATS = setOf(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            MediaFormat.MIMETYPE_AUDIO_AMR_NB,
            MediaFormat.MIMETYPE_AUDIO_AMR_WB,
        )

        /** Returns null if the video has no audio. */
        fun create(context: Context, uri: Uri): AudioSource? {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                val track = findTrack(extractor, "audio/")
                if (track < 0) {
                    extractor.release()
                    return null
                }
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                return if (format.getString(MediaFormat.KEY_MIME) in MP4_FORMATS) {
                    PassthroughAudio(extractor, format)
                } else {
                    TranscodedAudio(extractor, format)
                }
            } catch (e: Exception) {
                extractor.release()
                throw e
            }
        }
    }
}

/** Copies the compressed audio as it is: no quality loss and practically free. */
private class PassthroughAudio(
    private val extractor: MediaExtractor,
    override val format: MediaFormat,
) : AudioSource {
    private val buffer = ByteBuffer.allocateDirect(
        if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(64 * 1024)
        } else 256 * 1024
    )
    private val info = MediaCodec.BufferInfo()

    override fun writeUntil(timeUs: Long, muxer: MediaMuxer, track: Int) {
        while (true) {
            if (extractor.sampleTrackIndex < 0) return
            val time = extractor.sampleTime
            // AAC tracks usually start with inaudible encoder priming before the start of the video
            if (time < 0) {
                extractor.advance()
                continue
            }
            if (time > timeUs) return
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) return
            info.set(0, size, time, MediaCodec.BUFFER_FLAG_KEY_FRAME)
            muxer.writeSampleData(track, buffer, info)
            extractor.advance()
        }
    }

    override fun release() = extractor.release()
}

/** Converts formats that can't be stored in an MP4 file (PCM, Opus, AC-3, ...) to AAC. */
private class TranscodedAudio(private val extractor: MediaExtractor, inputFormat: MediaFormat) : AudioSource {
    private class Sample(val data: ByteArray, val timeUs: Long)

    private val decoder: MediaCodec
    private var encoder: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()
    private val samples = ArrayDeque<Sample>()

    private var sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
    private var channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
    private var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
    private var pcm: ByteBuffer? = null
    private var pcmTimeUs = 0L
    private var inputDone = false
    private var decoderDone = false
    private var encoderInputDone = false
    private var encoderDone = false

    private var outputFormat: MediaFormat? = null
    override val format: MediaFormat get() = outputFormat!!

    init {
        decoder = MediaCodec.createDecoderByType(inputFormat.getString(MediaFormat.KEY_MIME)!!)
        try {
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()
            // The muxer needs the output format before it can start
            while (outputFormat == null && !encoderDone) pump()
            if (outputFormat == null) throw CompressionException("The audio track cannot be converted to AAC")
        } catch (e: Exception) {
            releaseCodecs()
            throw e
        }
    }

    override fun writeUntil(timeUs: Long, muxer: MediaMuxer, track: Int) {
        while (true) {
            val sample = samples.firstOrNull()
            if (sample == null) {
                if (encoderDone) return
                pump()
                continue
            }
            if (sample.timeUs > timeUs) return
            samples.removeFirst()
            info.set(0, sample.data.size, sample.timeUs, MediaCodec.BUFFER_FLAG_KEY_FRAME)
            muxer.writeSampleData(track, ByteBuffer.wrap(sample.data), info)
        }
    }

    private fun pump() {
        if (!inputDone) {
            val index = decoder.dequeueInputBuffer(0)
            if (index >= 0) {
                val size = extractor.readSampleData(decoder.getInputBuffer(index)!!, 0)
                if (size < 0) {
                    decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
        }
        if (pcm == null && !decoderDone) readPcm()
        writePcm()
        readAac()
    }

    private fun readPcm() {
        val index = decoder.dequeueOutputBuffer(info, 1_000)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            val format = decoder.outputFormat
            sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                pcmEncoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            }
        } else if (index >= 0) {
            if (info.size > 0) {
                val data = decoder.getOutputBuffer(index)!!
                data.position(info.offset)
                data.limit(info.offset + info.size)
                pcm = toPcm16(data.order(ByteOrder.nativeOrder()))
                pcmTimeUs = info.presentationTimeUs.coerceAtLeast(0)
            }
            decoder.releaseOutputBuffer(index, false)
            decoderDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        }
    }

    private fun writePcm() {
        val data = pcm
        if (data == null && (!decoderDone || encoderInputDone)) return
        val encoder = encoder ?: createEncoder().also { encoder = it }
        val index = encoder.dequeueInputBuffer(1_000)
        if (index < 0) return
        if (data == null) {
            encoder.queueInputBuffer(index, 0, 0, pcmTimeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            encoderInputDone = true
            return
        }
        val target = encoder.getInputBuffer(index)!!
        val frameSize = channels * 2
        val size = minOf(data.remaining(), target.remaining() / frameSize * frameSize)
        val part = data.duplicate()
        part.limit(part.position() + size)
        target.put(part)
        encoder.queueInputBuffer(index, 0, size, pcmTimeUs, 0)
        data.position(data.position() + size)
        pcmTimeUs += size.toLong() / frameSize * 1_000_000 / sampleRate
        if (data.remaining() < frameSize) pcm = null
    }

    private fun readAac() {
        val encoder = encoder ?: return
        while (true) {
            val index = encoder.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outputFormat = encoder.outputFormat
            } else if (index >= 0) {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val data = encoder.getOutputBuffer(index)!!
                    data.position(info.offset)
                    samples.addLast(Sample(ByteArray(info.size).also { data.get(it) }, info.presentationTimeUs))
                }
                encoder.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    encoderDone = true
                    return
                }
            } else {
                return
            }
        }
    }

    private fun createEncoder(): MediaCodec {
        val mime = MediaFormat.MIMETYPE_AUDIO_AAC
        val format = MediaFormat.createAudioFormat(mime, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, if (channels == 1) 96_000 else 64_000 * channels)
        }
        val encoder = MediaCodec.createEncoderByType(mime)
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            return encoder
        } catch (e: Exception) {
            encoder.release()
            throw e
        }
    }

    private fun toPcm16(data: ByteBuffer): ByteBuffer {
        val output: ByteBuffer
        when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_16BIT -> {
                output = ByteBuffer.allocate(data.remaining()).order(ByteOrder.nativeOrder())
                output.put(data)
            }
            AudioFormat.ENCODING_PCM_FLOAT -> {
                output = ByteBuffer.allocate(data.remaining() / 2).order(ByteOrder.nativeOrder())
                while (data.remaining() >= 4) {
                    output.putShort((data.getFloat().coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
                }
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                output = ByteBuffer.allocate(data.remaining() / 3 * 2).order(ByteOrder.nativeOrder())
                while (data.remaining() >= 3) {
                    data.get() // Least significant byte
                    output.put(data.get()).put(data.get())
                }
            }
            AudioFormat.ENCODING_PCM_32BIT -> {
                output = ByteBuffer.allocate(data.remaining() / 2).order(ByteOrder.nativeOrder())
                while (data.remaining() >= 4) output.putShort((data.getInt() shr 16).toShort())
            }
            else -> throw CompressionException("Unsupported audio encoding: $pcmEncoding")
        }
        output.flip()
        return output
    }

    private fun releaseCodecs() {
        quietly { decoder.stop() }
        quietly { decoder.release() }
        quietly { encoder?.stop() }
        quietly { encoder?.release() }
    }

    override fun release() {
        releaseCodecs()
        extractor.release()
    }
}
