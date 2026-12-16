package co.electriccoin.zcash.ui.screen.chat.filesharing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.test.filters.SmallTest
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2660 / ZC-2729: a portrait phone photo is stored as landscape pixels plus an Exif Orientation tag (6 or 8;
 * 3 for upside down). Found on the phones at b4e1b4060 (release-2131/phones-b4e1b4060):
 *
 *  (a) ZC-2660: Send Image re-encodes a photo over [ImageUploadPrep.DEFAULT_COMPRESS_THRESHOLD_BYTES] with
 *      BitmapFactory + Bitmap.compress. BitmapFactory does not apply the tag and compress writes no Exif, so the
 *      photo arrives sideways in every viewer.
 *  (b) ZC-2729: the chat bubble and the full-screen viewer decode with ChatDetailView's decodeSampledBitmap
 *      (BitmapFactory.decodeFile) and draw the bitmap as is, so even a correctly tagged picture (the small-file
 *      path keeps a one-tag Exif, ZC-2602) is shown rotated.
 *
 * Wanted: (a) what prepare() returns looks upright: either the pixels are rotated, or the bytes keep an Orientation
 * tag (applied here as any viewer applies it); (b) the bitmap the bubble and viewer draw is already upright.
 *
 * "Upright" is checked by size (portrait stays portrait) and by a red marker painted in the top-left corner of the
 * stored pixels: after the tag is applied it must sit in the corner the tag puts it in (6: top right, 8: bottom
 * left, 3: bottom right).
 *
 * Instrumented on purpose: BitmapFactory, Bitmap.compress and ExifInterface are stubs in the JVM unit tests
 * (isReturnDefaultValues), and ui-lib has no Robolectric. Synthetic pictures only.
 */
class ImageOrientationIsAppliedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    // ------------------------------------------------------------ (a) ZC-2660 Send Image prep

    @Test
    @SmallTest
    fun sendImage_largePortraitPhotoOrientation6_arrivesUpright() = assertSendImageUpright(ExifInterface.ORIENTATION_ROTATE_90)

    @Test
    @SmallTest
    fun sendImage_largePortraitPhotoOrientation8_arrivesUpright() = assertSendImageUpright(ExifInterface.ORIENTATION_ROTATE_270)

    @Test
    @SmallTest
    fun sendImage_largeUpsideDownPhotoOrientation3_arrivesUpright() = assertSendImageUpright(ExifInterface.ORIENTATION_ROTATE_180)

    // ------------------------------------------------------------ (b) ZC-2729 bubble and viewer decode

    @Test
    @SmallTest
    fun chatViewerDecode_appliesOrientation6() = assertViewerDecodeUpright(ExifInterface.ORIENTATION_ROTATE_90)

    @Test
    @SmallTest
    fun chatViewerDecode_appliesOrientation8() = assertViewerDecodeUpright(ExifInterface.ORIENTATION_ROTATE_270)

    @Test
    @SmallTest
    fun chatViewerDecode_appliesOrientation3() = assertViewerDecodeUpright(ExifInterface.ORIENTATION_ROTATE_180)

    private fun assertSendImageUpright(orientation: Int) {
        val source = taggedJpeg(LARGE_W, LARGE_H, orientation, quality = 95, noise = true)
        assertTrue(
            source.size > ImageUploadPrep.DEFAULT_COMPRESS_THRESHOLD_BYTES,
            "fixture sanity: the photo must take the re-encode path (size ${source.size})",
        )
        assertEquals(orientation, exifOrientationOf(source), "fixture sanity: the photo carries its Orientation tag")
        val sourceView = visible(source)
        assertVisibleUpright(sourceView, orientation, LARGE_W, LARGE_H, "fixture sanity (source as a viewer shows it)")

        val file = tempFile("zc2660-o$orientation-", source)
        val out = ImageUploadPrep.prepare(context.contentResolver, Uri.fromFile(file))
        assertNotNull(out, "prepare refused a readable ${source.size}-byte photo")

        val shown = visible(out)
        assertVisibleUpright(
            shown,
            orientation,
            LARGE_W,
            LARGE_H,
            "ZC-2660: the photo sent with Send Image (Orientation $orientation, re-encode path) does not arrive upright " +
                "(bytes keep Orientation ${exifOrientationOf(out)})",
        )
    }

    private fun assertViewerDecodeUpright(orientation: Int) {
        val source = taggedJpeg(SMALL_W, SMALL_H, orientation, quality = 90, noise = false)
        assertVisibleUpright(visible(source), orientation, SMALL_W, SMALL_H, "fixture sanity (source as a viewer shows it)")
        val file = tempFile("zc2729-o$orientation-", source)

        val drawn = decodeSampledBitmapOfChatView(file.absolutePath, reqPx = 800)
        assertNotNull(drawn, "the chat view decode returned no bitmap for a readable JPEG")

        assertVisibleUpright(
            drawn,
            orientation,
            SMALL_W,
            SMALL_H,
            "ZC-2729: the chat bubble / viewer bitmap ignores the picture's Orientation $orientation tag",
        )
    }

    /**
     * [shown] must be the stored [storedW] x [storedH] picture turned as [orientation] says: swapped size for 6 and 8,
     * and the red marker (stored top-left) in the tag's corner.
     */
    private fun assertVisibleUpright(
        shown: Bitmap,
        orientation: Int,
        storedW: Int,
        storedH: Int,
        what: String,
    ) {
        val swaps = orientation == ExifInterface.ORIENTATION_ROTATE_90 || orientation == ExifInterface.ORIENTATION_ROTATE_270
        val storedPortrait = storedW < storedH
        val wantPortrait = if (swaps) !storedPortrait else storedPortrait
        assertEquals(
            wantPortrait,
            shown.width < shown.height,
            "$what: shown ${shown.width}x${shown.height}, want ${if (wantPortrait) "portrait" else "landscape"}",
        )
        val want = markerCorner(orientation)
        val reds = Corner.entries.filter { isRed(shown, it) }
        assertEquals(listOf(want), reds, "$what: the red top-left marker shows in $reds, want [$want]")
    }

    private enum class Corner { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

    /** Where the stored top-left pixel shows once [orientation] is applied (Exif 2.3, tag 0x0112). */
    private fun markerCorner(orientation: Int): Corner =
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> Corner.TOP_RIGHT
            ExifInterface.ORIENTATION_ROTATE_270 -> Corner.BOTTOM_LEFT
            ExifInterface.ORIENTATION_ROTATE_180 -> Corner.BOTTOM_RIGHT
            else -> Corner.TOP_LEFT
        }

    private fun isRed(
        b: Bitmap,
        corner: Corner,
    ): Boolean {
        val dx = b.width / MARKER_PROBE_DIV
        val dy = b.height / MARKER_PROBE_DIV
        val x = if (corner == Corner.TOP_LEFT || corner == Corner.BOTTOM_LEFT) dx else b.width - 1 - dx
        val y = if (corner == Corner.TOP_LEFT || corner == Corner.TOP_RIGHT) dy else b.height - 1 - dy
        val p = b.getPixel(x, y)
        return Color.red(p) > 200 && Color.green(p) < 90 && Color.blue(p) < 90
    }

    /** The picture as a viewer that honours Exif shows it: decoded pixels turned by the bytes' Orientation tag. */
    private fun visible(jpeg: ByteArray): Bitmap {
        val decoded = assertNotNull(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size), "the bytes do not decode")
        val m = Matrix()
        when (exifOrientationOf(jpeg)) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.setRotate(90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.setRotate(-90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(-90f)
            else -> return decoded
        }
        return Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
    }

    private fun exifOrientationOf(jpeg: ByteArray): Int =
        ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)

    /** ChatDetailView's private decodeSampledBitmap(path, reqPx): the decode both the bubble and the viewer draw. */
    private fun decodeSampledBitmapOfChatView(
        path: String,
        reqPx: Int,
    ): Bitmap? {
        val method =
            Class
                .forName("co.electriccoin.zcash.ui.screen.chat.view.ChatDetailViewKt")
                .getDeclaredMethod("decodeSampledBitmap", String::class.java, Int::class.javaPrimitiveType)
        method.isAccessible = true
        return method.invoke(null, path, reqPx) as Bitmap?
    }

    private fun tempFile(
        prefix: String,
        bytes: ByteArray,
    ): File =
        File.createTempFile(prefix, ".jpg", context.cacheDir).apply {
            deleteOnExit()
            writeBytes(bytes)
        }

    private companion object {
        // Stored landscape, like a phone sensor; at or under DEFAULT_TARGET_EDGE_PX * 2 so prepare keeps sample 1.
        const val LARGE_W = 2400
        const val LARGE_H = 1600
        const val SMALL_W = 600
        const val SMALL_H = 400
        const val MARKER_PROBE_DIV = 12 // probe 1/12 in from the corner; the marker covers 1/6 of each edge

        /**
         * A [w] x [h] JPEG whose stored top-left sixth is pure red (the rest dark, random noise when [noise] so it is
         * large), with a one-tag Exif APP1 (Orientation = [orientation]) inserted after the JFIF APP0.
         */
        fun taggedJpeg(
            w: Int,
            h: Int,
            orientation: Int,
            quality: Int,
            noise: Boolean,
        ): ByteArray {
            val rnd = Random(2660 + orientation)
            val px = IntArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    px[y * w + x] =
                        if (x < w / 6 && y < h / 6) {
                            Color.rgb(255, 0, 0)
                        } else if (noise) {
                            Color.rgb(rnd.nextInt(40), rnd.nextInt(40, 140), rnd.nextInt(40, 140))
                        } else {
                            Color.rgb(20, 90, 90)
                        }
                }
            }
            val bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
            val plain = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
            bmp.recycle()
            check(plain[0] == 0xFF.toByte() && plain[1] == 0xD8.toByte()) { "compress wrote no SOI" }
            val insertAt =
                if (plain[2] == 0xFF.toByte() && plain[3] == 0xE0.toByte()) {
                    4 + (((plain[4].toInt() and 0xFF) shl 8) or (plain[5].toInt() and 0xFF))
                } else {
                    2
                }
            return ByteArrayOutputStream()
                .apply {
                    write(plain, 0, insertAt)
                    write(orientationApp1(orientation))
                    write(plain, insertAt, plain.size - insertAt)
                }.toByteArray()
        }

        /** APP1 "Exif\0\0" + big-endian TIFF with IFD0 = one Orientation (0x0112, SHORT) entry. */
        fun orientationApp1(orientation: Int): ByteArray {
            val tiff =
                ByteBuffer
                    .allocate(8 + 2 + 12 + 4)
                    .apply {
                        put(byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0, 42))
                        putInt(8)
                        putShort(1)
                        putShort(0x0112)
                        putShort(3)
                        putInt(1)
                        putShort(orientation.toShort())
                        putShort(0)
                        putInt(0)
                    }.array()
            val payload = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + tiff
            val len = payload.size + 2
            return byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), len.toByte()) + payload
        }
    }
}
