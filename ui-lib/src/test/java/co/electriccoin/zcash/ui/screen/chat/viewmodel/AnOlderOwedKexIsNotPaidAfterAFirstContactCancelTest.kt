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
import java.lang.reflect.Modifier

/**
 * ZC-2347 (high, money; Fable review of 95ccbd82d, finding F5a). Owner decision W-205 (2026-11-19): "a Cancel on the
 * first-contact question means not now: no automatic key exchange for that chat (bootstrap, chat open, block) until the
 * user sends a message or taps Pay". At 95ccbd82d the hold is read by the bootstrap (`startNostrBootstrap`,
 * `firstContactHeld`) but not by `payOwedKex(forSend = false)`, the path of a block (`retryOwedKeyExchanges`) and of a chat
 * open (`retryOwedKeyExchange`): an older classic owed-KEX mark of that contact (a first message's, no reason) is paid
 * there after the user's Cancel, under no question.
 *
 * Here: the older classic mark stands; the user types, is asked the first-contact question and Cancels; then chat opens
 * and blocks. No KEX is built or paid. Over [BundleChat] (a Shielded chat with a new contact, the standing consent).
 * Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AnOlderOwedKexIsNotPaidAfterAFirstContactCancelTest {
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
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
        forgetProcessHolds()
    }

    @Test
    fun `an older classic owed-KEX mark, then a Cancel on the first-contact question - no block or chat open pays a KEX`() =
        runBlocking {
            val world = BundleChat(PEER)
            // The older classic mark: a first message's owed KEX (no reason), of the selected account.
            world.chat.kexOwed += PEER
            val vm = world.screen()

            world.type(vm)
            val action = world.questionAction(vm)
            assertTrue(
                "fixture: the first message was not asked a first-contact question: ${HandshakeHarness.sendMessageState(vm)}",
                action == BundleSeams.PAID_ACTION || action == CLASSIC_ACTION,
            )
            vm.dismissPaidAction()
            HandshakeHarness.awaitIdle(vm)
            assertEquals("fixture: the Cancel paid", 0, world.funds.submits.get())
            assertTrue("fixture: the older owed mark is gone after the Cancel", PEER in world.chat.kexOwed)

            repeat(2) {
                world.chatOpen(vm)
                repeat(3) { world.block(vm) }
            }
            world.settled()

            assertEquals(
                "after a Cancel on the first-contact question ($action) an automatic KEX was built: " +
                    "${world.funds.proposed.map(Zip321Request::kinds)}",
                0,
                world.funds.proposed.size,
            )
            assertEquals("after a Cancel on the first-contact question something was paid", 0, world.funds.submits.get())
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 234701)
        const val CLASSIC_ACTION = "FIRST_MESSAGE"

        /** Empties every process-wide set of declined first contacts (as TheHoldAfterAFirstContactCancelOutlivesTheProcessTest). */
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
