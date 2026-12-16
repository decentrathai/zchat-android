package co.electriccoin.zcash.ui.screen.chat.view

import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2674 (ZC-2658 round 2, text finding): at 902f5805e the refusal for a picture picked with File that could not be
 * cleaned sends the user to "the photo button" / «el botón de foto», a control the chat menu does not have, and the
 * Spanish uses the Spain-only «Prueba a». Wanted: both texts name the real menu entry (chat_feature_send_image, "Send
 * Image" / «Enviar imagen») and the Spanish is neutral Latin-American.
 */
class PickedPictureNotCleanedNamesSendImageTest {
    private val repoRoot: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !(File(dir, "gradle.properties").isFile && File(dir, "README.md").isFile)) dir = dir.parentFile
        assertNotNull(dir, "repo root not found above the test working dir")
    }

    private val key = "chat_file_picture_not_cleaned"

    @Test
    fun `the menu entry the refusal must name is Send Image and Enviar imagen`() {
        assertEquals("Send Image", strings("values", "chat_menu_composer_strings.xml")["chat_feature_send_image"])
        assertEquals("Enviar imagen", strings("values-es", "chat_menu_composer_strings.xml")["chat_feature_send_image"])
    }

    @Test
    fun `the English refusal names the Send Image menu entry, not a photo button`() {
        val en = assertNotNull(strings("values", "chat_media_strings.xml")[key], "no English $key")
        val menu = assertNotNull(strings("values", "chat_menu_composer_strings.xml")["chat_feature_send_image"])
        assertTrue(menu in en, "$key (EN) does not name the menu entry \"$menu\": $en")
        assertFalse("photo button" in en.lowercase(), "$key (EN) names a photo button the chat does not have: $en")
    }

    @Test
    fun `the Spanish refusal names Enviar imagen in neutral Latin-American Spanish`() {
        val es = assertNotNull(strings("values-es", "chat_media_strings.xml")[key], "no Spanish $key")
        val menu = assertNotNull(strings("values-es", "chat_menu_composer_strings.xml")["chat_feature_send_image"])
        assertTrue(menu in es, "$key (ES) does not name the menu entry «$menu»: $es")
        assertFalse("botón de foto" in es.lowercase(), "$key (ES) names a photo button the chat does not have: $es")
        assertFalse(Regex("""\bprueba a\b""", RegexOption.IGNORE_CASE).containsMatchIn(es), "$key (ES) uses Spain-only «Prueba a»: $es")
    }

    private fun strings(
        dir: String,
        file: String,
    ): Map<String, String> {
        val xml = File(repoRoot, "ui-lib/src/main/res/ui/common/$dir/$file").readText()
        return Regex("""<string name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml)
            .associate { it.groupValues[1] to it.groupValues[2].replace("\\'", "'") }
    }
}
