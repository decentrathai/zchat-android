package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.ChainTiming
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptKind
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.nostr.RelayCopySlots
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-2361 (medium; GPT cross-family pass verified by Fable at 95ccbd82d). The Delete (and the Retry) of a KZ bundle row
 * reads the row's set first (`deleteBundleRow`: `bundleEntriesOf`), then takes only the owed-KEX claim (not the KZ claim a
 * relay repair runs under) and settles the set it read before the claim (`settleBundleNotSent(peer, rowId, set)`). A
 * relay repair of our identity between that read and the settle writes `deliveredByRelay` on the ZBOOT entry and
 * removes the identity's relay-copy mark; the settle then reads `deliveredByRelay = false` from its stale set and the
 * mark fresh (gone), and clears `sentNostrBootPubkey`: an identity the relay did deliver is sent a second time (paid in
 * Tunnel with the relays down).
 *
 * Here the repair runs right after the Delete's first ledger read. Must hold: the identity marker is kept.
 * GUARDS (green at HEAD): with no relay-copy mark and no repair the same Delete clears the marker (the settle reaches
 * its identity step); with the repair done before the Delete the marker is kept.
 * Seeded on [LedgerWorld] by [BundleScene], as BundleSettleRunsOnceTest. Synthetic only.
 */
class ABundleDeleteRacingARelayRepairKeepsTheIdentityMarkerTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() = LedgerTests.setUp(sendScopes)

    @After
    fun tearDown() = LedgerTests.tearDown(sendScopes)

    /** The identity's relay-copy mark stands while this is true (a relay copy of our identity is still owed). */
    private val markStands = AtomicBoolean(false)

    private class Phone(
        val world: LedgerWorld,
        val vm: ChatViewModel,
        val scene: BundleScene,
    )

    private suspend fun phone(markStanding: Boolean): Phone {
        val world = bundleLedgerWorld(PEER)
        val vm = world.openVm()
        val scene =
            BundleScene(world)
                .bind(vm)
                .set(SendAttemptState.NOT_SENT)
                .markers()
                .mark()
                .row(notSent = true)
        markStands.set(markStanding)
        PaymentHarness.setField(
            vm,
            "zchatPreferences",
            interceptRelayIdentityStore(
                world.prefs.proxy,
                mapOf(
                    "getRelayCopyMarkSlots" to { _ -> if (markStands.get()) setOf(RelayCopySlots.identity(PEER)) else emptySet<String>() },
                    "getRelayCopyMark" to { a ->
                        if (markStands.get() && a!![0] == RelayCopySlots.identity(PEER)) "synthetic-relay-copy-mark" else null
                    },
                ),
            ),
        )
        canHideMessages(vm)
        PaymentHarness.loadPendingMessagesFromPrefs(vm)
        assertTrue("fixture: the identity marker is not ours", world.base.sentNostrBoot[PEER] == scene.relay)
        return Phone(world, vm, scene)
    }

    /** What a relay repair of our identity does: `deliveredByRelay` on the standing ZBOOT entry, the relay-copy mark gone. */
    private fun relayRepair(phone: Phone) {
        val scene = phone.scene
        val zboot = scene.zbootEntry() ?: throw AssertionError("fixture: no ZBOOT entry to repair")
        phone.world.ledger.remove(zboot)
        phone.world.ledger.put(
            BundleEntries.entry(
                SendAttemptKind.ZBOOT,
                PEER,
                scene.relay,
                scene.rowId,
                scene.stamp,
                "KZ",
                state = SendAttemptState.NOT_SENT,
                txIds = listOf(scene.txid),
                expiry = BundleScene.N + ChainTiming.NU7_EXPIRY_DELTA,
                attemptHeight = BundleScene.N,
                deliveredByRelay = true,
                provenNotSentAtHeight = BundleScene.N + 400,
                accountHash = phone.world.accountHash(),
            ),
        )
        markStands.set(false)
        assertTrue("fixture: the repair wrote no deliveredByRelay", scene.zbootEntry()?.let(BundleEntries::deliveredByRelay) == true)
    }

    /** The identity marker as a word (never the key itself, which the transcript scanner flags): kept, cleared or other. */
    private fun markerState(phone: Phone): String =
        when (phone.world.base.sentNostrBoot[PEER]) {
            phone.scene.relay -> KEPT
            null -> "cleared"
            else -> "another identity"
        }

    private suspend fun delete(phone: Phone) {
        phone.vm.hideMessage(phone.scene.rowId)
        HandshakeHarness.awaitIdle(phone.vm)
    }

    @Test
    fun `GUARD - with no relay-copy mark and no repair, the Delete's settle clears the identity marker`() =
        runBlocking {
            val phone = phone(markStanding = false)
            delete(phone)
            assertEquals(
                "fixture: the Delete's settle did not reach its identity step: ${phone.world.ledger.calls}",
                "cleared",
                markerState(phone),
            )
        }

    @Test
    fun `GUARD - a relay repair before the Delete keeps the identity marker`() =
        runBlocking {
            val phone = phone(markStanding = true)
            relayRepair(phone)
            delete(phone)
            assertEquals("a delivered identity's marker was cleared", KEPT, markerState(phone))
        }

    @Test
    fun `a relay repair between the Delete's read of the set and its settle keeps the identity marker`() =
        runBlocking {
            val phone = phone(markStanding = true)
            val repaired = AtomicBoolean(false)
            phone.world.ledger.afterMethod("all") { if (repaired.compareAndSet(false, true)) relayRepair(phone) }

            delete(phone)

            assertTrue("fixture: the Delete never read the ledger: ${phone.world.ledger.calls}", repaired.get())
            assertEquals(
                "the settle cleared the identity marker the relay had delivered (stale set read before the claims): " +
                    "${phone.world.ledger.calls}",
                KEPT,
                markerState(phone),
            )
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 236101)
        const val KEPT = "kept"
    }
}
