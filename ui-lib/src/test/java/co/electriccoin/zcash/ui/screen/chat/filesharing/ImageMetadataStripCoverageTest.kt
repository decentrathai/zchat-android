package co.electriccoin.zcash.ui.screen.chat.filesharing

import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.BASELINE_BODY
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.DHT
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.DHT_AC
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.DQT
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.EOI
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.GAMA
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.IDAT
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.IEND
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.IHDR
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.JFIF_APP0
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.PNG_SIGNATURE
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.SCAN_DATA
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.SCAN_DATA_2
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.SOF0
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.SOF2
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.SOI
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.SOS
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.SOS_AC_REFINE
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.SOS_DC_FIRST
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.VP8
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.VP8X_ALPHA
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.VP8X_EXIF
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.VP8X_XMP
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.bytes
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.concat
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.exifApp1
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.headerSegments
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.indexOf
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.latin1
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.le32
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.pngChunk
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.prepareFromFile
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ZC-2661: coverage for the ZC-2602 metadata strip ([ImageMetadataStrip]); these pin behaviour that is already
 * right at the fix, so a later change cannot lose it silently. Synthetic byte arrays only.
 */
class ImageMetadataStripCoverageTest {
    @Test
    fun `an Exif Orientation 6 is carried over as a one-tag big-endian Exif with no GPS and no Make`() {
        val source = concat(SOI, JFIF_APP0, exifApp1(orientation = 6, make = MAKE), BASELINE_BODY, EOI)
        assertTrue(text(source).contains(MAKE), "fixture sanity: the source carries Make")

        val out = assertNotNull(ImageMetadataStrip.strip(source))

        val app1 = headerSegments(out).filter { it.marker == 0xE1 }
        assertEquals(1, app1.size, "the output must hold exactly one APP1 (the orientation-only Exif)")
        val payload = app1.single().payload
        val expectedPayload =
            concat(
                latin1("Exif\u0000\u0000"),
                latin1("MM"),
                bytes(0, 42, 0, 0, 0, 8),
                bytes(0, 1), // one entry
                bytes(0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0), // Orientation SHORT 1 = 6
                bytes(0, 0, 0, 0) // no next IFD
            )
        assertContentEquals(expectedPayload, payload, "the carried-over Exif is not the well-formed one-tag block")
        assertFalse(indexOf(payload, bytes(0x88, 0x25)) >= 0, "the carried-over Exif still has a GPS IFD pointer")
        assertFalse(text(out).contains(MAKE), "the output still contains the Make value")
        assertContentEquals(
            concat(SOI, JFIF_APP0, seg(0xE1, expectedPayload), BASELINE_BODY, EOI),
            out,
            "everything except the Exif must pass through byte for byte"
        )
    }

    @Test
    fun `a big-endian Exif Orientation 6 is carried over too`() {
        val source = concat(SOI, exifApp1(orientation = 6, make = MAKE, littleEndian = false), BASELINE_BODY, EOI)
        val out = assertNotNull(ImageMetadataStrip.strip(source))
        val app1 = headerSegments(out).filter { it.marker == 0xE1 }
        assertEquals(1, app1.size)
        assertEquals(6, app1.single().payload[6 + 19].toInt(), "Orientation value")
        assertFalse(text(out).contains(MAKE))
    }

    @Test
    fun `an Exif Orientation 1 leaves no Exif at all`() {
        val source = concat(SOI, JFIF_APP0, exifApp1(orientation = 1, make = MAKE), BASELINE_BODY, EOI)
        val out = assertNotNull(ImageMetadataStrip.strip(source))
        assertTrue(headerSegments(out).none { it.marker == 0xE1 }, "an upright photo must carry no Exif at all")
        assertContentEquals(concat(SOI, JFIF_APP0, BASELINE_BODY, EOI), out)
    }

