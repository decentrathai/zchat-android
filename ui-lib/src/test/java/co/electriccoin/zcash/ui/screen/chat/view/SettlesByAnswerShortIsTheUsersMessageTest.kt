package co.electriccoin.zcash.ui.screen.chat.view

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2298 (ZC-691 review finding 4; skill app-texts) — "short" in `group_admin_settles_by_answer` belongs to the user's
 * own Shielded message, not to the admin's answer.
 *
 * - The code limits only the user's message: it becomes the probe only when its INIT form needs no more memos than the
 *   plain form (`legacyOnChainRoute`, ChatViewModel.kt:15203-15211). The admin's answer under the armed reply id may be
 *   of any length (ChatViewModel.kt:15202; a chunked answer keeps its conversation id and reads as REGULAR,
 *   `ZMSGProtocol.reassembleChunks`), and the receiver's gate checks no length (ChatViewModel.kt:11351-11357, 15120-15143).
 * - A quoted reply goes under the chat's own id (`sendReply`, ChatViewModel.kt:25486-25489), never the probe id, so it
 *   does not count.
 *
 * At c5b9868a7 the English says "answers a Shielded message from you with a short Shielded message" and the Spanish
 * "responde a un mensaje Shielded tuyo con un mensaje Shielded corto": "short" is on the answer.
 */
class SettlesByAnswerShortIsTheUsersMessageTest {
    private val en by lazy { ChatResourceText.strings("values") }
    private val es by lazy { ChatResourceText.strings("values-es") }

    private val english =
        "It also settles when %1\$s, on ZChat 2.13 or newer, answers a short Shielded message from you with a Shielded " +
            "message. A reply over the relays does not count. A quoted reply does not count either. Each of you pays what " +
            "a Shielded message costs; ZChat shows your price first."

    private val spanish =
        "También se resuelve cuando %1\$s, con ZChat 2.13 o posterior, responde a un mensaje Shielded corto tuyo con un " +
            "mensaje Shielded. Una respuesta citada o por los relays no cuenta. Cada uno paga lo que cuesta un mensaje " +
            "Shielded; ZChat te muestra tu precio antes."

    @Test
    fun the_english_puts_short_on_the_users_own_message() {
        val text = assertNotNull(en["group_admin_settles_by_answer"], "no group_admin_settles_by_answer")
        assertTrue("answers a short Shielded message from you" in text, "the English does not say the user's message is short: $text")
        assertFalse("with a short Shielded message" in text, "the English still puts \"short\" on the admin's answer: $text")
        assertEquals(english, text, "English group_admin_settles_by_answer")
    }

    @Test
    fun the_spanish_puts_short_on_the_users_own_message() {
        val text = assertNotNull(es["group_admin_settles_by_answer"], "no Spanish group_admin_settles_by_answer")
        assertTrue("mensaje Shielded corto tuyo" in text, "the Spanish does not say the user's message is short: $text")
        assertFalse("con un mensaje Shielded corto" in text, "the Spanish still puts \"corto\" on the admin's answer: $text")
        assertEquals(spanish, text, "Spanish group_admin_settles_by_answer")
    }
}
