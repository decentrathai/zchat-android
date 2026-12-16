package co.electriccoin.zcash.ui.screen.chat.filesharing

import android.content.ContentResolver
import android.net.TestFileUri
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32

/**
 * ZC-2661 / ZC-2662: hand-built synthetic JPEG, PNG and WebP byte arrays for [ImageMetadataStrip] tests.
 * [ImageMetadataStrip] never decodes pixels, so the structures only need to be well formed, not decodable.
 * Every "metadata" value is a synthetic marker string (ZC266x...), never a real position or device.
 */
internal object StripFixtures {
    fun bytes(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    fun latin1(s: String): ByteArray = s.toByteArray(Charsets.ISO_8859_1)

    fun concat(vararg parts: ByteArray): ByteArray =
        ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()

    fun text(b: ByteArray): String = String(b, Charsets.ISO_8859_1)

    fun indexOf(
        haystack: ByteArray,
        needle: ByteArray
    ): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (k in needle.indices) if (haystack[i + k] != needle[k]) continue@outer
            return i
        }
        return -1
    }

    // ------------------------------------------------------------ JPEG

    val SOI = bytes(0xFF, 0xD8)
    val EOI = bytes(0xFF, 0xD9)

    /** A marker segment: FF marker, big-endian length (payload + 2), payload. */
    fun seg(
        marker: Int,
        payload: ByteArray
    ): ByteArray {
        val len = payload.size + 2
        return concat(bytes(0xFF, marker, len shr 8, len and 0xFF), payload)
    }

    /** JFIF 1.01, aspect-ratio units, 1:1 density, no thumbnail (the standard 14-byte payload). */
    val JFIF_APP0 = seg(0xE0, concat(latin1("JFIF\u0000"), bytes(1, 1, 0, 0, 1, 0, 1, 0, 0)))
    val DQT = seg(0xDB, concat(bytes(0x00), ByteArray(64) { 1 }))
    private val FRAME = bytes(8, 0, 12, 0, 16, 3, 1, 0x22, 0, 2, 0x11, 1, 3, 0x11, 1)
    val SOF0 = seg(0xC0, FRAME)
    val SOF2 = seg(0xC2, FRAME)
    val DHT = seg(0xC4, concat(bytes(0x00), ByteArray(16) { if (it == 0) 1 else 0 }, bytes(0x00)))
    val DHT_AC = seg(0xC4, concat(bytes(0x10), ByteArray(16) { if (it == 1) 1 else 0 }, bytes(0x00)))
    val SOS = seg(0xDA, bytes(3, 1, 0x00, 2, 0x11, 3, 0x11, 0, 63, 0))
    val SOS_DC_FIRST = seg(0xDA, bytes(3, 1, 0x00, 2, 0x00, 3, 0x00, 0, 0, 1))
    val SOS_AC_REFINE = seg(0xDA, bytes(1, 1, 0x00, 1, 63, 0x10))

    /** Entropy-coded bytes with 0xFF00 stuffing and RST0 / RST7 markers inside the scan. */
    val SCAN_DATA = bytes(0x12, 0x34, 0xFF, 0x00, 0x56, 0xFF, 0xD0, 0x78, 0xFF, 0x00, 0xFF, 0xD7, 0x9A)
    val SCAN_DATA_2 = bytes(0xA1, 0xFF, 0xD1, 0xFF, 0x00, 0xB2, 0xFF, 0xD2, 0xC3, 0xFF, 0xD3, 0xD4, 0xFF, 0x00)

    /** The segments after SOI and before EOI of a plain baseline JPEG with no metadata. */
    val BASELINE_BODY = concat(DQT, SOF0, DHT, SOS, SCAN_DATA)

    data class Segment(
        val marker: Int,
        val payload: ByteArray
    )

    /** Every marker segment from SOI up to and including the first SOS; stops at EOI. */
    fun headerSegments(jpeg: ByteArray): List<Segment> {
        val out = mutableListOf<Segment>()
        var i = 2
        while (i + 4 <= jpeg.size && jpeg[i] == 0xFF.toByte()) {
            val marker = jpeg[i + 1].toInt() and 0xFF
            if (marker == 0xD9) break
            val len = ((jpeg[i + 2].toInt() and 0xFF) shl 8) or (jpeg[i + 3].toInt() and 0xFF)
            out += Segment(marker, jpeg.copyOfRange(i + 4, minOf(i + 2 + len, jpeg.size)))
            if (marker == 0xDA) break
            i += 2 + len
        }
        return out
    }

    class IfdEntry(
        val tag: Int,
        val type: Int,
        val count: Int,
        val value: Int
    )

    /**
     * An Exif APP1: "Exif\0\0" + a TIFF block (II or MM) whose IFD0 holds Make (an ASCII string stored after the
     * IFD), Orientation and a GPS IFD pointer, and a GPS IFD with GPSLatitudeRef.
     */
    fun exifApp1(
        orientation: Int,
        make: String,
        littleEndian: Boolean = true
    ): ByteArray {
        val order = if (littleEndian) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        val makeBytes = latin1(make + "\u0000")
        val ifd0At = 8
        val ifd0Size = 2 + 3 * 12 + 4
        val makeAt = ifd0At + ifd0Size
        val gpsAt = makeAt + makeBytes.size
        val gpsSize = 2 + 1 * 12 + 4
        val buf = ByteBuffer.allocate(gpsAt + gpsSize).order(order)
        buf.put(latin1(if (littleEndian) "II" else "MM"))
        buf.putShort(42)
        buf.putInt(ifd0At)

        fun entry(e: IfdEntry) {
            buf.putShort(e.tag.toShort())
            buf.putShort(e.type.toShort())
            buf.putInt(e.count)
            if (e.type == 3 && e.count == 1) {
                buf.putShort(e.value.toShort())
                buf.putShort(0)
            } else {
                buf.putInt(e.value)
            }
        }
        buf.putShort(3)
        entry(IfdEntry(0x010F, 2, makeBytes.size, makeAt))
        entry(IfdEntry(0x0112, 3, 1, orientation))
        entry(IfdEntry(0x8825, 4, 1, gpsAt))
        buf.putInt(0)
        buf.put(makeBytes)
        buf.putShort(1)
        // GPSLatitudeRef "N\0": two ASCII bytes in the value field itself.
        buf.putShort(0x0001)
        buf.putShort(2)
        buf.putInt(2)
        buf.put(latin1("N\u0000\u0000\u0000"))
        buf.putInt(0)
        return seg(0xE1, concat(latin1("Exif\u0000\u0000"), buf.array()))
    }

    // ------------------------------------------------------------ PNG

    val PNG_SIGNATURE = bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    fun pngChunk(
        type: String,
        data: ByteArray
    ): ByteArray {
        val typeBytes = latin1(type)
        val crc = CRC32().apply { update(typeBytes + data) }.value
        val head = ByteBuffer.allocate(4).putInt(data.size).array()
        val tail = ByteBuffer.allocate(4).putInt(crc.toInt()).array()
        return concat(head, typeBytes, data, tail)
    }

    val IHDR = pngChunk("IHDR", bytes(0, 0, 0, 16, 0, 0, 0, 12, 8, 2, 0, 0, 0))
    val GAMA = pngChunk("gAMA", bytes(0, 0, 0xB1, 0x8F))
    val IDAT = pngChunk("IDAT", bytes(0x78, 0x9C, 0x63, 0x60, 0x00, 0x00, 0x00, 0x02, 0x00, 0x01))
    val IEND = pngChunk("IEND", ByteArray(0))

    // ------------------------------------------------------------ WebP

    fun riffChunk(
        fourcc: String,
        data: ByteArray
    ): ByteArray {
        val size = le32Bytes(data.size)
        val pad = if (data.size % 2 == 1) ByteArray(1) else ByteArray(0)
        return concat(latin1(fourcc), size, data, pad)
    }

    fun webp(vararg chunks: ByteArray): ByteArray {
        val body = concat(*chunks)
        val size = le32Bytes(4 + body.size)
        return concat(latin1("RIFF"), size, latin1("WEBP"), body)
    }

    const val VP8X_ALPHA = 0x10
    const val VP8X_EXIF = 0x08
    const val VP8X_XMP = 0x04

    /** VP8X with the given flags, canvas 16x12. */
    fun vp8x(flags: Int): ByteArray = riffChunk("VP8X", bytes(flags, 0, 0, 0, 15, 0, 0, 11, 0, 0))

    /** A stand-in VP8 bitstream chunk of odd size, so the pad byte is exercised. */
    val VP8 = riffChunk("VP8 ", bytes(0x30, 0x01, 0x00, 0x9D, 0x01))

    fun le32(
        b: ByteArray,
        i: Int
    ): Long = (0 until 4).fold(0L) { acc, k -> acc or ((b[i + k].toLong() and 0xFF) shl (8 * k)) }

    fun le32Bytes(v: Int): ByteArray = ByteArray(4) { k -> (v shr (8 * k)).toByte() }

    /** The fourcc of every top-level chunk inside the RIFF body, or null if the layout does not add up. */
    fun webpChunkIds(b: ByteArray): List<String>? {
        val end = 8 + le32(b, 4)
        if (end != b.size.toLong()) return null
        val ids = mutableListOf<String>()
        var pos = 12
        while (pos + 8 <= end) {
            ids += String(b, pos, 4, Charsets.ISO_8859_1)
            val size = le32(b, pos + 4)
            pos += 8 + (size + (size and 1L)).toInt()
        }
        return if (pos.toLong() == end) ids else null
    }

    // ------------------------------------------------------------ ImageUploadPrep

    /** Runs [ImageUploadPrep.prepare] on [bytes] written to a temp file and opened through a file:// URI. */
    fun prepareFromFile(bytes: ByteArray): ByteArray? {
        val file = Files.createTempFile("zc2661-", ".img").toFile().apply { deleteOnExit() }
        file.writeBytes(bytes)
        val uri: Uri = TestFileUri(file)
        return ImageUploadPrep.prepare(FileContentResolver(file), uri)
    }

    /** Opens the test file for any URI: the platform stub's openInputStream returns null in a JVM test. */
    private class FileContentResolver(
        private val file: File
    ) : ContentResolver(null) {
        override fun openInputStream(uri: Uri?): InputStream = FileInputStream(file)
    }
}
