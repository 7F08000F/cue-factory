package com.cuefactory.core.audio

import java.io.File
import java.io.RandomAccessFile

/**
 * Rewrites FLAC frame headers so a sliced/stitched stream is a valid standalone file.
 *
 * Problems we fix:
 * 1. Frame-copy / hybrid middle keep the parent album's absolute frame/sample numbers
 *    → many players refuse to play (Poweramp is more tolerant).
 * 2. Hybrid lead/trail often have a different block size than the middle. Keeping the
 *    fixed-blocksize strategy makes naive decoders compute pts as
 *    `frame_number * STREAMINFO.blocksize`, so timestamps jump. For mixed block sizes we
 *    emit **variable** strategy with absolute sample numbers.
 *
 * For pure FrameCopy of uniform block-size slices we keep **fixed** strategy and only
 * renumber frame indices 0,1,2… (preserves byte-identical payload when numbers already 0-based).
 *
 * Header CRC-8 and frame CRC-16 are recomputed. UTF-8 coded number length may change.
 *
 * Implementation notes:
 * - Frames are read into one reusable buffer (sequential source reads) and rewritten in
 *   place before being written out; no per-frame byte-array allocation.
 * - A frame whose coded number length is unchanged is patched in place (only the number
 *   bytes + header CRC-8 + frame CRC-16 change). A length change shifts the frame body
 *   into the output buffer.
 */
internal object FlacFrameRenumber {
    private const val MIN_FRAME = 6
    /** Read window for streaming frames; a frame may not exceed it. */
    private const val READ_CHUNK_BYTES = 512 * 1024
    /** Writes are batched to this size to avoid a syscall per frame. */
    private const val WRITE_CHUNK_BYTES = 1024 * 1024
    /** Room for a coded number growing up to 7 UTF-8 bytes plus block/sample-rate extras. */
    private const val HEADER_SLACK_BYTES = 16

    enum class Mode {
        /** Keep fixed strategy; write frame index (0,1,2…). Requires uniform block size. */
        FixedFrameIndex,
        /** Force variable strategy; write absolute sample number. Safe for hybrid stitch. */
        VariableSampleNumber,
    }

