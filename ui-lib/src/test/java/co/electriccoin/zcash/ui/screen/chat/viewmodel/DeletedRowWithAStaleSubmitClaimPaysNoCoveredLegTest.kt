package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.QuotedChatSetup
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.KEX
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.LEG
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.kinds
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

/**
 * ZC-2243 (high; Fable review of 8f4350183) — a retried row that died with its Retry claim's submit marker and that the
 * user then deletes pays no covered leg.
 *
 * Retry's Pay writes the covered legs owned by row R; the process dies inside the run before the KEX is paid. After the
 * restart R is on disk as SENDING with the claim's `submitStartedAtMillis` (no attemptProcessId, no txids), and the chat
 * shows it FAILED. The user deletes it: the Delete writes the tombstone and the hide and returns early (the row may have
 * gone out, so it withdraws nothing), and at 8f4350183 `owningRowDeleted` reads `submitStartedAtMillis != null -> false`
 * ("not deleted"): the next block (payCoveredKeyExchange) or chat open pays the covered KEX for the deleted row.
 * Wanted (money-path rule 2): a row the user deleted whose submit never handed anything to the network (no txid, no
 * attempt of a live process) owns no covered leg that pays. A sent-then-deleted row keeps its ZBOOT
 * (CoveredSetupOwnerKeepsLegitimateSpendsTest 3, unchanged).
 *
 * The state after the restart is seeded as the Retry writer and the claim leave it. Real ChatViewModel over
 * [OneDecisionWorld], with the ZC-2160 tombstones ([Tombstones]); everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeletedRowWithAStaleSubmitClaimPaysNoCoveredLegTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        OwnedCoveredLegChat.forgetProcessZbootMemory()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        OwnedCoveredLegChat.forgetProcessZbootMemory()
        LiveSenders.resetForTest()
    }

    @Test
    fun `a deleted retried row left SENDING by a dead claim pays no covered KEX on a block`() =
        runBlocking { deletedPaysNothing(chatOpen = false, peerSeed = PEER_SEED) }

    @Test
    fun `a deleted retried row left SENDING by a dead claim pays no covered KEX on a chat open`() =
        runBlocking { deletedPaysNothing(chatOpen = true, peerSeed = PEER_SEED + 1) }

    private suspend fun deletedPaysNothing(
        chatOpen: Boolean,
        peerSeed: Int,
    ) {
        val world = OneDecisionWorld(peer = SyntheticUnifiedAddress.mainnet(seed = peerSeed))
        world.memory.consent = false
        world.memory.answers["getQuotedChatSetupPeers"] = setOf(world.peer)
        world.chat.fixture.mode = ConversationMode.TUNNEL
        world.fundsConfirmed()
        val x = OwnedCoveredLegChat.selectedKey(world)
        // What the Retry's Pay wrote (CVM:19523) and what its claim left on the row when the process died.
        world.store.setQuotedChatSetup(
            world.peer,
            QuotedChatSetup(kex = LEG, message = MESSAGE_LEG, account = x, ownerRow = ROW).encode(),
        )
        world.chat.prefs.addPendingMessage(
            ZchatPreferences.PendingMessageData(
                id = ROW,
                text = OneDecisionWorld.FIRST_WORDS,
                timestampMillis = System.currentTimeMillis() - AGE_MS,
                peerAddress = world.peer,
                isOutgoing = true,
                isPending = true,
                status = MessageStatus.SENDING.name,
                sendAmountZatoshi = 1_000L,
                submitTracked = true,
                submitStartedAtMillis = System.currentTimeMillis() - AGE_MS,
                acceptedPriceZatoshi = ACCEPTED,
                acceptedAccountKey = x,
            ),
        )
        // The next process.
        val vm = world.chatScreen()
        val tombs = Tombstones()
        vm.overTombstones(tombs)
        vm.hideMessage(ROW)
        val stored =
            world.chat.prefs
                .getPendingMessages()
                .firstOrNull { it.id == ROW }
        val atDelete =
            stored?.let {
                "status ${it.status}, submit started ${it.submitStartedAtMillis != null}, txids ${it.submittedTxIds.size}, " +
                    "process ${it.attemptProcessId != null}"
            } ?: "gone"
        assertTrue("fixture: the delete wrote no tombstone (the row: $atDelete)", ROW in tombs.ids)
        val legs = world.store.getQuotedChatSetup(world.peer)
        if (chatOpen) {
            OwnedCoveredLegChat.openChat(world, vm)
        }
        repeat(BLOCKS) {
            world.funds.block(vm)
            world.funds.paymentsSettled()
        }
        val paid = kinds(world)
        val state =
            "${if (chatOpen) "chat open and blocks" else "blocks"}; paid: $paid; the row after the delete: $atDelete; " +
                "legs at the delete: ${legs != null}, now: ${world.store.getQuotedChatSetup(world.peer) != null}"
        assertEquals("a covered KEX was paid for the retried row the user deleted ($state)", 0, paid.count { it == KEX })
        assertEquals("something was paid for the retried row the user deleted ($state)", 0, world.submits())
    }

    private companion object {
        const val PEER_SEED = 22_430
        const val ROW = "pending_synthetic_zc2243_retried"
        const val MESSAGE_LEG = 18_000L
        const val ACCEPTED = 52_000L
        const val AGE_MS = 600_000L
        const val BLOCKS = 3
    }
}
