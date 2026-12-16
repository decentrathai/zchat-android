package co.electriccoin.zcash.ui.screen.chat.filesharing

import co.electriccoin.zcash.ui.screen.chat.model.ZFILEType
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * ZC-2602: removes metadata (Exif with GPS and device tags, XMP, IPTC, comments, maker data) from an image
 * without decoding it, so the pixels and their quality stay exactly as they were.
 *
 * Allowlists, so an unknown metadata block is dropped rather than kept:
 *  - JPEG: keeps only SOFn, DHT, DQT, DRI, DAC, DNL and SOS segments, APP0 "JFIF" (rewritten to its standard
 *    14-byte payload without a thumbnail), APP2 "ICC_PROFILE" (colour profile) and APP14 "Adobe" (trimmed to its
 *    standard 12-byte payload; colour transform flag needed to decode CMYK/YCCK). Drops every other segment:
 *    other APPn (Exif, XMP, extended XMP, MPF, IPTC/Photoshop, JFXX, maker segments), COM, reserved and JPGn
 *    markers. Anything after EOI (gain maps, maker trailers) is dropped. An Exif Orientation other than 1 is kept
 *    as a one-tag Exif, so the picture is not shown rotated.
 *  - PNG: keeps critical chunks and the rendering chunks listed in [PNG_KEPT_ANCILLARY]; drops eXIf, tEXt, iTXt,
 *    zTXt, tIME and any other ancillary chunk.
 *  - WebP: keeps only the chunks in [WEBP_KEPT_CHUNKS] (drops EXIF, XMP and any unknown chunk), clears the
 *    EXIF, XMP and reserved VP8X flag bits and rewrites the RIFF size.
 *
 * Returns null for any other format or any malformed structure; the caller must then re-encode, never send the
 * original bytes.
 */
internal object ImageMetadataStrip {
    fun strip(bytes: ByteArray): ByteArray? =
        runCatching {
            when (strippableTypeOf(bytes)) {
                ZFILEType.JPEG -> stripJpeg(bytes)
                ZFILEType.PNG -> stripPng(bytes)
                ZFILEType.WEBP -> stripWebp(bytes)
                else -> null
            }
        }.getOrNull()

    /** The picture format [strip] handles that [bytes] are by their magic (JPEG, PNG or WebP); null for any other. */
    fun strippableTypeOf(bytes: ByteArray): ZFILEType? =
        when {
            isJpeg(bytes) -> ZFILEType.JPEG
            isPng(bytes) -> ZFILEType.PNG
            isWebp(bytes) -> ZFILEType.WEBP
            else -> null
        }

    private fun u8(
        b: ByteArray,
        i: Int,
    ): Int = b[i].toInt() and 0xFF

    private fun be16(
        b: ByteArray,
        i: Int,
    ): Int = (u8(b, i) shl 8) or u8(b, i + 1)

    private fun be32(
        b: ByteArray,
        i: Int,
    ): Long = (be16(b, i).toLong() shl 16) or be16(b, i + 2).toLong()

    private fun le32(
        b: ByteArray,
        i: Int,
    ): Long =
        u8(b, i).toLong() or (u8(b, i + 1).toLong() shl 8) or (u8(b, i + 2).toLong() shl 16) or
            (u8(b, i + 3).toLong() shl 24)

    private fun startsWith(
        b: ByteArray,
        at: Int,
        end: Int,
        prefix: String,
    ): Boolean {
        if (end - at < prefix.length) return false
        for (k in prefix.indices) if (b[at + k] != prefix[k].code.toByte()) return false
        return true
    }

    // ---------------------------------------------------------------- JPEG

    private fun isJpeg(b: ByteArray) = b.size >= 4 && u8(b, 0) == 0xFF && u8(b, 1) == 0xD8

    private const val EOI = 0xD9
    private const val SOS = 0xDA

