package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-2372 (medium; Fable re-review of 6df26db8d). ZC-2350 (W-212): after a first-contact Cancel, a Call or Reconnect tap
 * asks the price of our one key exchange. That question's Pay is the user's consent for exactly that payment, as the Pay of
 * a Reset or of a confirmed mode switch is (ZC-285, ZC-286): the standing "Allow handshake transactions" consent is neither
 * needed, asked nor written for it. At 6df26db8d the Pay runs the forced bootstrap through the standing-consent gate
 * (`startNostrBootstrap` -> `sendKEXMessage(confirmedByQuote = null)`), so a user who never granted "Allow handshake
 * transactions" pays nothing (or is asked a second question) after tapping Pay, while the hold has already ended.
 *
 * Over [BundleChat] with the standing consent NOT granted (the store answers false and records any write of it). The tap
 * is asked (GUARD of the fixture), Pay must send exactly one key exchange at no more than the quoted price, with no second
 * question on screen, and must not write the standing consent. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PayOnTheHeldKeyExchangeQuestionIsItsOwnConsentTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        BundleChat.resetProcess()
        forgetProcessHolds()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
        forgetProcessHolds()
    }

    @Test
    fun `without the standing consent, Pay on the Call tap's key-exchange question sends one key exchange at its quote`() =
        runBlocking {
            val (world, vm, consentWritten) = cancelledWithoutStandingConsent(PEER_CALL)
            vm.ensureNostrBootstrapSent(PEER_CALL, true)
            payAsked(world, vm, consentWritten, "Call")
        }

    @Test
    fun `without the standing consent, Pay on the Reconnect tap's key-exchange question sends one key exchange at its quote`() =
        runBlocking {
            val (world, vm, consentWritten) = cancelledWithoutStandingConsent(PEER_RECONNECT)
            vm.reSendOurIdentity(PEER_RECONNECT)
            payAsked(world, vm, consentWritten, "Reconnect")
        }

    private suspend fun cancelledWithoutStandingConsent(peer: String): Triple<BundleChat, ChatViewModel, AtomicBoolean> {
        val world = BundleChat(peer)
        val consentWritten = AtomicBoolean(false)
        world.store.answers["hasConsentedToHandshakeSpend"] = { consentWritten.get() }
        world.store.answers["setConsentedToHandshakeSpend"] = {
            consentWritten.set(true)
            true
        }
        val vm = world.screen()
        world.type(vm)
        assertEquals("fixture: not the first-contact question", BundleSeams.PAID_ACTION, world.questionAction(vm))
        vm.dismissPaidAction()
        HandshakeHarness.awaitIdle(vm)
        world.settled()
        assertEquals("fixture: the Cancel built a payment", 0, world.funds.proposed.size)
        assertEquals("fixture: the Cancel stored no hold", true, world.store.declinedFirstContacts[peer])
        return Triple(world, vm, consentWritten)
    }

    private suspend fun payAsked(
        world: BundleChat,
        vm: ChatViewModel,
        consentWritten: AtomicBoolean,
        tap: String,
    ) {
        HandshakeHarness.awaitIdle(vm)
        world.settled()
        assertEquals("fixture: the $tap tap built before its question", 0, world.funds.proposed.size)
        val quoted =
            world.questionTotal(vm)
                ?: throw AssertionError("fixture: the $tap tap asked no key-exchange price: ${HandshakeHarness.sendMessageState(vm)}")

        world.pay(vm)

        val after = HandshakeHarness.sendMessageState(vm)
        assertEquals(
            "Pay on the $tap tap's key-exchange question (no standing consent) sent ${world.funds.submits.get()} transaction(s) " +
                "(built ${world.funds.proposed.map(Zip321Request::kinds)}; state after Pay: $after)",
            1,
            world.funds.submits.get(),
        )
        assertEquals("Pay sent other than our key exchange", listOf("KEX"), Zip321Request.kinds(world.submittedUris().single()))
        assertTrue("Pay paid ${world.funds.paidFigures.sum()} zat above the quoted $quoted", world.funds.paidFigures.sum() <= quoted)
        assertFalse(
            "Pay on the $tap tap's question was followed by a second question: $after",
            after is SendMessageState.NeedsHandshakeSpendConsent || after is SendMessageState.NeedsPaidActionConfirmation,
        )
        assertFalse("Pay on the $tap tap's question wrote the standing 'Allow handshake transactions' consent", consentWritten.get())
    }

    private companion object {
        val PEER_CALL = SyntheticUnifiedAddress.mainnet(seed = 237201)
        val PEER_RECONNECT = SyntheticUnifiedAddress.mainnet(seed = 237202)

        fun forgetProcessHolds() {
            ChatViewModel::class.java.declaredFields
                .filter { Modifier.isStatic(it.modifiers) && it.name.contains("declin", ignoreCase = true) }
                .forEach { field ->
                    field.isAccessible = true
                    (field.get(null) as? MutableCollection<*>)?.clear()
                    (field.get(null) as? MutableMap<*, *>)?.clear()
                }
        }
    }
}
