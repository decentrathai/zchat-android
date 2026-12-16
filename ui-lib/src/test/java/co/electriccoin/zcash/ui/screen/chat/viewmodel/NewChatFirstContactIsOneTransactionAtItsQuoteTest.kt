package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.model.NetworkUpgradeTestApi
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 19, New Chat twin (SPEC draft 3 2.1, 2.8, section 4 rule 1; W-196): New Chat in Tunnel sends the message,
 * our key exchange and our relay identity in ONE transaction (KZ), and New Chat in Shielded the message and our key
 * exchange (K), each at the exact total its one question (`FIRST_CONTACT_ONE_TRANSACTION`) showed. Nothing is covered on
 * disk: no QuotedChatSetup and no ZBOOT allowance are written.
 *
 * RED at 33e8269a7: Tunnel pays the message alone (NEW_CHAT_FIRST_MESSAGE_TUNNEL) and leaves the KEX and ZBOOT as covered
 * legs; Shielded sends the message alone. Real ZchatComposeVM, use case and repository over [NewChatBundleWorld].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NewChatFirstContactIsOneTransactionAtItsQuoteTest {
    private val world = NewChatBundleWorld()

    @Before
    fun setUp() {
        NetworkUpgradeTestApi.resetIfPresent()
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        world.close()
        Dispatchers.resetMain()
        NetworkUpgradeTestApi.resetIfPresent()
    }

    @Test
    fun `New Chat in Tunnel is one transaction - message, key exchange and relay identity - at its question's total`() =
        runBlocking {
            val vm = world.typed(ConversationMode.TUNNEL)
            world.tap(vm)
            val asked = NewChatPriceQuestion.require(vm)
            assertEquals("the question is not the one-transaction first contact", BundleSeams.PAID_ACTION, asked.action.name)

            NewChatPriceQuestion.pay(vm)
            world.settle(vm)

            assertEquals("New Chat Tunnel paid ${world.proposals.submitted.size} transactions", 1, world.proposals.submitted.size)
            val request = world.proposals.proposed.single()
            assertTrue(
                "the transaction is not message + KEX + ZBOOT under one id: ${Zip321Request.kinds(request)}",
                Zip321Request.isBundle(request, withZboot = true),
            )
            assertEquals("what was paid is not what the question showed", asked.totalCost.value, world.proposals.paid(0))
            assertNothingCovered()
        }

    @Test
    fun `New Chat in Shielded builds K - the message and our key exchange - in one transaction`() =
        runBlocking {
            val vm = world.typed(ConversationMode.VAULT)
            world.tap(vm)
            val asked = NewChatPriceQuestion.require(vm)
            assertEquals(BundleSeams.PAID_ACTION, asked.action.name)

            NewChatPriceQuestion.pay(vm)
            world.settle(vm)

            assertEquals(1, world.proposals.submitted.size)
            val request = world.proposals.proposed.single()
            assertTrue("Shielded New Chat is not K: ${Zip321Request.kinds(request)}", Zip321Request.isBundle(request, withZboot = false))
            assertEquals(asked.totalCost.value, world.proposals.paid(0))
            assertNothingCovered()
        }

    /**
     * SPEC draft 3 section 2.2 ("restored history read"): before this process has read its own history our key cannot be
     * made, so no bundle can be built yet. ZC-2959 (no new wire format): a Tunnel first contact can carry its Tunnel intent
     * only as the bundle, so it is asked as the one transaction ("at most") and Pay pays nothing and leaves one waiting row.
     */
    @Test
    fun `New Chat in Tunnel before its own history is read asks the one transaction at most and Pay pays nothing`() =
        runBlocking {
            TunnelFirstContactWaitsForHistory.historyNotRead()
            val vm = world.typed(ConversationMode.TUNNEL)
            world.tap(vm)
            val asked = TunnelFirstContactWaitsForHistory.requireAsked(vm, world.proposals.notes.sum())
            assertEquals("the question submitted before Pay", 0, world.proposals.submitted.size)

            NewChatPriceQuestion.pay(vm)
            world.settle(vm)

            TunnelFirstContactWaitsForHistory.assertWaited(world, asked)
        }

    /** Shielded keeps the classic first-message question before its own history is read (SPEC draft 3 section 2.2). */
    @Test
    fun `New Chat in Shielded before its own history is read stays on the classic first-message question`() =
        runBlocking {
            TunnelFirstContactWaitsForHistory.historyNotRead()
            val vm = world.typed(ConversationMode.VAULT)
            world.tap(vm)
            assertEquals(
                "Shielded New Chat offered the one-transaction first contact before its own history was read",
                "NEW_CHAT_FIRST_MESSAGE",
                NewChatPriceQuestion.require(vm).action.name,
            )
        }

    private fun assertNothingCovered() {
        assertTrue(
            "a covered setup (QuotedChatSetup) was written",
            world.store.called("setQuotedChatSetup").none { it.getOrNull(1) != null },
        )
        assertTrue("a ZBOOT allowance was written", world.store.called("setZbootQuoted").none { it.getOrNull(1) == true })
    }
}
