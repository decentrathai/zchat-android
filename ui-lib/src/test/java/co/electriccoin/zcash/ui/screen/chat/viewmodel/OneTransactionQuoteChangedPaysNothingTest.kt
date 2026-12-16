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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 20 (SPEC draft 3 section 4 rule 1, section 5 "Price or pool changed"; money-path rule 1): a one-transaction
 * first contact whose real build costs more than its question showed pays NOTHING: nothing is submitted, no BUNDLE entry
 * stands, no marker or paid record is left, and the user is asked again before anything goes out. In chat and in New Chat.
 *
 * RED at 33e8269a7: there is no one-transaction question (FIRST_MESSAGE / NEW_CHAT_FIRST_MESSAGE_TUNNEL is asked).
 * Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OneTransactionQuoteChangedPaysNothingTest {
    private val sendScopes = SendHarnessScopes()
    private val newChat = NewChatBundleWorld()

    @Before
    fun setUp() {
        sendScopes.open()
        NetworkUpgradeTestApi.resetIfPresent()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        BundleChat.resetProcess()
    }

    @After
    fun tearDown() {
        newChat.close()
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
        NetworkUpgradeTestApi.resetIfPresent()
        NostrChatBridge.unregisterPublisher()
    }

    @Test
    fun `in chat - a build dearer than the question pays nothing, stamps nothing and asks again`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            world.type(vm)
            assertEquals(BundleSeams.PAID_ACTION, world.questionAction(vm))

            world.funds.feeDelta = 5_000L
            world.pay(vm)

            assertEquals("a dearer transaction than the quoted one was submitted", 0, world.funds.submits.get())
            assertTrue("a BUNDLE entry stands after a refused build: ${world.bundleEntries()}", world.bundleEntries().isEmpty())
            assertTrue("a paid record was left (${world.store.paidRecords.size})", world.store.paidRecords.isEmpty())
            assertTrue("an identity marker was left", world.store.sentBoot.isEmpty())
            assertTrue("isOwnBootSent was left up", world.store.ownBootSent[PEER] != true)
            world.block(vm)
            world.chatOpen(vm)
            world.settled()
            assertEquals("a block or chat open paid what the user was not asked again", 0, world.funds.submits.get())

            world.funds.feeDelta = 0L
            val again = world.row()?.id
            assertNotNull("the refused first message left no row to retry", again)
            vm.retryMessage(PEER, again!!)
            HandshakeHarness.awaitIdle(vm)
            assertEquals("the Retry after a price change was not asked its new price", BundleSeams.PAID_ACTION, world.questionAction(vm))
        }

    @Test
    fun `New Chat - a build dearer than the question pays nothing and asks again`() =
        runBlocking {
            val vm = newChat.typed(ConversationMode.TUNNEL)
            newChat.tap(vm)
            assertEquals(BundleSeams.PAID_ACTION, NewChatPriceQuestion.require(vm).action.name)

            newChat.proposals.feeDelta = 5_000L
            NewChatPriceQuestion.pay(vm)
            newChat.settle(vm)

            assertEquals("New Chat paid a transaction dearer than its question", 0, newChat.proposals.submitted.size)
            assertEquals("asked again", BundleSeams.PAID_ACTION, NewChatPriceQuestion.require(vm).action.name)
            assertTrue(
                "a marker was written for a first contact that paid nothing",
                newChat.store.called("setOwnBootSent").none { it.getOrNull(1) == true } &&
                    newChat.store.called("setHandshakePaidRecord").none { it.getOrNull(1) != null },
            )
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127420)
    }
}
