package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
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
 * ZC-2580 (high, money; owner decision W-205: "a Cancel on the first-contact question means not now: no automatic key
 * exchange for that chat (bootstrap, chat open, block) until the user sends a message or taps Pay"). `holdFirstContactOf`
 * returns Unit: when the store refuses `setFirstContactDeclined(peer, true)` it only logs and keeps the hold in this
 * process. The question's open and its Cancel ignore that, nothing tells the user, and after the process ends
 * (`firstContactHeld` reads no stored hold) the next chat open or block pays the automatic key exchange the user declined.
 *
 * Here: an older classic owed-KEX mark of the contact; a store that refuses every write of the hold; the user types, the
 * first-contact question is handled (its Cancel, or a refusal of the question itself), the process ends, the chat opens
 * again and blocks arrive. Pinned: nothing is built or paid, and the user is told the hold could not be stored (an error
 * notice on screen at the question or at its Cancel). Over [BundleChat]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AFirstContactHoldTheStoreRefusesNeverPaysAfterARestartTest {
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
    fun `a first-contact hold the store refuses - no chat open or block after a restart pays, and the user is told`() =
        runBlocking {
            val world = BundleChat(PEER)
            world.chat.kexOwed += PEER
            // The store refuses the hold (a full disk, a failed commit): the write of `true` answers false.
            world.store.answers["setFirstContactDeclined"] = { args ->
                if (args[1] as Boolean) {
                    false
                } else {
                    world.store.declinedFirstContacts.remove(args[0] as String)
                    true
                }
            }
            val vm = world.screen()

            world.type(vm)
            val asked = world.question(vm)
            val notices = mutableListOf<SendMessageState>()
            notices += HandshakeHarness.sendMessageState(vm)
            if (asked != null) {
                vm.dismissPaidAction()
                HandshakeHarness.awaitIdle(vm)
                notices += HandshakeHarness.sendMessageState(vm)
            }
            assertEquals("fixture: the question or its Cancel paid", 0, world.funds.submits.get())
            assertTrue("fixture: the store kept a hold it refused", world.store.declinedFirstContacts[PEER] != true)

            // The process ends; the chat opens again and blocks arrive.
            val after = world.restart(vm)
            forgetProcessHolds()
            repeat(2) {
                world.chatOpen(after)
                repeat(3) { world.block(after) }
            }
            world.settled()

            assertEquals(
                "after a first-contact question (${asked?.confirmation?.action}) whose hold the store refused and a restart, " +
                    "an automatic KEX was built: ${world.funds.proposed.map(Zip321Request::kinds)}",
                0,
                world.funds.proposed.size,
            )
            assertEquals("after a refused hold and a restart something was paid", 0, world.funds.submits.get())
            assertTrue(
                "the store refused the first-contact hold and the user was not told (states: $notices)",
                notices.any { it is SendMessageState.Error },
            )
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 258001)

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
