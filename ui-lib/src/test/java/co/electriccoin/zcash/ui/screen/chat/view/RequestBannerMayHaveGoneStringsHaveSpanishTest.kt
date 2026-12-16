package co.electriccoin.zcash.ui.screen.chat.view

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ZC-2836 — the request banner's full text while an Accept's answer may have been sent or could not be finished exists in
 * English and Spanish, has no placeholder, never says nothing was paid, and says the answer may have been sent.
 */
class RequestBannerMayHaveGoneStringsHaveSpanishTest {
    private val keys = listOf("chat_request_banner_answer_may_have_gone", "chat_request_banner_answer_may_have_gone_known")

    @Test
    fun `the may-have-gone banner texts exist in English and Spanish and never say nothing was paid`() {
        val english = ChatResourceText.strings("values")
        val spanish = ChatResourceText.strings("values-es")
        for (key in keys) {
            val en = assertNotNullValue(english[key], "no English $key")
            val es = assertNotNullValue(spanish[key], "no Spanish $key")
            assertNotEquals("$key: the Spanish text is still English", en, es)
            assertFalse("$key has a placeholder", PLACEHOLDER.containsMatchIn(en) || PLACEHOLDER.containsMatchIn(es))
            assertFalse("$key says nothing was paid: $en", NOTHING_PAID_EN.containsMatchIn(en))
            assertFalse("$key says nothing was paid: $es", NOTHING_PAID_ES.containsMatchIn(es))
            assertTrue("$key does not say the answer may have been sent: $en", "may already have been sent" in en)
            assertTrue("$key does not say the answer may have been sent: $es", "ya se haya enviado" in es)
        }
    }

    private fun assertNotNullValue(
        value: String?,
        message: String,
    ): String {
        assertNotNull(message, value)
        return value!!
    }

    private companion object {
        val PLACEHOLDER = Regex("""%\d*\$?[sd]""")
        val NOTHING_PAID_EN = Regex("""nothing (has been |was )?(sent or )?paid""", RegexOption.IGNORE_CASE)
        val NOTHING_PAID_ES = Regex("""no se ha pagado nada|no se pagó nada""", RegexOption.IGNORE_CASE)
    }
}