    /**
     * Copy [frames] from [source], rewriting headers per [mode].
     *
     * @return pair of (framesWritten, samplesWritten)
     */
    fun copyRenumbered(
        source: File,
        frames: List<FlacFrameIndex.Frame>,
        out: RandomAccessFile,
        baseSample: Long = 0L,
        baseFrameIndex: Int = 0,
        mode: Mode = Mode.VariableSampleNumber,
    ): Pair<Int, Long> {
        if (frames.isEmpty()) return 0 to 0L

        // Fast path: pure FrameCopy of prefix already numbered 0..n-1 with fixed strategy
        // and [mode] FixedFrameIndex — raw byte copy is valid and bit-identical.
        if (mode == Mode.FixedFrameIndex &&
            baseFrameIndex == 0 &&
            baseSample == 0L &&
            frames.first().index == 0
        ) {
            val first = frames.first()
            val last = frames.last()
            FlacRemuxWriter.copyBytes(source, first.byteOffset, last.endByte - first.byteOffset, out)
            return frames.size to frames.sumOf { it.sampleCount.toLong() }
        }

        var sampleCursor = baseSample
        var frameCursor = baseFrameIndex
        var samplesWritten = 0L
        // Per-frame staging slot: frame bytes + slack for a growing header. One allocation for the
        // whole call; frames are copied in from a large read window and written out in batches.
        var maxFrameBytes = 0
        for (frame in frames) if (frame.byteLength > maxFrameBytes) maxFrameBytes = frame.byteLength
        val slot = ByteArray(maxFrameBytes + HEADER_SLACK_BYTES)
        val writeBuf = ByteArray(WRITE_CHUNK_BYTES)
        var writeLen = 0
        fun flush() {
            if (writeLen > 0) {
                out.write(writeBuf, 0, writeLen)
                writeLen = 0
            }
        }
        fun emit(buf: ByteArray, off: Int, len: Int) {
            if (len > writeBuf.size) {
                flush()
                out.write(buf, off, len)
                return
            }
            if (writeLen + len > writeBuf.size) flush()
            System.arraycopy(buf, off, writeBuf, writeLen, len)
            writeLen += len
        }

        // Contiguous frame ranges (all indexed slices) stream through one read window; a gap falls
        // back to a seek per frame. Either way the staging slot is reused — no per-frame arrays.
        var contiguous = true
        var expectByte = frames.first().byteOffset
        for (frame in frames) {
            if (frame.byteOffset != expectByte) {
                contiguous = false
                break
            }
            expectByte = frame.endByte
        }
        val readWindow = ByteArray(maxOf(maxFrameBytes + HEADER_SLACK_BYTES, READ_CHUNK_BYTES))

        RandomAccessFile(source, "r").use { input ->
            if (contiguous) {
                val endByte = frames.last().endByte
                input.seek(frames.first().byteOffset)
                var windowStart = frames.first().byteOffset
                var windowLen = 0
                for (frame in frames) {
                    var rel = (frame.byteOffset - windowStart).toInt()
                    if (rel < 0 || rel + frame.byteLength > windowLen) {
                        if (rel > 0 && rel <= windowLen) {
                            System.arraycopy(readWindow, rel, readWindow, 0, windowLen - rel)
                            windowStart += rel
                            windowLen -= rel
                        } else {
                            windowStart = frame.byteOffset
                            windowLen = 0
                        }
                        while (windowLen < readWindow.size && windowStart + windowLen < endByte) {
                            val want = minOf(
                                (readWindow.size - windowLen).toLong(),
                                endByte - (windowStart + windowLen),
                            ).toInt()
                            val got = input.read(readWindow, windowLen, want)
                            if (got <= 0) break
                            windowLen += got
                        }
                        rel = (frame.byteOffset - windowStart).toInt()
                        if (rel < 0 || rel + frame.byteLength > windowLen) {
                            throw IllegalStateException("Unexpected EOF copying FLAC frames")
                        }
                    }
                    System.arraycopy(readWindow, rel, slot, 0, frame.byteLength)
                    val number = if (mode == Mode.FixedFrameIndex) frameCursor.toLong() else sampleCursor
                    val newLength = renumberInBuffer(
                        slot, 0, frame.byteLength, number, mode == Mode.VariableSampleNumber,
                    )
                    emit(slot, 0, newLength)
                    sampleCursor += frame.sampleCount
                    samplesWritten += frame.sampleCount
                    frameCursor++
                }
            } else {
                for (frame in frames) {
                    input.seek(frame.byteOffset)
                    input.readFully(slot, 0, frame.byteLength)
                    val number = if (mode == Mode.FixedFrameIndex) frameCursor.toLong() else sampleCursor
                    val newLength = renumberInBuffer(
                        slot, 0, frame.byteLength, number, mode == Mode.VariableSampleNumber,
                    )
                    emit(slot, 0, newLength)
                    sampleCursor += frame.sampleCount
                    samplesWritten += frame.sampleCount
                    frameCursor++
                }
            }
        }
        flush()
        return frames.size to samplesWritten
    }

    /**
     * Walk every frame in a FLAC file and rewrite numbers starting at [baseSample].
     * Always uses variable sample numbers (hybrid lead/trail may differ in block size).
     */
    fun copyFileAudioRenumbered(
        source: File,
        out: RandomAccessFile,
        baseSample: Long = 0L,
        baseFrameIndex: Int = 0,
    ): Pair<Int, Long> {
        val index = FlacFrameIndex().build(source)
        return copyRenumbered(
            source = source,
            frames = index.frames,
            out = out,
            baseSample = baseSample,
            baseFrameIndex = baseFrameIndex,
            mode = Mode.VariableSampleNumber,
        )
    }

    /**
     * Prefer fixed frame indices when every frame shares the same sample count;
     * otherwise variable sample numbers (required for hybrid mixed edges).
     */
    fun preferredMode(frames: List<FlacFrameIndex.Frame>): Mode {
        if (frames.isEmpty()) return Mode.FixedFrameIndex
        val n = frames.first().sampleCount
        return if (frames.all { it.sampleCount == n }) Mode.FixedFrameIndex else Mode.VariableSampleNumber
    }

    /**
     * Rewrite coded number; optionally force variable blocking strategy.
     * Returns a new array (kept for callers/tests that need an immutable copy).
     */
    fun renumberFrame(
        frame: ByteArray,
        number: Long,
        forceVariable: Boolean,
    ): ByteArray {
        // Slack: a coded number can grow (e.g. 1 → 4 UTF-8 bytes) and push the frame length up.
        val out = ByteArray(frame.size + HEADER_SLACK_BYTES)
        System.arraycopy(frame, 0, out, 0, frame.size)
        val newLength = renumberInBuffer(out, 0, frame.size, number, forceVariable)
        return if (newLength == out.size) out else out.copyOf(newLength)
    }

