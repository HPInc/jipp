// © Copyright 2018 - 2025 HP Development Company, L.P.
// SPDX-License-Identifier: MIT

package com.hp.jipp.pdl.pwg

import com.hp.jipp.pdl.pwg.PwgSettings.Companion.BITS_PER_BYTE
import com.hp.jipp.pdl.util.TeeInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.ceil

/**
 * Encoder/Decoder for the PackBits algorithm described in the Wi-Fi Peer-to-Peer Services Print Technical
 * Specification v1.1
 */
class PackBits(
    /** Number of bits per pixel (1 for bi-level, 8 for grayscale, 24 for RGB) */
    private val bitsPerPixel: Int,
    /** Total number of pixels on each horizontal line */
    private val pixelsPerLine: Int
) {
    /** Number of bytes used to encode each PackBits pixel unit. */
    private val bytesPerPixel = ceil(bitsPerPixel.toDouble() / BITS_PER_BYTE).toInt()

    /** Decoded bytes per line: TRUNCATE((BitsPerPixel * Width + 7) / 8), computed without overflow. */
    private val bytesPerLine: Long = (bitsPerPixel.toLong() * pixelsPerLine + BITS_PER_BYTE - 1) / BITS_PER_BYTE

    /** Reads [inputPixels] until there are no more, writing encoded bytes to [outputBytes] */
    fun encode(inputPixels: InputStream, outputBytes: OutputStream) {
        EncodeContext(inputPixels, outputBytes, bytesPerPixel, pixelsPerLine).encode()
    }

    /** Manage the mutable context during encoding */
    private class EncodeContext(
        private val pixelsIn: InputStream,
        private val bytesOut: OutputStream,
        private val bytesPerPixel: Int, // bitsPerPixel: Int,
        pixelsPerLine: Int
    ) {
        private val bytesPerLine =
            bytesPerPixel * pixelsPerLine // ceil(bitsPerPixel.toDouble() / BITS_PER_BYTE * pixelsPerLine).toInt()
        private var lineArrayValid = false
        private var lineArray = ByteArray(bytesPerLine)
        private var nextLineArrayValid = false
        private var nextLineArray = ByteArray(bytesPerLine)
        private var lineRepeatCount = 0
        private var bytePos: Int = 0
        private var pixelCount: Int = 0

        /** Consume the next event from the current encoding context */
        fun encode() {
            while (readNextLine()) {
                bytesOut.write(lineRepeatCount - 1)
                encodePixelGroups()
            }
        }

        private fun encodePixelGroups() {
            bytePos = 0
            while (bytePos < lineArray.size) {
                if (bytePos + bytesPerPixel == lineArray.size) {
                    // Exactly one pixel left so encode it as repeating of 1
                    pixelCount = 1
                    encodeRepeatingPixelGroup()
                } else if (lineArray.equals(bytePos, bytesPerPixel, lineArray, bytePos + bytesPerPixel)) {
                    pixelCount = 2
                    seekNonMatchingPixel()
                    encodeRepeatingPixelGroup()
                } else {
                    // Non-repeating pixels, seek the first two matching pixels at end
                    pixelCount = 2
                    seekMatchingPixels()
                    if (pixelCount == 1) {
                        encodeRepeatingPixelGroup()
                    } else {
                        encodeNonRepeatingPixelGroup()
                    }
                }
            }
        }

        private fun seekNonMatchingPixel() {
            // Multiple repeating pixels, seek EOL or non-matching pixel
            var nextPixelIndex = bytePos + pixelCount * bytesPerPixel
            while (pixelCount < MAX_GROUP &&
                nextPixelIndex < lineArray.size &&
                lineArray.equals(bytePos, bytesPerPixel, lineArray, nextPixelIndex)
            ) {
                pixelCount++
                nextPixelIndex += bytesPerPixel
            }
        }

        private fun seekMatchingPixels() {
            var nextPixelIndex = bytePos + pixelCount * bytesPerPixel
            while (nextPixelIndex < lineArray.size && pixelCount < MAX_GROUP) {
                if (lineArray.equals(
                        nextPixelIndex - bytesPerPixel, bytesPerPixel,
                        lineArray, nextPixelIndex
                    )
                ) {
                    // We found two matching pixels so back up
                    pixelCount--
                    break
                } else {
                    pixelCount++
                    nextPixelIndex += bytesPerPixel
                }
            }
        }

        private fun encodeRepeatingPixelGroup() {
            bytesOut.write(pixelCount - 1)
            bytesOut.write(lineArray, bytePos, bytesPerPixel)
            bytePos += pixelCount * bytesPerPixel
        }

        private fun encodeNonRepeatingPixelGroup() {
            bytesOut.write(NON_REPEAT_SUBTRACT_FROM - pixelCount)
            bytesOut.write(lineArray, bytePos, bytesPerPixel * pixelCount)
            bytePos += pixelCount * bytesPerPixel
        }

        /** Compare a section of this ByteArray with a section of the same length in another byte array */
        private fun ByteArray.equals(offset: Int, length: Int, other: ByteArray, otherOffset: Int): Boolean {
            for (index in 0 until length) {
                if (this[offset + index] != other[otherOffset + index]) return false
            }
            return true
        }

        @Suppress("LoopWithTooManyJumpStatements")
        private fun readNextLine(): Boolean {
            lineArrayValid = false

            // Take the next line if we can
            if (nextLineArrayValid) {
                val swap = lineArray
                lineArray = nextLineArray
                nextLineArray = swap
                nextLineArrayValid = false
                lineArrayValid = true
            }

            // Read a new line if we need it
            if (!lineArrayValid) {
                if (!readLine(lineArray)) return false
            }

            // Now read additional lines beyond lineIn to see if there are repeats
            lineRepeatCount = 1
            while (lineRepeatCount <= MAX_LINE_REPEAT) {
                if (readLine(nextLineArray)) {
                    if (lineArray.contentEquals(nextLineArray)) {
                        lineRepeatCount++
                    } else {
                        // We found a different line so hold for later
                        nextLineArrayValid = true
                        break
                    }
                } else {
                    // No more lines to read
                    nextLineArrayValid = false
                    break
                }
            }
            return true
        }

        private fun readLine(into: ByteArray): Boolean {
            return when (val bytesRead = pixelsIn.read(into)) {
                -1 -> false
                into.size -> true
                else -> throw IOException("Could not read whole line ($bytesRead bytes instead of ${lineArray.size}")
            }
        }
    }

    /**
     * Read PackBits-encoded [inputBytes] into pixels in the OutputStream until [lines] have been reached.
     * If decoding fails, [outputPixels] may contain partial output; discard it rather than using it.
     */
    fun decode(inputBytes: InputStream, outputPixels: OutputStream, lines: Int) {
        decodeLines(inputBytes, lines) { bytes, offset, length, _ -> outputPixels.write(bytes, offset, length) }
    }

    /**
     * Read and validate [lines] of PackBits-encoded [inputBytes] without retaining any decoded pixels, so memory
     * use does not depend on the decoded size of the lines.
     */
    fun skip(inputBytes: InputStream, lines: Int) {
        decodeLines(inputBytes, lines, null)
    }

    /**
     * Decode [lines] from [inputBytes] in bounded chunks. A chunk never spans two lines, and the final chunk of
     * each line is marked with [onBytes]'s end-of-line argument. If [onBytes] is null, lines are validated only.
     * Repeated lines are decoded again from their encoded bytes rather than retained as decoded lines.
     */
    internal fun decodeLines(
        inputBytes: InputStream,
        lines: Int,
        onBytes: ((ByteArray, Int, Int, Boolean) -> Unit)?
    ) {
        val lineSize = lineSize()
        val writer = ChunkWriter(if (lines > 0) onBytes else null)
        val pixel = ByteArray(bytesPerPixel)
        var linesWritten = 0L
        while (linesWritten < lines) {
            val lineRepeat = inputBytes.read()
            if (lineRepeat == -1) throw IOException("Too few lines (read $linesWritten, expected $lines)")
            val count = lineRepeat + 1
            decodeRepeatedLine(inputBytes, writer, lineSize, pixel, count)
            linesWritten += count
        }
        if (linesWritten > lines) throw IOException("Too many lines (read $linesWritten, expected $lines)")
    }

    private fun decodeRepeatedLine(
        inputBytes: InputStream,
        writer: ChunkWriter,
        lineSize: Int,
        pixel: ByteArray,
        count: Int
    ) {
        val needsReplay = writer.hasConsumer && count > 1
        val encodedLine = if (needsReplay && !inputBytes.markSupported()) ReplayBuffer() else null
        if (encodedLine != null) {
            decodeLine(TeeInputStream(inputBytes, encodedLine), writer, lineSize, pixel)
            for (i in 1 until count) decodeLine(encodedLine.inputStream(), writer, lineSize, pixel)
        } else if (needsReplay) {
            inputBytes.mark(Int.MAX_VALUE)
            try {
                decodeLine(inputBytes, writer, lineSize, pixel)
                for (i in 1 until count) {
                    inputBytes.reset()
                    decodeLine(inputBytes, writer, lineSize, pixel)
                }
            } finally {
                inputBytes.mark(0)
            }
        } else {
            decodeLine(inputBytes, writer, lineSize, pixel)
        }
    }

    /** Buffers decoded output in fixed-size chunks before passing them to a consumer. */
    private class ChunkWriter(private val onBytes: ((ByteArray, Int, Int, Boolean) -> Unit)?) {
        val hasConsumer: Boolean get() = onBytes != null
        private val buffer = if (onBytes != null) ByteArray(CHUNK_SIZE) else null
        private var used = 0

        fun write(bytes: ByteArray) {
            val chunk = buffer ?: return
            var offset = 0
            while (offset < bytes.size) {
                val length = minOf(bytes.size - offset, chunk.size - used)
                bytes.copyInto(chunk, used, offset, offset + length)
                used += length
                offset += length
                if (used == chunk.size) flush(endOfLine = false)
            }
        }

        fun fill(value: Byte, count: Int) {
            val chunk = buffer ?: return
            var remaining = count
            while (remaining > 0) {
                val length = minOf(remaining, chunk.size - used)
                chunk.fill(value, used, used + length)
                used += length
                remaining -= length
                if (used == chunk.size) flush(endOfLine = false)
            }
        }

        fun endLine() {
            flush(endOfLine = true)
        }

        private fun flush(endOfLine: Boolean) {
            val chunk = buffer
            if (chunk != null && (used > 0 || endOfLine)) onBytes?.invoke(chunk, 0, used, endOfLine)
            used = 0
        }
    }

    /** Captures a line only when its input stream cannot be reset for repeated-line decoding. */
    private class ReplayBuffer : ByteArrayOutputStream() {
        fun inputStream(): InputStream = ByteArrayInputStream(buf, 0, count)
    }

    /** Return the decoded size of a line (BytesPerLine per PWG 5102.4), throwing if it cannot be represented. */
    private fun lineSize(): Int {
        if (bitsPerPixel < 0 || pixelsPerLine < 0 || bytesPerLine > Int.MAX_VALUE) {
            throw IOException("Invalid line size for $pixelsPerLine pixels at $bitsPerPixel bits per pixel")
        }
        return bytesPerLine.toInt()
    }

    /**
     * Decode a single line of exactly [lineSize] bytes to [writer]. Each group is checked against the
     * remaining line length before any of its pixels are written.
     */
    private fun decodeLine(bytes: InputStream, writer: ChunkWriter, lineSize: Int, pixel: ByteArray) {
        var pos = 0
        while (pos < lineSize) {
            val control = bytes.read()
            if (control == -1) throw IOException("EOF before EOL")
            if (control == MAX_GROUP) {
                // Clear to end of line, fill with 0xFF (white) like CUPS does for common color spaces
                writer.fill(WHITE_FILL.toByte(), lineSize - pos)
                break
            }
            val groupSize = groupCount(control).toLong() * pixel.size
            if (pos + groupSize > lineSize) {
                throw IOException("Line too long; ${pos + groupSize} with max $lineSize")
            }
            readGroup(bytes, writer, control, pixel)
            pos += groupSize.toInt()
        }
        writer.endLine()
    }

    /** Repeating (control < 128): control + 1 copies of one pixel. Otherwise 257 - control literal pixels. */
    private fun groupCount(control: Int) =
        if (control < MAX_GROUP) control + 1 else NON_REPEAT_SUBTRACT_FROM - control

    /** Read the pixel group described by [control], passing its decoded pixels to [writer]. */
    private fun readGroup(bytes: InputStream, writer: ChunkWriter, control: Int, pixel: ByteArray) {
        val repeating = control < MAX_GROUP
        for (i in 0 until groupCount(control)) {
            if (i == 0 || !repeating) bytes.readFully(pixel)
            writer.write(pixel)
        }
    }

    /** Fill [bytes] completely from this stream, throwing if input ends first. */
    private fun InputStream.readFully(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val read = read(bytes, offset, bytes.size - offset)
            if (read < 0) throw IOException("EOF before end of pixel")
            offset += read
        }
    }

    companion object {
        private const val MAX_GROUP = 128
        private const val MAX_LINE_REPEAT = 256
        private const val NON_REPEAT_SUBTRACT_FROM = 257
        private const val WHITE_FILL = 0xFF
        private const val CHUNK_SIZE = 4096
    }
}
