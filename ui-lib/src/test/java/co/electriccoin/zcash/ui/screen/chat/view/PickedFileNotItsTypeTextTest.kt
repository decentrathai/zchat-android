package co.electriccoin.zcash.ui.screen.chat.view

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2658 round 3 (GPT review fs2 of 39b9354aa, decision 4): a file picked with File that is refused because its bytes
 * are not the type it says it is (a ZIP, PDF, GIF or M4A that is not one, binary labelled text) has its own text, not the
 * picture text that tells the user to try Send Image. At 39b9354aa there is no such string.
 *
 * Wanted: chat_file_not_its_type, English "Not sent: this file isn't the type it says it is." (ZC-2724: fits a toast), and a neutral
 * Latin-American Spanish text. Neither names Send Image / «Enviar imagen» or speaks of a picture.
 */
class PickedFileNotItsTypeTextTest {
    private val key = "chat_file_not_its_type"
    private val english = "Not sent: this file isn't the type it says it is."

    @Test
    fun `the English text of chat_file_not_its_type says the file is not its type and was not sent`() {
        val en = assertNotNull(ChatResourceText.strings("values")[key], "no English $key")
        assertEquals(english, en, "$key (EN)")
    }

    @Test
    fun `the Spanish text of chat_file_not_its_type exists, is translated and neutral Latin-American`() {
        val es = assertNotNull(ChatResourceText.strings("values-es")[key], "no Spanish $key")
        assertNotEquals(english, es, "$key (ES) is the English text")
        assertTrue("archivo" in es.lowercase(), "$key (ES) does not say «archivo»: $es")
        assertFalse("fichero" in es.lowercase(), "$key (ES) uses Spain-only «fichero»: $es")
        assertFalse(
            Regex("""\b(prueba a|vosotros|habéis|podéis|tenéis|vale)\b""", RegexOption.IGNORE_CASE).containsMatchIn(es),
            "$key (ES) uses a Spain-only form: $es",
        )
    }

    @Test
    fun `neither text names Send Image or speaks of a picture`() {
        val en = assertNotNull(ChatResourceText.strings("values")[key], "no English $key")
        val es = assertNotNull(ChatResourceText.strings("values-es")[key], "no Spanish $key")
        assertFalse("send image" in en.lowercase() || "picture" in en.lowercase(), "$key (EN) speaks of a picture: $en")
        assertFalse("enviar imagen" in es.lowercase() || "imagen" in es.lowercase(), "$key (ES) speaks of a picture: $es")
    }
}
