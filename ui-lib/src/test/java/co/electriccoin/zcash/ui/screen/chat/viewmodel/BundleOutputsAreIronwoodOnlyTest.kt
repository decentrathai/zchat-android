package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_IRONWOOD
import co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_ORCHARD
import co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_SAPLING
import co.electriccoin.zcash.ui.common.model.ProposalChange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 22 (SPEC draft 3.2 section 2.7; draft 3 section 3 "2.12.4 reads nothing" and money-path rule 7): every payment of
 * a one-transaction first contact except ZChat's fee (the last index, equal to the memo count) appears exactly once and is
 * Ironwood, and every change output is Ironwood. A payment index the proposal leaves out (proto3 omits 0) reads as 0. A
 * missing payment, a repeated index, a non-Ironwood change or an unreadable shape refuses; a non-Ironwood fee payment does
 * not. At price time the classic question is asked instead; before signing nothing is signed.
 *
 * Seams 1 (`FirstContactBundle.outputsHeldToIronwood`), 8 (the SweepShape pairs) and 9 (`feeProbeOf`) of
 * OneTransactionSenderSeams.kt. RED at 33e8269a7: the reader drops the payment index, the rule does not exist, and no
 * one-transaction question is asked. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BundleOutputsAreIronwoodOnlyTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        BundleChat.resetProcess()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
    }

    @Test
    fun `the reader keeps each payment's index with its pool, and an absent index reads as 0`() {
        val listed = listOf(2 to IW, 0 to IW, 3 to SAPLING, 1 to IW)
        val pairs = BundleSeams.paymentPairs(BundleProposalBytes.bytes(listed, omitZeroIndex = true))
        assertEquals("index and pool per payment, in listing order (index 0 written with no index field)", listed, pairs)
    }

    @Test
    fun `a non-Ironwood pool at any contact index refuses, in any listing order`() {
        val memos = 3
        for (bad in 0 until memos) {
            val payments = (0..memos).map { i -> i to if (i == bad) ORCHARD else IW }
            for (order in BundleMemos.orders(payments)) {
                assertFalse(
                    "a contact output at index $bad in Orchard was accepted (listed ${order.map { it.first }})",
                    BundleSeams.outputsHeldToIronwood(BundleProposalBytes.bytes(order), memos),
                )
            }
        }
    }

    @Test
    fun `a missing payment, a repeated index, a non-Ironwood change and an unreadable shape refuse, a non-Ironwood fee does not`() {
        val memos = 2
        val good = (0..memos).map { it to IW }
        assertTrue("an all-Ironwood bundle was refused", BundleSeams.outputsHeldToIronwood(BundleProposalBytes.bytes(good), memos))
        assertTrue(
            "the contact's index 0 with no index field was not read as index 0",
            BundleSeams.outputsHeldToIronwood(BundleProposalBytes.bytes(listOf(null to IW, 1 to IW, 2 to IW)), memos),
        )
        assertFalse(
            "a missing contact payment (index 1) was accepted",
            BundleSeams.outputsHeldToIronwood(BundleProposalBytes.bytes(listOf(0 to IW, 2 to IW)), memos),
        )
        assertFalse(
            "a repeated index was accepted",
            BundleSeams.outputsHeldToIronwood(BundleProposalBytes.bytes(listOf(0 to IW, 0 to IW, 1 to IW, 2 to IW)), memos),
        )
        assertFalse(
            "a Sapling change output was accepted",
            BundleSeams.outputsHeldToIronwood(BundleProposalBytes.bytes(good, change = listOf(ProposalChange(9_000L, SAPLING))), memos),
        )
        assertFalse("an unreadable shape was accepted", BundleSeams.outputsHeldToIronwood(byteArrayOf(0x0a, 0x7f, 0x01), memos))
        assertTrue(
            "a non-Ironwood ZChat fee payment (the last index) refused the bundle",
            BundleSeams.outputsHeldToIronwood(BundleProposalBytes.bytes(listOf(0 to IW, 1 to IW, 2 to ORCHARD)), memos),
        )
    }

    @Test
    fun `at price time a Sapling change asks the classic question, an Ironwood shape the one-transaction question`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            world.type(vm)
            assertEquals("an all-Ironwood shape is not asked as one transaction", BundleSeams.PAID_ACTION, world.questionAction(vm))
            vm.dismissPaidAction()
            HandshakeHarness.awaitIdle(vm)

            world.funds.shape = { n -> BundleProposalBytes.ironwood(n) to listOf(ProposalChange(9_000L, SAPLING)) }
            world.type(vm)
            assertEquals("a Sapling change was quoted as one transaction", "FIRST_MESSAGE", world.questionAction(vm))
        }

    @Test
    fun `before signing a contact output outside Ironwood signs nothing and stamps nothing`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            world.type(vm)
            assertEquals(BundleSeams.PAID_ACTION, world.questionAction(vm))

            world.funds.builtShape = { n ->
                (0 until n).map { i -> i to if (i == 1) SAPLING else IW } to listOf(ProposalChange(9_000L, IW))
            }
            world.pay(vm)

            assertEquals("a bundle with a Sapling contact output was submitted", 0, world.funds.submits.get())
            assertTrue("a BUNDLE entry stands for a transaction never handed off", world.bundleEntries().isEmpty())
            assertTrue("a paid record stands for it", world.store.paidRecords.isEmpty())
        }

    private companion object {
        const val IW = PROPOSAL_POOL_IRONWOOD
        const val SAPLING = PROPOSAL_POOL_SAPLING
        const val ORCHARD = PROPOSAL_POOL_ORCHARD
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127422)
    }
}
