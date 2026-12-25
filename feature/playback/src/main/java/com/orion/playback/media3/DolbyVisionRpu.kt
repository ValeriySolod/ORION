package com.orion.playback.media3

import java.io.ByteArrayOutputStream

/**
 * Dolby Vision RPU handling for Profile 7. [toProfile81] rewrites an RPU so that the base layer alone
 * forms a Profile 8.1 stream: the reshaping curves become identity, the NLQ (FEL residual) part is
 * removed and the display-management metadata is kept bit for bit. The source RPU must pass its CRC and
 * a full structural walk; anything unexpected returns null and the caller keeps the HDR10 base layer.
 * Syntax follows ETSI GS CCM 001 as implemented by libavcodec/dovi_rpudec.c.
 */
internal object DolbyVisionRpu {
    private const val PREFIX = 0x19

    /** [nal] holds one complete RPU NAL unit (type 62) starting with its two-byte header. */
    fun toProfile81(nal: ByteArray, offset: Int, length: Int): ByteArray? = try {
        convert(unescape(nal, offset + 2, length - 2))?.let(::wrap)
    } catch (_: IndexOutOfBoundsException) {
        null
    } catch (_: IllegalStateException) {
        null
    }

    private fun convert(raw: ByteArray): ByteArray? {
        var end = raw.size
        while (end > 0 && raw[end - 1].toInt() == 0) end--
        if (end < 8 || raw[0].toInt() != PREFIX || raw[end - 1].toInt() and 0xff != 0x80) return null
        val crcAt = end - 5
        val stored = (raw[crcAt].u() shl 24) or (raw[crcAt + 1].u() shl 16) or (raw[crcAt + 2].u() shl 8) or raw[crcAt + 3].u()
        if (crc32(raw, 1, crcAt) != stored) return null
        val r = BitReader(raw, 1, crcAt)
        if (r.bits(6) != 2) return null
        val format = r.bits(11)
        r.bits(4) // vdr_rpu_profile
        val level = r.bits(4)
        if (r.bits(1) == 0) return null
        val chromaFilter = r.bits(1)
        val coefType = r.bits(2)
        if (coefType > 1) return null
        val denom = if (coefType == 0) r.ue().also { check(it in 13..32) } else 32
        val normalized = r.bits(2)
        val fullRange = r.bits(1)
        val depths = format and 0x700 == 0
        var blDepth = 0
        var elDepthRaw = 0
        var vdrDepth = 0
        var spatial = 0
        var disableResidual = 1
        if (depths) {
            blDepth = r.ue() + 8
            elDepthRaw = r.ue()
            vdrDepth = r.ue()
            check(blDepth <= 16 && (elDepthRaw and 0xff) <= 8 && vdrDepth <= 8)
            spatial = r.bits(1)
            r.bits(3)
            r.bits(1) // el_spatial_resampling_filter_flag
            disableResidual = r.bits(1)
        } else return null
        val elDepth = (elDepthRaw and 0xff) + 8
        val dmPresent = r.bits(1)
        val usePrevious = r.bits(1)
        val nlq = depths && disableResidual == 0
        if (usePrevious == 1) {
            r.ue()
        } else {
            r.ue(); r.ue(); r.ue()
            val pivots = IntArray(3)
            for (c in 0 until 3) {
                pivots[c] = r.ue() + 2
                check(pivots[c] <= 9)
                r.skip(pivots[c] * blDepth)
            }
            var nlqMethod = 0
            if (nlq) {
                nlqMethod = r.bits(3)
                r.skip(2 * blDepth)
            }
            r.ue(); r.ue()
            val coefficient = { r.se(); r.skip(denom) }
            val floatOrFixed: () -> Unit = if (coefType == 0) coefficient else ({ r.skip(32) })
            for (c in 0 until 3) {
                repeat(pivots[c] - 1) {
                    when (r.ue()) {
                        0 -> {
                            val order = r.ue() + 1
                            check(order <= 2)
                            if (order == 1) check(r.bits(1) == 0)
                            repeat(order + 1) { floatOrFixed() }
                        }
                        1 -> {
                            val order = r.bits(2) + 1
                            check(order <= 3)
                            floatOrFixed()
                            repeat(order * 7) { floatOrFixed() }
                        }
                        else -> return null
                    }
                }
            }
            if (nlq) {
                val unsigned: () -> Unit = if (coefType == 0) ({ r.ue(); r.skip(denom) }) else ({ r.skip(32) })
                for (c in 0 until 3) {
                    r.skip(elDepth)
                    unsigned()
                    if (nlqMethod == 0) { unsigned(); unsigned() }
                }
            }
        }
        val w = BitWriter()
        w.bits(2, 6); w.bits(format, 11); w.bits(1, 4); w.bits(level, 4); w.bits(1, 1)
        w.bits(chromaFilter, 1); w.bits(coefType, 2)
        if (coefType == 0) w.ue(denom)
        w.bits(normalized, 2); w.bits(fullRange, 1)
        w.ue(blDepth - 8); w.ue(elDepthRaw); w.ue(vdrDepth)
        w.bits(spatial, 1); w.bits(0, 3); w.bits(0, 1); w.bits(1, 1)
        w.bits(dmPresent, 1); w.bits(0, 1)
        w.ue(0); w.ue(0); w.ue(0)
        repeat(3) { w.ue(0); w.bits(0, blDepth); w.bits((1 shl blDepth) - 1, blDepth) }
        w.ue(0); w.ue(0)
        repeat(3) {
            w.ue(0); w.ue(0); w.bits(0, 1)
            if (coefType == 0) {
                w.se(0); w.bits(0, denom)
                w.se(1); w.bits(0, denom)
            } else {
                w.bits(0, 32)
                w.bits(0x3F800000, 32)
            }
        }
        if (dmPresent == 1) {
            val start = r.position
            r.ue(); r.ue(); r.ue()
            r.skip(9 * 16 + 3 * 32 + 9 * 16 + 16 + 16 + 16 + 32 + 5 + 2 + 2 + 2 + 12 + 12 + 10)
            copyExtensionBlocks(r, w, start)
            if (r.remaining() > 8) copyExtensionBlocks(r, w, r.position)
        }
        check(r.remaining() < 8 && (r.remaining() == 0 || r.bits(r.remaining()) == 0))
        w.align()
        val body = w.toByteArray()
        val out = ByteArray(body.size + 6)
        out[0] = PREFIX.toByte()
        body.copyInto(out, 1)
        val crc = crc32(out, 1, body.size + 1)
        for (i in 0 until 4) out[body.size + 1 + i] = (crc ushr (24 - 8 * i)).toByte()
        out[out.size - 1] = 0x80.toByte()
        return out
    }

