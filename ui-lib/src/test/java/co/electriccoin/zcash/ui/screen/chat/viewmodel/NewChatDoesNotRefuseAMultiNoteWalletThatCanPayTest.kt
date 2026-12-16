package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.model.NetworkUpgradeTestApi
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
 * Fable re-review of e224d8f7a, finding 1 (ZC-2782 fix): the relay-identity check refuses a classic Tunnel first contact
 * (own history not read, relay identity due) for a wallet with notes [40,000 oldest, 100,000], although the wallet holds
 * 140,000 and can pay all three legs (51,000) with valid change. Both probes spend the first note prefix that pays
 * (oldest first, as librustzcash orders by commitment tree position), so the key exchange's change is 23,000 and the
 * relay leg (17,000) leaves 6,000; the check refuses. At 20636d86f this wallet was asked 51,000 and could pay. A one-note
 * 40,000 wallet that follows the refusal's "add ZEC" and receives a newer 100,000 note is refused the same way.
 *
 * New Chat must not refuse a wallet that can pay the whole first contact: it asks a question the wallet can pay (51,000
 * with all legs, or without the relay leg and writing no ZBOOT allowance) and Pay pays at most what it asked.
 *
 * ZC-2959 (the one-transaction Tunnel first contact): before its own history is read each wallet is asked the one
 * transaction within what it holds and pays nothing at Pay; once history is read it pays at most what it asked.
 * Controls: one note at 40,000 and at 60,000 are asked within the note and wait; one note at 30,000 is still refused.
 * Real ZchatComposeVM over [NewChatBundleWorld]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NewChatDoesNotRefuseAMultiNoteWalletThatCanPayTest {
    private val worlds = mutableListOf<NewChatBundleWorld>()

    private fun world(vararg notes: Long) = NewChatBundleWorld(notes.toList()).also { worlds += it }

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
    fun `New Chat with notes 40,000 oldest and 100,000 asks a question it can pay instead of refusing`() =
        runBlocking { assertAskedAndPayable(world(SMALL_OLD_NOTE, LARGE_NEW_NOTE)) }

    @Test
    fun `a 40,000 wallet that adds a newer 100,000 note is not refused`() =
        runBlocking {
            val world = world(SMALL_OLD_NOTE)
            world.spendableNow(SMALL_OLD_NOTE, LARGE_NEW_NOTE)
            assertAskedAndPayable(world)
        }

    @Test
    fun `once its history is read, notes 40,000 oldest and 100,000 pay the one transaction at no more than it asked`() =
        runBlocking { assertAskedAndPayable(world(SMALL_OLD_NOTE, LARGE_NEW_NOTE), historyRead = true) }

    // ZC-2959: before its own history is read a Tunnel first contact is asked as the one transaction and waits; the
    // classic three legs (51,000) are no longer asked there.

    @Test
    fun `control - one note at 40,000 is asked at most what it holds and pays nothing yet`() =
        runBlocking {
            // At 40,000 the three classic legs (51,000) were refused (ZC-2782); the one transaction fits the note.
            val world = world(SMALL_OLD_NOTE)
            historyNotRead()
            val vm = world.typed(ConversationMode.TUNNEL)
            world.tap(vm)
            val asked = TunnelFirstContactWaitsForHistory.requireAsked(vm, SMALL_OLD_NOTE)
            NewChatPriceQuestion.pay(vm)
            world.settle(vm)
            TunnelFirstContactWaitsForHistory.assertWaited(world, asked)
        }

    @Test
    fun `control - one note at 30,000, whose one transaction leaves dust, is still refused with a reason and pays nothing`() =
        runBlocking {
            val world = world(SHORT_NOTE)
            historyNotRead()
            val vm = world.typed(ConversationMode.TUNNEL)
            world.tap(vm)
            assertNull("one note at 30,000 opened a question", NewChatPriceQuestion.open(vm))
            assertTrue("one note at 30,000 stated no reason", vm.state.value is ZchatComposeState.Error)
            assertEquals("one note at 30,000 submitted", 0, world.proposals.submitted.size)
        }

    @Test
    fun `control - one note at 60,000 is asked the one transaction with the relay identity and pays nothing yet`() =
        runBlocking {
            val world = world(FUNDABLE_NOTE)
            historyNotRead()
            val vm = world.typed(ConversationMode.TUNNEL)
            world.tap(vm)
            val asked = TunnelFirstContactWaitsForHistory.requireAsked(vm, FUNDABLE_NOTE)
            NewChatPriceQuestion.pay(vm)
            world.settle(vm)
            TunnelFirstContactWaitsForHistory.assertWaited(world, asked)
        }

    /**
     * Never refused, never asked above the wallet. Before its own history is read (ZC-2959) Pay pays nothing and leaves
     * one waiting row at the asked total; once it is read Pay submits and pays no more than it asked.
     */
    private suspend fun assertAskedAndPayable(
        world: NewChatBundleWorld,
        historyRead: Boolean = false,
    ) {
        val spendable = world.proposals.notes.sum()
        if (!historyRead) historyNotRead()
        val vm = world.typed(ConversationMode.TUNNEL)
        world.tap(vm)
        val asked = NewChatPriceQuestion.open(vm)
        assertTrue(
            "New Chat refused a first contact with notes ${world.proposals.notes} ($spendable spendable), which can pay " +
                "all three legs ($CLASSIC_THREE_LEGS); the screen is ${vm.state.value.javaClass.simpleName}",
            asked != null,
        )
        asked!!
        if (!historyRead) {
            TunnelFirstContactWaitsForHistory.requireAsked(vm, spendable)
            NewChatPriceQuestion.pay(vm)
            world.settle(vm)
            TunnelFirstContactWaitsForHistory.assertWaited(world, asked)
            return
        }
        val failures = mutableListOf<String>()
        if (asked.totalCost.value > spendable) {
            failures += "New Chat opened ${asked.action.name} at ${asked.totalCost.value} zat, above the $spendable spendable"
        }
        NewChatPriceQuestion.pay(vm)
        world.settle(vm)
        val submitted = world.proposals.submitted.size
        val paid = (0 until submitted).sumOf { world.proposals.paid(it) }
        if (submitted == 0) failures += "Pay at $spendable submitted nothing"
        if (paid > asked.totalCost.value) failures += "Pay spent $paid zat, more than the ${asked.totalCost.value} asked"
        val zboot = world.store.called("setZbootQuoted").any { it.getOrNull(1) == true }
        if (zboot && asked.totalCost.value < CLASSIC_THREE_LEGS) {
            failures += "a ZBOOT allowance was written under a ${asked.totalCost.value} question that did not price the relay identity"
        }
        assertTrue(failures.joinToString("; "), failures.isEmpty())
    }

    /** After the world raised them: this process has not read its own history yet, so New Chat offers no bundle. */
    private fun historyNotRead() {
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(false)
        AutoSpendVm.setHistoryRead(false)
    }

    private companion object {
        /** The oldest note: key exchange then message from it leaves 6,000, too little for the relay identity. */
        const val SMALL_OLD_NOTE = 40_000L

        /** A newer note that alone pays every leg. */
        const val LARGE_NEW_NOTE = 100_000L

        const val FUNDABLE_NOTE = 60_000L

        /** One note: the one transaction (29,000) leaves 1,000 of change, under the dust line; the classic legs do not fit. */
        const val SHORT_NOTE = 30_000L

        /** The classic Tunnel question: message, key exchange and relay identity at 17,000 each. */
        const val CLASSIC_THREE_LEGS = 51_000L
    }
}
