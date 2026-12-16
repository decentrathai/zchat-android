package co.electriccoin.zcash.ui.screen.chat.viewmodel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 24 (SPEC draft 3.2 section 2.5 "Claims and scope", "The owed mark"; draft 3 section 5 "A block or chat open
 * during the build"): while the one transaction is being built (the `bundle` mark is written, the claims are held), every
 * new block and a chat open pay nothing: the rotation skips a `bundle` mark, the lock holds, and `payOwedKex` never pays
 * a `bundle` mark. When the build is let go, exactly the one bundle is submitted.
 *
 * RED at 33e8269a7: the build is the classic KEX alone, and the message is then paid as a second transaction.
 * Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ABlockDuringTheBundleBuildPaysNothingTest {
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
    fun `blocks and a chat open during the build pay nothing, and the build pays the one bundle`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            val gate = CompletableDeferred<Unit>()
            world.funds.holdBuilds = gate
            world.type(vm)
            assertEquals(BundleSeams.PAID_ACTION, world.questionAction(vm))
            vm.confirmPaidAction()
            withTimeout(HandshakeHarness.TIMEOUT_MS) { world.funds.buildEntered.await() }

            assertTrue(
                "the owed mark of the build is not a bundle mark",
                world.store.reasons.values
                    .any(BundleSeams::isBundleReason),
            )
            val second = world.screen()
            repeat(3) { world.block(vm, second) }
            // ZC-2285: not world.chatOpen, whose awaitIdle joins the process scope that holds the parked build.
            world.chatOpenDuringHold(second)
            assertEquals("a block or chat open started a build of its own", 1, world.funds.proposed.size)

            world.funds.holdBuilds = null
            gate.complete(Unit)
            HandshakeHarness.awaitIdle(vm, second)
            world.settled()

            assertEquals("not exactly one transaction: ${world.submittedUris().map(Zip321Request::kinds)}", 1, world.funds.submits.get())
            assertTrue("the one transaction is not the bundle", Zip321Request.isBundle(world.submittedUris().single(), withZboot = true))
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127424)
    }
}
