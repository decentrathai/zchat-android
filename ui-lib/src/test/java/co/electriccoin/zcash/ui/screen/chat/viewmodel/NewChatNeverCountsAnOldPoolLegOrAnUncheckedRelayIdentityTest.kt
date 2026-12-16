package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.model.NetworkUpgradeTestApi
import co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_ORCHARD
import co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_SAPLING
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.SeedDerivedE2EKeyProvider
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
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
 * ZC-2793 (Grok review of 2f70bf920, Important 1 and 2; Fable FABLE_REVIEW_2f70bf920 finding 2). Real ZchatComposeVM over
 * [NewChatBundleWorld]. Synthetic only.
 *
 * A. `FirstMessagePlanFunding.decide` / `decideWithRelayIdentity` take the key-exchange and message probes as they come:
 * SDK 3.0.0 funds a request Ironwood cannot pay from Orchard or Sapling, and their change is then counted for the
 * Ironwood-only relay identity. A Sapling-only wallet of 200,000 is asked the three-leg Tunnel question with a covered
 * setup and a ZBOOT allowance the send door can never pay (the Orchard-only twin is pinned too). The same hole at Pay: a
 * question asked over Ironwood, the Ironwood spent before Pay, an untouched old pool: Pay's re-check says Fundable and
 * writes the covered setup and the allowance.
 *
 * B. `ZchatComposeVM` runs the plan check only while the key exchange is due (`kexDue`, `paid.coversKex`). With our own
 * boot already sent (key exchange not complete) and the relay identity still due, the question prices the relay leg with
 * no check: one Ironwood note of 30,000 pays the message (17,000) but not the relay leg after it (17,000 more).
 *
 * Controls: Ironwood-only 60,000 with own boot sent still asks message plus relay identity (34,000) and allows it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NewChatNeverCountsAnOldPoolLegOrAnUncheckedRelayIdentityTest {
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

    // A. Leg probes held to Ironwood.

    @Test
    fun `an Orchard-only wallet of 200,000 is asked no setup legs and writes no covered setup or ZBOOT allowance`() =
        runBlocking { assertNoSetupFromOldPool(oldPoolOnly(PROPOSAL_POOL_ORCHARD)) }

    @Test
    fun `a Sapling-only wallet of 200,000 is asked no setup legs and writes no covered setup or ZBOOT allowance`() =
        runBlocking { assertNoSetupFromOldPool(oldPoolOnly(PROPOSAL_POOL_SAPLING)) }

    @Test
    fun `asked over Ironwood, Ironwood spent before Pay, an Orchard old pool of 200,000 - Pay submits nothing`() =
        runBlocking { assertPayAfterIronwoodSpentWritesNothing(PROPOSAL_POOL_ORCHARD) }

    @Test
    fun `asked over Ironwood, Ironwood spent before Pay, a Sapling old pool of 200,000 - Pay submits nothing`() =
        runBlocking { assertPayAfterIronwoodSpentWritesNothing(PROPOSAL_POOL_SAPLING) }

    // B. Relay identity due while the key exchange is not.

    @Test
    fun `own boot sent and relay identity due - one Ironwood note of 30,000 is never quoted or allowed the relay leg`() =
        runBlocking {
            val world = NewChatBundleWorld(listOf(SHORT_FOR_RELAY)).kept()
            ownBootSent(world)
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
            } else {
                if (asked.totalCost.value > SHORT_FOR_RELAY) {
                    failures +=
                        "New Chat opened ${asked.action.name} at ${asked.totalCost.value} zat for one Ironwood note of " +
                        "$SHORT_FOR_RELAY: it prices a relay identity the wallet cannot pay after the message (no plan " +
                        "check runs when only the relay identity is due)"
                }
                NewChatPriceQuestion.pay(vm)
                world.settle(vm)
            }
            zbootAllowance(world)?.let { failures += "at $SHORT_FOR_RELAY $it" }
            assertTrue(failures.joinToString("; "), failures.isEmpty())
        }

    @Test
    fun `control - own boot sent and relay identity due - 60,000 is asked message and relay identity and allows it`() =
        runBlocking {
            val world = NewChatBundleWorld(listOf(FUNDABLE_NOTE)).kept()
            ownBootSent(world)
            historyNotRead()
            val vm = world.typed(ConversationMode.TUNNEL)
            world.tap(vm)
            val asked = NewChatPriceQuestion.require(vm)
            assertEquals("NEW_CHAT_FIRST_MESSAGE_TUNNEL", asked.action.name)
            assertEquals("message plus relay identity", MESSAGE_AND_RELAY, asked.totalCost.value)
            assertEquals("the question submitted before Pay", 0, world.proposals.submitted.size)
            NewChatPriceQuestion.pay(vm)
            world.settle(vm)
            assertEquals("the fundable message was not paid", 1, world.proposals.submitted.size)
            assertTrue(
                "at 60,000 the relay identity the question priced was not allowed",
                world.store.called("setZbootQuoted").any { it.getOrNull(1) == true },
            )
        }

    private fun NewChatBundleWorld.kept(): NewChatBundleWorld = also { worlds += it }

    /** No Ironwood; [pool] holds one unmoved note of 200,000 that SDK 3.0.0 funds every probe from. */
    private fun oldPoolOnly(pool: Int): NewChatBundleWorld =
        NewChatBundleWorld(emptyList(), oldNotes = listOf(OLD_BALANCE), oldPool = pool).kept().also {
            it.proposals.oldPoolPaysFeeProbe = true
        }

    /**
     * Tunnel first contact, own history not read: no question that carries setup legs (key exchange or relay identity),
     * no covered setup, no ZBOOT allowance, nothing submitted. A stated refusal passes.
     */
    private suspend fun assertNoSetupFromOldPool(world: NewChatBundleWorld) {
        val wallet = "no Ironwood, old pool ${world.proposals.oldPool} ${world.proposals.oldNotes}"
        historyNotRead()
        val vm = world.typed(ConversationMode.TUNNEL)
        world.tap(vm)
        val asked = NewChatPriceQuestion.open(vm)
        val failures = mutableListOf<String>()
        if (asked != null) {
            failures +=
                "New Chat opened ${asked.action.name} at ${asked.totalCost.value} zat for $wallet: its legs are probed " +
                "from notes the Ironwood-only send cannot spend"
            NewChatPriceQuestion.pay(vm)
            world.settle(vm)
        } else if (vm.state.value !is ZchatComposeState.Error) {
            failures += "New Chat asked nothing and stated no reason; the screen is ${vm.state.value.javaClass.simpleName}"
        }
        noSubmitNoSetup(world, wallet, failures)
        assertTrue(failures.joinToString("; "), failures.isEmpty())
    }

    /**
     * Ironwood 200,000 and an old [pool] of 200,000, own history not read: since ZC-2959 the Tunnel first contact is asked
     * as the one transaction ("at most", within Ironwood), not as the three classic legs. Ironwood falls to 1,000 before
     * Pay (the old pool untouched). Pay must submit nothing and write no covered setup or allowance; what it may leave is
     * one waiting row at the asked total that goes only as the one (Ironwood-only) transaction, or a stated refusal.
     */
    private suspend fun assertPayAfterIronwoodSpentWritesNothing(pool: Int) {
        val world = NewChatBundleWorld(listOf(OLD_BALANCE), oldNotes = listOf(OLD_BALANCE), oldPool = pool).kept()
        historyNotRead()
        val vm = world.typed(ConversationMode.TUNNEL)
        world.tap(vm)
        val asked = TunnelFirstContactWaitsForHistory.requireAsked(vm, OLD_BALANCE)
        world.ironwoodNowKeepingOldPool(IRONWOOD_LEFT)
        world.store.calls.clear()
        NewChatPriceQuestion.pay(vm)
        world.settle(vm)
        val wallet = "Ironwood [$IRONWOOD_LEFT] at Pay, old pool $pool ${world.proposals.oldNotes}"
        val failures = mutableListOf<String>()
        noSubmitNoSetup(world, wallet, failures)
        val rows =
            world.store
                .called("addPendingMessage")
                .plus(world.store.called("commitPendingMessage"))
                .mapNotNull { it.firstOrNull() as? ZchatPreferences.PendingMessageData }
                .filter { it.peerAddress == NewChatBundleWorld.PEER_ADDRESS }
        if (rows.isEmpty()) {
            if (vm.state.value !is ZchatComposeState.Error) {
                failures += "Pay with $wallet left no waiting row and stated no reason (${vm.state.value.javaClass.simpleName})"
            }
        } else {
            rows.filter { !it.waitsForFunds() || (it.acceptedPriceZatoshi ?: Long.MAX_VALUE) > asked.totalCost.value }.forEach {
                failures += "Pay with $wallet left a row that is not waiting within the ${asked.totalCost.value} asked " +
                    "(accepted ${it.acceptedPriceZatoshi}, status ${it.status})"
            }
            rows.filter { it.firstContactBundle != "KZ" }.forEach {
                failures += "Pay with $wallet left a row that does not go as the one transaction (${it.firstContactBundle})"
            }
        }
        assertTrue(failures.joinToString("; "), failures.isEmpty())
    }

    private fun noSubmitNoSetup(
        world: NewChatBundleWorld,
        wallet: String,
        failures: MutableList<String>,
    ) {
        val submitted = world.proposals.submitted.size
        if (submitted != 0) failures += "$submitted transaction(s) submitted for $wallet"
        if (world.store.called("setQuotedChatSetup").any { it.getOrNull(1) != null }) {
            failures += "a covered setup (QuotedChatSetup) was written for $wallet"
        }
        zbootAllowance(world)?.let { failures += "for $wallet $it" }
    }

    /** What a write of the relay-identity allowance looks like, or null when none was written. */
    private fun zbootAllowance(world: NewChatBundleWorld): String? {
        val flag = world.store.called("setZbootQuoted").any { it.getOrNull(1) == true }
        val account = world.store.called("setZbootQuotedAccount").any { it.getOrNull(1) != null }
        if (!flag && !account) return null
        return "a ZBOOT allowance (setZbootQuoted=$flag, setZbootQuotedAccount=$account) was written"
    }

    /** Our boot (key exchange) to the peer already went out; the exchange is not complete and no relay identity was sent. */
    private fun ownBootSent(world: NewChatBundleWorld) {
        world.store.values["OwnBootSent:${NewChatBundleWorld.PEER_ADDRESS}"] = true
    }

    /** After the world raised them: this process has not read its own history yet, so New Chat offers no bundle. */
    private fun historyNotRead() {
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(false)
        AutoSpendVm.setHistoryRead(false)
    }

    private companion object {
        /** One unmoved note: pays every leg on its own. */
        const val OLD_BALANCE = 200_000L

        /** Ironwood left at Pay: not zero (so not a sealed-Orchard wallet), far below one leg. */
        const val IRONWOOD_LEFT = 1_000L

        /**
         * One Ironwood note: pays the message (17,000, change 13,000 above dust), not the relay identity after it. At
         * 20,000 the message's own change (3,000) is dust and the price probe already refuses, so it pins nothing.
         */
        const val SHORT_FOR_RELAY = 30_000L

        /** One Ironwood note that pays the message and the relay identity from its change. */
        const val FUNDABLE_NOTE = 60_000L

        const val MESSAGE_AND_RELAY = 34_000L
    }
}
