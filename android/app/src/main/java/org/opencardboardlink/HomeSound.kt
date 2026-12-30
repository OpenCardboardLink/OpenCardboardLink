package org.opencardboardlink

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The sound of a custom home. Slow: call it off the main thread. */
object HomeSound {
    const val STEREO = "stereo.wav"

    /**
     * Quest homes may have sound from all around in 4 channels (ambisonics: everything, left, up, ahead). Android would play those as four
     * loudspeakers, so that nearly all of it came from one side. Makes ordinary stereo of such a file in [folder] and returns
     * that; returns any other file as it is.
     */
    fun prepare(file: File, folder: File): File {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("the home's sound cannot be read")
            val format = extractor.getTrackFormat(track)
            if (format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != 4) return file
            extractor.selectTrack(track)
            val result = File(folder, STEREO)
            val size = BufferedOutputStream(result.outputStream()).use { out -> out.write(ByteArray(44)); decode(extractor, format, out) }
            RandomAccessFile(result, "rw").use { it.write(wavHeader(size, format.getInteger(MediaFormat.KEY_SAMPLE_RATE))) }
            return result
        } finally { extractor.release() }
    }

    private fun decode(extractor: MediaExtractor, format: MediaFormat, out: OutputStream): Int {
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var ended = false
            var size = 0
            var idle = 0
            while (true) {
                if (!ended) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val read = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                        ended = read < 0
                        codec.queueInputBuffer(i, 0, maxOf(0, read), maxOf(0L, extractor.sampleTime), if (ended) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        extractor.advance()
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != 4)
                    throw IOException("the home's sound cannot be read")
                if (o < 0) { if (++idle > 500) throw IOException("the home's sound cannot be read"); continue }
                idle = 0
                val data = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                val stereo = stereo(data.part(info.offset, info.size))
                out.write(stereo)
                size += stereo.size
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return size
                if (size > MOST_BYTES) return size // some ten minutes, which then start over
            }
        } finally { codec.release() }
    }

    private const val MOST_BYTES = 120 * 1024 * 1024

    /** Two channels of 16 bits from four of them, in the order W, Y, Z, X: everything, with more of the left on the left. */
    fun stereo(data: ByteBuffer): ByteArray {
        val frames = data.remaining() / 8
        val out = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val all = data.getShort(i * 8).toInt()
            val left = data.getShort(i * 8 + 2) / 2
            out.putShort((all + left).coerceIn(-32768, 32767).toShort())
            out.putShort((all - left).coerceIn(-32768, 32767).toShort())
        }
        return out.array()
    }

    /** The beginning of a WAV file with [size] bytes of stereo sound. */
    fun wavHeader(size: Int, rate: Int): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(36 + size); put("WAVEfmt ".toByteArray())
        putInt(16); putShort(1); putShort(2); putInt(rate); putInt(rate * 4); putShort(4); putShort(16)
        put("data".toByteArray()); putInt(size)
    }.array()
}
