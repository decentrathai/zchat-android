package co.electriccoin.zcash.ui.screen.chat

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2801 (owner test 24 Nov, O10): Take Photo writes cacheDir/camera_<ms>.jpg, the camera's raw file with its full
 * EXIF (GPS included), and nothing ever deletes it. After the photo is sent or the capture is cancelled no camera_*
 * file may remain, and camera_* files left by an earlier run are removed at start.
 *
 * The capture file's life is a small helper, `CameraCaptureFiles` in this package, reached BY NAME so this test compiles
 * at the RED commit:
 *  - `newCaptureFile(cacheDir: File, nowMillis: Long): File`: cacheDir/camera_<nowMillis>.jpg;
 *  - `afterCapture(success: Boolean, file: File): File?`: the file to queue for the preview on success; on a cancelled
 *    or failed capture the file is deleted and null comes back;
 *  - `deleteStale(cacheDir: File): Int`: deletes every camera_* file in cacheDir (start-up), nothing else; the count.
 * A photo that reaches the preview carries its file in its PendingImageSend, so the preview's Send, its Cancel and
 * leaving the chat delete it the way they delete a share-inbox copy (AndroidChat.kt, `pending.shareInboxFile`).
 * Compose and the camera cannot run on the JVM, so the wiring in AndroidChat.kt is checked in its source.
 * The MP4 voice-note creation time is out of scope (2.13.2).
 */
class CameraCaptureFilesAreDeletedTest {
    private lateinit var cacheDir: File

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("zc2801-cache").toFile()
    }

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    @Test
    fun a_capture_file_is_camera_ms_jpg_in_the_cache() {
        val file = newCaptureFile(cacheDir, NOW)
        assertEquals(File(cacheDir, "camera_$NOW.jpg").absolutePath, file.absolutePath)
    }

    @Test
    fun a_cancelled_capture_leaves_no_camera_file() {
        val file = newCaptureFile(cacheDir, NOW)
        // The camera app may have written a partial picture before the user backed out.
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertNull(afterCapture(false, file), "a cancelled capture must not reach the preview")
        assertFalse(file.exists(), "the cancelled capture's camera file is still in the cache")
        assertEquals(emptyList(), cameraFiles(), "a camera_* file remains after a cancelled capture")
    }

    @Test
    fun a_taken_photo_is_kept_for_the_preview() {
        val file = newCaptureFile(cacheDir, NOW)
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(file.absolutePath, afterCapture(true, file)?.absolutePath)
        assertTrue(file.exists(), "the photo was deleted before the preview could show it")
    }

    @Test
    fun stale_camera_files_are_removed_at_start_and_nothing_else() {
        File(cacheDir, "camera_1.jpg").writeBytes(byteArrayOf(1))
        File(cacheDir, "camera_2.jpg").writeBytes(byteArrayOf(2))
        val other = File(cacheDir, "voice_3.m4a").apply { writeBytes(byteArrayOf(3)) }
        val inbox = File(cacheDir, "share-inbox").apply { mkdirs() }
        val shared = File(inbox, "share_4_1").apply { writeBytes(byteArrayOf(4)) }

        assertEquals(2, deleteStale(cacheDir))
        assertEquals(emptyList(), cameraFiles(), "stale camera_* files remain after start")
        assertTrue(other.exists() && shared.exists(), "deleteStale removed a file that is not a camera capture")
    }

    @Test
    fun the_chat_screen_uses_the_helper_and_hands_the_photo_file_to_the_preview() {
        val chat = ChatResourceText.source(ANDROID_CHAT)

        val takePhoto = region(chat, "onTakePhoto = {", "onSendFile = {")
        assertTrue("CameraCaptureFiles.newCaptureFile(" in takePhoto, "Take Photo still names its camera file by hand")
        assertTrue(
            "CameraCaptureFiles.afterCapture(" in takePhoto,
            "a camera that fails to launch leaves its camera file (the catch branch must hand it to afterCapture(false, …))",
        )

        val launcher = region(chat, "val cameraLauncher =", "// Audio recording state")
        assertTrue("CameraCaptureFiles.afterCapture(" in launcher, "the camera result never deletes a cancelled capture")
        val pending = arguments(launcher, "PendingImageSend(")
        assertEquals(
            3,
            pending.size,
            "the photo's PendingImageSend carries no file, so the preview's Send/Cancel never delete it: $pending",
        )

        val startsClean =
            listOf(File(ChatResourceText.repoRoot, "ui-lib/src/main"), File(ChatResourceText.repoRoot, "app/src/main"))
                .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
                .any { "CameraCaptureFiles.deleteStale(" in it.readText() }
        assertTrue(startsClean, "nothing removes camera_* files left by an earlier run")
    }

    private fun cameraFiles(): List<String> =
        cacheDir
            .listFiles()
            .orEmpty()
            .map { it.name }
            .filter { it.startsWith("camera_") }
            .sorted()

    private fun region(
        src: String,
        from: String,
        to: String,
    ): String {
        val start = src.indexOf(from).takeIf { it >= 0 } ?: fail("no '$from' in $ANDROID_CHAT")
        val end = src.indexOf(to, start).takeIf { it > start } ?: fail("no '$to' after '$from' in $ANDROID_CHAT")
        return src.substring(start, end)
    }

    /** The top-level arguments of the first call [call] in [src]. */
    private fun arguments(
        src: String,
        call: String,
    ): List<String> {
        val at = src.indexOf(call).takeIf { it >= 0 } ?: fail("no $call in the camera result")
        var depth = 0
        val args = ArrayList<String>()
        val current = StringBuilder()
        for (i in at + call.length - 1 until src.length) {
            val c = src[i]
            when (c) {
                '(', '{', '[' -> {
                    depth++
                    if (depth > 1) current.append(c)
                }
                ')', '}', ']' -> {
                    depth--
                    if (depth == 0) {
                        if (current.isNotBlank()) args.add(current.toString().trim())
                        return args
                    }
                    current.append(c)
                }
                ',' ->
                    if (depth == 1) {
                        if (current.isNotBlank()) args.add(current.toString().trim())
                        current.clear()
                    } else {
                        current.append(c)
                    }
                else -> current.append(c)
            }
        }
        fail("unbalanced $call")
    }

    private fun helper(): Class<*> =
        try {
            Class.forName("co.electriccoin.zcash.ui.screen.chat.CameraCaptureFiles")
        } catch (e: ClassNotFoundException) {
            fail("ZC-2801: no CameraCaptureFiles helper, so nothing deletes the camera_* file ($e)")
        }

    private fun call(
        name: String,
        vararg args: Any?,
    ): Any? {
        val owner = helper()
        val method =
            owner.methods.firstOrNull { it.name == name && it.parameterCount == args.size }
                ?: fail("ZC-2801: CameraCaptureFiles has no $name with ${args.size} parameters")
        val instance = runCatching { owner.getField("INSTANCE").get(null) }.getOrNull()
        return try {
            method.invoke(instance, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun newCaptureFile(
        dir: File,
        now: Long,
    ): File = call("newCaptureFile", dir, now) as File

    private fun afterCapture(
        success: Boolean,
        file: File,
    ): File? = call("afterCapture", success, file) as File?

    private fun deleteStale(dir: File): Int = (call("deleteStale", dir) as Number).toInt()

    private companion object {
        const val ANDROID_CHAT = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/AndroidChat.kt"
        const val NOW = 1_764_000_000_000L
    }
}