    @Test
    fun `COM and APP13 IPTC segments are dropped`() {
        val com = seg(0xFE, latin1("ZC2661 comment: taken at home"))
        val app13 = seg(0xED, concat(latin1("Photoshop 3.0\u0000"), latin1("8BIM"), bytes(4, 4), latin1(IPTC_VALUE)))
        val source = concat(SOI, JFIF_APP0, com, app13, BASELINE_BODY, EOI)

        val out = assertNotNull(ImageMetadataStrip.strip(source))

        val markers = headerSegments(out).map { it.marker }
        assertFalse(0xFE in markers, "COM survived")
        assertFalse(0xED in markers, "APP13 (IPTC/Photoshop) survived")
        assertFalse(text(out).contains("ZC2661 comment"))
        assertFalse(text(out).contains(IPTC_VALUE))
        assertContentEquals(concat(SOI, JFIF_APP0, BASELINE_BODY, EOI), out)
    }

    @Test
    fun `bytes after EOI are dropped`() {
        val trailer = concat(latin1("ZC2661 maker trailer"), SOI, seg(0xE1, latin1("Exif\u0000\u0000 hidden")), EOI)
        val source = concat(SOI, JFIF_APP0, BASELINE_BODY, EOI, trailer)

        val out = assertNotNull(ImageMetadataStrip.strip(source))

        assertContentEquals(concat(SOI, JFIF_APP0, BASELINE_BODY, EOI), out, "the output must end at the first EOI")
        assertFalse(text(out).contains("ZC2661 maker trailer"))
    }

    @Test
    fun `a progressive JPEG with two scans and RSTn markers keeps its scan data byte for byte`() {
        val body = concat(DQT, SOF2, DHT, SOS_DC_FIRST, SCAN_DATA, DHT_AC, SOS_AC_REFINE, SCAN_DATA_2)
        val source = concat(SOI, JFIF_APP0, exifApp1(orientation = 1, make = MAKE), body, EOI)

        val out = assertNotNull(ImageMetadataStrip.strip(source))

        assertContentEquals(concat(SOI, JFIF_APP0, body, EOI), out)
        val first = indexOf(out, concat(SOS_DC_FIRST, SCAN_DATA, DHT_AC))
        val second = indexOf(out, concat(SOS_AC_REFINE, SCAN_DATA_2, EOI))
        assertTrue(first > 0 && second > first, "the two scans are not intact and in order")
    }

    @Test
    fun `a plain baseline JPEG with no metadata passes through unchanged`() {
        val source = concat(SOI, JFIF_APP0, DQT, SOF0, DHT, SOS, SCAN_DATA, EOI)
        assertContentEquals(source, ImageMetadataStrip.strip(source))
    }

    @Test
    fun `PNG eXIf tEXt iTXt zTXt and tIME are dropped and IHDR IDAT IEND kept`() {
        val exif = pngChunk("eXIf", concat(latin1("MM"), bytes(0, 42, 0, 0, 0, 8), latin1(MAKE)))
        val tEXt = pngChunk("tEXt", latin1("Author\u0000ZC2661tEXt"))
        val iTXt = pngChunk("iTXt", latin1("XML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000ZC2661iTXt"))
        val zTXt = pngChunk("zTXt", concat(latin1("Comment\u0000"), bytes(0), latin1("ZC2661zTXt")))
        val tIME = pngChunk("tIME", bytes(0x07, 0xEA, 11, 23, 12, 0, 0))
        val source = concat(PNG_SIGNATURE, IHDR, exif, tEXt, GAMA, iTXt, zTXt, tIME, IDAT, IEND, latin1("ZC2661tail"))

        val out = assertNotNull(ImageMetadataStrip.strip(source))

        val s = text(out)
        for (type in listOf("eXIf", "tEXt", "iTXt", "zTXt", "tIME")) assertFalse(s.contains(type), "$type survived")
        for (value in listOf(MAKE, "ZC2661tEXt", "ZC2661iTXt", "ZC2661zTXt", "ZC2661tail")) {
            assertFalse(s.contains(value), "'$value' survived")
        }
        assertContentEquals(concat(PNG_SIGNATURE, IHDR, GAMA, IDAT, IEND), out)
    }

