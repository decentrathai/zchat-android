package co.electriccoin.zcash.ui.screen.chat.view

import org.junit.Test
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2658: the refusal shown for a picture picked with File whose metadata could not be stripped exists in English and
 * Spanish, has no placeholders, and says plainly that nothing was sent.
 */
class PickedPictureNotCleanedStringHasSpanishTest {
    private val repoRoot: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !(File(dir, "gradle.properties").isFile && File(dir, "README.md").isFile)) dir = dir.parentFile
        assertNotNull(dir, "repo root not found above the test working dir")
    }

    @Test
    fun `the picture-not-cleaned refusal has English and Spanish and says it was not sent`() {
        val key = "chat_file_picture_not_cleaned"
        val en = assertNotNull(strings("values")[key], "no English $key")
        val es = assertNotNull(strings("values-es")[key], "no Spanish $key")
        assertNotEquals(en, es, "$key: the Spanish text is still English")
        assertTrue(en.lowercase().contains("not sent"), "$key: English must say it was not sent")
        assertTrue(es.lowercase().contains("no se envió"), "$key: Spanish must say it was not sent")
        for (text in listOf(en, es)) assertFalse(Regex("""%\d?\$?[sd]""").containsMatchIn(text), "$key has a placeholder")
    }

    private fun strings(dir: String): Map<String, String> {
        val xml = File(repoRoot, "ui-lib/src/main/res/ui/common/$dir/chat_media_strings.xml").readText()
        return Regex("""<string name="([^"]+)">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml)
            .associate { it.groupValues[1] to it.groupValues[2].replace("\\'", "'") }
    }
}
