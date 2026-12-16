package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 26 (SPEC draft 3.2 section 2.5 "The owed mark" and "The forSend caller"; money-path rule 2): an owed mark
 * whose reason cannot be read answers Busy and pays nothing, on the block path and on the send path (`forSend`); Busy, and
 * Pending on a `bundle` mark, refuse the send under `forSend`: nothing is built or paid and the row is not recorded as "KEX
 * paid". (A classic mark's Pending still goes on as today: pinned by the F8 ledger tests, SPEC 4.1 b, unchanged.)
 *
 * RED at 33e8269a7: an unreadable reason reads as a first message's KEX (`owedKexReason` answers null), so a block and the
 * Retry pay it; and `Pending` falls through to `kexPaidFirst = true`. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BundleMarkThatCannotPayRefusesTheSendTest {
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

    /** A first contact whose build failed: the row FAILED, the mark owed, nothing paid. */
    private suspend fun failedFirstContact(world: BundleChat): Pair<ChatViewModel, String> {
        val vm = world.screen()
        world.funds.failBuildsWith = IllegalStateException("synthetic build failure")
        world.type(vm)
        vm.confirmPaidAction()
        HandshakeHarness.awaitIdle(vm)
        world.settled()
        world.funds.failBuildsWith = null
        val id = world.row()?.id
        assertNotNull("fixture: the failed first message left no row", id)
        assertTrue(
            "fixture: the row is not FAILED",
            PaymentHarness.eventually(FundsConfirmingChat.SETTLE_MS) {
                PaymentHarness.pendingMessages(vm).any { it.id == id && it.status == MessageStatus.FAILED }
            },
        )
        assertEquals("fixture: the failed build paid something", 0, world.funds.submits.get())
        assertTrue("fixture: no owed mark after the failed build", PEER in world.chat.kexOwed)
        return vm to id!!
    }

    @Test
    fun `an unreadable owed reason pays nothing on the block path`() =
        runBlocking {
            val world = BundleChat(PEER)
            val (vm, _) = failedFirstContact(world)
            world.store.throwing += "getKexOwedReason"
            repeat(3) { world.block(vm) }
            world.chatOpen(vm)
            world.settled()
            assertEquals(
                "a block or chat open paid an owed key exchange whose reason could not be read: " +
                    "${world.submittedUris().map(Zip321Request::kinds)}",
                0,
                world.funds.submits.get(),
            )
        }

    @Test
    fun `an unreadable owed reason refuses the Retry under forSend - nothing built or paid`() =
        runBlocking {
            val world = BundleChat(PEER)
            val (vm, id) = failedFirstContact(world)
            world.store.throwing += "getKexOwedReason"
            val proposedBefore = world.funds.proposed.size
            vm.retryMessage(PEER, id)
            HandshakeHarness.awaitIdle(vm)
            if (world.question(vm) != null) vm.confirmPaidAction()
            HandshakeHarness.awaitIdle(vm)
            world.settled()
            assertEquals("the Retry built a proposal under an unreadable owed reason", proposedBefore, world.funds.proposed.size)
            assertEquals("the Retry paid under an unreadable owed reason", 0, world.funds.submits.get())
            assertFalse("the row was recorded as KEX paid", id in rowsWithKexPaid(vm))
        }

    @Test
    fun `Pending on a bundle mark refuses the send - a set left LIVE by a kill is not paid again by its Retry`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            world.type(vm)
            world.ledger.afterMethod("beginPair") { killHere() }
            runCatching { world.pay(vm) }
            world.ledger.clearHooks()
            assertEquals("the first contact was paid although the process died inside step 4", 0, world.funds.submits.get())
            assertTrue("no LIVE set was left by the kill: ${world.bundleEntries()}", world.bundleEntries().any { it.state == "LIVE" })

            val again = world.restart(vm)
            val id = world.row()?.id ?: throw AssertionError("the killed first contact left no row")
            again.retryMessage(PEER, id)
            HandshakeHarness.awaitIdle(again)
            if (world.question(again) != null) again.confirmPaidAction()
            HandshakeHarness.awaitIdle(again)
            world.settled()
            assertEquals("the Retry paid while the set stands LIVE", 0, world.funds.submits.get())
            assertFalse("the row was recorded as KEX paid", id in rowsWithKexPaid(again))
            assertTrue("the bundle mark was cleared", PEER in world.chat.kexOwed)
        }

    @Suppress("UNCHECKED_CAST")
    private fun rowsWithKexPaid(vm: ChatViewModel): Set<String> =
        ChatViewModel::class.java.declaredFields
            .firstOrNull { it.name == "rowsWithKexPaid" }
            ?.apply { isAccessible = true }
            ?.let { field ->
                (
                    if (
                        java.lang.reflect.Modifier
                            .isStatic(field.modifiers)
                    ) {
                        field.get(null)
                    } else {
                        field.get(vm)
                    }
                ) as? Set<String>
            }?.toSet()
            ?: emptySet()

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127426)
    }
}