    @Test
    fun `WebP EXIF and XMP chunks are dropped with their VP8X flags cleared and the RIFF size right`() {
        val exif = riffChunk("EXIF", concat(latin1("II"), bytes(42, 0, 8, 0, 0, 0), latin1(MAKE + "!")))
        val xmp = riffChunk("XMP ", latin1("<x:xmpmeta>ZC2661xmp</x:xmpmeta>"))
        val source = webp(vp8x(VP8X_ALPHA or VP8X_EXIF or VP8X_XMP), VP8, exif, xmp)
        assertEquals(listOf("VP8X", "VP8 ", "EXIF", "XMP "), webpChunkIds(source), "fixture sanity")

        val out = assertNotNull(ImageMetadataStrip.strip(source))

        assertEquals(listOf("VP8X", "VP8 "), webpChunkIds(out), "chunk list (null = RIFF size or layout wrong)")
        assertEquals(out.size.toLong() - 8, le32(out, 4), "RIFF size")
        assertEquals(VP8X_ALPHA, out[12 + 8].toInt() and 0xFF, "VP8X flags: Exif/XMP bits cleared, alpha kept")
        assertFalse(text(out).contains(MAKE))
        assertFalse(text(out).contains("ZC2661xmp"))
        assertContentEquals(webp(vp8x(VP8X_ALPHA), VP8), out)
    }

    @Test
    fun `malformed or truncated input makes strip return null and prepare never returns the source bytes`() {
        val goodJpeg = concat(SOI, JFIF_APP0, exifApp1(orientation = 6, make = MAKE), BASELINE_BODY, EOI)
        val goodPng = concat(PNG_SIGNATURE, IHDR, IDAT, IEND)
        val goodWebp = webp(vp8x(VP8X_EXIF), VP8, riffChunk("EXIF", latin1(MAKE)))
        val cases =
            mapOf(
                "JPEG cut inside a segment" to goodJpeg.copyOf(10),
                "JPEG cut inside the Exif" to goodJpeg.copyOf(2 + JFIF_APP0.size + 20),
                "JPEG cut inside the scan (no EOI)" to goodJpeg.copyOf(goodJpeg.size - 2),
                "JPEG cut after the last FF" to goodJpeg.copyOf(goodJpeg.size - 1),
                "JPEG segment length past the end" to concat(SOI, bytes(0xFF, 0xE1, 0x7F, 0xFF), latin1(MAKE)),
                "JPEG segment length below 2" to concat(SOI, bytes(0xFF, 0xDB, 0x00, 0x01), BASELINE_BODY, EOI),
                "JPEG EOI before any scan" to concat(SOI, JFIF_APP0, exifApp1(6, MAKE), EOI),
                "JPEG junk where a marker belongs" to concat(SOI, latin1(MAKE), BASELINE_BODY, EOI),
                "JPEG second SOI" to concat(SOI, SOI, BASELINE_BODY, EOI),
                "PNG without IEND" to concat(PNG_SIGNATURE, IHDR, pngChunk("tEXt", latin1(MAKE)), IDAT),
                "PNG chunk length past the end" to concat(PNG_SIGNATURE, bytes(0x7F, 0xFF, 0xFF, 0xFF), latin1("tEXt")),
                "PNG bad chunk type" to concat(PNG_SIGNATURE, IHDR, pngChunk("tE1t", latin1(MAKE)), IDAT, IEND),
                "PNG cut" to goodPng.copyOf(goodPng.size - 3),
                "WebP RIFF size past the end" to goodWebp.copyOf(goodWebp.size - 2),
                "WebP chunk past the RIFF end" to
                    webp(VP8, concat(latin1("EXIF"), bytes(0xFF, 0, 0, 0), latin1(MAKE))),
                "WebP short VP8X" to webp(riffChunk("VP8X", bytes(VP8X_EXIF, 0, 0)), riffChunk("EXIF", latin1(MAKE))),
                "WebP stray bytes before the RIFF end" to webp(VP8, riffChunk("EXIF", latin1(MAKE)), bytes(1, 2, 3)),
                "GIF" to concat(latin1("GIF89a"), latin1(MAKE)),
                "three bytes" to bytes(0xFF, 0xD8, 0xFF)
            )
        for ((name, input) in cases) {
            assertNull(ImageMetadataStrip.strip(input), "strip must refuse: $name")
            val prepared = prepareFromFile(input)
            assertFalse(
                prepared != null && prepared.contentEquals(input),
                "prepare returned the original bytes for: $name"
            )
            assertFalse(prepared != null && text(prepared).contains(MAKE), "prepare kept the metadata for: $name")
        }
    }

    private companion object {
        const val MAKE = "ZC2661SyntheticMake"
        const val IPTC_VALUE = "ZC2661SyntheticByline"
    }
}
