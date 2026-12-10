// © Copyright 2019 - 2021 HP Development Company, L.P.
// SPDX-License-Identifier: MIT

package pwg

import com.hp.jipp.model.PrintQuality
import com.hp.jipp.model.Sides
import com.hp.jipp.pdl.ColorSpace
import com.hp.jipp.pdl.OutputSettings
import com.hp.jipp.pdl.RenderableDocument
import com.hp.jipp.pdl.pwg.PackBits
import com.hp.jipp.pdl.pwg.PwgHeader
import com.hp.jipp.pdl.pwg.PwgReader
import com.hp.jipp.pdl.pwg.PwgSettings
import com.hp.jipp.pdl.pwg.PwgSettings.Companion.BITS_PER_BYTE
import com.hp.jipp.pdl.pwg.PwgWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Ignore
import org.junit.Test
import util.KotlinTest
import util.PageUtil
import util.PageUtil.BLUE
import util.PageUtil.describe
import util.PageUtil.fakePage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.Locale

private const val BITS_PER_COLOR_OFFSET = 384
private const val WIDTH_OFFSET = 372
private const val BITS_PER_PIXEL_OFFSET = 388
private const val BYTES_PER_LINE_OFFSET = 392
private const val VENDOR_LENGTH_OFFSET = 512

private class NonMarkableInputStream(bytes: ByteArray) : InputStream() {
    private val source = ByteArrayInputStream(bytes)

    override fun read(): Int = source.read()

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int = source.read(bytes, offset, length)

    override fun markSupported() = false
}

class PwgReaderTest {

    @Test fun `read rejects out of range vendorData length before allocating`() {
        listOf(104_857_600, Int.MAX_VALUE, -1, PwgHeader.MAX_VENDOR_DATA_SIZE + 1).forEach { length ->
            val bytes = headerBytes().also { ByteBuffer.wrap(it).putInt(VENDOR_LENGTH_OFFSET, length) }
            try {
                PwgHeader.read(ByteArrayInputStream(bytes))
                fail("Should have thrown for vendorData length $length")
            } catch (e: IOException) {
                // As anticipated
            }
        }
    }

    @Test fun `vendorData of maximum length round trips`() {
        val header = testHeader().copy(vendorData = ByteArray(PwgHeader.MAX_VENDOR_DATA_SIZE) { it.toByte() })
        val output = ByteArrayOutputStream()
        header.write(output)
        assertEquals(PwgHeader.HEADER_SIZE, output.size())
        assertEquals(header, PwgHeader.read(ByteArrayInputStream(output.toByteArray())))
    }

    @Test fun `read rejects bytesPerLine that does not match the spec formula`() {
        val bytes = headerBytes().also { ByteBuffer.wrap(it).putInt(BYTES_PER_LINE_OFFSET, 9) }
        try {
            PwgHeader.read(ByteArrayInputStream(bytes))
            fail("Should have thrown")
        } catch (e: IOException) {
            // As anticipated
        }
    }

    @Test fun `read rejects invalid size fields`() {
        listOf(
            WIDTH_OFFSET to 0,
            WIDTH_OFFSET to -1,
            WIDTH_OFFSET to Int.MAX_VALUE, // BytesPerLine cannot be represented
            BITS_PER_PIXEL_OFFSET to 0,
            BITS_PER_PIXEL_OFFSET to 12, // Not a multiple of bitsPerColor (8)
            BITS_PER_COLOR_OFFSET to 3
        ).forEach { (offset, value) ->
            val bytes = headerBytes().also { ByteBuffer.wrap(it).putInt(offset, value) }
            try {
                PwgHeader.read(ByteArrayInputStream(bytes))
                fail("Should have thrown for $value at offset $offset")
            } catch (e: IOException) {
                // As anticipated
            }
        }
    }

