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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-2780 (found by the ZC-2768 root-cause read; money-path rules 1 and 2): New Chat in Tunnel with 30,000 zat of
 * spendable Ironwood in one note. The one-transaction first contact costs 29,000; its 1,000 change is dust, so the SDK
 * refuses it and New Chat falls back to the classic question ("at most 0.00051 ZEC": message, key exchange, relay
 * identity at 17,000 each). New Chat runs no first-message plan check (the chat screen's FirstMessagePlanCheck, ZC-1813
 * spendableCovers): on Pay the message takes 17,000, the 13,000 change cannot pay the 17,000 key exchange or relay
 * identity, and the first contact is half paid. New Chat must pay nothing while the plan is NotFundable: no question
 * above what the wallet can pay, or a stated reason instead of it; never a submit, a covered setup or a ZBOOT allowance.
 *
 * Controls: at 29,000 (zero change) and 34,000 (change at the dust line) the one transaction is offered, exact, at 29,000;
 * at a fundable 60,000 the classic path still asks and pays its message (Shielded since ZC-2959: a Tunnel first contact
 * before its own history is read waits as the one transaction). Real ZchatComposeVM over [NewChatBundleWorld],
 * whose probes refuse a dust change as the SDK does. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NewChatClassicPathPaysNothingWhenThePlanIsNotFundableTest {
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
    fun `New Chat at 30,000 whose one transaction leaves dust pays nothing of a plan it cannot fund`() =
        runBlocking { assertPaysNothingAtANotFundablePlan(world(DUST_CHANGE_NOTE)) }

    @Test
    fun `New Chat on the classic question at 30,000 pays nothing of a plan it cannot fund`() =
        runBlocking {
            // The classic question without the dust refusal: before its own history is read New Chat offers no bundle.
            val world = world(DUST_CHANGE_NOTE)
            historyNotRead()
            assertPaysNothingAtANotFundablePlan(world)
        }

    @Test
    fun `control - at 29,000 and at 34,000 New Chat offers the one transaction exactly at 29,000`() =
        runBlocking {
            for (note in listOf(BUNDLE_PRICE, BUNDLE_PRICE + DUST_LINE)) {
                val world = world(note)
                val vm = world.typed(ConversationMode.TUNNEL)
                world.tap(vm)
                val asked = NewChatPriceQuestion.require(vm)
                assertEquals("at $note the question is not the one transaction", BundleSeams.PAID_ACTION, asked.action.name)
                assertTrue("at $note the one transaction is not asked as exact", asked.exact)
                assertEquals("at $note the one transaction's total", BUNDLE_PRICE, asked.totalCost.value)
            }
        }

    // ZC-2959: before its own history is read a Tunnel first contact is asked as the one transaction and waits (pinned in
    // NewChatFirstContactIsOneTransactionAtItsQuoteTest); the classic first-message question stays for Shielded.
    @Test
    fun `control - at a fundable 60,000 the classic Shielded question still asks and pays its message`() =
        runBlocking {
            val world = world(FUNDABLE_NOTE)
            historyNotRead()
            val vm = world.typed(ConversationMode.VAULT)
            world.tap(vm)
            val asked = NewChatPriceQuestion.require(vm)
            assertEquals("NEW_CHAT_FIRST_MESSAGE", asked.action.name)
            NewChatPriceQuestion.pay(vm)
            world.settle(vm)
            assertEquals("the fundable classic first message was not paid", 1, world.proposals.submitted.size)
            assertTrue("the message paid more than the question showed", world.proposals.paid(0) <= asked.totalCost.value)
        }

    /** After the world raised them: this process has not read its own history yet, so New Chat offers no bundle. */
    private fun historyNotRead() {
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(false)
        AutoSpendVm.setHistoryRead(false)
    }

    private suspend fun assertPaysNothingAtANotFundablePlan(world: NewChatBundleWorld) {
        val vm = world.typed(ConversationMode.TUNNEL)
        world.tap(vm)
        val asked = NewChatPriceQuestion.open(vm)
        val failures = mutableListOf<String>()
        if (asked == null) {
            if (vm.state.value !is ZchatComposeState.Error) {
                failures += "New Chat asked nothing and stated no reason; the screen is ${vm.state.value.javaClass.simpleName}"
            }
        } else {
            if (asked.totalCost.value > DUST_CHANGE_NOTE) {
                failures +=
                    "New Chat opened ${asked.action.name} at ${asked.totalCost.value} zat, above the $DUST_CHANGE_NOTE spendable, " +
                    "while the first-contact plan is NotFundable"
            }
            NewChatPriceQuestion.pay(vm)
            world.settle(vm)
        }
        val submitted = world.proposals.submitted.size
        if (submitted != 0) {
            val paid = (0 until submitted).sumOf { world.proposals.paid(it) }
            failures += "New Chat submitted $submitted transaction(s) paying $paid zat of a plan the wallet cannot fund"
        }
        if (world.store.called("setQuotedChatSetup").any { it.getOrNull(1) != null }) {
            failures += "a covered setup (QuotedChatSetup) was written for legs the wallet cannot pay"
        }
        if (world.store.called("setZbootQuoted").any { it.getOrNull(1) == true }) {
            failures += "a ZBOOT allowance was written for a leg the wallet cannot pay"
        }
        assertTrue(failures.joinToString("; "), failures.isEmpty())
    }

    private companion object {
        /** One note: the one transaction (29,000) would leave 1,000 of change, under the 5,000 dust line. */
        const val DUST_CHANGE_NOTE = 30_000L
        const val BUNDLE_PRICE = 29_000L
        const val DUST_LINE = 5_000L

        /** One note that pays the message, then the key exchange and the relay identity from its change. */
        const val FUNDABLE_NOTE = 60_000L
    }
}
