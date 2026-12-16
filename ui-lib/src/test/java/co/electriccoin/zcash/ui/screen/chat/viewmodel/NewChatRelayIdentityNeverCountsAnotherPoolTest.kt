package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.model.NetworkUpgradeTestApi
import co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_ORCHARD
import co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_SAPLING
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.SeedDerivedE2EKeyProvider
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.ZchatComposeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-2789 (Fable review of dd260eee8, finding 1, P1 money): the ZC-2787 relay-leg probe
 * (`CreateChunkedMessageProposalUseCase.relayLegFromUntouchedNotes`) accepts any `PlanProbe.Built` without reading its
 * pool or shape. A wallet with one Ironwood note of 40,000 and an unmoved Orchard or Sapling old balance of 70,000:
 * key exchange and message are paid from Ironwood and leave 6,000, too little for the relay identity; the extra probe
 * (relay plus the 40,000 again) cannot be paid from Ironwood, so SDK 3.0.0 builds it from the old pool and the check
 * says Fundable. New Chat then asks 51,000 and Pay writes a ZBOOT allowance; the real ZBOOT is Ironwood-only and refused
 * at the send door (ProposalDataSource), so the allowance stands and pays 17,000 later without a question.
 *
 * New Chat must never count a note from another pool, or a note it cannot name (no txid or index), toward the relay
 * identity: refusing with a reason, or asking only what Ironwood pays and writing no ZBOOT allowance, both pass.
 *
 * Also Fable's untested cases: [40,000, 16,999] (short) and [40,000, 19,000] (dust change) are refused.
 * Controls (ZC-2959, the one-transaction Tunnel first contact): Ironwood [40,000, 100,000] and one note at 40,000 are asked
 * the one transaction within the wallet and pay nothing before history is read; one note at 30,000 is still refused.
 * Real ZchatComposeVM over [NewChatBundleWorld]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NewChatRelayIdentityNeverCountsAnotherPoolTest {
    private val worlds = mutableListOf<NewChatBundleWorld>()

    @Before
    fun setUp() {
        NetworkUpgradeTestApi.resetIfPresent()
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        worlds.forEach { it.close() }
        Dispatchers.resetMain()
        NetworkUpgradeTestApi.resetIfPresent()
    }

    @Test
    fun `Ironwood 40,000 and an Orchard old balance of 70,000 never get the relay identity quoted or allowed`() =
        runBlocking {
            assertNoRelayIdentityFromIronwood(
                NewChatBundleWorld(listOf(SMALL_NOTE), oldNotes = listOf(OLD_BALANCE), oldPool = PROPOSAL_POOL_ORCHARD).kept(),
            )
        }

    @Test
    fun `Ironwood 40,000 and a Sapling old balance of 70,000 never get the relay identity quoted or allowed`() =
        runBlocking {
            assertNoRelayIdentityFromIronwood(
                NewChatBundleWorld(listOf(SMALL_NOTE), oldNotes = listOf(OLD_BALANCE), oldPool = PROPOSAL_POOL_SAPLING).kept(),
            )
        }

    @Test
    fun `a relay probe whose inputs have no txid or index is not counted`() =
        runBlocking {
            val world = NewChatBundleWorld(listOf(SMALL_NOTE, LARGE_NOTE)).kept()
            // Only the relay request carries the spent notes on its peer output (41,000); the two legs read normally.
            world.proposals.unreadableInputs = { amounts -> amounts.firstOrNull()?.let { it > SMALL_NOTE } == true }
            assertNoRelayIdentityFromIronwood(world)
        }

    @Test
    fun `notes 40,000 and 16,999 are short of the relay identity and never get it quoted or allowed`() =
        runBlocking { assertNoRelayIdentityFromIronwood(NewChatBundleWorld(listOf(SMALL_NOTE, 16_999L)).kept()) }

    @Test
    fun `notes 40,000 and 19,000 leave dust change and never get the relay identity quoted or allowed`() =
        runBlocking { assertNoRelayIdentityFromIronwood(NewChatBundleWorld(listOf(SMALL_NOTE, 19_000L)).kept()) }

    // ZC-2959: a Tunnel first contact before its own history is read is asked as the one transaction and waits; the
    // classic three legs (51,000) are no longer asked there, so the controls hold that question to the wallet instead.

    @Test
    fun `control - Ironwood notes 40,000 and 100,000 are asked the one transaction with the relay identity and pay nothing yet`() =
        runBlocking {
            val world = NewChatBundleWorld(listOf(SMALL_NOTE, LARGE_NOTE)).kept()
            historyNotRead()
            val vm = world.typed(ConversationMode.TUNNEL)
            world.tap(vm)
            val asked = TunnelFirstContactWaitsForHistory.requireAsked(vm, world.proposals.notes.sum())
            NewChatPriceQuestion.pay(vm)
            world.settle(vm)
            TunnelFirstContactWaitsForHistory.assertWaited(world, asked)
        }

    @Test
    fun `control - one Ironwood note at 40,000 is asked at most what it holds and pays nothing yet`() =
        runBlocking {
            // At 40,000 the three classic legs (51,000) were refused (ZC-2782); the one transaction fits the note.
            val world = NewChatBundleWorld(listOf(SMALL_NOTE)).kept()
            historyNotRead()
            val vm = world.typed(ConversationMode.TUNNEL)
            world.tap(vm)
            val asked = TunnelFirstContactWaitsForHistory.requireAsked(vm, SMALL_NOTE)
            NewChatPriceQuestion.pay(vm)
            world.settle(vm)
            TunnelFirstContactWaitsForHistory.assertWaited(world, asked)
        }

    @Test
    fun `control - one Ironwood note at 30,000, whose one transaction leaves dust, is still refused with a reason`() =
        runBlocking {
            val world = NewChatBundleWorld(listOf(SHORT_NOTE)).kept()
            historyNotRead()
            val vm = world.typed(ConversationMode.TUNNEL)
            world.tap(vm)
            assertNull("one note at 30,000 opened a question", NewChatPriceQuestion.open(vm))
            assertTrue("one note at 30,000 stated no reason", vm.state.value is ZchatComposeState.Error)
            assertEquals("one note at 30,000 submitted", 0, world.proposals.submitted.size)
            assertTrue(
                "one note at 30,000 wrote a ZBOOT allowance",
                world.store.called("setZbootQuoted").none { it.getOrNull(1) == true },
            )
        }

    private fun NewChatBundleWorld.kept(): NewChatBundleWorld = also { worlds += it }

    /**
     * Tunnel first contact, own history not read, relay identity due: either a stated refusal with nothing submitted and
     * no covered setup, or a question below the three-leg figure the Ironwood notes can pay, whose Pay writes no ZBOOT
     * allowance. Never a question that prices the relay identity.
     */
    private suspend fun assertNoRelayIdentityFromIronwood(world: NewChatBundleWorld) {
        val ironwood = world.proposals.notes.sum()
        val wallet = "Ironwood ${world.proposals.notes}, old pool ${world.proposals.oldPool} ${world.proposals.oldNotes}"
        historyNotRead()
        val vm = world.typed(ConversationMode.TUNNEL)
        world.tap(vm)
        val asked = NewChatPriceQuestion.open(vm)
        val failures = mutableListOf<String>()
        if (asked == null) {
            if (vm.state.value !is ZchatComposeState.Error) {
                failures += "New Chat asked nothing and stated no reason; the screen is ${vm.state.value.javaClass.simpleName}"
            }
            if (world.proposals.submitted.isNotEmpty()) failures += "New Chat submitted without a question"
            if (world.store.called("setQuotedChatSetup").any { it.getOrNull(1) != null }) {
                failures += "a covered setup (QuotedChatSetup) was written with no question asked"
            }
        } else if (asked.totalCost.value >= CLASSIC_THREE_LEGS || asked.totalCost.value > ironwood) {
            failures +=
                "New Chat opened ${asked.action.name} at ${asked.totalCost.value} zat for $wallet: it prices the relay " +
                "identity ($CLASSIC_THREE_LEGS) from notes the Ironwood-only ZBOOT cannot spend"
        } else {
            NewChatPriceQuestion.pay(vm)
            world.settle(vm)
        }
        val flag = world.store.called("setZbootQuoted").any { it.getOrNull(1) == true }
        val account = world.store.called("setZbootQuotedAccount").any { it.getOrNull(1) != null }
        if (flag || account) {
            failures += "a ZBOOT allowance (setZbootQuoted=$flag, setZbootQuotedAccount=$account) was written for $wallet"
        }
        assertTrue(failures.joinToString("; "), failures.isEmpty())
    }

    /** After the world raised them: this process has not read its own history yet, so New Chat offers no bundle. */
    private fun historyNotRead() {
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(false)
        AutoSpendVm.setHistoryRead(false)
    }

    private companion object {
        /** Key exchange then message from it leaves 6,000, too little for the relay identity. */
        const val SMALL_NOTE = 40_000L

        /**
         * An unmoved old balance that alone pays the relay probe (relay plus the 40,000 again, 57,000 with its fee) with
         * change above dust; at exactly 60,000 the fixture's change (3,000) would be dust and the probe Short.
         */
        const val OLD_BALANCE = 70_000L

        /** A newer Ironwood note that pays every leg. */
        const val LARGE_NOTE = 100_000L

        /** One note: the one transaction (29,000) leaves 1,000 of change, under the dust line; the classic legs do not fit. */
        const val SHORT_NOTE = 30_000L

        /** The classic Tunnel question: message, key exchange and relay identity at 17,000 each. */
        const val CLASSIC_THREE_LEGS = 51_000L
    }
}
