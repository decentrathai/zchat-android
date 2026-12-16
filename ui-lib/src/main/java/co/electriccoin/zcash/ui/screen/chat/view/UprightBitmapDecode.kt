package co.electriccoin.zcash.ui.screen.chat.view

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import co.electriccoin.zcash.ui.screen.chat.filesharing.BitmapOrientation
import java.io.FileInputStream

/**
 * ZC-2729: the chat bubble and full-screen viewer decode ([path] with [opts], sampled), turned upright by the file's
 * Exif Orientation (BitmapFactory ignores the tag); null when the file does not decode.
 */
internal fun decodeFileUpright(
    path: String,
    opts: BitmapFactory.Options,
): Bitmap? {
    val decoded = BitmapFactory.decodeFile(path, opts) ?: return null
    return BitmapOrientation.upright(decoded, BitmapOrientation.read { FileInputStream(path) })
}
