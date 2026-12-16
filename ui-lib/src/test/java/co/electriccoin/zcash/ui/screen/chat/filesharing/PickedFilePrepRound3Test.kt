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
 * ZC-2658 round 3 (GPT review fs2 of 39b9354aa; orchestrator decisions 1 to 3), on PickedFilePrep.prepare.
 *
 * At 39b9354aa:
 * 1. A file declared text/plain goes out unchanged whatever its bytes are, unless they carry one of the listed picture
 *    magics. A Panasonic RW2 camera raw (`II 55 00`, Exif and GPS inside) or any other binary labelled text leaves raw.
 *    Wanted: text must be text. Refused when the first 64 KB hold a NUL byte or are not valid UTF-8 (a UTF-8 BOM is
 *    allowed); plain ASCII and UTF-8 text still pass byte for byte.
 * 2. The ISO-BMFF `ftyp` parser rejects the 64-bit box size (size field 1, then an 8-byte largesize): a voice note
 *    written that way is refused as M4A and a HEIC written that way is not seen as a picture. It also builds one String
 *    per 4-byte brand over the whole box: a hostile `ftyp` spanning megabytes allocates millions of objects.
 *    Wanted: the 64-bit size is read; the brand scan is capped (a few KB / a few dozen brands), and a picture brand in
 *    the capped window is still refused.
 * 3. A valid empty ZIP (only an end-of-central-directory record, `PK 05 06`) is refused. Wanted: it passes as ZIP;
 *    four bytes `PK 05 06` alone are no ZIP record and stay refused.
 *
 * Every byte here is synthetic.
 */
class PickedFilePrepRound3Test {
    private companion object {
        const val MARKER = "Exif ZC2658r3SyntheticMake GPS 55.7558N 37.6173E"
        const val TEXT_WINDOW = 64 * 1024

        fun be32(v: Long): ByteArray = ByteArray(4) { ((v ushr (8 * (3 - it))) and 0xFF).toByte() }

        fun be64(v: Long): ByteArray = ByteArray(8) { ((v ushr (8 * (7 - it))) and 0xFF).toByte() }

        fun le16(v: Int): ByteArray = bytes(v and 0xFF, v ushr 8 and 0xFF)

        fun utf8(s: String): ByteArray = s.toByteArray(Charsets.UTF_8)

        /** A Panasonic RW2 raw: TIFF-like `II 55 00` header, IFD offset 0x18, then Exif-looking camera and GPS text. */
        val RW2: ByteArray = concat(bytes(0x49, 0x49, 0x55, 0x00, 0x18, 0, 0, 0), ByteArray(16), latin1(MARKER), ByteArray(64))

        /** An ISO-BMFF `ftyp` box written with the 64-bit size form, then a `meta` box with Exif text. */
        fun isoBmff64(
            major: String,
            vararg compatible: String,
        ): ByteArray {
            val ftypBody = concat(latin1(major), be32(0), *compatible.map(::latin1).toTypedArray())
            val metaBody = latin1(MARKER)
            return concat(
                be32(1),
                latin1("ftyp"),
                be64(16L + ftypBody.size),
                ftypBody,
                be32(8L + metaBody.size),
                latin1("meta"),
                metaBody,
            )
        }

        /** An end-of-central-directory record of a ZIP with no entries, with an optional archive [comment]. */
        fun emptyZip(comment: String = ""): ByteArray =
            concat(
                bytes(0x50, 0x4B, 0x05, 0x06),
                le16(0), // this disk
                le16(0), // disk with the central directory
                le16(0), // entries on this disk
                le16(0), // entries in total
                ByteArray(4), // central directory size
                ByteArray(4), // central directory offset
                le16(comment.length),
                latin1(comment),
            )

        /** (name, bytes) of binary files a provider may label text/plain: none may leave as text. */
        val BINARY_AS_TEXT: List<Pair<String, ByteArray>> =
            listOf(
                "Panasonic RW2 raw (II 55 00)" to RW2,
                "Olympus ORF raw (IIRO)" to concat(latin1("IIRO"), bytes(8, 0, 0, 0), latin1(MARKER), ByteArray(8)),
                "ASCII with a NUL at byte 30000" to concat(latin1("a".repeat(30_000)), ByteArray(1), latin1(MARKER)),
                "invalid UTF-8 (0xC3 0x28), no NUL" to concat(latin1("notes "), bytes(0xC3, 0x28), latin1(" $MARKER")),
                "a lone 0xFF byte, no NUL" to concat(latin1(MARKER), bytes(0xFF), latin1(" more")),
                "a truncated 3-byte UTF-8 sequence at the end" to concat(latin1(MARKER), bytes(0xE2, 0x82)),
                "UTF-8 overlong NUL (0xC0 0x80)" to concat(latin1(MARKER), bytes(0xC0, 0x80), latin1("x")),
                "a UTF-8 BOM, then binary" to concat(bytes(0xEF, 0xBB, 0xBF), latin1("x"), ByteArray(4), latin1(MARKER)),
            )

        /** (name, bytes) of real text files: each must still go out byte for byte. */
        val REAL_TEXT: List<Pair<String, ByteArray>> =
            listOf(
                "ASCII with tabs and CRLF" to latin1("Notes:\tline one\r\nline two\r\nII and MM and 8BPS are words.\r\n"),
                "UTF-8 Spanish, Russian and an emoji" to utf8("Mañana: niño, acción. Привет, мир. 😀 Fin.\n"),
                "UTF-8 with a BOM" to concat(bytes(0xEF, 0xBB, 0xBF), utf8("Con BOM: café y señal.\n")),
                "an empty text file" to ByteArray(0),
                "UTF-8 longer than 64 KB with a 3-byte character across byte 65536" to
                    concat(latin1("a".repeat(TEXT_WINDOW - 1)), utf8("€"), utf8(" después del límite\n".repeat(50))),
            )
    }