    /**
     * Rewrite the frame header inside [buf] at [offset] with byte length [length].
     * Returns the new frame length (may grow/shrink when the coded number changes length).
     * The frame body is shifted in place when the header length changes; the frame's
     * CRC-16 is recomputed over the final frame bytes.
     */
    fun renumberInBuffer(
        buf: ByteArray,
        offset: Int,
        length: Int,
        number: Long,
        forceVariable: Boolean,
    ): Int {
        if (length < MIN_FRAME + 2) {
            throw IllegalArgumentException("Frame too short: $length")
        }
        val b0 = buf[offset].toInt() and 0xFF
        val b1 = buf[offset + 1].toInt() and 0xFF
        if (b0 != 0xFF || (b1 and 0xFE) != 0xF8) {
            throw IllegalArgumentException("Not a FLAC frame sync")
        }
        val oldNumLen = utf8LengthAt(buf, offset + 4)
            ?: throw IllegalArgumentException("Bad frame number UTF-8")
        val oldUtfValue = readUtf8At(buf, offset + 4, oldNumLen)

        var pos = 4 + oldNumLen
        val blockSizeCode = (buf[offset + 2].toInt() and 0xF0) shr 4
        val sampleRateCode = buf[offset + 2].toInt() and 0x0F
        pos = skipBlockSizeExtra(blockSizeCode, buf, offset, length, pos)
        pos = skipSampleRateExtra(sampleRateCode, buf, offset, length, pos)
        if (pos >= length - 2) {
            throw IllegalArgumentException("Truncated frame header")
        }
        val headerCrcPos = pos
        val storedHeaderCrc = buf[offset + headerCrcPos].toInt() and 0xFF
        val calcHeaderCrc = FlacCrc.crc8(buf, offset, headerCrcPos)
        if (storedHeaderCrc != calcHeaderCrc) {
            throw IllegalArgumentException(
                "Header CRC-8 mismatch (stored=$storedHeaderCrc calc=$calcHeaderCrc)",
            )
        }

        val newB1 = if (forceVariable) (b1 or 0x01) else (b1 and 0xFE)
        val strategyOk = if (forceVariable) (b1 and 0x01) != 0 else (b1 and 0x01) == 0

        // Fast path: same number length and strategy already correct — patch number bytes in place.
        val newNumLen = utf8LengthFor(number)
        if (strategyOk && newNumLen == oldNumLen && oldUtfValue == number) {
            // Nothing changes at all (byte-identical frame), matching the previous behavior.
            return length
        }
        if (strategyOk && newNumLen == oldNumLen) {
            // Patch coded number in place, recompute header CRC-8 and frame CRC-16.
            buf[offset + 1] = newB1.toByte()
            writeUtf8(buf, offset + 4, newNumLen, number)
            val newHeaderCrc = FlacCrc.crc8(buf, offset, headerCrcPos)
            buf[offset + headerCrcPos] = newHeaderCrc.toByte()
            val bodyEnd = length - 2
            val frameCrc = FlacCrc.crc16(buf, offset, bodyEnd)
            buf[offset + bodyEnd] = ((frameCrc shr 8) and 0xFF).toByte()
            buf[offset + bodyEnd + 1] = (frameCrc and 0xFF).toByte()
            return length
        }

        // Number length changes (or strategy flips with different UTF length): rebuild header and
        // shift the body. This is rare (only when the coded number crosses a UTF length boundary).
        val bodyStart = headerCrcPos + 1 // after CRC-8
        val bodyEnd = length - 2 // exclude CRC-16
        if (bodyEnd < bodyStart) {
            throw IllegalArgumentException("Degenerate frame body")
        }
        val extrasLen = headerCrcPos - (4 + oldNumLen)
        val newHeaderLen = 4 + newNumLen + extrasLen + 1 // includes CRC-8
        val newFrameLen = newHeaderLen + (bodyEnd - bodyStart) + 2
        if (newFrameLen > buf.size - offset) {
            throw IllegalArgumentException("Frame buffer too small for rewritten frame: $newFrameLen")
        }
        // Capture extras before shifting: a shorter header can overwrite them when the body moves left.
        val extras = if (extrasLen > 0) {
            buf.copyOfRange(offset + 4 + oldNumLen, offset + 4 + oldNumLen + extrasLen)
        } else null
        // Move body (including old CRC-16 bytes) to its new position.
        val bodyLen = bodyEnd - bodyStart
        if (newFrameLen != length) {
            System.arraycopy(buf, offset + bodyStart, buf, offset + newHeaderLen, bodyLen)
        }
        // Rebuild header bytes [0, newHeaderLen).
        val h = offset
        buf[h + 1] = newB1.toByte()
        writeUtf8(buf, h + 4, newNumLen, number)
        if (extras != null) {
            System.arraycopy(extras, 0, buf, h + 4 + newNumLen, extrasLen)
        }
        val newHeaderCrc = FlacCrc.crc8(buf, h, newHeaderLen - 1)
        buf[h + newHeaderLen - 1] = newHeaderCrc.toByte()
        val crcPos = h + newFrameLen - 2
        val frameCrc = FlacCrc.crc16(buf, h, newFrameLen - 2)
        buf[crcPos] = ((frameCrc shr 8) and 0xFF).toByte()
        buf[crcPos + 1] = (frameCrc and 0xFF).toByte()
        return newFrameLen
    }

