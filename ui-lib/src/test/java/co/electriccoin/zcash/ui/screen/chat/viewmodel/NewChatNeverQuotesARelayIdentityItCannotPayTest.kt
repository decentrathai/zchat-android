package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.model.NetworkUpgradeTestApi
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.SeedDerivedE2EKeyProvider
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.PaidActionConfirmation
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
 * ZC-2782 (Fable and Grok review of 20636d86f; money-path rules 1, 2 and 4): New Chat's first-contact plan check
 * (ZC-2780) asks only for our key exchange and then the message, while the classic Tunnel question still quotes three
 * legs at 17,000 each (message, key exchange, relay identity: "at most 51,000"). With one note of 34,000 to 50,000 zat,
 * own history not read (no one-transaction bundle) and the contact's relay key unknown (the relay identity is due), the
 * two-leg plan is Fundable, so the 51,000 question opens above the wallet; Pay spends 17,000 on the message and writes a
 * ZBOOT allowance (setZbootQuoted) for a relay identity the wallet cannot pay, which then pays 17,000 by itself once the
 * wallet is funded. New Chat must never open a question whose legs the wallet cannot all pay and never write a ZBOOT
 * allowance for an unpayable leg: it either refuses with a stated reason and pays and writes nothing, or asks only for
 * what it can pay and pays no more than that.
 *
 * Pay time (also ZC-2783): asked at 60,000, the wallet drops before Pay to 40,000 or 30,000. Pay submits nothing and
 * writes no ZBOOT allowance and no covered setup. Since ZC-2959 a Tunnel first contact before its own history is read is
 * asked as the one transaction (relay identity inside it, "at most") and Pay leaves it waiting, so after the drop Pay
 * states a reason (the classic re-check's [ChatSendCopy.FIRST_MESSAGE_PLAN_UNFUNDABLE]) or leaves one waiting row that
 * holds no more than was asked and goes only as the one transaction.
 *
 * Controls: at 60,000 the one-transaction question carries the relay identity and Pay pays nothing yet (one waiting row,
 * no allowance). The 29,000 and 34,000 bundle controls live in NewChatClassicPathPaysNothingWhenThePlanIsNotFundableTest.
 * Real ZchatComposeVM over [NewChatBundleWorld]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NewChatNeverQuotesARelayIdentityItCannotPayTest {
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
    fun `New Chat at 40,000 with the relay identity due never quotes or allows a leg the wallet cannot pay`() =
        runBlocking { assertNoUnpayableLeg(BAND_NOTE) }

    @Test
    fun `New Chat at the band edges 34,000 and 50,000 never quotes or allows a leg the wallet cannot pay`() =
        runBlocking {
            val failures = mutableListOf<String>()
            for (note in listOf(BAND_LOW, BAND_HIGH)) {
                try {
                    assertNoUnpayableLeg(note)
                } catch (e: AssertionError) {
                    failures += "at $note: ${e.message}"
                }
            }
            assertTrue(failures.joinToString(" | "), failures.isEmpty())
        }

    // ZC-2959: before its own history is read the Tunnel first contact at 60,000 is asked as the one transaction ("at
    // most", relay identity inside it), not as the three classic legs, and Pay leaves it waiting: nothing is paid at Pay.

    @Test
    fun `asked at 60,000, a wallet down to 40,000 at Pay submits nothing and writes no relay-identity allowance`() =
        runBlocking {
            val (world, asked) = askedAtSixtyThousand()
            world.spendableNow(BAND_NOTE)
            val vm = world.vms.last()
            NewChatPriceQuestion.pay(vm)
            world.settle(vm)
            val failures = mutableListOf<String>()
            noSubmitNoSetup(world, BAND_NOTE, failures)
            reasonOrWaitingWithin(world, vm, asked.totalCost.value, BAND_NOTE, failures)
            assertTrue(failures.joinToString("; "), failures.isEmpty())
        }

    @Test
    fun `asked at 60,000, a wallet down to 30,000 at Pay submits nothing and writes no relay-identity allowance`() =
        runBlocking {
            val (world, asked) = askedAtSixtyThousand()
            world.spendableNow(SHORT_NOTE)
            val vm = world.vms.last()
            NewChatPriceQuestion.pay(vm)
            world.settle(vm)
            val failures = mutableListOf<String>()
            noSubmitNoSetup(world, SHORT_NOTE, failures)
            reasonOrWaitingWithin(world, vm, asked.totalCost.value, SHORT_NOTE, failures)
            assertTrue(failures.joinToString("; "), failures.isEmpty())
        }

    @Test
    fun `control - at 60,000 the one-transaction question carries the relay identity and Pay pays nothing yet`() =
        runBlocking {
            val (world, asked) = askedAtSixtyThousand()
            val vm = world.vms.last()
            assertEquals("the question submitted before Pay", 0, world.proposals.submitted.size)
            NewChatPriceQuestion.pay(vm)
            world.settle(vm)
            TunnelFirstContactWaitsForHistory.assertWaited(world, asked)
        }

    /** A world at 60,000, own history not read, its one-transaction question (relay identity inside) open within the note. */
    private suspend fun askedAtSixtyThousand(): Pair<NewChatBundleWorld, PaidActionConfirmation> {
        val world = world(FUNDABLE_NOTE)
        historyNotRead()
        val vm = world.typed(ConversationMode.TUNNEL)
        world.tap(vm)
        return world to TunnelFirstContactWaitsForHistory.requireAsked(vm, FUNDABLE_NOTE)
    }

    private suspend fun assertNoUnpayableLeg(note: Long) {
        val world = world(note)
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
        } else {
            if (asked.totalCost.value > note) {
                failures +=
                    "New Chat opened ${asked.action.name} at ${asked.totalCost.value} zat, above the $note spendable " +
                    "(a leg of it cannot be paid)"
            }
            NewChatPriceQuestion.pay(vm)
            world.settle(vm)
            val submitted = world.proposals.submitted.size
            val paid = (0 until submitted).sumOf { world.proposals.paid(it) }
            if (paid > asked.totalCost.value) failures += "Pay spent $paid zat, more than the ${asked.totalCost.value} asked"
        }
        zbootAllowance(world)?.let { failures += "at $note spendable $it" }
        assertTrue(failures.joinToString("; "), failures.isEmpty())
    }

    /** Pay after the drop: nothing submitted, no covered setup, no ZBOOT allowance. */
    private fun noSubmitNoSetup(
        world: NewChatBundleWorld,
        spendable: Long,
        failures: MutableList<String>,
    ) {
        val submitted = world.proposals.submitted.size
        if (submitted != 0) {
            val paid = (0 until submitted).sumOf { world.proposals.paid(it) }
            failures += "Pay at $spendable submitted $submitted transaction(s) paying $paid zat of a contact it cannot finish"
        }
        if (world.store.called("setQuotedChatSetup").any { it.getOrNull(1) != null }) {
            failures += "Pay at $spendable wrote a covered setup (QuotedChatSetup) for legs the wallet cannot pay"
        }
        zbootAllowance(world)?.let { failures += "Pay at $spendable $it" }
    }

    /**
     * After Pay on a wallet that dropped: a stated reason, a question asked again that the wallet can pay, or (ZC-2959)
     * the one waiting row, holding no more than was asked and going only as the one transaction.
     */
    private fun reasonOrWaitingWithin(
        world: NewChatBundleWorld,
        vm: ZchatComposeVM,
        askedTotal: Long,
        spendable: Long,
        failures: MutableList<String>,
    ) {
        val rows =
            world.store
                .called("addPendingMessage")
                .plus(world.store.called("commitPendingMessage"))
                .mapNotNull { it.firstOrNull() as? ZchatPreferences.PendingMessageData }
                .filter { it.peerAddress == NewChatBundleWorld.PEER_ADDRESS }
        val again = NewChatPriceQuestion.open(vm)
        when {
            rows.isNotEmpty() ->
                rows.forEach { row ->
                    val accepted = row.acceptedPriceZatoshi
                    if (!row.waitsForFunds() || accepted == null || accepted > askedTotal || row.firstContactBundle != "KZ") {
                        failures +=
                            "Pay at $spendable left a row that is not the one transaction waiting within the $askedTotal " +
                            "asked (accepted $accepted, status ${row.status}, bundle ${row.firstContactBundle})"
                    }
                }
            again != null ->
                if (again.totalCost.value > spendable) {
                    failures += "Pay at $spendable left a question open at ${again.totalCost.value} zat, above the wallet"
                }
            vm.state.value !is ZchatComposeState.Error ->
                failures += "Pay at $spendable paid nothing and stated no reason; the screen is ${vm.state.value.javaClass.simpleName}"
        }
    }

    /** What a write of the relay-identity allowance looks like, or null when none was written. */
    private fun zbootAllowance(world: NewChatBundleWorld): String? {
        val flag = world.store.called("setZbootQuoted").any { it.getOrNull(1) == true }
        val account = world.store.called("setZbootQuotedAccount").any { it.getOrNull(1) != null }
        if (!flag && !account) return null
        return "a ZBOOT allowance (setZbootQuoted=$flag, setZbootQuotedAccount=$account) was written for a relay " +
            "identity the wallet cannot pay"
    }

    /** After the world raised them: this process has not read its own history yet, so New Chat offers no bundle. */
    private fun historyNotRead() {
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(false)
        AutoSpendVm.setHistoryRead(false)
    }

    private companion object {
        /** One note: key exchange then message leaves 6,000 (above dust), the relay identity's 17,000 does not fit. */
        const val BAND_NOTE = 40_000L
        const val BAND_LOW = 34_000L
        const val BAND_HIGH = 50_000L

        /** One note under key exchange plus message: the ZC-2780 plan check refuses it. */
        const val SHORT_NOTE = 30_000L

        /** One note that pays the message, then the key exchange and the relay identity from its change. */
        const val FUNDABLE_NOTE = 60_000L
    }
}
