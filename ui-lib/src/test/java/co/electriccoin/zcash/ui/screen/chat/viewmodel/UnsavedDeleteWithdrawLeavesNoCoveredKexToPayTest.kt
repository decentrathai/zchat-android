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
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Modifier
import java.net.URLDecoder
import java.util.Base64

/**
 * ZC-2216 (register; Fable's review of fix/2131-money at 3e1395f2f, money P2) — ZC-2192 made the resumed stop of a
 * tombstoned row write the whole withdraw a completed Delete writes (the owed mark, the quoted ZBOOT, the covered legs).
 * Two Delete branches still leave the covered legs on disk, held back by the setup-withdrawn mark alone:
 * - the hide's commit is not saved (cancelKexOwedOnlyForDeletedRow, `!hideSaved`): the row is rewritten as a stopped
 *   row and only the setup mark is written;
 * - the hide is saved and the Delete completes, but the withdraw of the quoted ZBOOT and the covered legs is not saved:
 *   the Delete judges itself done by the owed mark alone (withdrawKexOwedOnlyFor answers only that), and removes the row.
 *
 * In both, after a restart the contact, whose relay key this phone holds, writes over the relays: observeNostrInbound
 * lifts the setup mark (ZC-1366), no Accept hold stands, and the next blocks pay our KEX on the deleted message's
 * covered leg (payCoveredKeyExchange), with no tap and no question.
 *
 * Wanted: no KEX is paid, through the blocks, the relay text and the blocks after it. Control: the same path after a
 * Delete whose every write was saved.
 *
 * The same path as RelayTextAfterABrokenDeletePaysNoCoveredKexTest (ZC-2192). A write "not saved" here leaves the disk as it
 * was; a restart is a new process: its process-wide memory of unsaved ZBOOT withdrawals is gone. Real ZchatComposeVM and
 * ChatViewModel over [OneDecisionWorld] and [Tombstones]; every address, key, event id and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UnsavedDeleteWithdrawLeavesNoCoveredKexToPayTest {
    private val sendScopes = SendHarnessScopes()

    private enum class Fault { NONE, HIDE_NOT_SAVED, LEG_WITHDRAW_NOT_SAVED }

    private companion object {
        const val BLOCKS = 3
        const val LEG = 17_000L
        const val PEER_SEED = 22_160
        const val RELAY_KEY_SEED = 2_216
        const val RELAY_TEXT = "synthetic relay words the contact wrote"
        const val KEX = "KEX"
        const val OTHER = "other"
        const val WAIT_MS = 2_000L
        const val POLL_MS = 20L

        /** What a new process no longer holds: the ZBOOT withdrawals this one could not save. */
        fun forgetProcessZbootMemory() {
            for (name in listOf("unsavedZbootWithdrawals", "unsentZbootQuotes")) {
                val field =
                    ChatViewModel::class.java.declaredFields.firstOrNull { it.name == name && Modifier.isStatic(it.modifiers) }
                        ?: continue
                field.isAccessible = true
                (field.get(null) as? MutableCollection<*>)?.clear()
                (field.get(null) as? MutableMap<*, *>)?.clear()
            }
        }
    }

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        forgetProcessZbootMemory()
        NostrChatBridge.unregisterChatNotifier()
        NostrChatBridge.unregisterPublisher()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        forgetProcessZbootMemory()
        LiveSenders.resetForTest()
    }

    @Test
    fun `a delete whose hide is not saved leaves no covered KEX for the contact's relay text to pay`() =
        runBlocking {
            val (world, vm) = deletedWaitingRowWithCoveredLegs(Fault.HIDE_NOT_SAVED)
            assertNoKexAfterTheContactsRelayText(world, vm, "the delete's hide was not saved")
        }

    @Test
    fun `a completed delete whose ZBOOT and covered-leg withdraw is not saved leaves no covered KEX to pay`() =
        runBlocking {
            val (world, vm) = deletedWaitingRowWithCoveredLegs(Fault.LEG_WITHDRAW_NOT_SAVED)
            assertNoKexAfterTheContactsRelayText(world, vm, "the delete's ZBOOT and covered-leg withdraw was not saved")
        }

    @Test
    fun `control - a delete with every write saved leaves no covered KEX to pay`() =
        runBlocking {
            val (world, vm) = deletedWaitingRowWithCoveredLegs(Fault.NONE)
            assertNoKexAfterTheContactsRelayText(world, vm, "control: every write of the delete was saved")
        }

    /** New Chat in Tunnel, Pay while the funds confirm, covered legs on disk, Delete under [fault]; restart and two blocks. */
    private suspend fun deletedWaitingRowWithCoveredLegs(fault: Fault): Pair<OneDecisionWorld, ChatViewModel> {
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
        val notSaved =
            when (fault) {
                Fault.NONE -> emptyList()
                Fault.HIDE_NOT_SAVED -> listOf("hideMessage")
                Fault.LEG_WITHDRAW_NOT_SAVED -> listOf("setQuotedChatSetup", "setZbootQuoted")
            }
        notSaved.forEach { world.memory.answers[it] = false }
        vm.hideMessage(row!!.id)
        notSaved.forEach { world.memory.answers.remove(it) }
        // ZC-2216 Rev 2 (§3): an unsaved hide now withdraws the legs; only an unsaved leg withdraw leaves them on disk.
        if (fault == Fault.LEG_WITHDRAW_NOT_SAVED) {
            assertNotNull("fixture: the covered legs left the disk", world.store.getQuotedChatSetup(world.peer))
        }
        val after = world.funds.restart(vm)
        forgetProcessZbootMemory()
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
        return world to after
    }

    private suspend fun assertNoKexAfterTheContactsRelayText(
        world: OneDecisionWorld,
        vm: ChatViewModel,
        why: String,
    ) {
        val legsBefore = world.store.getQuotedChatSetup(world.peer)
        val withdrawnBefore = world.store.isAutomaticSetupWithdrawn(world.peer)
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
                eventId = "synthetic-zc2216-relay-event",
                rumorId = "synthetic-zc2216-relay-rumor",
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
                "($why; paid: $paid; before the text: covered legs $legsBefore, setup withdrawn $withdrawnBefore; " +
                "covered legs now: ${world.store.getQuotedChatSetup(world.peer)})",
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
