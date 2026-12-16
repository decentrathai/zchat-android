package co.electriccoin.zcash.ui.screen.chat.filesharing

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.InputStream

/**
 * ZC-2660 / ZC-2729: BitmapFactory does not apply a picture's Exif Orientation tag (a phone camera stores a portrait
 * photo as landscape pixels plus Orientation 6 or 8), so a decoded bitmap must be turned before it is drawn or
 * re-encoded. Bitmap.compress writes no Exif, so a bitmap turned here and re-encoded is upright with no tag.
 */
internal object BitmapOrientation {
    /** The Exif Orientation of the picture [open] reads; [ExifInterface.ORIENTATION_NORMAL] if none or unreadable. */
    fun read(open: () -> InputStream?): Int =
        runCatching {
            open()?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

    /**
     * [bitmap] turned as [orientation] says. A new bitmap replaces [bitmap], which is then recycled; [bitmap] itself
     * is returned for a normal or unknown orientation, or when the turned copy cannot be made (out of memory).
     */
    fun upright(
        bitmap: Bitmap,
        orientation: Int,
    ): Bitmap {
        val m = matrixFor(orientation) ?: return bitmap
        val turned =
            runCatching { Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true) }.getOrNull()
                ?: return bitmap
        if (turned !== bitmap) bitmap.recycle()
        return turned
    }

    private fun matrixFor(orientation: Int): Matrix? =
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Matrix().apply { setScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_180 -> Matrix().apply { setRotate(180f) }
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> Matrix().apply { setScale(1f, -1f) }
            ExifInterface.ORIENTATION_TRANSPOSE ->
                Matrix().apply {
                    setRotate(90f)
                    postScale(-1f, 1f)
                }
            ExifInterface.ORIENTATION_ROTATE_90 -> Matrix().apply { setRotate(90f) }
            ExifInterface.ORIENTATION_TRANSVERSE ->
                Matrix().apply {
                    setRotate(-90f)
                    postScale(-1f, 1f)
                }
            ExifInterface.ORIENTATION_ROTATE_270 -> Matrix().apply { setRotate(-90f) }
            else -> null
        }
}
