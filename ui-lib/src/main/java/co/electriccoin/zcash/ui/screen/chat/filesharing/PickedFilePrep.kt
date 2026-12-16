package co.electriccoin.zcash.ui.screen.chat.filesharing

import co.electriccoin.zcash.ui.screen.chat.model.ZFILEType

/**
 * ZC-2658 (owner W-240): a picture sent with the chat "File" button loses its metadata like a photo does.
 *
 * Bytes that are JPEG, PNG or WebP by their magic ([ImageMetadataStrip.strippableTypeOf]), whatever MIME the provider
 * declared, are replaced with [ImageMetadataStrip.strip] and typed as that image so the receiver renders them. A file
 * declared JPEG/PNG/WebP, or one whose bytes are such an image, that cannot be stripped is refused ([Refused]): the
 * original bytes never leave.
 *
 * ZC-2673: bytes that carry a picture format the strip does not handle (HEIC/HEIF/AVIF, TIFF/DNG, JPEG XL, PSD) are
 * refused whatever type was declared, and a pass-through type must be that type by its own bytes: GIF `GIF87a`/`GIF89a`,
 * PDF `%PDF-` within the first 1024 bytes, ZIP `PK\x03\x04`, M4A an ISO-BMFF `ftyp` with an audio brand. Text is sent
 * as it is unless it carries one of those picture magics. Only then does a file go out unchanged.
 *
 * ZC-2658 r3: text must be text (no NUL and valid UTF-8 in the first [TEXT_WINDOW] bytes, a UTF-8 BOM allowed); the
 * `ftyp` box may use the 64-bit size and its brand scan is bounded ([MAX_COMPATIBLE_BRANDS], no allocation per brand);
 * an empty ZIP (only its end-of-central-directory record) is a ZIP. [isPictureRefusal] tells a picture refusal from a
 * file that is not the type it says it is, so the user sees the right text.
 *
 * ZC-2723: an `ftyp` box with more compatible brands than the scan cap is refused whatever type was declared, since a
 * picture brand past the cap would go unseen; it is a picture refusal only when a scanned brand is a picture brand.
 */
internal object PickedFilePrep {
    sealed interface Result

    data class Send(
        val bytes: ByteArray,
        val type: ZFILEType,
    ) : Result

    data object Refused : Result

    private val STRIPPED_TYPES = setOf(ZFILEType.JPEG, ZFILEType.PNG, ZFILEType.WEBP)

    fun prepare(
        raw: ByteArray,
        declared: ZFILEType,
    ): Result {
        ImageMetadataStrip.strippableTypeOf(raw)?.let { byMagic ->
            val stripped = ImageMetadataStrip.strip(raw) ?: return Refused
            return Send(stripped, byMagic)
        }
        if (declared in STRIPPED_TYPES || isUnstrippablePicture(raw) || hasBrandsPastScanCap(raw)) return Refused
        val matches =
            when (declared) {
                ZFILEType.GIF -> ascii(raw, 0, "GIF87a") || ascii(raw, 0, "GIF89a")
                ZFILEType.PDF -> hasPdfHeader(raw)
                ZFILEType.ZIP -> startsWithBytes(raw, 0x50, 0x4B, 0x03, 0x04) || isEmptyZip(raw)
                ZFILEType.M4A -> isAudioMp4(raw)
                ZFILEType.TXT -> isText(raw)
                ZFILEType.JPEG, ZFILEType.PNG, ZFILEType.WEBP -> false
            }
        return if (matches) Send(raw, declared) else Refused
    }

    /**
     * Whether a [Refused] result for these bytes is a picture refusal (a picture the strip could not clean, a declared
     * JPEG/PNG/WebP, or a picture format the strip does not handle); otherwise the file is not the type it says it is.
     */
    fun isPictureRefusal(
        raw: ByteArray,
        declared: ZFILEType,
    ): Boolean = ImageMetadataStrip.strippableTypeOf(raw) != null || declared in STRIPPED_TYPES || isUnstrippablePicture(raw)