    // ------------------------------------------------------------------ 1: text must be text (RED at 39b9354aa)

    @Test
    fun `a binary file or a camera raw labelled text is refused, never sent raw`() {
        val leaks =
            BINARY_AS_TEXT.mapNotNull { (name, raw) ->
                val result = PickedFilePrep.prepare(raw, ZFILEType.TXT)
                if (result !is PickedFilePrep.Send) {
                    null
                } else if (result.bytes.contentEquals(raw)) {
                    "$name: sent raw as ${result.type}"
                } else {
                    "$name: sent changed as ${result.type}"
                }
            }
        assertEquals(emptyList(), leaks, "${leaks.size} of ${BINARY_AS_TEXT.size} binary files labelled text were sent")
    }

    @Test
    fun `guard - ASCII, UTF-8, UTF-8 with a BOM and long UTF-8 text go out byte for byte as text`() {
        for ((name, raw) in REAL_TEXT) {
            val result = PickedFilePrep.prepare(raw, ZFILEType.TXT)
            if (result !is PickedFilePrep.Send) fail("$name: not sent ($result)")
            assertEquals(ZFILEType.TXT, result.type, "$name: retyped")
            assertContentEquals(raw, result.bytes, "$name: changed")
        }
    }

    // ------------------------------------------------------------------ 2: ftyp 64-bit size and bounded scan

    @Test
    fun `a voice note whose ftyp box uses the 64-bit size goes out as M4A`() {
        val cases =
            listOf(
                "ftyp64 M4A " to isoBmff64("M4A ", "M4A ", "isom", "mp42"),
                "ftyp64 mp42" to isoBmff64("mp42", "isom", "mp42"),
            )
        for ((name, raw) in cases) {
            val result = PickedFilePrep.prepare(raw, ZFILEType.M4A)
            if (result !is PickedFilePrep.Send) fail("$name: a valid 64-bit-size ftyp audio file was refused ($result)")
            assertEquals(ZFILEType.M4A, result.type, "$name: retyped")
            assertContentEquals(raw, result.bytes, "$name: changed")
        }
    }

    @Test
    fun `a HEIC or AVIF whose ftyp box uses the 64-bit size is refused under every pass-through type`() {
        val pictures =
            listOf(
                "ftyp64 heic" to isoBmff64("heic", "mif1", "heic"),
                "ftyp64 M4A  with a heic brand" to isoBmff64("M4A ", "isom", "heic"),
                "ftyp64 avif" to isoBmff64("avif", "mif1", "avif"),
            )
        val leaks = mutableListOf<String>()
        for ((name, raw) in pictures) {
            for (declared in listOf(ZFILEType.GIF, ZFILEType.PDF, ZFILEType.ZIP, ZFILEType.TXT, ZFILEType.M4A)) {
                val result = PickedFilePrep.prepare(raw, declared)
                if (result is PickedFilePrep.Send) leaks += "$name declared ${declared.mimeType}: sent as ${result.type}"
            }
        }
        assertEquals(emptyList(), leaks, "${leaks.size} 64-bit-size ftyp pictures were not refused")
    }

