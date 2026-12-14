// © Copyright 2020 HP Development Company, L.P.
// SPDX-License-Identifier: MIT

package com.hp.jipp.pdl.util

import java.io.InputStream
import java.io.OutputStream

/** For every byte read from [source], also write to a [duplicate] [OutputStream]. */
class TeeInputStream(
    /** Closed when this stream is closed. */
    private val source: InputStream,
    /** Destination for all bytes read from [source], left open after this stream is closed. */
    private val duplicate: OutputStream
) : InputStream() {

    override fun read() =
        source.read().also { if (it >= 0) duplicate.write(it) }

    override fun available() = source.available()

    override fun close() {
        source.close()
    }

    override fun mark(readlimit: Int) {
        source.mark(readlimit)
    }

    override fun markSupported() = source.markSupported()

    override fun read(bytes: ByteArray, offset: Int, length: Int) =
        source.read(bytes, offset, length).also {
            // Only duplicate the bytes actually read
            if (it > 0) duplicate.write(bytes, offset, it)
        }

    override fun read(bytes: ByteArray) = read(bytes, 0, bytes.size)

    override fun reset() {
        source.reset()
    }

    override fun skip(length: Long) = source.skip(length)
}