    /** Copies bits from [start] through num_ext_blocks, re-aligns, then copies the blocks themselves. */
    private fun copyExtensionBlocks(r: BitReader, w: BitWriter, start: Int) {
        val count = r.ue()
        w.copy(r, start, r.position)
        r.align()
        w.align()
        val blocks = r.position
        repeat(count) {
            val length = r.ue()
            check(length <= 4096)
            r.bits(8)
            r.skip(length * 8)
        }
        w.copy(r, blocks, r.position)
    }

    private fun wrap(rbsp: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(rbsp.size + 16)
        out.write(0x7C); out.write(0x01)
        var zeros = 0
        for (byte in rbsp) {
            val value = byte.toInt() and 0xff
            if (zeros >= 2 && value <= 3) {
                out.write(3)
                zeros = 0
            }
            out.write(value)
            zeros = if (value == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private fun unescape(data: ByteArray, offset: Int, length: Int): ByteArray {
        val out = ByteArray(length)
        var size = 0
        var zeros = 0
        for (i in offset until offset + length) {
            val value = data[i].toInt() and 0xff
            if (zeros >= 2 && value == 3) {
                zeros = 0
                continue
            }
            out[size++] = data[i]
            zeros = if (value == 0) zeros + 1 else 0
        }
        return out.copyOf(size)
    }

    private val table = IntArray(256) { index ->
        var c = index shl 24
        repeat(8) { c = if (c and Int.MIN_VALUE != 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
        c
    }

    /** CRC-32/MPEG-2 over [from, to). */
    private fun crc32(data: ByteArray, from: Int, to: Int): Int {
        var crc = -1
        for (i in from until to) crc = (crc shl 8) xor table[((crc ushr 24) xor data[i].u()) and 0xff]
        return crc
    }

    private fun Byte.u() = toInt() and 0xff

    private class BitReader(private val data: ByteArray, from: Int, private val end: Int) {
        var position = from * 8
            private set
        private val limit = end * 8

        fun remaining() = limit - position

        fun bits(count: Int): Int {
            check(count in 0..32 && position + count <= limit)
            var value = 0L
            repeat(count) {
                value = (value shl 1) or ((data[position ushr 3].toInt() ushr (7 - (position and 7))) and 1).toLong()
                position++
            }
            return value.toInt()
        }

        fun skip(count: Int) {
            check(count >= 0 && position + count <= limit)
            position += count
        }

        fun ue(): Int {
            var zeros = 0
            while (bits(1) == 0) check(++zeros <= 31)
            return ((1L shl zeros) - 1 + bits(zeros).toLong().and(0xffffffffL)).toInt()
        }

        fun se(): Int {
            val code = ue().toLong() and 0xffffffffL
            return if (code and 1L == 1L) ((code + 1) / 2).toInt() else (-(code / 2)).toInt()
        }

        fun align() {
            val pad = (8 - (position and 7)) and 7
            check(bits(pad) == 0)
        }

        fun bitAt(index: Int) = (data[index ushr 3].toInt() ushr (7 - (index and 7))) and 1
    }

    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var current = 0
        private var filled = 0

        fun bit(value: Int) {
            current = (current shl 1) or (value and 1)
            if (++filled == 8) {
                out.write(current)
                current = 0
                filled = 0
            }
        }

        fun bits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bit(value ushr i)
        }

        fun ue(value: Int) {
            val code = value.toLong() + 1
            val length = 63 - java.lang.Long.numberOfLeadingZeros(code)
            repeat(length) { bit(0) }
            for (i in length downTo 0) bit((code ushr i).toInt())
        }

        fun se(value: Int) = ue(if (value > 0) 2 * value - 1 else -2 * value)

        fun copy(reader: BitReader, from: Int, to: Int) {
            for (index in from until to) bit(reader.bitAt(index))
        }

        fun align() {
            while (filled != 0) bit(0)
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }
}
