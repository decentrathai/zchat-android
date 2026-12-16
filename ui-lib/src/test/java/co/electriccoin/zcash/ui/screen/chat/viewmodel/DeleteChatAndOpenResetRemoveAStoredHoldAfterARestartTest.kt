package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * ZC-2373 (medium; Fable re-review of 6df26db8d). Owner decision W-212: Delete chat and Reset in Open remove the chat's
 * first-contact hold. At 6df26db8d both call `endKnownFirstContactHold`, which ends only a hold this process already holds
 * (`peerAddress in declinedFirstContacts`); after the process ended, the hold is only on disk (seam 10, keyed by the
 * contact's full address) and stays there after Delete chat or Reset.
 *
 * Each case: the first message typed and its first-contact question Cancelled (the hold stored), the process ends
 * ([BundleChat.restart] plus the end of every process-wide set of declined first contacts), and the user's action on the
 * new screen must leave no stored hold for the contact. Over [BundleChat]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeleteChatAndOpenResetRemoveAStoredHoldAfterARestartTest {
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
    fun `after a restart, Delete chat removes the stored first-contact hold`() =
        runBlocking {
            val world = BundleChat(PEER_DELETE)
            val after = cancelledThenRestarted(world)

            after.hideChat(PEER_DELETE)
            HandshakeHarness.awaitIdle(after)

            assertNull("Delete chat after a restart left the stored first-contact hold", world.store.declinedFirstContacts[PEER_DELETE])
        }

    @Test
    fun `after a restart, Reset in an Open chat removes the stored first-contact hold`() =
        runBlocking {
            val world = BundleChat(PEER_RESET)
            val after = cancelledThenRestarted(world)
            world.chat.fixture.mode = ConversationMode.OPEN

            after.resetSecureSession(PEER_RESET)
            HandshakeHarness.awaitIdle(after)
            world.settled()

            assertEquals("fixture: the Open Reset paid", 0, world.funds.submits.get())
            assertNull("Reset in Open after a restart left the stored first-contact hold", world.store.declinedFirstContacts[PEER_RESET])
        }

    private suspend fun cancelledThenRestarted(world: BundleChat): ChatViewModel {
        val vm = world.screen()
        world.type(vm)
        assertEquals("fixture: not the first-contact question", BundleSeams.PAID_ACTION, world.questionAction(vm))
        vm.dismissPaidAction()
        HandshakeHarness.awaitIdle(vm)
        world.settled()
        assertEquals("fixture: the Cancel stored no hold (seam 10)", true, world.store.declinedFirstContacts[world.peer])
        val after = world.restart(vm)
        forgetProcessHolds()
        assertEquals("fixture: the restart removed the stored hold", true, world.store.declinedFirstContacts[world.peer])
        return after
    }

    private companion object {
        val PEER_DELETE = SyntheticUnifiedAddress.mainnet(seed = 237301)
        val PEER_RESET = SyntheticUnifiedAddress.mainnet(seed = 237302)

        /** The end of the process: every process-wide set of declined first contacts emptied (only the store outlives it). */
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
