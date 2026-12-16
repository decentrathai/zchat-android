package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.model.PersistableWallet
import co.electriccoin.zcash.ui.common.provider.PersistableWalletProvider
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-2348 (medium; Fable review of 95ccbd82d, finding F7). SPEC draft 3 section 2.5 "Claims and scope": the bundle send
 * holds `owedKexLocks[peer]` and the ZBOOT in-flight claim "from before the mark until the submit has ended"; "they are
 * released in finally and when the deadline wins". At 95ccbd82d `launchBundleSend` reads its deadline only once, before
 * its first suspension: a run that parks under the claims (here in the eligibility read under the claims, `bundleShapeFor`
 * deriving our relay identity) past the 15-minute build limit is released by the deadline (`BundleClaims.release`, once,
 * with `zboot` still false), and when it wakes it takes the ZBOOT in-flight claim (`nostrBootInFlight.add`), which its
 * finally never frees (the claims were already released), writes the row 'sending' and the owed mark after the deadline.
 *
 * Here: the Pay's run parks under the contact's claim; the deadline passes and releases it; the run then wakes. It takes no
 * claim again, writes no row and no mark, pays nothing, and the contact's ZBOOT claim is free. Over [BundleChat] with the
 * main dispatcher on virtual time (as BundleBuildDeadlineReleasesOnlyItsOwnRunTest). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ABundleRunWokenPastItsDeadlineTakesNothingAgainTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        BundleChat.resetProcess()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
    }

    @Test(timeout = 120_000L)
    fun `a run parked under its claims past the deadline takes no claim, row or mark when it wakes`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            val wallet = ParkingWallet(field(vm, "persistableWalletProvider") as PersistableWalletProvider)
            PaymentHarness.setField(vm, "persistableWalletProvider", wallet)

            world.type(vm)
            assertEquals("fixture: not the one-transaction question", BundleSeams.PAID_ACTION, world.questionAction(vm))
            val gate = CompletableDeferred<Unit>()
            wallet.gate = gate
            vm.confirmPaidAction()
            withTimeout(HandshakeHarness.TIMEOUT_MS) { wallet.entered.await() }
            assertTrue("fixture: the run did not park under the contact's claim", BundleScene.claim(PEER).isLocked)

            pass(SEND_BUILD_LIMIT_MS + LATE_MS)
            assertFalse("fixture: the deadline did not release the contact's claim", BundleScene.claim(PEER).isLocked)
            assertFalse("fixture: the ZBOOT claim is held after the deadline, before the run woke", zbootClaimed(PEER))
            val callsAtDeadline = world.store.calls.size
            val markWritesAtDeadline = world.chat.kexOwedWrites.size

            wallet.gate = null
            gate.complete(Unit)
            world.settled()
            scheduler.runCurrent()

            val after =
                synchronized(world.store.calls) { world.store.calls.toList() }
                    .drop(callsAtDeadline)
                    .map { it.first }
            val markWrites = world.chat.kexOwedWrites.drop(markWritesAtDeadline)
            assertFalse(
                "the run woken past its deadline took the ZBOOT in-flight claim again and never let it go",
                zbootClaimed(PEER),
            )
            assertFalse("the run woken past its deadline holds the contact's claim", BundleScene.claim(PEER).isLocked)
            assertTrue(
                "the run woken past its deadline wrote a row: ${after.filter { it in ROW_WRITES }}",
                after.none { it in ROW_WRITES },
            )
            assertNotEquals("the run woken past its deadline left a row 'sending'", MessageStatus.SENDING.name, world.row()?.status)
            assertTrue(
                "the run woken past its deadline wrote the owed mark: $markWrites, " +
                    "${after.filter { it == "setKexOwedReason" || it == "setKexOwedAccount" }}",
                markWrites.none { it.second } &&
                    after.none { it == "setKexOwedReason" || it == "setKexOwedAccount" },
            )
            assertEquals("the run woken past its deadline paid", 0, world.funds.submits.get())
        }

    private fun pass(ms: Long) {
        scheduler.advanceTimeBy(ms)
        scheduler.runCurrent()
    }

    private fun field(
        vm: ChatViewModel,
        name: String,
    ): Any? =
        ChatViewModel::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(vm)

    /** Whether the process-wide ZBOOT in-flight claim of [peer] is held. */
    private fun zbootClaimed(peer: String): Boolean {
        val claims =
            ChatViewModel::class.java.declaredFields
                .first { it.name == "nostrBootInFlight" }
                .apply { isAccessible = true }
                .get(null)
        return when (claims) {
            is Collection<*> -> peer in claims
            is Map<*, *> -> claims.containsKey(peer)
            else -> throw AssertionError("fixture: nostrBootInFlight is ${claims?.javaClass}")
        }
    }

    /** The seed read our relay identity is derived from; while [gate] is set it parks there until the gate opens. */
    private class ParkingWallet(
        private val inner: PersistableWalletProvider,
    ) : PersistableWalletProvider by inner {
        @Volatile var gate: CompletableDeferred<Unit>? = null
        val entered = CompletableDeferred<Unit>()

        private suspend fun park() {
            val held = gate ?: return
            entered.complete(Unit)
            held.await()
        }

        override suspend fun getPersistableWallet(): PersistableWallet? {
            park()
            return inner.getPersistableWallet()
        }

        override suspend fun requirePersistableWallet(): PersistableWallet {
            park()
            return inner.requirePersistableWallet()
        }
    }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 234801)
        const val LATE_MS = 60_000L
        val ROW_WRITES = setOf("addPendingMessage", "commitPendingMessage")
    }
}
