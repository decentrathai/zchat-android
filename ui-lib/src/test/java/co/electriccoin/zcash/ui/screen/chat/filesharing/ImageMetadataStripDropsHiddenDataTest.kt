package co.electriccoin.zcash.ui.screen.chat.filesharing

import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.BASELINE_BODY
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.EOI
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.JFIF_APP0
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.SOI
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.VP8
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.bytes
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.concat
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.headerSegments
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.latin1
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.le32
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.riffChunk
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.seg
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.text
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.vp8x
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.webp
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.webpChunkIds
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2662 (privacy): [ImageMetadataStrip] still lets data that is not pixels leave the app inside blocks it keeps
 * or passes through unchecked. Each test hides a synthetic marker string in one such block; the stripped output
 * must still be produced (the strip, not the re-encode path) and must not carry the marker.
 */
class ImageMetadataStripDropsHiddenDataTest {
    @Test
    fun `a WebP chunk of unknown type is dropped`() {
        val unknown = riffChunk("ABCD", latin1(HIDDEN_WEBP))
        val source = webp(vp8x(0), VP8, unknown)
        assertEquals(listOf("VP8X", "VP8 ", "ABCD"), webpChunkIds(source), "fixture sanity")

        val out = assertNotNull(ImageMetadataStrip.strip(source), "strip refused a well-formed WebP")

        assertFalse(webpChunkIds(out)?.contains("ABCD") ?: true, "the unknown 'ABCD' chunk survived the strip")
        assertFalse(text(out).contains(HIDDEN_WEBP), "the text in the unknown chunk survived the strip")
        assertEquals(out.size.toLong() - 8, le32(out, 4), "RIFF size")
        assertContentEquals(webp(vp8x(0), VP8), out)
    }

    @Test
    fun `a JFIF APP0 embedded thumbnail is removed`() {
        // JFIF 1.02, dpi, 72x72, a 2x2 RGB thumbnail (12 bytes) that is a synthetic marker string.
        val thumbnail = latin1(HIDDEN_THUMB)
        assertEquals(3 * 2 * 2, thumbnail.size, "fixture sanity: 2x2 RGB")
        val app0 = seg(0xE0, concat(latin1("JFIF\u0000"), bytes(1, 2, 1, 0, 72, 0, 72, 2, 2), thumbnail))
        val source = concat(SOI, app0, BASELINE_BODY, EOI)

        val out = assertNotNull(ImageMetadataStrip.strip(source), "strip refused a JPEG with a JFIF thumbnail")

        assertFalse(text(out).contains(HIDDEN_THUMB), "the JFIF thumbnail bytes survived the strip")
        for (app in headerSegments(out).filter { it.marker == 0xE0 }) {
            assertEquals(14, app.payload.size, "a kept JFIF APP0 must be the 14-byte payload with no thumbnail")
            assertEquals(0, app.payload[12].toInt(), "Xthumbnail must be 0")
            assertEquals(0, app.payload[13].toInt(), "Ythumbnail must be 0")
        }
        assertTrue(
            out.copyOfRange(out.size - BASELINE_BODY.size - 2, out.size).contentEquals(concat(BASELINE_BODY, EOI)),
            "the image segments after the APP0 must pass through byte for byte"
        )
    }

    @Test
    fun `a reserved JPGn marker segment before the scan is dropped`() {
        val jpg0 = seg(0xF0, latin1(HIDDEN_JPG0))
        val source = concat(SOI, JFIF_APP0, jpg0, BASELINE_BODY, EOI)

        val out = assertNotNull(ImageMetadataStrip.strip(source), "strip refused a JPEG with a reserved marker")

        assertTrue(headerSegments(out).none { it.marker == 0xF0 }, "the reserved 0xFFF0 segment survived the strip")
        assertFalse(text(out).contains(HIDDEN_JPG0), "the payload of the reserved segment survived the strip")
        assertContentEquals(concat(SOI, JFIF_APP0, BASELINE_BODY, EOI), out)
    }

    @Test
    fun `an Adobe APP14 longer than the standard 12-byte payload loses its extra bytes`() {
        val standard = concat(latin1("Adobe"), bytes(0, 100, 0, 0, 0, 0, 1))
        assertEquals(12, standard.size, "fixture sanity")
        val app14 = seg(0xEE, concat(standard, latin1(HIDDEN_ADOBE)))
        val source = concat(SOI, JFIF_APP0, app14, BASELINE_BODY, EOI)

        val out = assertNotNull(ImageMetadataStrip.strip(source), "strip refused a JPEG with a long Adobe APP14")

        assertFalse(text(out).contains(HIDDEN_ADOBE), "the bytes after the Adobe APP14 payload survived the strip")
        for (app in headerSegments(out).filter { it.marker == 0xEE }) {
            assertContentEquals(standard, app.payload, "a kept APP14 must be exactly the standard Adobe payload")
        }
    }

    private companion object {
        const val HIDDEN_WEBP = "ZC2662 hidden text in an unknown WebP chunk"
        const val HIDDEN_THUMB = "ZC2662THUMB!"
        const val HIDDEN_JPG0 = "ZC2662 hidden text in a JPG0 segment"
        const val HIDDEN_ADOBE = "ZC2662 hidden text after the Adobe payload"
    }
}
