package co.electriccoin.zcash.ui.screen.chat.viewmodel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * ZC-2375 (medium; Fable re-review of 6df26db8d): pins for ZC-2350 branches no test covered (money-path rule 2). Pins, not
 * REDs: they hold the W-205/W-212 hold behaviour where it may already be right, so the ZC-2371..2374 fixes cannot lose it.
 * - another Pay (the paid Reset's question in a Shielded chat) ends the stored hold (`confirmPaidAction`);
 * - a stored hold that cannot be read holds (`firstContactHeld`, ZC-2347 fail closed): a Call tap, a chat open, a forced
 *   bootstrap and blocks build nothing;
 * - the hold written when the first-contact question opens survives the end of the process with the question unanswered:
 *   after the restart no chat open, forced bootstrap or block builds a key exchange, and the hold is still stored.
 * Over [BundleChat] (a Shielded chat with a new contact, the standing consent granted). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FirstContactHoldBranchPinsTest {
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
    fun `PIN - Pay on the paid Reset's question ends the stored first-contact hold`() =
        runBlocking {
            val world = BundleChat(PEER_RESET_PAY)
            val vm = world.screen()
            world.type(vm)
            assertEquals("fixture: not the first-contact question", BundleSeams.PAID_ACTION, world.questionAction(vm))
            vm.dismissPaidAction()
            HandshakeHarness.awaitIdle(vm)
            assertEquals("fixture: the Cancel stored no hold", true, world.store.declinedFirstContacts[PEER_RESET_PAY])

            vm.resetSecureSession(PEER_RESET_PAY)
            HandshakeHarness.awaitIdle(vm)
            assertEquals("fixture: the Reset did not ask its price", "RESET_ENCRYPTION", world.questionAction(vm))
            world.pay(vm)

            assertNull("Pay on the Reset's question did not end the stored hold", world.store.declinedFirstContacts[PEER_RESET_PAY])
        }

    @Test
    fun `PIN - a stored hold that cannot be read holds - a Call tap, a chat open, a bootstrap and blocks build nothing`() =
        runBlocking {
            val world = BundleChat(PEER_UNREADABLE)
            world.store.throwing += "isFirstContactDeclined"
            val vm = world.screen()

            vm.ensureNostrBootstrapSent(PEER_UNREADABLE, true)
            HandshakeHarness.awaitIdle(vm)
            if (world.question(vm) != null) vm.dismissPaidAction()
            HandshakeHarness.awaitIdle(vm)
            everyTrigger(world, vm, PEER_UNREADABLE)

            assertEquals(
                "an unreadable stored hold did not hold: built ${world.funds.proposed.map(Zip321Request::kinds)}",
                0,
                world.funds.proposed.size,
            )
            assertEquals("an unreadable stored hold did not hold: paid", 0, world.funds.submits.get())
        }

    @Test
    fun `PIN - the hold written when the question opens survives the end of the process with the question unanswered`() =
        runBlocking {
            val world = BundleChat(PEER_DEATH)
            val vm = world.screen()
            world.type(vm)
            assertEquals("fixture: not the first-contact question", BundleSeams.PAID_ACTION, world.questionAction(vm))
            assertNotNull("fixture: the question is not open", world.question(vm))

            val after = world.restart(vm)
            forgetProcessHolds()
            everyTrigger(world, after, PEER_DEATH)

            assertEquals(
                "after the process ended with the question open, a key exchange was built: " +
                    "${world.funds.proposed.map(Zip321Request::kinds)}",
                0,
                world.funds.proposed.size,
            )
            assertEquals("after the process ended with the question open, something was paid", 0, world.funds.submits.get())
            assertEquals("the hold written at the question's open is not stored", true, world.store.declinedFirstContacts[PEER_DEATH])
        }

    /** Every automatic trigger of the chat, twice: a chat open, a forced bootstrap (its question dismissed), three blocks. */
    private suspend fun everyTrigger(
        world: BundleChat,
        vm: ChatViewModel,
        peer: String,
    ) {
        repeat(2) {
            world.chatOpen(vm)
            vm.ensureNostrBootstrapSent(peer, true)
            HandshakeHarness.awaitIdle(vm)
            if (world.question(vm) != null) vm.dismissPaidAction()
            HandshakeHarness.awaitIdle(vm)
            repeat(3) { world.block(vm) }
        }
        world.settled()
    }

    private companion object {
        val PEER_RESET_PAY = SyntheticUnifiedAddress.mainnet(seed = 237501)
        val PEER_UNREADABLE = SyntheticUnifiedAddress.mainnet(seed = 237502)
        val PEER_DEATH = SyntheticUnifiedAddress.mainnet(seed = 237503)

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
