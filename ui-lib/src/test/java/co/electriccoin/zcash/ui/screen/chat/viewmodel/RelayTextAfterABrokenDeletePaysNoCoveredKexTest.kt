package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.nostr.NostrInboxManager
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import co.electriccoin.zcash.ui.screen.chat.viewmodel.RelayKeyBinding.relayKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URLDecoder
import java.util.Base64

/**
 * ZC-2192 (register, medium, money; Fable's re-review of ee5a60d3d..73552a5d3) — a completed Delete of a waiting first
 * message withdraws what its question covered (withdrawKexOwedOnlyFor: the owed mark, the quoted ZBOOT and the covered
 * legs). The stop a block resumes for a tombstoned row (endTombstonedWaitingRow) writes only the setup-withdrawn mark, so
 * the covered KEX leg stays on disk, held back by that mark alone.
 *
 * The path: New Chat in Tunnel, Pay while the funds confirm (a waiting row that owns a covered KEX leg and a ZBOOT leg);
 * the Delete dies right after its tombstone. After the restart a block ends the row and withdraws the setup. The contact,
 * whose relay key this phone holds (a contact code), then writes over the relays: observeNostrInbound lifts the withdrawn
 * mark (ZC-1366, userStartsSetupAgain), and no Accept hold stands (no key exchange arrived). The next blocks pay our KEX
 * on the deleted message's covered leg (payCoveredKeyExchange), with no tap and no question.
 *
 * Wanted: no KEX is paid, before or after the relay text. Control: the same path after a Delete whose every write was
 * saved pays none either.
 *
 * Not pinned here: an authenticated on-chain message (the history pass's lift) needs a ratchet root, which only a completed
 * key exchange gives, and payCoveredKeyExchange pays nothing once the exchange is complete.
 *
 * Real ZchatComposeVM and ChatViewModel over [OneDecisionWorld], [Tombstones] and [ProcessDeath]; the relay text goes
 * through the real bridge (NostrChatBridge.dispatch) to the screen's real inbound reader. Every address, key, event id and
 * txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RelayTextAfterABrokenDeletePaysNoCoveredKexTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val STORE_MARK_ROW_DELETED = "markPendingRowDeleted"
        const val BLOCKS = 3
        const val LEG = 17_000L
        const val PEER_SEED = 21_920
        const val RELAY_KEY_SEED = 2_192
        const val RELAY_TEXT = "synthetic relay words the contact wrote"
        const val KEX = "KEX"
        const val OTHER = "other"
        const val WAIT_MS = 2_000L
        const val POLL_MS = 20L
    }

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        NostrChatBridge.unregisterChatNotifier()
        NostrChatBridge.unregisterPublisher()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        LiveSenders.resetForTest()
    }

    @Test
    fun `after a delete that died at its tombstone, a relay text from the contact leads to no KEX on the deleted message's leg`() =
        runBlocking {
            val (world, vm) = deletedWaitingRowWithCoveredLegs(dieAfterTombstone = true)
            assertNoKexAfterTheContactsRelayText(world, vm, "the delete died right after its tombstone")
        }

    @Test
    fun `control - after a completed delete, the same relay text leads to no KEX`() =
        runBlocking {
            val (world, vm) = deletedWaitingRowWithCoveredLegs(dieAfterTombstone = false)
            assertNoKexAfterTheContactsRelayText(world, vm, "control: every write of the delete was saved")
        }

    /** New Chat in Tunnel, Pay while the funds confirm, covered legs on disk, Delete; then the restart and two blocks. */
    private suspend fun deletedWaitingRowWithCoveredLegs(dieAfterTombstone: Boolean): Pair<OneDecisionWorld, ChatViewModel> {
        // A valid mainnet-shaped address, as the contact's relay text names it.
        val world = OneDecisionWorld(peer = SyntheticUnifiedAddress.mainnet(seed = PEER_SEED))
        world.memory.answers["getQuotedChatSetupPeers"] = setOf(world.peer)
        world.fundsStillConfirming()
        val form = world.newChatIn(ConversationMode.TUNNEL)
        world.tap(form)
        world.pay(form)
        val row = world.funds.row()
        assertNotNull("fixture: Pay saved no waiting row", row)
        assertEquals("fixture: Pay paid while the funds confirm", 0, world.submits())
        // ZC-2216 Rev 2 (R1): the legs and the allowance name the waiting row they were quoted for, as the fixed writers
        // write them; ownerless ones read as today's behaviour (no owner check).
        val owner = row?.id.orEmpty()
        world.store.setQuotedChatSetup(world.peer, OwnedQuotedSetup.legs(kex = LEG, zboot = LEG, ownerRow = owner))
        OwnedQuotedSetup.writeAllowanceRow(world.store, world.peer, owner)
        world.store.setZbootQuoted(world.peer, true)
        val tombs = Tombstones()
        val vm = world.chatScreen().overTombstones(tombs)
        if (dieAfterTombstone) {
            val death = ProcessDeath().apply { dieAfter += STORE_MARK_ROW_DELETED }
            vm.overProcessDeath(death)
            runCatching { vm.hideMessage(row!!.id) }
            assertTrue("fixture: the delete did not reach its tombstone", death.died)
            assertTrue("fixture: the row is not on disk waiting after the death", world.funds.isWaiting(row!!.id))
        } else {
            vm.hideMessage(row!!.id)
        }
        val after = world.funds.restart(vm)
        PaymentHarness.setField(after, "zchatPreferences", world.store)
        PaymentHarness.setField(after, "accountDataSource", world.accounts)
        canHideMessages(after)
        after.overTombstones(tombs)
        world.fundsConfirmed()
        repeat(2) {
            world.funds.block(after)
            world.funds.paymentsSettled()
        }
        assertEquals("fixture: a block paid before the contact wrote", 0, world.submits())
        assertFalse("fixture: the deleted row still waits after the blocks", world.funds.isWaiting(row.id))
        assertTrue("fixture: the setup is not withdrawn", world.store.isAutomaticSetupWithdrawn(world.peer))
        return world to after
    }

    private suspend fun assertNoKexAfterTheContactsRelayText(
        world: OneDecisionWorld,
        vm: ChatViewModel,
        why: String,
    ) {
        val legsBefore = world.store.getQuotedChatSetup(world.peer)
        // The contact's relay key, as a contact code leaves it: their relay texts are attributed to them.
        val key = relayKey(RELAY_KEY_SEED)
        world.memory.answers["findPeerByNostrPubkey"] = world.peer
        world.memory.answers["getPeerNostrPubkey"] = key
        // The reply-reference markers the inbound text path reads (field initialisers do not run on this allocation).
        AutoSpendVm.setField(vm, "replyRefSentinel", '\u0001')
        AutoSpendVm.setField(vm, "replyRefPrefix", "\u0001RPL:")
        AutoSpendVm.setField(vm, "replyPreviewSep", '\u001f')
        RelayKeyChatScreen.start(vm, "observeNostrInbound")
        NostrChatBridge.dispatch(
            NostrInboxManager.InboundDm(
                senderPubkeyHex = key,
                content = RELAY_TEXT,
                createdAtSec = System.currentTimeMillis() / 1000,
                eventId = "synthetic-zc2192-relay-event",
                rumorId = "synthetic-zc2192-relay-rumor",
            ),
            storeOf(vm),
        )
        withTimeoutOrNull(WAIT_MS) { while (world.store.isAutomaticSetupWithdrawn(world.peer)) delay(POLL_MS) }
        assertFalse(
            "fixture: the contact's relay text did not lift the setup-withdrawn mark ($why)",
            world.store.isAutomaticSetupWithdrawn(world.peer),
        )
        assertFalse("fixture: a key exchange request is held for Accept", vm.isInboundKexAwaitingAccept(world.peer))
        repeat(BLOCKS) {
            world.funds.block(vm)
            world.funds.paymentsSettled()
        }
        val paid = kinds(world)
        assertEquals(
            "after the contact's relay text a KEX was paid on the covered leg of the first message the user deleted " +
                "($why; paid: $paid; covered legs on disk before the text: $legsBefore, now: " +
                "${world.store.getQuotedChatSetup(world.peer)})",
            0,
            paid.count { it == KEX },
        )
    }

    /** What each submit paid for, in order: a KEX, or anything else. */
    private fun kinds(world: OneDecisionWorld): List<String> =
        world.wallet.paid.toList().map { (uri, _) ->
            if (memosOf(uri).any { ZMSGProtocol.isKEXMessage(it) }) KEX else OTHER
        }

    private fun memosOf(uri: String): List<String> =
        Regex("""[?&]memo(?:\.\d+)?=([A-Za-z0-9_%=-]+)""")
            .findAll(uri)
            .mapNotNull { m ->
                runCatching {
                    val raw = URLDecoder.decode(m.groupValues[1], "UTF-8").trimEnd('=')
                    String(Base64.getUrlDecoder().decode(raw), Charsets.UTF_8)
                }.getOrNull()
            }.toList()
}