    private fun stripJpeg(b: ByteArray): ByteArray? {
        val out = ByteArrayOutputStream(b.size)
        out.write(0xFF)
        out.write(0xD8)
        var pos = 2
        var sawScan = false
        var orientationWritten = false
        while (true) {
            if (pos >= b.size || u8(b, pos) != 0xFF) return null
            while (pos < b.size && u8(b, pos) == 0xFF) pos++ // marker fill bytes
            if (pos >= b.size) return null
            val marker = u8(b, pos)
            pos++
            when {
                marker == EOI -> {
                    if (!sawScan) return null
                    out.write(0xFF)
                    out.write(EOI)
                    return out.toByteArray()
                }
                marker in 0xD0..0xD7 || marker == 0x01 -> {
                    out.write(0xFF)
                    out.write(marker)
                    continue
                }
                marker == 0x00 || marker == 0xD8 -> return null
            }
            if (pos + 2 > b.size) return null
            val len = be16(b, pos)
            if (len < 2 || pos + len > b.size) return null
            val segStart = pos - 2
            val payload = pos + 2
            val segEnd = pos + len
            if (marker == 0xE1 && !orientationWritten && startsWith(b, payload, segEnd, EXIF_ID)) {
                val orientation = exifOrientation(b, payload + EXIF_ID.length, segEnd)
                if (orientation != null && orientation in 2..8) {
                    out.write(minimalOrientationApp1(orientation))
                    orientationWritten = true
                }
            } else {
                keptJpegSegment(marker, b, segStart, payload, segEnd)?.let { out.write(it) }
            }
            pos = segEnd
            if (marker == SOS) {
                sawScan = true
                // Entropy-coded data: copy until a real marker (0xFF not followed by 0x00 stuffing or RSTn).
                val dataStart = pos
                while (true) {
                    if (pos + 1 >= b.size) return null // no EOI: truncated
                    if (u8(b, pos) == 0xFF) {
                        val next = u8(b, pos + 1)
                        if (next != 0x00 && next !in 0xD0..0xD7) break
                        pos += 2
                    } else {
                        pos++
                    }
                }
                out.write(b, dataStart, pos - dataStart)
            }
        }
    }

    private const val JFIF_FIXED_SIZE = 12 // "JFIF\0", version, units, Xdensity, Ydensity
    private const val ADOBE_PAYLOAD_SIZE = 12 // "Adobe", version, flags0, flags1, transform

    /** Image structure segments kept byte for byte: SOFn (not C4 DHT, C8 JPG, CC DAC), DHT, DAC, SOS, DNL, DQT, DRI. */
    private fun isJpegImageSegment(marker: Int): Boolean =
        (marker in 0xC0..0xCF && marker != 0xC8) || marker in 0xDA..0xDD

    /** The bytes to write for the segment b[segStart, end), or null to drop it. */
    private fun keptJpegSegment(
        marker: Int,
        b: ByteArray,
        segStart: Int,
        payload: Int,
        end: Int,
    ): ByteArray? =
        when {
            isJpegImageSegment(marker) -> b.copyOfRange(segStart, end)
            marker == 0xE0 && startsWith(b, payload, end, "JFIF\u0000") && end - payload >= JFIF_FIXED_SIZE + 2 ->
                // The standard payload with Xthumbnail = Ythumbnail = 0: the thumbnail bytes are dropped.
                jpegSegment(marker, b.copyOfRange(payload, payload + JFIF_FIXED_SIZE) + byteArrayOf(0, 0))
            marker == 0xE2 && startsWith(b, payload, end, "ICC_PROFILE\u0000") -> b.copyOfRange(segStart, end)
            marker == 0xEE && startsWith(b, payload, end, "Adobe") && end - payload >= ADOBE_PAYLOAD_SIZE ->
                jpegSegment(marker, b.copyOfRange(payload, payload + ADOBE_PAYLOAD_SIZE))
            else -> null // other APPn, COM, JFXX, reserved 0x02-0xBF, JPGn 0xF0-0xFD, DHP, EXP, ...
        }

    private fun jpegSegment(
        marker: Int,
        payload: ByteArray,
    ): ByteArray {
        val len = payload.size + 2
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + payload
    }

    private const val EXIF_ID = "Exif\u0000\u0000"
    private const val MINIMAL_TIFF_SIZE = 26

    /** The IFD0 Orientation (tag 0x0112, SHORT) of a TIFF block in b[start, end), or null. */
    private fun exifOrientation(
        b: ByteArray,
        start: Int,
        end: Int,
    ): Int? {
        if (end - start < 8) return null
        val little =
            when {
                startsWith(b, start, end, "II") -> true
                startsWith(b, start, end, "MM") -> false
                else -> return null
            }

        fun r16(o: Int): Int? {
            val i = start + o
            if (o < 0 || i + 2 > end) return null
            return if (little) u8(b, i) or (u8(b, i + 1) shl 8) else be16(b, i)
        }

        fun r32(o: Int): Long? {
            val i = start + o
            if (o < 0 || i + 4 > end) return null
            return if (little) le32(b, i) else be32(b, i)
        }
        if (r16(2) != 42) return null
        val ifd = r32(4)?.takeIf { it in 8..Int.MAX_VALUE.toLong() }?.toInt() ?: return null
        val count = r16(ifd) ?: return null
        for (n in 0 until count) {
            val e = ifd + 2 + 12 * n
            val tag = r16(e) ?: return null
            if (tag != 0x0112) continue
            if (r16(e + 2) != 3) return null
            return r16(e + 8)
        }
        return null
    }