    @Test
    fun `guard - a 64-bit ftyp size that is absurd, negative or past the file end does not throw`() {
        val cases =
            listOf(
                "largesize Long.MAX_VALUE" to concat(be32(1), latin1("ftyp"), be64(Long.MAX_VALUE), latin1("M4A "), be32(0)),
                "largesize negative" to concat(be32(1), latin1("ftyp"), be64(-1L), latin1("M4A "), be32(0)),
                "largesize 2^40" to concat(be32(1), latin1("ftyp"), be64(1L shl 40), latin1("M4A "), be32(0), latin1("isom")),
                "largesize below the header" to concat(be32(1), latin1("ftyp"), be64(8), latin1("M4A "), be32(0)),
                "size 1, file cut inside the largesize" to concat(be32(1), latin1("ftyp"), bytes(0, 0, 0)),
            )
        for ((name, raw) in cases) {
            for (declared in listOf(ZFILEType.M4A, ZFILEType.TXT, ZFILEType.PDF)) {
                try {
                    PickedFilePrep.prepare(raw, declared)
                } catch (e: Exception) {
                    fail("$name declared ${declared.mimeType}: prepare threw $e")
                }
            }
        }
    }

    @Test
    fun `a hostile ftyp box spanning megabytes is inspected with bounded allocation`() {
        // 2 million 4-byte brands: at 39b9354aa ftypBrands keeps a String for each (and runs twice for M4A).
        val brands = 2_000_000
        val bodySize = 8 + 4 * brands
        val raw = ByteArray(8 + bodySize)
        System.arraycopy(be32(8L + bodySize), 0, raw, 0, 4)
        System.arraycopy(latin1("ftyp"), 0, raw, 4, 4)
        System.arraycopy(latin1("M4A "), 0, raw, 8, 4)
        val isom = latin1("isom")
        for (i in 0 until brands) System.arraycopy(isom, 0, raw, 16 + 4 * i, 4)

        PickedFilePrep.prepare(latin1("warm-up text"), ZFILEType.TXT)
        val before = threadAllocatedBytes()
        PickedFilePrep.prepare(raw, ZFILEType.M4A)
        val allocated = threadAllocatedBytes() - before
        val limit = 4L * 1024 * 1024
        assertTrue(
            allocated < limit,
            "prepare allocated ${allocated / 1024} KB to inspect a ${raw.size / 1024} KB ftyp box (limit ${limit / 1024} KB)",
        )
    }

    @Test
    fun `a picture brand in the first compatible brands of a huge ftyp box is still refused`() {
        val filler = 1_000_000
        val body = concat(latin1("M4A "), be32(0), latin1("isom"), latin1("mp42"), latin1("heic"), ByteArray(4 * filler))
        val raw = concat(be32(8L + body.size), latin1("ftyp"), body)
        for (declared in listOf(ZFILEType.M4A, ZFILEType.TXT, ZFILEType.PDF)) {
            val result = PickedFilePrep.prepare(raw, declared)
            assertTrue(
                result !is PickedFilePrep.Send,
                "a huge ftyp with heic as its third compatible brand, declared ${declared.mimeType}, was sent",
            )
        }
    }

    /**
     * Bytes this thread has allocated so far (HotSpot's com.sun.management.ThreadMXBean), read by reflection because
     * the unit-test compile classpath is android.jar, which has no java.lang.management.
     */
    private fun threadAllocatedBytes(): Long {
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val read = Class.forName("com.sun.management.ThreadMXBean").getMethod("getCurrentThreadAllocatedBytes")
        return read.invoke(bean) as Long
    }

    // ------------------------------------------------------------------ 3: an empty ZIP (RED at 39b9354aa)

    @Test
    fun `a valid empty ZIP, with or without an archive comment, goes out byte for byte as ZIP`() {
        val cases = listOf("empty ZIP" to emptyZip(), "empty ZIP with a comment" to emptyZip("ZC2658 r3 empty archive"))
        for ((name, raw) in cases) {
            val result = PickedFilePrep.prepare(raw, ZFILEType.ZIP)
            if (result !is PickedFilePrep.Send) fail("$name (${raw.size} bytes, PK 05 06): refused ($result)")
            assertEquals(ZFILEType.ZIP, result.type, "$name: retyped")
            assertContentEquals(raw, result.bytes, "$name: changed")
        }
    }

    @Test
    fun `guard - four bytes PK 05 06 alone are not a ZIP record and are refused`() {
        val result = PickedFilePrep.prepare(bytes(0x50, 0x4B, 0x05, 0x06), ZFILEType.ZIP)
        assertTrue(result !is PickedFilePrep.Send, "a bare PK 05 06 prefix was sent as ZIP")
    }
}
