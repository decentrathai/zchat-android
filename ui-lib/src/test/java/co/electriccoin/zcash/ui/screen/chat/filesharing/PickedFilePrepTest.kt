package co.electriccoin.zcash.ui.screen.chat.filesharing

import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.bytes
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.concat
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.latin1
import co.electriccoin.zcash.ui.screen.chat.model.ZFILEType
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2673 (ZC-2658 round 2, Fable finding 1).
 *
 * At 902f5805e PickedFilePrep.prepare strips only bytes whose magic is JPEG, PNG or WebP; every other byte string goes
 * out unchanged under the MIME the provider declared. A HEIC/HEIF/AVIF (ISO-BMFF `ftyp` with a picture brand), a
 * TIFF/DNG, a JPEG XL or a PSD picture declared as image/gif, application/pdf, application/zip, text/plain or audio/mp4
 * therefore leaves the phone raw, with its Exif GPS and camera data.
 *
 * Wanted:
 * 1. A pass-through type is checked by its own magic: GIF needs `GIF87a`/`GIF89a`, PDF needs `%PDF-` within the first
 *    1024 bytes, ZIP needs `PK\x03\x04`. Anything else declared as one of them is refused.
 * 2. TXT and M4A (any other type) carrying a known picture or picture-container magic are refused; an M4A whose `ftyp`
 *    brand is an audio brand (M4A /isom/mp42, the voice-note recorder's) still goes out unchanged.
 * 3. Guard: real GIF, PDF, ZIP, text and M4A bytes go out byte for byte under their declared type.
 *
 * Every byte here is synthetic.
 */
class PickedFilePrepTest {
    private companion object {
        const val MARKER = "Exif ZC2673SyntheticMake GPS"

        fun be32(v: Int): ByteArray = bytes(v ushr 24 and 0xFF, v ushr 16 and 0xFF, v ushr 8 and 0xFF, v and 0xFF)

        /** An ISO-BMFF file: an `ftyp` box with [major] and [compatible] brands, then a `meta` box with Exif text. */
        fun isoBmff(
            major: String,
            vararg compatible: String,
        ): ByteArray {
            val ftypBody = concat(latin1(major), be32(0), *compatible.map(::latin1).toTypedArray())
            val metaBody = latin1(MARKER)
            return concat(
                be32(8 + ftypBody.size),
                latin1("ftyp"),
                ftypBody,
                be32(8 + metaBody.size),
                latin1("meta"),
                metaBody,
            )
        }

        /** (name, bytes) of pictures in a format the strip does not handle: none may leave under another type. */
        val MISNAMED_PICTURES: List<Pair<String, ByteArray>> =
            listOf(
                "HEIC (ftyp heic)" to isoBmff("heic", "mif1", "heic"),
                "HEIC sequence (ftyp heix)" to isoBmff("heix", "mif1", "heix"),
                "HEIF (ftyp mif1)" to isoBmff("mif1", "mif1", "heic"),
                "HEIF sequence (ftyp msf1)" to isoBmff("msf1", "msf1", "hevc"),
                "AVIF (ftyp avif)" to isoBmff("avif", "mif1", "avif"),
                "AVIF sequence (ftyp avis)" to isoBmff("avis", "msf1", "avis"),
                "TIFF little-endian" to concat(bytes(0x49, 0x49, 0x2A, 0x00, 8, 0, 0, 0), latin1(MARKER)),
                "TIFF big-endian / DNG" to concat(bytes(0x4D, 0x4D, 0x00, 0x2A, 0, 0, 0, 8), latin1(MARKER)),
                "JPEG XL codestream" to concat(bytes(0xFF, 0x0A, 0xFA, 0x7F), latin1(MARKER)),
                "JPEG XL container" to
                    concat(bytes(0, 0, 0, 0x0C), latin1("JXL "), bytes(0x0D, 0x0A, 0x87, 0x0A), latin1(MARKER)),
                "PSD" to concat(latin1("8BPS"), bytes(0, 1, 0, 0, 0, 0, 0, 0), latin1(MARKER)),
            )

        /** Every type the File button sends raw today. */
        val PASS_THROUGH = listOf(ZFILEType.GIF, ZFILEType.PDF, ZFILEType.ZIP, ZFILEType.TXT, ZFILEType.M4A)

        val GIF87: ByteArray = concat(latin1("GIF87a"), bytes(1, 0, 1, 0, 0, 0, 0), bytes(0x3B))
        val GIF89: ByteArray = concat(latin1("GIF89a"), bytes(1, 0, 1, 0, 0, 0, 0), latin1(MARKER), bytes(0x3B))
        val PDF: ByteArray = latin1("%PDF-1.7\n$MARKER\n%%EOF\n")
        val PDF_LATE_HEADER: ByteArray = concat(ByteArray(600) { 0x20 }, latin1("%PDF-1.4\n$MARKER\n%%EOF\n"))
        val ZIP: ByteArray = concat(bytes(0x50, 0x4B, 0x03, 0x04, 20, 0), latin1(MARKER))
        val TXT: ByteArray = latin1("Plain notes: $MARKER\nII and MM and 8BPS are only words here.\n")
        val M4A: ByteArray = isoBmff("M4A ", "M4A ", "isom", "mp42")
        val MP42: ByteArray = isoBmff("mp42", "isom", "mp42")
    }

    // ------------------------------------------------------------------ 1+2: misnamed pictures (RED at 902f5805e)

    @Test
    fun `a HEIC, AVIF, TIFF, DNG, JPEG XL or PSD picture declared as GIF, PDF, ZIP, text or audio is refused, never sent raw`() {
        val leaks = mutableListOf<String>()
        for ((name, raw) in MISNAMED_PICTURES) {
            for (declared in PASS_THROUGH) {
                val result = PickedFilePrep.prepare(raw, declared)
                if (result != PickedFilePrep.Refused) {
                    val how =
                        if (result is PickedFilePrep.Send && result.bytes.contentEquals(raw)) "sent raw as ${result.type}" else "$result"
                    leaks += "$name declared ${declared.mimeType}: $how"
                }
            }
        }
        assertEquals(
            emptyList(),
            leaks,
            "${leaks.size} of ${MISNAMED_PICTURES.size * PASS_THROUGH.size} misnamed pictures were not refused",
        )
    }

    @Test
    fun `a GIF, PDF or ZIP whose bytes are not that format is refused`() {
        val cases =
            listOf(
                Triple("a PDF declared as GIF", ZFILEType.GIF, PDF),
                Triple("text declared as GIF", ZFILEType.GIF, TXT),
                Triple("a ZIP declared as PDF", ZFILEType.PDF, ZIP),
                Triple("a PDF header after byte 1024", ZFILEType.PDF, concat(ByteArray(1100) { 0x20 }, PDF)),
                Triple("text declared as ZIP", ZFILEType.ZIP, TXT),
                Triple("a GIF declared as ZIP", ZFILEType.ZIP, GIF89),
            )
        val leaks =
            cases.mapNotNull { (name, declared, raw) ->
                val result = PickedFilePrep.prepare(raw, declared)
                if (result == PickedFilePrep.Refused) null else "$name: $result"
            }
        assertEquals(emptyList(), leaks, "${leaks.size} of ${cases.size} files that are not their declared type were sent")
    }

    // ------------------------------------------------------------------ 3: guards (pass before and after)

    @Test
    fun `guard - real GIF, PDF, ZIP, text and M4A voice-note bytes go out byte for byte under their declared type`() {
        val cases =
            listOf(
                Triple("GIF87a", ZFILEType.GIF, GIF87),
                Triple("GIF89a", ZFILEType.GIF, GIF89),
                Triple("PDF", ZFILEType.PDF, PDF),
                Triple("PDF with its header at byte 600", ZFILEType.PDF, PDF_LATE_HEADER),
                Triple("ZIP", ZFILEType.ZIP, ZIP),
                Triple("text", ZFILEType.TXT, TXT),
                Triple("M4A (ftyp M4A )", ZFILEType.M4A, M4A),
                Triple("M4A (ftyp mp42)", ZFILEType.M4A, MP42),
            )
        for ((name, declared, raw) in cases) {
            val result = PickedFilePrep.prepare(raw, declared)
            if (result !is PickedFilePrep.Send) fail("$name: not sent ($result)")
            assertEquals(declared, result.type, "$name: retyped")
            assertContentEquals(raw, result.bytes, "$name: changed")
        }
    }

    @Test
    fun `guard - a JPEG declared as PDF and a PNG declared as text leave stripped and retyped as the picture they are`() {
        val jpeg =
            concat(
                StripFixtures.SOI,
                StripFixtures.JFIF_APP0,
                StripFixtures.exifApp1(orientation = 1, make = "ZC2673SyntheticMake"),
                StripFixtures.BASELINE_BODY,
                StripFixtures.EOI,
            )
        val png =
            concat(
                StripFixtures.PNG_SIGNATURE,
                StripFixtures.IHDR,
                StripFixtures.pngChunk("tEXt", latin1("Comment\u0000$MARKER")),
                StripFixtures.IDAT,
                StripFixtures.IEND,
            )
        for ((declared, raw, want) in listOf(Triple(ZFILEType.PDF, jpeg, ZFILEType.JPEG), Triple(ZFILEType.TXT, png, ZFILEType.PNG))) {
            val result = PickedFilePrep.prepare(raw, declared)
            if (result !is PickedFilePrep.Send) fail("$want declared ${declared.mimeType}: not sent ($result)")
            assertEquals(want, result.type, "$want declared ${declared.mimeType}: not retyped")
            val stripped = ImageMetadataStrip.strip(raw) ?: fail("fixture sanity: strip refused the $want")
            assertContentEquals(stripped, result.bytes, "$want declared ${declared.mimeType}: not strip(raw)")
            assertTrue(!StripFixtures.text(result.bytes).contains("ZC2673SyntheticMake"), "$want: the camera make left")
        }
    }
}