    /** ISO-BMFF brands of still pictures and picture sequences (HEIF, HEIC, AVIF, Canon CR3). */
    private val PICTURE_BRANDS =
        brandCodes(
            "heic",
            "heix",
            "heim",
            "heis",
            "hevc",
            "hevx",
            "hevm",
            "hevs",
            "mif1",
            "mif2",
            "msf1",
            "avif",
            "avis",
            "avio",
            "crx ",
        )

    /** ISO-BMFF major brands of audio in an MP4 container (the voice-note recorder writes isom/mp42). */
    private val AUDIO_MAJOR_BRANDS =
        brandCodes(
            "M4A ",
            "M4B ",
            "M4P ",
            "isom",
            "iso2",
            "iso4",
            "iso5",
            "iso6",
            "mp41",
            "mp42",
            "3gp4",
            "3gp5",
            "3gp6",
            "3g2a",
            "dash",
            "F4A ",
        )

    private const val PDF_HEADER_WINDOW = 1024

    private fun hasPdfHeader(b: ByteArray): Boolean {
        val last = minOf(b.size, PDF_HEADER_WINDOW) - "%PDF-".length
        return (0..last).any { ascii(b, it, "%PDF-") }
    }

    private const val TEXT_WINDOW = 64 * 1024

    /** Compatible brands read from an `ftyp` box at most: real files list a handful. */
    private const val MAX_COMPATIBLE_BRANDS = 64

    private fun brandCodes(vararg brands: String): IntArray =
        IntArray(brands.size) { i -> brands[i].fold(0) { acc, c -> (acc shl 8) or (c.code and 0xFF) } }

    /**
     * Where the brands of an `ftyp` box at the file start lie: (major brand offset, scan end offset, box size), or null
     * when the file does not start with a well-formed `ftyp` box. Reads the 32-bit size and the 64-bit size (size 1, then
     * an 8-byte largesize); a size below the header plus major brand and minor version, or past the file end, is no box.
     */
    private fun ftypBounds(b: ByteArray): LongArray? {
        if (b.size < 16 || !ascii(b, 4, "ftyp")) return null
        val size32 = be32(b, 0)
        val header: Int
        val boxSize: Long
        when (size32) {
            1L -> {
                if (b.size < 24) return null
                header = 16
                boxSize = (be32(b, 8) shl 32) or be32(b, 12)
            }
            else -> {
                header = 8
                boxSize = size32
            }
        }
        // Major brand and minor version follow the header; a negative largesize fails here too.
        if (boxSize < header + 8L || boxSize > b.size) return null
        val brandsEnd = minOf(boxSize, header + 8L + 4L * MAX_COMPATIBLE_BRANDS)
        return longArrayOf(header.toLong(), brandsEnd, boxSize)
    }

    /** Whether the file starts with an `ftyp` box that holds more than [MAX_COMPATIBLE_BRANDS] compatible brands. */
    private fun hasBrandsPastScanCap(b: ByteArray): Boolean {
        val bounds = ftypBounds(b) ?: return false
        return bounds[2] > bounds[1]
    }

    /** The major brand of an `ftyp` box whose bounds are [bounds]. */
    private fun majorBrand(
        b: ByteArray,
        bounds: LongArray,
    ): Int = be32(b, bounds[0].toInt()).toInt()

    /** Whether the major brand or one of the first [MAX_COMPATIBLE_BRANDS] compatible brands is in [set]. */
    private fun anyBrandIn(
        b: ByteArray,
        bounds: LongArray,
        set: IntArray,
    ): Boolean {
        if (majorBrand(b, bounds) in set) return true
        var at = bounds[0].toInt() + 8
        val end = bounds[1].toInt()
        while (at + 4 <= end) {
            if (be32(b, at).toInt() in set) return true
            at += 4
        }
        return false
    }

