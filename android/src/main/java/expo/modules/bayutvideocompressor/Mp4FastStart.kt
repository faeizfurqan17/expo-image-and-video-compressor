package expo.modules.bayutvideocompressor

import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Moves the index ("moov") of an MP4 file in front of the media data. */
internal object Mp4FastStart {
    private const val TAG = "BayutCompressor"
    private const val MAX_INDEX_SIZE = 64L * 1024 * 1024
    private const val HEADER = 8

    private class Atom(val type: String, val start: Long, val size: Long)

    /** Leaves the file as it is if it can't be optimized. */
    fun apply(file: File) {
        val temp = File(file.parentFile, "${file.name}.tmp")
        try {
            if (rewrite(file, temp)) temp.renameTo(file)
        } catch (e: Exception) {
            Log.w(TAG, "Could not optimize the file for streaming", e)
        } finally {
            temp.delete()
        }
    }

    private fun rewrite(file: File, target: File): Boolean {
        RandomAccessFile(file, "r").use { input ->
            val channel = input.channel
            val atoms = readAtoms(channel) ?: return false
            val moov = atoms.firstOrNull { it.type == "moov" } ?: return false
            val firstData = atoms.firstOrNull { it.type == "mdat" } ?: return false
            if (moov.start < firstData.start || moov.size > MAX_INDEX_SIZE) return false

            val index = ByteBuffer.allocate(moov.size.toInt())
            readFully(channel, index, moov.start)
            // Everything between the first media data and the index moves back by the size of the index
            if (!shiftOffsets(index, HEADER, index.capacity(), moov.size)) return false

            RandomAccessFile(target, "rw").use { output ->
                output.setLength(0)
                val out = output.channel
                copy(channel, 0, firstData.start, out)
                index.rewind()
                while (index.hasRemaining()) out.write(index)
                copy(channel, firstData.start, moov.start - firstData.start, out)
                val end = moov.start + moov.size
                copy(channel, end, channel.size() - end, out)
                return out.size() == channel.size()
            }
        }
    }

    private fun readAtoms(channel: FileChannel): List<Atom>? {
        val atoms = mutableListOf<Atom>()
        val header = ByteBuffer.allocate(16)
        var position = 0L
        while (position + HEADER <= channel.size()) {
            header.clear()
            header.limit(minOf(16L, channel.size() - position).toInt())
            readFully(channel, header, position)
            var size = header.getInt(0).toLong() and 0xffffffffL
            if (size == 1L && header.limit() == 16) size = header.getLong(8)
            if (size == 0L) size = channel.size() - position
            if (size < HEADER || position + size > channel.size()) return null
            atoms.add(Atom(typeAt(header, 4), position, size))
            position += size
        }
        return atoms
    }

    /** Adds [shift] to all chunk offsets. Returns false if one of them no longer fits. */
    private fun shiftOffsets(data: ByteBuffer, start: Int, end: Int, shift: Long): Boolean {
        var position = start
        while (position + HEADER <= end) {
            val size = data.getInt(position)
            if (size < HEADER || position + size > end) return false
            when (typeAt(data, position + 4)) {
                "trak", "mdia", "minf", "stbl" ->
                    if (!shiftOffsets(data, position + HEADER, position + size, shift)) return false
                "stco" -> for (i in 0 until data.getInt(position + 12)) {
                    val at = position + 16 + i * 4
                    val offset = (data.getInt(at).toLong() and 0xffffffffL) + shift
                    if (offset > 0xffffffffL) return false
                    data.putInt(at, offset.toInt())
                }
                "co64" -> for (i in 0 until data.getInt(position + 12)) {
                    val at = position + 16 + i * 8
                    data.putLong(at, data.getLong(at) + shift)
                }
            }
            position += size
        }
        return true
    }

    private fun typeAt(data: ByteBuffer, position: Int) =
        String(CharArray(4) { (data.get(position + it).toInt() and 0xff).toChar() })

    private fun readFully(channel: FileChannel, buffer: ByteBuffer, position: Long) {
        var at = position
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, at)
            if (read < 0) throw java.io.EOFException()
            at += read
        }
    }

    private fun copy(from: FileChannel, start: Long, length: Long, to: FileChannel) {
        var done = 0L
        while (done < length) {
            val count = from.transferTo(start + done, length - done, to)
            if (count <= 0) throw java.io.EOFException()
            done += count
        }
    }
}
