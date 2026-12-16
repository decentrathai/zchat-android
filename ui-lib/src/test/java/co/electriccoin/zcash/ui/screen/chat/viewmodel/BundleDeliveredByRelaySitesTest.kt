package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptKind
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.nostr.RelayCopyMarksApi
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.RelayIdentity.PEER
import co.electriccoin.zcash.ui.screen.chat.viewmodel.RelayIdentity.ourRelayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.RelayIdentity.repairAtChatOpen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 28, the two sites of `deliveredByRelay` that BundleSettleRunsOnceTest leaves out (SPEC draft 3.2 section 2.6
 * "Where deliveredByRelay is written"; ZC-2279, ZC-2289). The flag goes on the contact's standing BUNDLE ZBOOT entry before
 * the relay-copy mark is noted or removed, and a flag that is not written keeps the mark:
 * - `announceRotationOverNostr`: beside the marker write, before `noteRelayCopy` (GUARD: green at cb0aef535);
 * - the repair (`NostrChatBridge.repairRelayCopy`), on CONFIRMED and on RESENT_UNCONFIRMED: through a callback that runs
 *   before the mark is removed or replaced; a callback that answers false keeps the mark, so there is no moment in which the
 *   mark is gone and the flag is not written.
 *
 * Over [RelayIdentityChat] (a Tunnel chat with keys both ways and the contact's relay key known) with the in-memory ledger
 * twin of a [LedgerWorld] installed as `sendAttempts`, holding a LIVE KZ set whose ZBOOT entry names our current relay
 * identity. RED at cb0aef535 (ZC-2289): the repair writes no flag and removes or replaces the mark whatever the ledger
 * answers. Every key is made per run; every address is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BundleDeliveredByRelaySitesTest {
    private val sendScopes = SendHarnessScopes()
    private val net = IdentityRelayNet()
    private val old = ourRelayKey(0)
    private val rotated = ourRelayKey(1)

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        LedgerProcess.reset()
        net.install()
    }

    @After
    fun tearDown() {
        net.uninstall()
        RelayCopyMarksApi.unregister()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        LedgerProcess.reset()
    }

    /** A standing KZ set of [chat]'s contact, its ZBOOT entry naming [identity], in a ledger installed on [vm]. */
    private fun standingSet(
        chat: RelayIdentityChat,
        vm: ChatViewModel,
        identity: String,
    ): LedgerDouble {
        val world = LedgerWorld(PEER).also { it.scriptAccountHash(BundleChat.ACCOUNT) }
        world.install(vm)
        val stamp = System.currentTimeMillis() - 2 * 3_600_000L
        val txIds = listOf(SendAttemptHarness.txId(9_911))
        val kexKey =
            chat.prefs.ourKeys
                .getValue(PEER)
                .publicKey
        for ((kind, carried) in listOf(SendAttemptKind.KEX to kexKey, SendAttemptKind.ZBOOT to identity)) {
            world.ledger.put(
                BundleEntries.entry(
                    kind,
                    PEER,
                    carried,
                    ROW_ID,
                    stamp,
                    "KZ",
                    state = SendAttemptState.LIVE,
                    txIds = txIds,
                    expiry = 3_000_120L,
                ),
            )
        }
        return world.ledger
    }

    private fun zbootEntry(ledger: LedgerDouble): EntryView? = ledger.all().firstOrNull { BundleEntries.isBundle(it) && it.kind == "ZBOOT" }

    private fun RelayIdentityChat.marksOrFail() {
        assertTrue("fixture: this build keeps no relay-copy marks", registerMarks())
    }

    @Test
    fun `the rotation announce writes deliveredByRelay on the standing bundle ZBOOT entry before it notes the mark`() =
        runBlocking {
            val chat = RelayIdentityChat().apply { marksOrFail() }
            chat.prefs.sentNostrBoot[PEER] = old
            net.answer = Triple(0, "rumor-rot", 1)
            val vm = chat.viewModel()
            val ledger = standingSet(chat, vm, identity = old)
            var markWhenFlagged: String? = "the flag was never written"
            ledger.afterMethod("markDeliveredByRelay") { markWhenFlagged = chat.marks.rumorId(chat.slot()) }

            vm.rotateNostrIdentity()
            awaitIdle(vm)

            assertEquals("fixture: one announce", 1, net.published.size)
            val zboot = zbootEntry(ledger)
            assertNotNull("the announce deleted the bundle ZBOOT entry", zboot)
            assertTrue("the announce did not write deliveredByRelay on the bundle ZBOOT entry", BundleEntries.deliveredByRelay(zboot!!))
            assertEquals("deliveredByRelay was written after the relay-copy mark was noted", "", markWhenFlagged)
            assertEquals("rumor-rot", chat.marks.rumorId(chat.slot()))
        }

    @Test
    fun `the rotation announce whose flag write is refused keeps the mark`() =
        runBlocking {
            val chat = RelayIdentityChat().apply { marksOrFail() }
            chat.prefs.sentNostrBoot[PEER] = old
            net.answer = Triple(0, "rumor-rot-refused", 1)
            val vm = chat.viewModel()
            val ledger = standingSet(chat, vm, identity = old)
            ledger.beforeMethod("markDeliveredByRelay") { throw IllegalStateException("synthetic: the ledger refused the flag") }

            vm.rotateNostrIdentity()
            awaitIdle(vm)

            assertEquals("fixture: one announce", 1, net.published.size)
            assertEquals("a refused flag write noted the mark, so nothing repairs the identity", "", chat.marks.rumorId(chat.slot()))
            assertEquals("the kept mark does not name the new key", rotated, chat.marks.extra(chat.slot()))
        }

    /** The repair of a begun mark of our current identity, its publish answered [answer]; returns the mark it left. */
    private suspend fun repair(
        answer: Triple<Int, String, Int>,
        refuseFlag: Boolean,
    ): Triple<RelayIdentityChat, LedgerDouble, String?> {
        val chat = RelayIdentityChat().apply { marksOrFail() }
        chat.prefs.sentNostrBoot[PEER] = old
        val begun = "|${System.currentTimeMillis() - 5 * 60_000L}|$old"
        chat.marks.map[chat.slot()] = begun
        net.answer = answer
        val vm = chat.viewModel()
        val ledger = standingSet(chat, vm, identity = old)
        var markWhenFlagged: String? = "the flag was never written"
        ledger.afterMethod("markDeliveredByRelay") { markWhenFlagged = chat.marks.map[chat.slot()] }
        if (refuseFlag) {
            ledger.beforeMethod("markDeliveredByRelay") { throw IllegalStateException("synthetic: the ledger refused the flag") }
        }

        repairAtChatOpen(vm)
        awaitIdle(vm)

        assertEquals("fixture: the repair published our identity once", 1, net.published.size)
        if (!refuseFlag) assertEquals("deliveredByRelay was not written while the begun mark still stood", begun, markWhenFlagged)
        return Triple(chat, ledger, begun)
    }

    @Test
    fun `a repair a shared relay confirmed writes deliveredByRelay before it removes the mark`() =
        runBlocking {
            val (_, ledger, _) = repair(Triple(1, "rumor-repair", 1), refuseFlag = false)
            val zboot = zbootEntry(ledger)
            assertNotNull("the repair deleted the bundle ZBOOT entry", zboot)
            assertTrue("the repair did not write deliveredByRelay on the bundle ZBOOT entry", BundleEntries.deliveredByRelay(zboot!!))
        }

    @Test
    fun `a repair only a public relay took writes deliveredByRelay before it replaces the mark`() =
        runBlocking {
            val (_, ledger, _) = repair(Triple(0, "rumor-repair-public", 1), refuseFlag = false)
            val zboot = zbootEntry(ledger)
            assertNotNull("the repair deleted the bundle ZBOOT entry", zboot)
            assertTrue("the repair did not write deliveredByRelay on the bundle ZBOOT entry", BundleEntries.deliveredByRelay(zboot!!))
        }

    @Test
    fun `a repair whose flag write is refused keeps the mark as it was`() =
        runBlocking {
            for (answer in listOf(Triple(1, "rumor-repair", 1), Triple(0, "rumor-repair-public", 1))) {
                LedgerProcess.reset()
                net.published.clear()
                val (chat, _, begun) = repair(answer, refuseFlag = true)
                assertEquals(
                    "the repair (${answer.second}) removed or replaced the mark although deliveredByRelay was not written",
                    begun,
                    chat.marks.map[chat.slot()],
                )
                RelayCopyMarksApi.unregister()
            }
        }

    private companion object {
        const val ROW_ID = "pending_zc1274_relay_sites"
    }
}
