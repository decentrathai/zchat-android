package co.electriccoin.zcash.ui.screen.chat.view

import co.electriccoin.zcash.ui.R
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/**
 * ZC-2820: the two refusals of an action on a row whose id a different message also holds (Pay on a request, Retry)
 * exist in English and Spanish, and the English is the exact text the view model records, so the notice shows in the
 * phone's language.
 */
class AmbiguousIdStringsHaveSpanishTest {
    private val repoRoot: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !(File(dir, "gradle.properties").isFile && File(dir, "README.md").isFile)) dir = dir.parentFile
        assertNotNull(dir, "repo root not found above the test working dir")
    }

    private val texts =
        listOf(
            ChatSendCopy.PAYMENT_REQUEST_AMBIGUOUS to "chat_request_ambiguous_id",
            ChatSendCopy.RETRY_AMBIGUOUS_ID to "chat_send_retry_ambiguous_id",
        )

    @Test
    fun `every ZC-2820 refusal has English and Spanish and is the exact English the app records`() {
        val english = strings("values")
        val spanish = strings("values-es")
        for ((text, key) in texts) {
            val en = assertNotNull(english[key], "no English $key")
            val es = assertNotNull(spanish[key], "no Spanish $key")
            assertNotEquals(en, es, "$key: the Spanish text is still English")
            assertEquals(text, en, "$key must be the exact text the view model records")
            val id = assertNotNull(ChatSendCopy.localizedResource(text), "no translation for: $text")
            assertEquals(R.string::class.java.getField(key).getInt(null), id)
        }
    }

    private fun strings(dir: String): Map<String, String> {
        val xml = File(repoRoot, "ui-lib/src/main/res/ui/common/$dir/chat_send_strings.xml").readText()
        return Regex("""<string name="([^"]+)">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml)
            .associate { it.groupValues[1] to it.groupValues[2].replace("\\'", "'") }
    }
}
