package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 (ZC-2302 item 10, high; SPEC draft 3.2 section 2.6 "The set ends only as a set": "Reset encryption deletes the
 * set as a pair"; money-path rule 3): a confirmed Reset encryption deletes the contact's bundle set only after its own
 * writes succeeded. When the Reset cannot record its own owed key exchange (the store refuses the write), it stops with
 * "storage paused" and changes nothing: the set stays as it was, LIVE with its txid, so the chain still decides it and
 * nothing it stamped can be paid again.
 *
 * Seeded on [LedgerWorld] by [BundleScene] (a Shielded chat, a KZ set handed off and still on its way); the view model's
 * store refuses the Reset's owed-mark writes. RED at cb0aef535: resetAndPayOwedKex deletes the set (deleteBundleSets)
 * before recordQuotedOwedKex, so a refused write leaves the Reset undone and the set gone. Synthetic only.
 */
class AResetWhoseOwnWriteFailsKeepsTheBundleSetTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() = LedgerTests.setUp(sendScopes)

    @After
    fun tearDown() = LedgerTests.tearDown(sendScopes)

    @Test
    fun `a Reset whose own owed-mark write is refused leaves the bundle set intact`() =
        runBlocking {
            for (shape in listOf("KZ", "K")) {
                LedgerProcess.reset()
                val world = bundleLedgerWorld(PEER)
                val vm = world.openVm()
                val scene =
                    BundleScene(world, shape)
                        .bind(vm)
                        .set(SendAttemptState.LIVE)
                        .markers()
                        .mark()
                        .row(notSent = false)
                val before = scene.entries().map { it.key to it.state }.sortedBy { it.first }
                val refused = listOf("setKexOwedAccount", "setKexOwedReason", "setKexOwed")
                PaymentHarness.setField(
                    vm,
                    "zchatPreferences",
                    interceptRelayIdentityStore(world.prefs.proxy, refused.associateWith { _ -> { _: Array<Any?>? -> false } }),
                )

                vm.resetSecureSession(PEER)
                HandshakeHarness.awaitIdle(vm)
                assertEquals("$shape: fixture: the Reset did not ask its price", "RESET_ENCRYPTION", world.question(vm))
                vm.confirmPaidAction()
                HandshakeHarness.awaitIdle(vm)
                world.settledSends()

                assertEquals(
                    "$shape: fixture: the Reset did not stop on its refused write",
                    ChatSendCopy.STORAGE_PAUSED_PAID_STEP,
                    (HandshakeHarness.sendMessageState(vm) as? SendMessageState.Error)?.message,
                )
                assertEquals(
                    "$shape: a Reset whose own write was refused deleted or changed the bundle set",
                    before,
                    scene.entries().map { it.key to it.state }.sortedBy { it.first },
                )
                assertEquals("$shape: a Reset whose own write was refused paid something", 0, world.seam.stored.size)
            }
        }

    /** Waits until the process-wide send scope's jobs (the confirmed Reset runs there) are done. */
    private suspend fun LedgerWorld.settledSends() {
        PaymentHarness.eventually(FundsConfirmingChat.QUIET_MS) { seam.proposals.get() > 0 }
    }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127437)
    }
}
