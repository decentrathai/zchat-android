package co.electriccoin.zcash.ui.screen.chat.view

import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.zecDisplay
import org.junit.Test
import java.lang.reflect.Modifier
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2823 (Fable review of 98dc1bc25, finding 6) — the Accept notices, English and Spanish in step (Qa2K1CopyTest pattern).
 * A reworded English constant would otherwise fall back to English on a Spanish phone without any test noticing
 * (AndroidChat localizedSendNotice: `?: text`).
 *
 * Every public `ACCEPT_*` String constant of [ChatSendCopy], also one a fix adds, maps through
 * [ChatSendCopy.localizedResource] to a resource whose English value is the constant, and that resource has a Spanish
 * value that differs. The funds-gate texts ([ChatSendCopy.acceptFundsGate]) equal chat_send_accept_funds_add /
 * chat_send_accept_funds_confirming filled with the same Locale.ROOT figures, and both have Spanish.
 */
class AcceptNoticeCopyTest {
    private val en by lazy { ChatResourceText.strings("values") }
    private val es by lazy { ChatResourceText.strings("values-es") }

    private fun acceptConstants(): Map<String, String> =
        ChatSendCopy::class.java.declaredFields
            .filter { it.name.startsWith("ACCEPT_") && it.type == String::class.java && Modifier.isStatic(it.modifiers) }
            .filter { Modifier.isPublic(it.modifiers) }
            .associate {
                it.isAccessible = true
                it.name to it.get(null) as String
            }

    @Test
    fun every_accept_constant_is_its_english_resource_and_has_spanish() {
        val constants = acceptConstants()
        assertTrue(constants.size >= MIN_CONSTANTS, "fixture: ChatSendCopy has only ${constants.keys} ACCEPT_ constants")
        val problems = mutableListOf<String>()
        for ((name, text) in constants) {
            val id = ChatSendCopy.localizedResource(text)
            val key = id?.let { ChatResourceText.stringName(it) }
            if (key == null) {
                problems += "$name: no resource (English on a Spanish phone)"
                continue
            }
            if (en[key] != text) problems += "$name: the Kotlin text and $key (English) differ"
            val spanish = es[key]
            when {
                spanish == null -> problems += "$name: values-es has no $key"
                spanish == text -> problems += "$name: $key (Spanish) is the English text"
            }
        }
        assertTrue(problems.isEmpty(), "Accept notices out of step:\n" + problems.joinToString("\n"))
    }

    @Test
    fun the_funds_gate_texts_are_their_english_resources_and_have_spanish() {
        val price = Zatoshi(PRICE)
        val spendable = Zatoshi(SPENDABLE)
        val figures = arrayOf(zecDisplay(price, Locale.ROOT), zecDisplay(spendable, Locale.ROOT))
        for ((confirming, key) in listOf(false to "chat_send_accept_funds_add", true to "chat_send_accept_funds_confirming")) {
            val english = assertNotNull(en[key], "values has no $key")
            val spanish = assertNotNull(es[key], "values-es has no $key")
            assertEquals(
                String.format(Locale.ROOT, english, *figures),
                ChatSendCopy.acceptFundsGate(price, spendable, confirming),
                "$key: the Kotlin text and the English resource differ",
            )
            assertNotEquals(english, spanish, "$key (Spanish) is the English text")
            for (placeholder in listOf("%1\$s", "%2\$s")) {
                assertTrue(placeholder in spanish, "$key (Spanish) lost $placeholder")
            }
        }
    }

    private companion object {
        const val MIN_CONSTANTS = 5
        const val PRICE = 17_000L
        const val SPENDABLE = 3_000L
    }
}