    /** An APP1 holding only "Exif\0\0" + a big-endian TIFF with one IFD0 entry: Orientation. */
    private fun minimalOrientationApp1(orientation: Int): ByteArray {
        val tiff =
            ByteBuffer
                .allocate(MINIMAL_TIFF_SIZE)
                .put('M'.code.toByte())
                .put('M'.code.toByte())
                .putShort(42)
                .putInt(8) // IFD0 offset
                .putShort(1) // one entry
                .putShort(0x0112) // Orientation
                .putShort(3) // SHORT
                .putInt(1) // count
                .putShort(orientation.toShort())
                .putShort(0) // value field padding
                .putInt(0) // no next IFD
                .array()
        val payload = EXIF_ID.toByteArray(Charsets.ISO_8859_1) + tiff
        val len = payload.size + 2
        return byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), len.toByte()) + payload
    }

    // ---------------------------------------------------------------- PNG

    private val PNG_SIGNATURE = "\u0089PNG\r\n\u001a\n".toByteArray(Charsets.ISO_8859_1)

    private fun isPng(b: ByteArray) = b.size >= 8 && (0 until 8).all { b[it] == PNG_SIGNATURE[it] }

    /** Rendering and animation chunks; everything else ancillary (eXIf, tEXt, iTXt, zTXt, tIME, private) is dropped. */
    private val PNG_KEPT_ANCILLARY =
        "tRNS gAMA cHRM sRGB iCCP sBIT bKGD pHYs sPLT hIST cICP mDCV cLLI acTL fcTL fdAT".split(' ').toSet()

    private fun stripPng(b: ByteArray): ByteArray? {
        val out = ByteArrayOutputStream(b.size)
        out.write(b, 0, 8)
        var pos = 8
        while (pos + 12 <= b.size) {
            val len = be32(b, pos)
            if (len > b.size.toLong()) return null
            val end = pos + 12 + len.toInt()
            if (end > b.size) return null
            val type = String(b, pos + 4, 4, Charsets.ISO_8859_1)
            if (!type.all { it in 'A'..'Z' || it in 'a'..'z' }) return null
            val critical = type[0] in 'A'..'Z'
            if (critical || type in PNG_KEPT_ANCILLARY) out.write(b, pos, end - pos)
            pos = end
            if (type == "IEND") return out.toByteArray() // trailing bytes after IEND are dropped
        }
        return null
    }

    // ---------------------------------------------------------------- WebP

    private fun isWebp(b: ByteArray) =
        b.size >= 12 && startsWith(b, 0, b.size, "RIFF") && startsWith(b, 8, b.size, "WEBP")

    /** Image, alpha, animation and colour profile chunks; EXIF, XMP and any other chunk are dropped. */
    private val WEBP_KEPT_CHUNKS = setOf("VP8 ", "VP8L", "VP8X", "ALPH", "ANIM", "ANMF", "ICCP")

    private const val VP8X_FLAG_ICC = 0x20
    private const val VP8X_FLAG_ALPHA = 0x10
    private const val VP8X_FLAG_ANIMATION = 0x02

    private fun stripWebp(b: ByteArray): ByteArray? {
        val riffEnd = 8L + le32(b, 4)
        if (riffEnd > b.size || riffEnd < 12) return null
        val body = ByteArrayOutputStream(b.size)
        var pos = 12
        while (pos + 8 <= riffEnd) {
            val fourcc = String(b, pos, 4, Charsets.ISO_8859_1)
            val size = le32(b, pos + 4)
            val padded = size + (size and 1L)
            val end = pos + 8 + padded
            if (end > riffEnd) return null
            val endInt = end.toInt()
            when {
                fourcc == "VP8X" -> {
                    if (size < 10) return null
                    val chunk = b.copyOfRange(pos, endInt)
                    // Keep only ICC, alpha and animation; EXIF, XMP and reserved bits are cleared.
                    chunk[8] =
                        (chunk[8].toInt() and (VP8X_FLAG_ICC or VP8X_FLAG_ALPHA or VP8X_FLAG_ANIMATION)).toByte()
                    for (k in 9..11) chunk[k] = 0 // reserved
                    body.write(chunk)
                }
                fourcc in WEBP_KEPT_CHUNKS -> body.write(b, pos, endInt - pos)
                else -> Unit // EXIF, XMP and unknown chunks
            }
            pos = endInt
        }
        if (pos.toLong() != riffEnd) return null
        val bodyBytes = body.toByteArray()
        val riffSize = 4 + bodyBytes.size
        val out = ByteArrayOutputStream(8 + riffSize)
        out.write("RIFF".toByteArray(Charsets.ISO_8859_1))
        out.write(
            byteArrayOf(
                riffSize.toByte(),
                (riffSize shr 8).toByte(),
                (riffSize shr 16).toByte(),
                (riffSize shr 24).toByte(),
            ),
        )
        out.write("WEBP".toByteArray(Charsets.ISO_8859_1))
        out.write(bodyBytes)
        return out.toByteArray()
    }
}
