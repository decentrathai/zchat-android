package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.QuotedChatSetup
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.KEX
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.LEG
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.ZBOOT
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
 * ZC-2254 (high; Fable and GPT follow-up review of 03106e31e) — a stale `attemptProcessId` does not make a deleted row
 * one that "went out".
 *
 * At 03106e31e `owningRowDeleted` keeps a row's setup when `submittedTxIds` is not empty or `attemptProcessId` is set.
 * keepUnsubmittedFailure, parkRowForFunds and the Retry claim clear or rewrite only `submitStartedAtMillis`, so an attempt
 * that stored nothing leaves its process id behind. Such a row the user deletes still owns its covered legs and its ZBOOT
 * allowance, and they are paid.
 * - A: an in-chat first message owns the ZBOOT allowance; its submit started and stored nothing, so the row stands
 *   FAILED with no submit marker and a stale process id. The user deletes it and the allowance's withdraw is not saved
 *   (the row stays, stopped). After a restart the contact answers: no ZBOOT may be paid.
 * - B: the ZC-2243 state (a Retry's covered legs owned by a row the dead claim left SENDING with its marker), with a stale
 *   process id beside the marker; the user deletes it: no covered KEX on a block.
 * Guards: A without a process id pays no ZBOOT (ZC-2216, green); a row that really went out keeps its ZBOOT
 * (CoveredSetupOwnerKeepsLegitimateSpendsTest 3, unchanged).
 *
 * The rows are seeded as those writers leave them. Real ChatViewModel over [OneDecisionWorld] with the ZC-2160
 * tombstones ([Tombstones]); everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StaleAttemptProcessIdKeepsNoDeletedRowSetupTest {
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
    fun `A - a deleted first message with a stale process id pays no ZBOOT once the contact answers`() =
        runBlocking { allowanceOfADeletedRowPaysNothing(processId = STALE_PROCESS, peerSeed = PEER_SEED) }

    @Test
    fun `guard - A without a process id pays no ZBOOT once the contact answers`() =
        runBlocking { allowanceOfADeletedRowPaysNothing(processId = null, peerSeed = PEER_SEED + 1) }

    @Test
    fun `B - a deleted retried row with a stale process id beside its claim marker pays no covered KEX on a block`() =
        runBlocking {
            val world = tunnelWorld(PEER_SEED + 2)
            val x = OwnedCoveredLegChat.selectedKey(world)
            world.store.setQuotedChatSetup(
                world.peer,
                QuotedChatSetup(kex = LEG, message = MESSAGE_LEG, account = x, ownerRow = ROW).encode(),
            )
            world.chat.prefs.addPendingMessage(
                row(world, x).copy(
                    isPending = true,
                    status = MessageStatus.SENDING.name,
                    submitStartedAtMillis = System.currentTimeMillis() - AGE_MS,
                    attemptProcessId = STALE_PROCESS,
                ),
            )
            val vm = world.chatScreen()
            val tombs = Tombstones()
            vm.overTombstones(tombs)
            vm.hideMessage(ROW)
            assertTrue("fixture: the delete wrote no tombstone", ROW in tombs.ids)
            repeat(BLOCKS) {
                world.funds.block(vm)
                world.funds.paymentsSettled()
            }
            val paid = kinds(world)
            val state = "paid: $paid; legs on disk: ${world.store.getQuotedChatSetup(world.peer) != null}"
            assertEquals("a covered KEX was paid for a deleted row whose process id is stale ($state)", 0, paid.count { it == KEX })
            assertEquals("something was paid for a deleted row whose process id is stale ($state)", 0, world.submits())
        }

    private suspend fun allowanceOfADeletedRowPaysNothing(
        processId: String?,
        peerSeed: Int,
    ) {
        val world = tunnelWorld(peerSeed)
        val x = OwnedCoveredLegChat.selectedKey(world)
        // The allowance the in-chat first message's send granted for its row (takeUnsentZbootQuote's grant order).
        assertTrue("fixture: the allowance's account was not stored", world.store.setZbootQuotedAccount(world.peer, x))
        assertTrue("fixture: the allowance's row was not stored", world.store.setZbootQuotedRow(world.peer, ROW))
        assertTrue("fixture: the allowance was not stored", world.store.setZbootQuoted(world.peer, true))
        // Our KEX went first (the message owed it): our key for this contact is held and the bootstrap marked sent.
        val ours = E2EEncryption.generateKeyPair()
        world.store.setE2EOurKeys(world.peer, ours.publicKey, ours.privateKey)
        world.store.setOwnBootSent(world.peer, true)
        // Its submit started and stored nothing: kept FAILED, the marker cleared, the process id left.
        world.chat.prefs.addPendingMessage(
            row(world, x).copy(
                isPending = false,
                status = MessageStatus.FAILED.name,
                failureReason = ChatSendCopy.STORAGE_PAUSED_PAID_STEP,
                attemptProcessId = processId,
            ),
        )
        val vm = world.chatScreen()
        val tombs = Tombstones()
        vm.overTombstones(tombs)
        world.memory.answers["setZbootQuoted"] = false
        world.memory.answers["setZbootQuotedRow"] = false
        world.memory.answers["setQuotedChatSetup"] = false
        vm.hideMessage(ROW)
        listOf("setZbootQuoted", "setZbootQuotedRow", "setQuotedChatSetup").forEach { world.memory.answers.remove(it) }
        assertTrue("fixture: the delete wrote no tombstone", ROW in tombs.ids)
        assertTrue("fixture: the allowance's withdraw was saved", world.store.isZbootQuoted(world.peer))
        // The next process: the contact answers.
        OwnedCoveredLegChat.forgetProcessZbootMemory()
        val after = world.funds.restart(vm)
        PaymentHarness.setField(after, "zchatPreferences", world.store)
        PaymentHarness.setField(after, "accountDataSource", world.accounts)
        canHideMessages(after)
        after.overTombstones(tombs)
        world.fundsConfirmed()
        // The contact answers: their words lift the setup mark the delete wrote (ZC-1366, as the relay text of
        // CoveredSetupOfADeletedRowIsNeverPaidTest does), and their key answer completes the exchange.
        val marked = world.store.isAutomaticSetupWithdrawn(world.peer)
        if (marked) world.store.setAutomaticSetupWithdrawn(world.peer, false)
        world.contactAnswered()
        world.openChat(after)
        world.funds.paymentsSettled()
        repeat(BLOCKS) {
            world.funds.block(after)
            world.funds.paymentsSettled()
        }
        val paid = kinds(world)
        val state = "process id ${if (processId == null) "none" else "stale"}; setup mark lifted: $marked; paid: $paid"
        assertEquals("the ZBOOT allowance of a first message the user deleted was paid ($state)", 0, paid.count { it == ZBOOT })
    }

    private fun tunnelWorld(peerSeed: Int): OneDecisionWorld {
        val world = OneDecisionWorld(peer = SyntheticUnifiedAddress.mainnet(seed = peerSeed))
        world.memory.consent = false
        world.memory.answers["getQuotedChatSetupPeers"] = setOf(world.peer)
        world.chat.fixture.mode = ConversationMode.TUNNEL
        world.fundsConfirmed()
        return world
    }

    private fun row(
        world: OneDecisionWorld,
        accountKey: String,
    ) = ZchatPreferences.PendingMessageData(
        id = ROW,
        text = OneDecisionWorld.FIRST_WORDS,
        timestampMillis = System.currentTimeMillis() - AGE_MS,
        peerAddress = world.peer,
        isOutgoing = true,
        sendAmountZatoshi = 1_000L,
        submitTracked = true,
        acceptedPriceZatoshi = ACCEPTED,
        acceptedAccountKey = accountKey,
    )

    private companion object {
        const val PEER_SEED = 22_540
        const val ROW = "pending_synthetic_zc2254_row"
        const val STALE_PROCESS = "synthetic-process-of-a-void-attempt"
        const val MESSAGE_LEG = 18_000L
        const val ACCEPTED = 52_000L
        const val AGE_MS = 600_000L
        const val BLOCKS = 3
    }
}