    private fun isAudioMp4(b: ByteArray): Boolean {
        val bounds = ftypBounds(b) ?: return false
        return majorBrand(b, bounds) in AUDIO_MAJOR_BRANDS && !anyBrandIn(b, bounds, PICTURE_BRANDS)
    }

    /**
     * A ZIP with no entries: exactly one end-of-central-directory record (`PK 05 06`, 22 bytes) with zero disks, zero
     * entries, an empty central directory at offset 0, and a comment length that matches the rest of the file.
     */
    private fun isEmptyZip(b: ByteArray): Boolean {
        if (b.size < 22 || !startsWithBytes(b, 0x50, 0x4B, 0x05, 0x06)) return false
        val zeroFields = (4 until 20).all { b[it] == 0.toByte() }
        val commentLength = (b[20].toInt() and 0xFF) or ((b[21].toInt() and 0xFF) shl 8)
        return zeroFields && commentLength == b.size - 22
    }

    /**
     * Text is text: the first [TEXT_WINDOW] bytes hold no NUL and are valid UTF-8 (no overlong form, no surrogate, no
     * code point above U+10FFFF), after an optional UTF-8 BOM. A character that starts inside the window is checked
     * with its bytes past the window; one cut off by the end of the file is not text.
     */
    private fun isText(b: ByteArray): Boolean {
        val window = minOf(b.size, TEXT_WINDOW)
        var i = if (startsWithBytes(b, 0xEF, 0xBB, 0xBF)) 3 else 0
        while (i < window) {
            val lead = b[i].toInt() and 0xFF
            if (lead == 0) return false
            if (lead < 0x80) {
                i++
                continue
            }
            // Continuation count, then the allowed range of the second byte (it rules out overlong forms and surrogates).
            val count =
                when (lead) {
                    in 0xC2..0xDF -> 1
                    in 0xE0..0xEF -> 2
                    in 0xF0..0xF4 -> 3
                    else -> return false
                }
            val low =
                when (lead) {
                    0xE0 -> 0xA0
                    0xF0 -> 0x90
                    else -> 0x80
                }
            val high =
                when (lead) {
                    0xED -> 0x9F
                    0xF4 -> 0x8F
                    else -> 0xBF
                }
            if (i + count >= b.size) return false
            val second = b[i + 1].toInt() and 0xFF
            if (second < low || second > high) return false
            for (k in 2..count) {
                if ((b[i + k].toInt() and 0xC0) != 0x80) return false
            }
            i += count + 1
        }
        return true
    }

    /** A picture (or picture container) whose metadata the strip cannot remove. */
    private fun isUnstrippablePicture(b: ByteArray): Boolean =
        when {
            ftypBounds(b)?.let { anyBrandIn(b, it, PICTURE_BRANDS) } == true -> true
            startsWithBytes(b, 0x49, 0x49, 0x2A, 0x00) -> true // TIFF little-endian (also DNG and most camera raws)
            startsWithBytes(b, 0x4D, 0x4D, 0x00, 0x2A) -> true // TIFF big-endian
            startsWithBytes(b, 0xFF, 0x0A) -> true // JPEG XL codestream
            startsWithBytes(b, 0x00, 0x00, 0x00, 0x0C) && ascii(b, 4, "JXL ") -> true // JPEG XL container
            else -> ascii(b, 0, "8BPS") // Photoshop
        }

    private fun startsWithBytes(
        b: ByteArray,
        vararg prefix: Int,
    ): Boolean = b.size >= prefix.size && prefix.indices.all { b[it] == prefix[it].toByte() }

    private fun be32(
        b: ByteArray,
        at: Int,
    ): Long = (0 until 4).fold(0L) { acc, k -> (acc shl 8) or (b[at + k].toLong() and 0xFF) }

    private fun ascii(
        b: ByteArray,
        at: Int,
        s: String,
    ): Boolean = at >= 0 && b.size - at >= s.length && s.indices.all { b[at + it] == s[it].code.toByte() }
}
