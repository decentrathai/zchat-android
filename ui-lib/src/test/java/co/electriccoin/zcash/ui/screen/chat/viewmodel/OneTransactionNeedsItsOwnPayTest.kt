package co.electriccoin.zcash.ui.screen.chat.viewmodel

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
 * ZC-1274 test 21 (SPEC draft 3 section 4 rule 2 "Only the user's Pay"; money-path rule 2): a one-transaction first contact
 * is paid only by its own Pay. Cancel writes no `bundle` mark and pays nothing; no block, chat open or standing handshake
 * consent (granted in this world) pays it, or any part of it, afterwards. Pay sends it once.
 *
 * RED at 33e8269a7: the question is FIRST_MESSAGE, not the one-transaction question, and Pay pays a lone KEX first.
 * Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OneTransactionNeedsItsOwnPayTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        BundleChat.resetProcess()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
    }

    @Test
    fun `Cancel pays nothing and leaves nothing a block or chat open could pay, and only Pay sends it once`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            world.type(vm)
            assertEquals("the question is not the one-transaction first contact", BundleSeams.PAID_ACTION, world.questionAction(vm))

            vm.dismissPaidAction()
            HandshakeHarness.awaitIdle(vm)
            repeat(3) { world.block(vm) }
            world.chatOpen(vm)
            world.settled()

            assertEquals("a declined first contact was built", 0, world.funds.proposed.size)
            assertTrue("Cancel left an owed mark", world.chat.kexOwed.isEmpty())
            assertTrue(
                "Cancel left a bundle reason",
                world.store.reasons.values
                    .none(BundleSeams::isBundleReason),
            )

            world.type(vm)
            assertEquals(BundleSeams.PAID_ACTION, world.questionAction(vm))
            world.pay(vm)
            repeat(3) { world.block(vm) }
            world.chatOpen(vm)
            world.settled()

            assertEquals("Pay sent ${world.funds.submits.get()} transactions", 1, world.funds.submits.get())
            assertTrue(
                "a lone key exchange was paid: ${world.submittedUris().map(Zip321Request::kinds)}",
                world.submittedUris().none(Zip321Request::isLoneKex),
            )
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127421)
    }
}