    @Test fun `reading a highly compressed wide line does not decompress it`() {
        // One 50,000,000-pixel RGB line encoded as 390,625 groups of 128 repeated pixels (1,564,301 bytes total).
        // Reading must only validate it; decoding would need ~150MB.
        val width = 50_000_000
        val groups = width / 128
        val output = ByteArrayOutputStream()
        output.write(PwgWriter.MAGIC_NUMBER)
        PwgHeader(
            hwResolutionX = 300, hwResolutionY = 300, width = width, height = 1,
            bitsPerColor = BITS_PER_BYTE, bitsPerPixel = BITS_PER_BYTE * 3, colorSpace = PwgHeader.ColorSpace.Srgb
        ).write(output)
        output.write(0) // Line repeat
        val group = byteArrayOf(127, 0, 0, 0)
        repeat(groups) { output.write(group) }
        assertEquals(1_564_301, output.size())

        val page = PwgReader(ByteArrayInputStream(output.toByteArray())).readDocument().first()
        assertEquals(width, page.widthPixels)

        // Rendering zero lines must not allocate a decoded line buffer
        page.render(0, 0, ColorSpace.Grayscale, ByteArray(0))
        page.render(0, 0, ColorSpace.Rgb, ByteArray(0))
    }

    @Test fun `decoding a wide line reads input before allocating its output`() {
        try {
            PackBits(24, 50_000_000).decode(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream(), 1)
            fail("Should have thrown")
        } catch (e: IOException) {
            // As anticipated
        }
    }

    @Test fun `decoding a highly compressed wide line uses bounded memory`() {
        val width = 50_000_000
        val encoded = ByteArrayOutputStream()
        encoded.write(0) // One line
        repeat(width / 128) {
            encoded.write(127)
            encoded.write(byteArrayOf(1, 2, 3))
        }
        val sink = object : java.io.OutputStream() {
            var bytesWritten = 0L

            override fun write(byte: Int) {
                bytesWritten++
            }

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                bytesWritten += length
            }
        }

