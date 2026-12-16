package co.electriccoin.zcash.ui.screen.chat.filesharing

import android.content.ContentResolver
import android.net.TestFileUri
import android.net.Uri
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2602 (high, privacy): a shared photo must not carry its EXIF / XMP metadata (GPS position, camera make and
 * model) to the other side.
 *
 * [ImageUploadPrep.prepare] is the one step between the picker and the encrypt + upload for the gallery picker, the
 * camera capture (TakePicture), the in-app share sheet / forward (PendingShareStore copy, then a file:// URI) and the
 * avatar pickers. A source at or below [ImageUploadPrep.DEFAULT_COMPRESS_THRESHOLD_BYTES] is read straight through
 * with readBytes(), so a phone photo's APP1 Exif segment (GPS IFD, Make, Model) and its XMP packet leave the app
 * byte for byte. Only sources above the threshold are re-encoded by Bitmap.compress, which writes no EXIF.
 *
 * Wanted: whatever prepare() returns for a shared image holds no Exif APP1 segment, no XMP packet and none of the
 * synthetic GPS / device values, and it is still a JPEG that decodes to the same size.
 *
 * Synthetic data only: a 16x12 JPEG with no metadata (made with Pillow, embedded below), plus a hand-built Exif APP1
 * (Make, Model, a GPS IFD with latitude) and an XMP APP1 naming the same values. "Decodes" is checked with the JDK's
 * javax.imageio, reached by reflection because the unit-test compile classpath is android.jar (no java.desktop).
 */
class ImageUploadPrepStripsMetadataTest {
    @Test
    fun `a small shared photo leaves the app without its EXIF GPS and device tags`() {
        val source = jpegWithMetadata()
        assertTrue(
            source.size < ImageUploadPrep.DEFAULT_COMPRESS_THRESHOLD_BYTES,
            "fixture sanity: the photo must take the small-file path",
        )
        assertTrue(app1Headers(source).any { it.startsWith(EXIF_HEADER) }, "fixture sanity: the photo carries Exif")
        assertTrue(app1Headers(source).any { it.startsWith(XMP_HEADER) }, "fixture sanity: the photo carries XMP")
        assertEquals(WIDTH to HEIGHT, decodedSize(source), "fixture sanity: the photo decodes")

        val file = Files.createTempFile("zc2602-", ".jpg").toFile().apply { deleteOnExit() }
        file.writeBytes(source)
        val uri: Uri = TestFileUri(file)

        val out = ImageUploadPrep.prepare(FileContentResolver(file), uri)

        assertNotNull(out, "prepare refused a small, readable photo")
        assertEquals(WIDTH to HEIGHT, decodedSize(out), "the photo that leaves the app no longer decodes to its size")

        val headers = app1Headers(out)
        assertFalse(
            headers.any { it.startsWith(EXIF_HEADER) },
            "the shared photo still carries an Exif APP1 segment (GPS position, camera make and model leave the app)",
        )
        assertFalse(headers.any { it.startsWith(XMP_HEADER) }, "the shared photo still carries an XMP packet")
        val text = String(out, Charsets.ISO_8859_1)
        for (value in listOf(MAKE, MODEL, "GPSLatitude")) {
            assertFalse(text.contains(value), "the shared photo still contains the synthetic metadata value '$value'")
        }
    }

    /** Opens the test file for any URI: the platform stub's openInputStream returns null in a JVM test. */
    private class FileContentResolver(
        private val file: File,
    ) : ContentResolver(null) {
        override fun openInputStream(uri: Uri?): InputStream = FileInputStream(file)
    }

    private companion object {
        const val WIDTH = 16
        const val HEIGHT = 12
        const val MAKE = "ZC2602SyntheticMake"
        const val MODEL = "ZC2602SyntheticModel"
        val EXIF_HEADER = "Exif\u0000\u0000"
        val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000"

        /** A 16x12 baseline JPEG with a JFIF APP0 and no other metadata (Pillow, quality 50). */
        val PLAIN_JPEG: ByteArray =
            Base64.getDecoder().decode(
                "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDABALDA4MChAODQ4SERATGCgaGBYWGDEjJR0oOjM9PDkzODdASFxOQERXRTc4UG1R" +
                    "V19iZ2hnPk1xeXBkeFxlZ2P/2wBDARESEhgVGC8aGi9jQjhCY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2Nj" +
                    "Y2NjY2NjY2NjY2NjY2P/wAARCAAMABADASIAAhEBAxEB/8QAFAABAAAAAAAAAAAAAAAAAAAABf/EABoQAAICAwAAAAAAAAAA" +
                    "AAAAAAADBCEFIjH/xAAVAQEBAAAAAAAAAAAAAAAAAAABBf/EABkRAAMAAwAAAAAAAAAAAAAAAAACBAMFIf/aAAwDAQACEQMR" +
                    "AD8AAj43monHxvNRSOhdUJx0LqiflrYNfa3D/9k=",
            )

        /** [PLAIN_JPEG] with an Exif APP1 and an XMP APP1 inserted after its JFIF APP0. */
        fun jpegWithMetadata(): ByteArray {
            val plain = PLAIN_JPEG
            check(plain[0] == 0xFF.toByte() && plain[1] == 0xD8.toByte()) { "the fixture has no SOI" }
            // Insert after APP0 (JFIF) when present, else right after SOI.
            val insertAt =
                if (plain[2] == 0xFF.toByte() && plain[3] == 0xE0.toByte()) {
                    4 + (((plain[4].toInt() and 0xFF) shl 8) or (plain[5].toInt() and 0xFF))
                } else {
                    2
                }
            val xmp =
                "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
                    "<rdf:Description xmlns:exif=\"http://ns.adobe.com/exif/1.0/\" xmlns:tiff=\"http://ns.adobe.com/tiff/1.0/\"" +
                    " exif:GPSLatitude=\"52,31.0000N\" exif:GPSLongitude=\"13,24.0000E\" tiff:Make=\"$MAKE\"" +
                    " tiff:Model=\"$MODEL\"/></rdf:RDF></x:xmpmeta>"
            return ByteArrayOutputStream()
                .apply {
                    write(plain, 0, insertAt)
                    write(app1(EXIF_HEADER.toByteArray(Charsets.ISO_8859_1) + tiffWithGps()))
                    write(app1(XMP_HEADER.toByteArray(Charsets.ISO_8859_1) + xmp.toByteArray(Charsets.UTF_8)))
                    write(plain, insertAt, plain.size - insertAt)
                }.toByteArray()
        }

        fun app1(payload: ByteArray): ByteArray {
            val len = payload.size + 2
            return byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), len.toByte()) + payload
        }

        /** Big-endian TIFF: IFD0 = Make, Model, GPS IFD pointer; GPS IFD = GPSLatitudeRef 'N', GPSLatitude 52/1 31/1 0/1. */
        fun tiffWithGps(): ByteArray {
            val make = (MAKE + "\u0000").toByteArray(Charsets.ISO_8859_1)
            val model = (MODEL + "\u0000").toByteArray(Charsets.ISO_8859_1)
            val ifd0At = 8
            val ifd0Size = 2 + 3 * 12 + 4
            val makeAt = ifd0At + ifd0Size
            val modelAt = makeAt + make.size
            val gpsAt = modelAt + model.size
            val gpsSize = 2 + 2 * 12 + 4
            val latAt = gpsAt + gpsSize
            val buf = ByteBuffer.allocate(latAt + 24)

            // One 12-byte IFD entry: tag, type (2 ASCII, 4 LONG, 5 RATIONAL), count, value or offset.
            fun entry(
                tag: Int,
                type: Int,
                count: Int,
                value: Int,
            ) {
                buf.putShort(tag.toShort())
                buf.putShort(type.toShort())
                buf.putInt(count)
                buf.putInt(value)
            }
            buf.put(byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0, 42))
            buf.putInt(ifd0At)
            buf.putShort(3)
            entry(0x010F, 2, make.size, makeAt)
            entry(0x0110, 2, model.size, modelAt)
            entry(0x8825, 4, 1, gpsAt)
            buf.putInt(0)
            buf.put(make)
            buf.put(model)
            buf.putShort(2)
            // GPSLatitudeRef "N": two ASCII bytes, stored in the value field itself.
            entry(0x0001, 2, 2, 'N'.code shl 24)
            entry(0x0002, 5, 3, latAt)
            buf.putInt(0)
            for (v in intArrayOf(52, 1, 31, 1, 0, 1)) buf.putInt(v)
            return buf.array()
        }

        /** Width and height as javax.imageio decodes them, or null when the bytes do not decode. */
        fun decodedSize(jpeg: ByteArray): Pair<Int, Int>? {
            val image =
                Class
                    .forName("javax.imageio.ImageIO")
                    .getMethod("read", InputStream::class.java)
                    .invoke(null, ByteArrayInputStream(jpeg)) ?: return null
            val width = image.javaClass.getMethod("getWidth").invoke(image) as Int
            val height = image.javaClass.getMethod("getHeight").invoke(image) as Int
            return width to height
        }

        /** The first bytes (as Latin-1 text) of every APP1 segment before the image data starts. */
        fun app1Headers(jpeg: ByteArray): List<String> {
            val headers = mutableListOf<String>()
            var i = 2
            while (i + 4 <= jpeg.size && jpeg[i] == 0xFF.toByte()) {
                val marker = jpeg[i + 1].toInt() and 0xFF
                if (marker == 0xDA || marker == 0xD9) break
                val len = ((jpeg[i + 2].toInt() and 0xFF) shl 8) or (jpeg[i + 3].toInt() and 0xFF)
                if (marker == 0xE1) {
                    val end = minOf(i + 2 + len, jpeg.size)
                    headers += String(jpeg, i + 4, minOf(40, end - (i + 4)), Charsets.ISO_8859_1)
                }
                i += 2 + len
            }
            return headers
        }
    }
}
