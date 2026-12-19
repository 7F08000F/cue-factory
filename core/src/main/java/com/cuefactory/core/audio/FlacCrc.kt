package com.cuefactory.core.audio

/**
 * FLAC CRC helpers (table-driven, slice-by-8 for the 16-bit frame CRC).
 *
 * Spec polynomials:
 * - header CRC-8:  x^8 + x^2 + x^1 + x^0  (0x07)
 * - frame CRC-16: x^16 + x^15 + x^2 + 1   (0x8005)
 *
 * Frame indexing and middle-frame renumbering are CRC-16-bound on large albums,
 * so the bulk path consumes eight bytes per iteration using precomputed slice
 * tables. Results are bit-identical to the byte-at-a-time reference.
 */
internal object FlacCrc {
    private val CRC8_TABLE = IntArray(256) { i ->
        var crc = i
        repeat(8) {
            crc = if ((crc and 0x80) != 0) {
                (crc shl 1) xor 0x07
            } else {
                crc shl 1
            }
        }
        crc and 0xFF
    }

    /** CRC-16 tables; [CRC16_TABLES][k] advances a byte k*8 extra zero shifts. */
    private val CRC16_TABLES: Array<IntArray> = Array(8) { slice ->
        IntArray(256) { i ->
            var crc = i shl 8
            repeat(8 + slice * 8) {
                crc = if ((crc and 0x8000) != 0) {
                    (crc shl 1) xor 0x8005
                } else {
                    crc shl 1
                }
            }
            crc and 0xFFFF
        }
    }
    private val T0 = CRC16_TABLES[0]
    private val T1 = CRC16_TABLES[1]
    private val T2 = CRC16_TABLES[2]
    private val T3 = CRC16_TABLES[3]
    private val T4 = CRC16_TABLES[4]
    private val T5 = CRC16_TABLES[5]
    private val T6 = CRC16_TABLES[6]
    private val T7 = CRC16_TABLES[7]

    fun crc8(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = 0
        val end = offset + length
        var i = offset
        val table = CRC8_TABLE
        while (i < end) {
            crc = table[crc xor (data[i].toInt() and 0xFF)]
            i++
        }
        return crc
    }

    fun crc16(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        return crc16Update(0, data, offset, length)
    }

    fun crc16Update(crc: Int, value: Int): Int {
        val idx = ((crc shr 8) xor (value and 0xFF)) and 0xFF
        return ((crc shl 8) xor T0[idx]) and 0xFFFF
    }

    /** Batch CRC-16 over a byte range (hot path for frame body indexing and renumber). */
    fun crc16Update(crcIn: Int, data: ByteArray, offset: Int, length: Int): Int {
        var crc = crcIn and 0xFFFF
        var i = offset
        val end = offset + length
        val limit = end - 8
        val t0 = T0
        val t1 = T1
        val t2 = T2
        val t3 = T3
        val t4 = T4
        val t5 = T5
        val t6 = T6
        val t7 = T7
        while (i <= limit) {
            val hi = ((crc shr 8) xor (data[i].toInt() and 0xFF)) and 0xFF
            val lo = ((crc and 0xFF) xor (data[i + 1].toInt() and 0xFF)) and 0xFF
            crc = t7[hi] xor
                t6[lo] xor
                t5[data[i + 2].toInt() and 0xFF] xor
                t4[data[i + 3].toInt() and 0xFF] xor
                t3[data[i + 4].toInt() and 0xFF] xor
                t2[data[i + 5].toInt() and 0xFF] xor
                t1[data[i + 6].toInt() and 0xFF] xor
                t0[data[i + 7].toInt() and 0xFF]
            i += 8
        }
        while (i < end) {
            val idx = ((crc shr 8) xor (data[i].toInt() and 0xFF)) and 0xFF
            crc = ((crc shl 8) xor t0[idx]) and 0xFFFF
            i++
        }
        return crc
    }

    fun crc16Update(crcIn: Int, data: java.nio.ByteBuffer, offset: Int, length: Int): Int {
        if (length <= 0) return crcIn and 0xFFFF
        // Heap buffers: use array path directly.
        if (data.hasArray()) {
            return crc16Update(crcIn, data.array(), data.arrayOffset() + offset, length)
        }
        // Direct/mmap buffers: bulk-copy into a reusable array. Per-byte
        // ByteBuffer.get() is very slow on Android ART (order-of-magnitude).
        var crc = crcIn
        var off = offset
        var rem = length
        val tmp = directCrcScratch()
        val dup = data.duplicate()
        while (rem > 0) {
            val n = minOf(rem, tmp.size)
            dup.position(off)
            dup.get(tmp, 0, n)
            crc = crc16Update(crc, tmp, 0, n)
            off += n
            rem -= n
        }
        return crc
    }

    fun crc8(data: java.nio.ByteBuffer, offset: Int, length: Int): Int {
        if (length <= 0) return 0
        if (data.hasArray()) {
            return crc8(data.array(), data.arrayOffset() + offset, length)
        }
        var crc = 0
        val table = CRC8_TABLE
        if (length <= 64) {
            var i = offset
            val end = offset + length
            while (i < end) {
                crc = table[crc xor (data.get(i).toInt() and 0xFF)]
                i++
            }
            return crc
        }
        val tmp = directCrcScratch()
        val dup = data.duplicate()
        var off = offset
        var rem = length
        while (rem > 0) {
            val n = minOf(rem, tmp.size)
            dup.position(off)
            dup.get(tmp, 0, n)
            crc = crc8Update(crc, tmp, 0, n)
            off += n
            rem -= n
        }
        return crc
    }

    private fun crc8Update(crcIn: Int, data: ByteArray, offset: Int, length: Int): Int {
        var crc = crcIn
        val end = offset + length
        var i = offset
        val table = CRC8_TABLE
        while (i < end) {
            crc = table[crc xor (data[i].toInt() and 0xFF)]
            i++
        }
        return crc
    }

    private fun directCrcScratch(): ByteArray {
        var buf = DIRECT_CRC_SCRATCH.get()
        if (buf == null) {
            buf = ByteArray(64 * 1024)
            DIRECT_CRC_SCRATCH.set(buf)
        }
        return buf
    }

    private val DIRECT_CRC_SCRATCH = ThreadLocal<ByteArray>()
}