        PackBits(24, width).decode(ByteArrayInputStream(encoded.toByteArray()), sink, 1)
        assertEquals(150_000_000L, sink.bytesWritten)
    }

    @Test fun `wide lines decode in chunks across pixel and repeated-line boundaries`() {
        val width = 2_000
        val header = PwgHeader(
            hwResolutionX = 300,
            hwResolutionY = 300,
            width = width,
            height = 2,
            bitsPerColor = BITS_PER_BYTE,
            bitsPerPixel = BITS_PER_BYTE * 3,
            colorSpace = PwgHeader.ColorSpace.Srgb
        )
        val inputPixels = ByteArray(width * 2 * 3)
        for (i in inputPixels.indices step 3) {
            inputPixels[i] = 1
            inputPixels[i + 1] = 2
            inputPixels[i + 2] = 3
        }

        val raster = ByteArrayOutputStream()
        raster.write(PwgWriter.MAGIC_NUMBER)
        header.write(raster)
        header.packBits.encode(ByteArrayInputStream(inputPixels), raster)

        val page = PwgReader(ByteArrayInputStream(raster.toByteArray())).readDocument().first()
        val rendered = ByteArray(width * 2)
        page.render(0, 2, ColorSpace.Grayscale, rendered)
        val expected = ByteArrayOutputStream().also {
            ColorSpace.Rgb.converter(ColorSpace.Grayscale)(byteArrayOf(1, 2, 3), 0, it)
        }.toByteArray().single()
        rendered.forEach { assertEquals(expected, it) }
    }

    @Test fun `repeated lines replay mixed literal and repeat groups without mark support`() {
        val encoded = byteArrayOf(
            1, // Repeat the next line once
            1, 0x11, // Two copies of 0x11
            0xFE.toByte(), 0x21, 0x22, 0x23, // Three literal pixels
            0, 0x33 // One copy of 0x33
        )
        val output = ByteArrayOutputStream()

        PackBits(8, 6).decode(NonMarkableInputStream(encoded), output, 2)

        val line = byteArrayOf(0x11, 0x11, 0x21, 0x22, 0x23, 0x33)
        assertEquals((line + line).toList(), output.toByteArray().toList())
    }

    @Test fun `truncated repeated line without mark support throws without emitting the partial line`() {
        val encoded = byteArrayOf(
            1, // Repeat the next line once
            1, 0x11, // Two copies of 0x11
            0xFE.toByte(), 0x21, 0x22 // Literal group is missing its third pixel
        )
        val output = ByteArrayOutputStream()

        try {
            PackBits(8, 6).decode(NonMarkableInputStream(encoded), output, 2)
            fail("Should have thrown")
        } catch (e: IOException) {
            // As anticipated
        }

        assertEquals(0, output.size())
    }

    @Test fun `group exceeding the line is rejected before it is written`() {
        val output = ByteArrayOutputStream()
        output.write(PwgWriter.MAGIC_NUMBER)
        testHeader().write(output)
        output.write(byteArrayOf(0, 127, 0)) // 128 pixels on an 8-pixel line
        try {
            PwgReader(ByteArrayInputStream(output.toByteArray())).readDocument()
            fail("Should have thrown")
        } catch (e: IOException) {
            // As anticipated
        }
    }

    @Test fun `truncated pixel data is rejected`() {
        val output = ByteArrayOutputStream()
        output.write(PwgWriter.MAGIC_NUMBER)
        PwgHeader(
            hwResolutionX = 300, hwResolutionY = 300, width = 8, height = 1,
            bitsPerColor = BITS_PER_BYTE, bitsPerPixel = BITS_PER_BYTE * 3, colorSpace = PwgHeader.ColorSpace.Srgb
        ).write(output)
        output.write(byteArrayOf(0, 7, 1, 2)) // Repeat group missing its final color byte
        try {
            PwgReader(ByteArrayInputStream(output.toByteArray())).readDocument()
            fail("Should have thrown")
        } catch (e: IOException) {
            // As anticipated
        }
    }

    private fun testHeader() = PwgHeader(
        hwResolutionX = 300,
        hwResolutionY = 300,
        width = 8,
        height = 1,
        bitsPerColor = BITS_PER_BYTE,
        bitsPerPixel = BITS_PER_BYTE,
        colorSpace = PwgHeader.ColorSpace.Sgray
    )

    private fun headerBytes(): ByteArray =
        ByteArrayOutputStream().also { testHeader().write(it) }.toByteArray()

    @Test(expected = IllegalArgumentException::class)
    fun `header rejects zero bits per color`() {
        PwgHeader(
            hwResolutionX = 300,
            hwResolutionY = 300,
            width = 8,
            height = 1,
            bitsPerColor = 0,
            bitsPerPixel = BITS_PER_BYTE,
            colorSpace = PwgHeader.ColorSpace.Sgray
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun `header rejects negative bits per color`() {
        PwgHeader(
            hwResolutionX = 300,
            hwResolutionY = 300,
            width = 8,
            height = 1,
            bitsPerColor = -1,
            bitsPerPixel = BITS_PER_BYTE,
            colorSpace = PwgHeader.ColorSpace.Sgray
        )
    }

    @Test fun `read rejects non-positive bits per color`() {
        listOf(0, -1).forEach { bitsPerColor ->
            try {
                PwgHeader.read(ByteArrayInputStream(headerBytesWithBitsPerColor(bitsPerColor)))
                fail("Should have thrown for bitsPerColor=$bitsPerColor")
            } catch (e: IOException) {
                // As anticipated
            }
        }
    }

    @Test fun `readDocument rejects zero bits per color`() {
        val document = PwgWriter.MAGIC_NUMBER + headerBytesWithBitsPerColor(0)
        try {
            PwgReader(ByteArrayInputStream(document)).readDocument()
            fail("Should have thrown")
        } catch (e: IOException) {
            // As anticipated
        }
    }

    /** Return valid header bytes with the bitsPerColor field (at offset 384) overwritten. */
    private fun headerBytesWithBitsPerColor(bitsPerColor: Int): ByteArray {
        val output = ByteArrayOutputStream()
        PwgHeader(
            hwResolutionX = 300,
            hwResolutionY = 300,
            width = 8,
            height = 1,
            bitsPerColor = BITS_PER_BYTE,
            bitsPerPixel = BITS_PER_BYTE,
            colorSpace = PwgHeader.ColorSpace.Sgray
        ).write(output)
        return output.toByteArray().also {
            ByteBuffer.wrap(it).putInt(BITS_PER_COLOR_OFFSET, bitsPerColor)
        }
    }

    //@Ignore // To use this drop .pwg documents into "src/test/resources" and comment out this line
    @Test fun `read from disk`() {
        val files = File("src/test/resources").listFiles { file -> file.extension.equals("pwg", ignoreCase = true) }
            .orEmpty().sortedBy { it.name }
        assertTrue("No .pwg files found in src/test/resources", files.isNotEmpty())
        files.forEach { file ->
            println("Reading ${file.name}")
            file.inputStream().use { input ->
                PwgReader(input).readDocument().forEach {
                    val page = it as PwgReader.PwgPage
                    println(page.header)
                    renderSwaths(page)
                }
            }
        }
    }

    /** Render the whole page in swaths, as [PwgWriter] does, in each supported color space. */
    private fun renderSwaths(page: PwgReader.PwgPage) {
        listOf(ColorSpace.Rgb, ColorSpace.Grayscale).forEach { colorSpace ->
            var yOffset = 0
            var byteArray: ByteArray? = null
            while (yOffset < page.heightPixels) {
                val height = minOf(PwgWriter.MAX_SWATH_HEIGHT, page.heightPixels - yOffset)
                val renderSize = page.renderSize(height, colorSpace)
                if (byteArray?.size != renderSize) {
                    byteArray = ByteArray(renderSize)
                }
                page.render(yOffset, height, colorSpace, byteArray)
                yOffset += height
            }
        }
    }

    @Test fun simple() {
        val doc = object : RenderableDocument() {
            override val dpi: Int = 1
            val pages = listOf(fakePage(BLUE, ColorSpace.Rgb))
            override fun iterator() = pages.iterator()
        }

        val output = ByteArrayOutputStream()
        PwgWriter(output).write(doc)

        val read = PwgReader(ByteArrayInputStream(output.toByteArray())).readDocument()
        assertEquals(doc.dpi, read.dpi)
        val page = read.first() as PwgReader.PwgPage
        describe(page, ColorSpace.Rgb).also {
            println(it)
            assertEquals("...B...........", it.split("\n")[3])
        }
    }

    @Test fun multiPage() {
        val doc = object : RenderableDocument() {
            override val dpi: Int = 1
            val pages = listOf(
                fakePage(BLUE, ColorSpace.Rgb),
                fakePage(byteArrayOf(PageUtil.BLACK_BYTE), ColorSpace.Grayscale)
            )
            override fun iterator() = pages.iterator()
        }

        val output = ByteArrayOutputStream()
        PwgWriter(output, settings = PwgSettings(output = OutputSettings())).write(doc)

        //val read = PwgReader(ByteArrayInputStream(output.toByteArray())).readDocument()
        //assertEquals(doc.dpi, read.dpi)
        val read = PwgReader(javaClass.getResourceAsStream("/document_001.pwg")!!).readDocument()
        val page = read.toList()[0] as PwgReader.PwgPage
        describe(page, ColorSpace.Rgb).also {
            println(it)
        //    assertEquals("...B...........", it.split("\n")[3])
        }
        val page2 = read.toList()[1] as PwgReader.PwgPage
        describe(page2, ColorSpace.Rgb).also {
            println(it)
        //    assertEquals("...K...........", it.split("\n")[3])
        }
    }

    @Test fun `allowPadding allows padding of two-sided job`() {
        val doc = object : RenderableDocument() {
            override val dpi: Int = 1
            val pages = listOf(fakePage(BLUE, ColorSpace.Rgb))
            override fun iterator() = pages.iterator()
        }

        val output = ByteArrayOutputStream()
        PwgWriter(output, settings = PwgSettings(output = OutputSettings(sides = Sides.twoSidedLongEdge), allowPadding = true)).write(doc)

        val read = PwgReader(ByteArrayInputStream(output.toByteArray())).readDocument()
        assertEquals(2, read.toList().size)
    }

    @Test fun colorToGray() {
        val doc = object : RenderableDocument() {
            override val dpi: Int = 1
            val pages = listOf(fakePage(BLUE, ColorSpace.Rgb))
            override fun iterator() = pages.iterator()
        }

        val output = ByteArrayOutputStream()
        PwgWriter(output).write(doc)

        val read = PwgReader(ByteArrayInputStream(output.toByteArray())).readDocument()
        assertEquals(doc.dpi, read.dpi)
        val page = read.first() as PwgReader.PwgPage
        describe(page, ColorSpace.Grayscale).also {
            println(it)
            assertEquals("...K...........", it.split("\n")[3])
        }
    }

    @Test fun shortLine() {
        // Ask PackBits to decode something which can't be decoded
        val bits = ByteArrayOutputStream()
        val pixels = ByteArrayInputStream(ByteArray(200))
        val packer = PackBits(2, 100)
        packer.encode(pixels, bits)
        val shortPacker = PackBits(2, 50)
        try {
            shortPacker.decode(ByteArrayInputStream(bits.toByteArray()), ByteArrayOutputStream(), 2)
            fail("Should have thrown")
        } catch (e: IOException) {
            // As anticipated
        }
    }

    @Test fun longLine() {
        // Ask PackBits to decode something which can't be decoded
        val bits = ByteArrayOutputStream()
        val pixels = ByteArrayInputStream(ByteArray(100))
        val packer = PackBits(2, 50)
        packer.encode(pixels, bits)
        val longPacker = PackBits(2, 100)
        try {
            longPacker.decode(ByteArrayInputStream(bits.toByteArray()), ByteArrayOutputStream(), 1)
            fail("Should have thrown")
        } catch (e: IOException) {
            // As anticipated
        }
    }

    @Test fun cover() {
        // Run typical operations to validate different classes defined for the PWG decoder
        val doc = object : RenderableDocument() {
            override val dpi: Int = 1
            val pages = listOf(fakePage(BLUE, ColorSpace.Rgb))
            override fun iterator() = pages.iterator()
        }

        val output = ByteArrayOutputStream()
        PwgWriter(output).write(doc)
        val read = PwgReader(ByteArrayInputStream(output.toByteArray())).readDocument()
        val page = read.first() as PwgReader.PwgPage
        KotlinTest.cover(page.header, page.header.copy(), page.header.copy(imageBoxBottom = 5))
        PwgHeader.MediaPosition.values().forEach { pos ->
            val ippName = (pos.name.first().lowercaseChar() + pos.name.drop(1)) // decapitalize first letter
                .split("(?=[A-Z0-9]+)".toRegex()).joinToString("-") // add dashes back
                .replace("[0-9][0-9-]+".toRegex()) { it.value.replace("-", "") } // fix tray-1-0
                .lowercase(Locale.getDefault())
            PwgSettings(output = OutputSettings(source = ippName))
        }

        PwgSettings(output = OutputSettings(quality = PrintQuality.draft))
        PwgSettings(output = OutputSettings(quality = PrintQuality.normal))
        PwgSettings(output = OutputSettings(quality = PrintQuality.high))

        val pwgHeader = PwgHeader(
            bitsPerColor = BITS_PER_BYTE,
            bitsPerPixel = BITS_PER_BYTE * ColorSpace.Rgb.bytesPerPixel, colorSpace = PwgHeader.ColorSpace.Srgb,
            width = 100, height = 100, hwResolutionY = 100, hwResolutionX = 100
        )
        KotlinTest.cover(pwgHeader, pwgHeader.copy(), pwgHeader.copy(alternatePrimary = 0))
    }
}
