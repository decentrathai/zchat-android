package co.electriccoin.zcash.ui.screen.chat.view

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2724 (ZC-2658 text; skill app-texts): a file picked with File that is refused is told in a Toast
 * (AndroidChat.kt). On the Seeker a Toast shows about 70 characters, so the old picture text (115 EN, 131 ES) lost
 * its end and the user never read that the file was not sent.
 *
 * Wanted for `chat_file_picture_not_cleaned` and `chat_file_not_its_type`, English and Spanish: at most 80
 * characters, the outcome first ("Not sent" / «No se envió»), the picture text still names the Send Image action,
 * and the Spanish is neutral (no «Prueba a», «fichero», «vosotros»).
 */
class PickedFileRefusalToastFitsTest {
    private val keys = listOf("chat_file_picture_not_cleaned", "chat_file_not_its_type")
    private val maxLength = 80

    private fun text(
        dir: String,
        key: String,
    ): String = assertNotNull(ChatResourceText.strings(dir)[key], "no $dir $key")

    @Test
    fun `each refusal fits a toast and starts with the outcome in English`() {
        keys.forEach { key ->
            val en = text("values", key)
            assertTrue(en.length <= maxLength, "$key EN is ${en.length} chars (max $maxLength): $en")
            assertTrue(en.startsWith("Not sent"), "$key EN must start with Not sent: $en")
        }
    }

    @Test
    fun `each refusal fits a toast and starts with the outcome in Spanish`() {
        keys.forEach { key ->
            val es = text("values-es", key)
            assertTrue(es.length <= maxLength, "$key ES is ${es.length} chars (max $maxLength): $es")
            assertTrue(es.startsWith("No se envió"), "$key ES must start with No se envió: $es")
            listOf("Prueba a", "fichero", "vosotros").forEach { word ->
                assertFalse(word in es, "$key ES uses «$word»: $es")
            }
        }
    }

    @Test
    fun `the picture refusal still names Send Image in both languages`() {
        val en = text("values", "chat_file_picture_not_cleaned")
        val es = text("values-es", "chat_file_picture_not_cleaned")
        assertTrue("Send Image" in en, en)
        assertTrue("Enviar imagen" in es, es)
    }
}
