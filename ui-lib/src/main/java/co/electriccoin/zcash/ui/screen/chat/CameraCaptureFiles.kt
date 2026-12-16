package co.electriccoin.zcash.ui.screen.chat

import java.io.File

/**
 * ZC-2801: the life of a Take Photo capture file. The camera app writes its raw picture (full EXIF, GPS included) to
 * cacheDir/camera_<ms>.jpg; a cancelled or failed capture deletes it at once, a taken photo is carried by its
 * PendingImageSend so the preview's Send, its Cancel and leaving the chat delete it, and [deleteStale] removes any
 * camera_* file an earlier run left behind.
 */
object CameraCaptureFiles {
    private const val PREFIX = "camera_"

    fun newCaptureFile(
        cacheDir: File,
        nowMillis: Long,
    ): File = File(cacheDir, "$PREFIX$nowMillis.jpg")

    /** The file to queue for the preview on success; a cancelled or failed capture is deleted and null comes back. */
    fun afterCapture(
        success: Boolean,
        file: File,
    ): File? {
        if (success) return file
        runCatching { file.delete() }
        return null
    }

    /** Deletes every camera_* file directly in [cacheDir] and nothing else; returns how many were deleted. */
    fun deleteStale(cacheDir: File): Int =
        cacheDir
            .listFiles()
            .orEmpty()
            .filter { it.isFile && it.name.startsWith(PREFIX) }
            .count { runCatching { it.delete() }.getOrDefault(false) }
}
