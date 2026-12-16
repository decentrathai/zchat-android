package co.electriccoin.zcash.ui.screen.chat.filesharing

import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.concat
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.latin1
import co.electriccoin.zcash.ui.screen.chat.model.ZFILEType
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2658 round 4 (GPT review fs3 of 045d0e0fb), on PickedFilePrep.prepare.
 *
 * At 045d0e0fb the `ftyp` brand scan stops after 64 compatible brands, and a file declared audio/mp4 whose major brand
 * is an audio brand passes as M4A when no scanned brand is a picture brand. A HEIC that lists 64 non-picture compatible
 * brands and `heic` as the 65th therefore leaves raw, Exif and all.
 * Wanted: an `ftyp` box with more compatible brands than the scan cap is refused, never sent raw (a picture refusal
 * when a scanned brand is a picture brand, otherwise not its type). A normal M4A with up to 64 brands still goes out.
 *
 * Every byte here is synthetic.
 */
class PickedFilePrepRound4Test {
    private companion object {
        const val MARKER = "Exif ZC2658r4SyntheticMake GPS 55.7558N 37.6173E"
        const val SCAN_CAP = 64

        /** Compatible brands real audio MP4 files list; none is a picture brand. */
        val AUDIO_BRANDS = listOf("isom", "iso2", "mp41", "mp42", "M4A ", "avc1", "dash", "3gp6")

        fun be32(v: Long): ByteArray = ByteArray(4) { ((v ushr (8 * (3 - it))) and 0xFF).toByte() }

        /** An ISO-BMFF file: an `ftyp` box with [major] and [compatible] brands, then a `meta` box with Exif text. */
        fun isoBmff(
            major: String,
            compatible: List<String>,
        ): ByteArray {
            val ftypBody = concat(latin1(major), be32(0), *compatible.map(::latin1).toTypedArray())
            val metaBody = latin1(MARKER)
            return concat(
                be32(8L + ftypBody.size),
                latin1("ftyp"),
                ftypBody,
                be32(8L + metaBody.size),
                latin1("meta"),
                metaBody,
            )
        }

        fun fillerBrands(count: Int): List<String> = List(count) { AUDIO_BRANDS[it % AUDIO_BRANDS.size] }
    }

    @Test
    fun `an ftyp with heic as the 65th compatible brand declared audio mp4 is refused`() {
        val raw = isoBmff("mp42", fillerBrands(SCAN_CAP) + "heic")
        val result = PickedFilePrep.prepare(raw, ZFILEType.M4A)
        assertTrue(
            result !is PickedFilePrep.Send,
            "an ftyp with 64 non-picture compatible brands and heic as the 65th, declared audio/mp4, was sent raw ($result)",
        )
    }

    @Test
    fun `an ftyp with 65 non-picture compatible brands declared audio mp4 is refused`() {
        val raw = isoBmff("mp42", fillerBrands(SCAN_CAP + 1))
        val result = PickedFilePrep.prepare(raw, ZFILEType.M4A)
        assertTrue(
            result !is PickedFilePrep.Send,
            "an ftyp with 65 compatible brands (more than the scan cap), declared audio/mp4, was sent raw ($result)",
        )
    }

    @Test
    fun `guard - a normal M4A with up to 64 compatible brands goes out byte for byte as M4A`() {
        val files =
            listOf(
                "M4A  with three brands" to isoBmff("M4A ", listOf("M4A ", "isom", "mp42")),
                "mp42 with isom" to isoBmff("mp42", listOf("isom", "mp42")),
                "mp42 with exactly 64 brands" to isoBmff("mp42", fillerBrands(SCAN_CAP)),
            )
        for ((name, raw) in files) {
            val result = PickedFilePrep.prepare(raw, ZFILEType.M4A)
            if (result !is PickedFilePrep.Send) fail("$name: a valid audio MP4 was refused ($result)")
            assertContentEquals(raw, result.bytes, "$name: the audio bytes changed")
            assertTrue(result.type == ZFILEType.M4A, "$name: sent as ${result.type}, not M4A")
        }
    }
}
