package co.electriccoin.zcash.ui.screen.chat.view

import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupKind
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.FirstContactBundle
import co.electriccoin.zcash.ui.screen.chat.model.QueuedAutomaticSetup
import co.electriccoin.zcash.ui.screen.chat.model.automaticSetupTransactions
import co.electriccoin.zcash.ui.screen.chat.model.onChainSendMinimumCost
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ChatViewModel
import org.junit.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2730 (2.13.1, release-blocking) — since ZC-1274 / ZC-2284 New Chat sends a Tunnel first contact as ONE transaction
 * (the message, our key exchange and, when it must go on-chain, our relay identity: ChatViewModel.bundleConfirmation asks
 * onChainMessages = 1). Only when no bundle may be planned or priced (a custom amount, a file, an address that is not a
 * mainnet unified one, Keystone, funds still confirming, a memo set that does not fit, a proposal outside Ironwood) does
 * New Chat take the classic question: the message, then our key exchange, then our relay identity, two or three. Paid
 * phone evidence (release-2131 LEDGER rows P2#1-a/b): one transaction quoted "Pay 0.00029 ZEC". The texts still say
 * "2–3 on-chain payments (first message, then handshake)".
 *
 * A switch to Tunnel in an existing chat makes no bundle and pays at most two transactions (ChatViewModel.modeSwitchPlan):
 * our key exchange and our relay identity. The mode change itself goes on-chain only while both E2E keys are held
 * (modeChangeGoesOnChain), which is exactly a finished handshake (isE2EKeyExchangeComplete), and our key exchange is paid
 * only while it is not; so the two never add up to three. The chat-side texts still say "two or three".
 *
 * Wanted, in English and Spanish: New Chat says 1–3, usually one, with the message and the handshake together; a switch
 * says up to two. The floor of one transaction and "the exact number is shown before you pay" stay. Counts and figures
 * come from the code, never typed here (skill money-path). Texts only: nothing here drives a send.
 */
class TunnelTextsCountTheRealOnChainPaymentsTest {
    private val en = ChatResourceText.strings("values").mapValues { it.value.replace("\\n", "\n") }
    private val es = ChatResourceText.strings("values-es").mapValues { it.value.replace("\\n", "\n") }

    private val keyExchange = listOf(QueuedAutomaticSetup(AutomaticSetupKind.KEX, "peer"))

    /** Our key exchange and our relay identity when it can only go on-chain. */
    private val handshakeMost = automaticSetupTransactions(keyExchange, emptyList())

    /** New Chat's one-transaction first contact (KZ: message, KEX, relay identity), as its question counts it. */
    private val newChatLeast =
        ChatViewModel
            .bundleConfirmation(FirstContactBundle.SHAPE_KZ, 29_000L, null, 3, waits = false)
            .onChainMessages

    /** New Chat's classic fallback: the message, then the handshake. */
    private val newChatMost = 1 + handshakeMost

    /** A switch to Tunnel: our key exchange and our relay identity; never also the mode change (see the class doc). */
    private val switchMost = handshakeMost

    private val floorEn: String =
        BigDecimal(onChainSendMinimumCost().value).movePointLeft(8).stripTrailingZeros().toPlainString()
    private val floorEs: String = floorEn.replace('.', ',')

    private val wordsEn = mapOf(1 to "one", 2 to "two", 3 to "three")
    private val wordsEs = mapOf(1 to "uno", 2 to "dos", 3 to "tres")

    private fun text(
        strings: Map<String, String>,
        key: String,
    ): String = assertNotNull(strings[key], "no $key")

    @Test
    fun control_the_code_counts_one_to_three_for_new_chat_and_up_to_two_for_a_switch() {
        assertEquals(1, newChatLeast, "New Chat's first contact in one transaction is one on-chain payment")
        assertEquals(3, newChatMost, "the classic fallback is the message, our key exchange and our relay identity")
        assertEquals(2, switchMost, "a switch pays at most our key exchange and our relay identity")
        assertEquals("0.00017", floorEn)
    }

    @Test
    fun the_new_chat_tunnel_tag_counts_one_to_three() {
        for ((language, strings) in listOf("English" to en, "Spanish" to es)) {
            val tag = text(strings, "new_chat_mode_tag_tunnel")
            assertTrue(
                tag.startsWith("$newChatLeast–$newChatMost "),
                "$language tag must start with the code's count, $newChatLeast–$newChatMost: $tag",
            )
            assertTrue(tag.length <= TAG_MAX_CHARS, "$language tag is ${tag.length} characters, more than $TAG_MAX_CHARS: $tag")
        }
    }

    @Test
    fun the_english_new_chat_cue_says_usually_one_with_message_and_handshake_together() {
        val caption = text(en, "new_chat_mode_blurb_tunnel")
        assertFalse("then handshake" in caption, "the cue still pays the handshake after the first message: $caption")
        assertTrue(
            "$newChatLeast–$newChatMost on-chain payments, usually ${wordsEn[newChatLeast]} " +
                "(first message and handshake together)" in caption,
            "the cue must say \"$newChatLeast–$newChatMost on-chain payments, usually ${wordsEn[newChatLeast]} " +
                "(first message and handshake together)\": $caption",
        )
        assertTrue("each at least $floorEn ZEC" in caption, "the cue must keep the floor: $caption")
        assertEquals(caption, ConversationMode.TUNNEL.composeBlurb(), "composeBlurb() must stay equal to the resource")
    }

    @Test
    fun the_spanish_new_chat_cue_says_usually_one_with_message_and_handshake_together() {
        val caption = text(es, "new_chat_mode_blurb_tunnel")
        assertFalse("luego el intercambio de claves" in caption, "the cue still pays the handshake after the message: $caption")
        assertFalse("casi siempre" in caption, "the cue overstates usually as casi siempre: $caption")
        val count =
            "$newChatLeast–$newChatMost pagos en la cadena, normalmente ${wordsEs[newChatLeast]} " +
                "(primer mensaje e intercambio de claves juntos)"
        assertTrue(count in caption, "the cue must say «$count»: $caption")
        assertTrue("cada uno de al menos $floorEs ZEC" in caption, "the cue must keep the floor: $caption")
    }

    @Test
    fun the_open_needs_code_dialog_counts_tunnel_as_new_chat_does() {
        val english = text(en, "new_chat_open_needs_code_body")
        assertFalse("two or three" in english, "the dialog still says two or three: $english")
        val countEn =
            "Use Tunnel: $newChatLeast–$newChatMost on-chain payments, usually ${wordsEn[newChatLeast]} " +
                "(your first message and the handshake together), then free."
        assertTrue(countEn in english, "the dialog must say \"$countEn\": $english")

        val spanish = text(es, "new_chat_open_needs_code_body")
        assertFalse("dos o tres" in spanish, "the dialog still says dos o tres: $spanish")
        assertFalse("casi siempre" in spanish, "the dialog overstates usually as casi siempre: $spanish")
        val countEs =
            "Usa Tunnel: $newChatLeast–$newChatMost pagos en la cadena, normalmente ${wordsEs[newChatLeast]} " +
                "(tu primer mensaje y el intercambio de claves juntos), y luego gratis."
        assertTrue(countEs in spanish, "the dialog must say «$countEs»: $spanish")
    }

    @Test
    fun the_switch_dialogs_say_up_to_two_and_that_the_exact_number_is_shown_first() {
        val english =
            "switching to Tunnel costs up to ${wordsEn[switchMost]} on-chain payments, each at least $floorEn ZEC; " +
                "the exact number is shown before you pay"
        val spanish =
            "cambiar a Tunnel cuesta hasta ${wordsEs[switchMost]} pagos en la cadena, cada uno de al menos $floorEs ZEC; " +
                "el número exacto se muestra antes de pagar"
        val englishTexts =
            mapOf(
                "MODE_INTRO_TUNNEL_BODY" to MODE_INTRO_TUNNEL_BODY,
                "chat_mode_intro_tunnel_body" to text(en, "chat_mode_intro_tunnel_body"),
                "chat_mode_note_tunnel_body" to text(en, "chat_mode_note_tunnel_body"),
            )
        for ((name, body) in englishTexts) {
            assertFalse("three" in body, "$name still counts three: $body")
            assertTrue(english in body, "$name must say \"$english\": $body")
        }
        for (key in listOf("chat_mode_intro_tunnel_body", "chat_mode_note_tunnel_body")) {
            val body = text(es, key)
            assertFalse("tres" in body, "Spanish $key still counts tres: $body")
            assertTrue(spanish in body, "Spanish $key must say «$spanish»: $body")
        }
    }

    @Test
    fun the_picker_row_says_up_to_two() {
        val english = "Up to $switchMost on-chain payments, then free messages + voice through Nostr relays."
        val spanish = "Hasta $switchMost pagos en la cadena y luego mensajes y voz gratis por los relays de Nostr."
        assertEquals(english, en["chat_mode_picker_desc_tunnel"], "English picker row")
        assertEquals(spanish, es["chat_mode_picker_desc_tunnel"], "Spanish picker row")
        assertEquals(english, modeBlurb(ConversationMode.TUNNEL).first, "modeBlurb() must stay equal to the resource")
    }

    @Test
    fun no_tunnel_text_keeps_the_old_count() {
        val keys =
            listOf(
                "new_chat_mode_tag_tunnel",
                "new_chat_mode_blurb_tunnel",
                "new_chat_open_needs_code_body",
                "chat_mode_intro_tunnel_body",
                "chat_mode_note_tunnel_body",
                "chat_mode_picker_desc_tunnel",
            )
        val stale = listOf("2–3", "two or three", "dos o tres", "first message, then handshake", "luego el intercambio de claves)")
        val found =
            listOf("values" to en, "values-es" to es).flatMap { (dir, strings) ->
                keys.flatMap { key -> stale.filter { it in text(strings, key) }.map { "$dir $key: \"$it\"" } }
            }
        assertTrue(found.isEmpty(), "Tunnel texts that still count the old payments:\n" + found.joinToString("\n"))
    }

    private companion object {
        /** As NewChatTunnelTextsCountEveryOnChainPaymentTest: the longest tag the Tunnel chip shows uncut on 360 dp. */
        const val TAG_MAX_CHARS = 29
    }
}
