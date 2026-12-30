package org.opencardboardlink

import java.io.IOException
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Some of a buffer, in the same byte order and without copying. Through [Buffer], as Android 6 lacks ByteBuffer's own functions. */
fun ByteBuffer.part(from: Int, size: Int): ByteBuffer {
    val copy = duplicate()
    (copy as Buffer).clear()
    (copy as Buffer).position(from)
    (copy as Buffer).limit(from + size)
    return copy.slice().order(order())
}

/**
 * A texture in Khronos' KTX format, version 1, as Quest homes have them: compressed for the graphics chip, with smaller
 * versions of itself. No Android dependencies.
 */
class Ktx(
    /** The GL format, never an sRGB one: everything else here is drawn without conversion too. */
    val format: Int,
    /** For uncompressed textures, otherwise 0. */
    val type: Int, val layout: Int,
    val width: Int, val height: Int,
    /** From the largest to the smallest. */
    val levels: List<ByteBuffer>,
) {
    val compressed get() = type == 0

    companion object {
        private val MAGIC = byteArrayOf(0xAB.toByte(), 0x4B, 0x54, 0x58, 0x20, 0x31, 0x31, 0xBB.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)
        private const val HEADER = 64
        private const val UNSIGNED_BYTE = 0x1401
        private val LAYOUTS = mapOf(0x1907 to 3, 0x1908 to 4) // RGB and RGBA

        fun isKtx(data: ByteBuffer) = data.remaining() >= HEADER && (0..4).all { data.get(data.position() + it) == MAGIC[it] }

        fun parse(source: ByteBuffer): Ktx {
            val data = source.slice().order(ByteOrder.LITTLE_ENDIAN)
            if (data.remaining() < HEADER || MAGIC.indices.any { data.get(it) != MAGIC[it] }) throw IOException("only version 1 of KTX textures works")
            if (data.getInt(12) == 0x01020304) data.order(ByteOrder.BIG_ENDIAN) else if (data.getInt(12) != 0x04030201) throw IOException("damaged texture")
            val type = data.getInt(16)
            val layout = data.getInt(24)
            val width = data.getInt(36)
            val height = data.getInt(40)
            val extra = data.getInt(60)
            if (width !in 1..16384 || height !in 1..16384 || data.getInt(44) > 1 || data.getInt(48) > 1 || data.getInt(52) != 1 ||
                extra < 0 || type != 0 && (type != UNSIGNED_BYTE || layout !in LAYOUTS)) throw IOException("this kind of texture does not work")
            val levels = ArrayList<ByteBuffer>()
            var at = HEADER + extra.toLong()
            for (i in 0 until data.getInt(56).coerceIn(1, 15)) {
                if (at + 4 > data.capacity()) throw IOException("damaged texture")
                val size = data.getInt(at.toInt())
                val from = at + 4
                if (size <= 0 || from + size > data.capacity()) throw IOException("damaged texture")
                val w = maxOf(1, width shr i)
                val h = maxOf(1, height shr i)
                // GL reads as much as the size of the picture says, so it must be there. Rows start at whole 4 bytes.
                if (type != 0 && size < (w * LAYOUTS.getValue(layout) + 3) / 4 * 4L * h) throw IOException("damaged texture")
                levels.add(data.part(from.toInt(), size))
                at = (from + size + 3) / 4 * 4
                if (w == 1 && h == 1) break
            }
            return Ktx(plain(data.getInt(28)), type, layout, width, height, levels)
        }

        /** The format without sRGB for those of ASTC and ETC2. */
        fun plain(format: Int) = when (format) {
            in 0x93D0..0x93DD -> format - 0x20
            0x9275, 0x9277, 0x9279 -> format - 1
            else -> format
        }
    }
}