    private fun readU16(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
    }

    /** UTF-8 coded number byte length at [offset], or null when invalid. */
    private fun utf8LengthAt(buf: ByteArray, offset: Int): Int? {
        if (offset >= buf.size) return null
        val first = buf[offset].toInt() and 0xFF
        val bytes = when {
            first < 0x80 -> 1
            first and 0xE0 == 0xC0 -> 2
            first and 0xF0 == 0xE0 -> 3
            first and 0xF8 == 0xF0 -> 4
            first and 0xFC == 0xF8 -> 5
            first and 0xFE == 0xFC -> 6
            first == 0xFE -> 7
            else -> return null
        }
        if (offset + bytes > buf.size) return null
        for (i in 1 until bytes) {
            val c = buf[offset + i].toInt() and 0xFF
            if (c and 0xC0 != 0x80) return null
        }
        return bytes
    }

    private fun readUtf8At(buf: ByteArray, offset: Int, bytes: Int): Long {
        val first = buf[offset].toInt() and 0xFF
        var v = when (bytes) {
            1 -> first.toLong()
            else -> (first and (0x7F shr bytes)).toLong()
        }
        for (i in 1 until bytes) {
            val c = buf[offset + i].toInt() and 0xFF
            v = (v shl 6) or (c and 0x3F).toLong()
        }
        return v
    }

    private fun utf8LengthFor(n: Long): Int {
        require(n >= 0) { "negative coded number" }
        if (n < 0x80) return 1
        val caps = intArrayOf(0, 7, 11, 16, 21, 26, 31, 36)
        for (nbytes in 2..7) {
            if (n < (1L shl caps[nbytes]) || nbytes == 7) return nbytes
        }
        throw IllegalArgumentException("number too large for FLAC UTF-8: $n")
    }

    private fun writeUtf8(buf: ByteArray, offset: Int, bytes: Int, n: Long) {
        if (bytes == 1) {
            buf[offset] = n.toByte()
            return
        }
        val firstDataBits = (7 - bytes).coerceAtLeast(0)
        val shift = 6 * (bytes - 1)
        var first = ((1 shl bytes) - 1) shl (8 - bytes)
        if (firstDataBits > 0) {
            first = first or (((n shr shift).toInt()) and ((1 shl firstDataBits) - 1))
        }
        buf[offset] = first.toByte()
        var idx = 1
        for (k in (bytes - 2) downTo 0) {
            buf[offset + idx++] = (0x80 or (((n shr (6 * k)).toInt()) and 0x3F)).toByte()
        }
    }

    /** FLAC "UTF-8" coded number (up to 36-bit payload, 1–7 bytes). */
    internal fun encodeUtf8(n: Long): ByteArray {
        val size = utf8LengthFor(n)
        val out = ByteArray(size)
        writeUtf8(out, 0, size, n)
        return out
    }

    private fun skipBlockSizeExtra(code: Int, buf: ByteArray, offset: Int, length: Int, pos: Int): Int {
        return when (code) {
            6 -> pos + 1
            7 -> pos + 2
            else -> pos
        }.also {
            if (it > length) throw IllegalArgumentException("blocksize extra past end")
        }
    }

    private fun skipSampleRateExtra(code: Int, buf: ByteArray, offset: Int, length: Int, pos: Int): Int {
        return when (code) {
            12 -> pos + 1
            13, 14 -> pos + 2
            else -> pos
        }.also {
            if (it > length) throw IllegalArgumentException("samplerate extra past end")
        }
    }
}