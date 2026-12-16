package co.electriccoin.zcash.ui.screen.chat.model

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * ZC-2805 (owner test 24 Nov, O3; step 0 at 20:58 confirmed it on a fresh HONOR debug receiver): the first message of a
 * Tunnel first contact reads "Sender not verified" on the receiver before any session exists. The contact's KEX stored
 * the contact's key at once (e2eKeyExchangeComplete, so isE2EReady), while the receiver's answer waits for Accept: the
 * chip input `isE2EReady` is true before there is a session that could have signed anything.
 *
 * Wanted (FIX_PLAN_v2 lane 4, Fable lane-3-lite critique required change 7): the sender chip shows only once a session
 * exists (the answer sent or mined), while an unauthenticated payment request STILL shows its own chip before the answer,
 * because a forged ZREQ moves money (MessageAuthentication.unverifiedChip keeps `isE2EReady` for it). Only the
 * sender-chip input changes. Seams, by name so this compiles before they exist:
 * - `MessageAuthentication.unverifiedChip(isOutgoing, authenticated, isE2EReady, preSession, isPaymentRequest,
 *   senderSessionExists)`: the sender chip also needs `senderSessionExists`; the payment-request chip does not;
 * - `Conversation.senderChipSessionExists`: the chat has a session, isE2EReady and our answer settled
 *   (`e2eAckSettled`, E2EAckSettlement: our KEXACK sent for the KEX we hold, or we are the initiator);
 * - ChatDetailView hands `conversation.senderChipSessionExists` to the bubble as `senderSessionExists`.
 * Everything is synthetic.
 */
class SenderChipWaitsForASessionTest {
    private fun chipMethod(): Method =
        MessageAuthentication::class.java.methods.firstOrNull { it.name == "unverifiedChip" && it.parameterCount == 6 }
            ?: throw AssertionError("MessageAuthentication.unverifiedChip has no senderSessionExists input (6 parameters)")

    private fun chip(
        isOutgoing: Boolean = false,
        authenticated: Boolean = false,
        isE2EReady: Boolean = true,
        preSession: Boolean = false,
        isPaymentRequest: Boolean = false,
        senderSessionExists: Boolean,
    ): UnverifiedChip? =
        try {
            chipMethod().invoke(
                MessageAuthentication,
                isOutgoing,
                authenticated,
                isE2EReady,
                preSession,
                isPaymentRequest,
                senderSessionExists,
            ) as UnverifiedChip?
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }

    @Test
    fun `a received first message before the answer has no sender chip`() {
        assertNull(
            "the first message of a held first contact reads 'Sender not verified' before any session exists",
            chip(senderSessionExists = false),
        )
    }

    @Test
    fun `once a session exists an unratcheted message keeps its sender chip`() {
        assertEquals(UnverifiedChip.SENDER, chip(senderSessionExists = true))
        assertNull("our own message got a chip", chip(isOutgoing = true, senderSessionExists = true))
        assertNull("a ratcheted message got a chip", chip(authenticated = true, senderSessionExists = true))
        assertNull("a pre-session message got a chip", chip(preSession = true, senderSessionExists = true))
        assertNull("a chat with no key got a chip", chip(isE2EReady = false, senderSessionExists = true))
    }

    @Test
    fun `an unauthenticated payment request before the answer still shows its chip`() {
        assertEquals(
            "a forged payment request before Accept lost its warning",
            UnverifiedChip.PAYMENT_REQUEST,
            chip(isPaymentRequest = true, senderSessionExists = false),
        )
        assertEquals(UnverifiedChip.PAYMENT_REQUEST, chip(isPaymentRequest = true, preSession = true, senderSessionExists = false))
        assertEquals(UnverifiedChip.PAYMENT_REQUEST, chip(isPaymentRequest = true, senderSessionExists = true))
        assertNull(
            "a chat with no key got a payment-request chip",
            chip(isPaymentRequest = true, isE2EReady = false, senderSessionExists = false),
        )
        assertNull("our own payment request got a chip", chip(isPaymentRequest = true, isOutgoing = true, senderSessionExists = false))
        assertNull(
            "a ratcheted payment request got a chip",
            chip(isPaymentRequest = true, authenticated = true, senderSessionExists = false),
        )
    }

    private fun sessionOf(conversation: Conversation): Boolean {
        val getter =
            Conversation::class.java.methods.firstOrNull { it.name == "getSenderChipSessionExists" && it.parameterCount == 0 }
                ?: throw AssertionError("Conversation has no senderChipSessionExists")
        return getter.invoke(conversation) as Boolean
    }

    private fun chat(
        complete: Boolean,
        ackSettled: Boolean,
        enabled: Boolean = true,
    ) = Conversation(
        peerAddress = "usyntheticzc2805chippeer0001",
        messages = emptyList(),
        lastMessage = null,
        e2eEnabled = enabled,
        e2eKeyExchangeComplete = complete,
        e2eAckSettled = ackSettled,
    )

    @Test
    fun `a chat whose answer waits for Accept has no session for the sender chip`() {
        assertFalse(
            "the receiver of a held first contact (contact's key stored, our answer not sent) counts as having a session",
            sessionOf(chat(complete = true, ackSettled = false)),
        )
        assertTrue("a chat whose answer went out has no session", sessionOf(chat(complete = true, ackSettled = true)))
        assertFalse("a chat with no key exchange has a session", sessionOf(chat(complete = false, ackSettled = true)))
        assertFalse("a chat with E2E off has a session", sessionOf(chat(complete = true, ackSettled = true, enabled = false)))
    }

    @Test
    fun `the bubble gets the session input and the payment-request chip keeps isE2EReady`() {
        val view = ChatResourceText.source("ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/view/ChatDetailView.kt")
        assertTrue(
            "ChatDetailView does not hand the chat's session to the bubble",
            Regex("""senderSessionExists\s*=\s*conversation\.senderChipSessionExists""").containsMatchIn(view),
        )
        val call =
            Regex("""MessageAuthentication\.unverifiedChip\((.*?)\)""", RegexOption.DOT_MATCHES_ALL)
                .find(view)
                ?.groupValues
                ?.get(1)
                .orEmpty()
        assertTrue("the bubble's chip ignores the session: $call", "senderSessionExists" in call)
        assertTrue(
            "the bubble's chip no longer reads isE2EReady (the payment-request chip needs it): $call",
            "isE2EReady = isE2EReady" in call,
        )
    }
}
