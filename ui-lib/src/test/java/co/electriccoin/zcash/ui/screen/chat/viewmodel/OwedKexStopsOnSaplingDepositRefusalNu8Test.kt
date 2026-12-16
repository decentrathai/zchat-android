package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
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

/**
 * ZC-4069 (NU8 hotfix on 2.13.1, work/nu8-hotfix) — an automatic key exchange the ZIP 219 Sapling deposit refusal stops
 * (SaplingDepositException: the payment would add value to the Sapling pool, which NU8 forbids) is refused the same way
 * on every later block: nothing the next block brings changes it. At 2.13.1 the refusal leaves the KEX owed, so every
 * block and every chat open builds the same proposal again and is refused again (nothing is paid, but the contact's
 * handshake loops and the user is never told why).
 *
 * Must hold: after the refusal the KEX is no longer owed, later blocks and chat opens ask for no further KEX proposal,
 * nothing is submitted, and the chat shows the refusal's own sentence ("Not sent. Nothing was paid: …").
 *
 * Drives the real ViewModel through the real use case and repository ([ResetOwedChat]), with every KEX proposal refused.
 * The refusal type is reached by name so this file compiles before it exists. Every address and key is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OwedKexStopsOnSaplingDepositRefusalNu8Test {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc4069saplingdeposit01"
        const val REFUSAL = "co.electriccoin.zcash.ui.common.model.SaplingDepositException"
    }

    private fun refusal(): Throwable = Class.forName(REFUSAL).getConstructor().newInstance() as Throwable

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        NostrChatBridge.unregisterPublisher()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
    }

    @Test
    fun `an owed KEX refused as a Sapling deposit is not tried again on later blocks`() =
        runBlocking {
            val chat = ResetOwedChat(PEER, failEveryKexWith = { refusal() })
            val vm = chat.viewModel()
            // The user confirms "Reset encryption": its KEX is quoted, recorded as owed and tried at once.
            vm.resetSecureSession(PEER)
            awaitIdle(vm)
            chat.reset.assertAskedFirst(vm)
            vm.confirmPaidAction()
            awaitIdle(vm)
            assertEquals("fixture sanity: the confirmed KEX was tried once", 1, chat.seam.kexProposals.get())

            repeat(3) {
                chat.tick(vm)
                awaitIdle(vm)
            }
            chat.openChat(vm)
            awaitIdle(vm)

            assertEquals("a refused Sapling deposit was built again on a later block or chat open", 1, chat.seam.kexProposals.get())
            assertEquals("nothing may be submitted", 0, chat.seam.submitted.size)
            assertFalse("the refused KEX is still marked owed, so it loops", PEER in chat.kexOwed)
            // GPT r3 item A, Fable F2 (final round): the owed KEX's notice names the contact and its step.
            val told = (HandshakeHarness.sendMessageState(vm) as? SendMessageState.Error)?.message
            assertTrue("the chat must say why nothing was sent: $told", told != null && ": setup step not sent, nothing paid. " in told)
        }
}
