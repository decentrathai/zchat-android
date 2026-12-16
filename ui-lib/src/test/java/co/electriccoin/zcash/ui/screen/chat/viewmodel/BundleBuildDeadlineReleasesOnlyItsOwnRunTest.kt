package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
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
 * ZC-1274 test 29, the deadline half (SPEC draft 3.2 section 2.5 "Claims and scope"; ZC-2279 item 29, ZC-2302 item 4;
 * money-path rules 2 and 3). The send of a first contact in one transaction runs under a SendBuildDeadline that covers only
 * the stretch before its submit, and its claims are released once, by their owner:
 * - a build parked before its submit is released by its deadline (owedKexLocks and the ZBOOT in-flight claim), wakes up
 *   paying nothing, and its finally does not release a claim a newer holder took (GUARD: green at cb0aef535);
 * - a run that has ENDED (a Pay that waits for its funds saved its row and returned) leaves no deadline behind: the build
 *   limit after it does not settle the waiting row as "took too long", and it does not settle the row while a newer run
 *   of the same row (resumed by a block) owns it and is still building.
 *
 * Over [BundleChat] with the main dispatcher on virtual time (the build limit is timed there). RED at cb0aef535: the
 * run's limit is cancelled only after the submit or in its catch, so every early return (the funds wait, a refusal, a plan
 * that changed) leaves it armed; fifteen minutes later it settles that row as not sent whoever owns it by then
 * (settleStalledBuild: the row FAILED, its flight left, its live sender released). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BundleBuildDeadlineReleasesOnlyItsOwnRunTest {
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

    private fun pass(ms: Long) {
        scheduler.advanceTimeBy(ms)
        scheduler.runCurrent()
    }

    /** Whether the process-wide ZBOOT in-flight claim of [peer] is held (a set of contacts, or a map by contact). */
    private fun zbootClaimed(peer: String): Boolean {
        val field =
            ChatViewModel::class.java.declaredFields
                .first { it.name == "nostrBootInFlight" }
                .apply { isAccessible = true }
        return when (val claims = field.get(null)) {
            is Collection<*> -> peer in claims
            is Map<*, *> -> claims.containsKey(peer)
            else -> throw AssertionError("fixture: nostrBootInFlight is ${claims?.javaClass}")
        }
    }

    @Test
    fun `a build parked before its submit is released by its deadline, pays nothing when it wakes, and frees no newer claim`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            val gate = CompletableDeferred<Unit>()
            world.funds.holdBuilds = gate
            world.type(vm)
            assertEquals("fixture: not the one-transaction question", BundleSeams.PAID_ACTION, world.questionAction(vm))
            vm.confirmPaidAction()
            withTimeout(HandshakeHarness.TIMEOUT_MS) { world.funds.buildEntered.await() }
            assertTrue("fixture: the contact's claim is not held while the build runs", BundleScene.claim(PEER).isLocked)
            assertTrue("fixture: the ZBOOT in-flight claim is not held while a KZ build runs", zbootClaimed(PEER))

            pass(SEND_BUILD_LIMIT_MS + LATE_MS)

            assertFalse("the deadline did not release the contact's claim (owedKexLocks)", BundleScene.claim(PEER).isLocked)
            assertFalse("the deadline did not release the ZBOOT in-flight claim", zbootClaimed(PEER))
            assertEquals("the parked row is not settled as not sent", MessageStatus.FAILED.name, world.row()?.status)

            // A newer holder takes the contact's claim; the parked build then wakes up and ends.
            val newer = BundleScene.claim(PEER)
            assertTrue("fixture: the released claim could not be taken", newer.tryLock())
            try {
                world.funds.holdBuilds = null
                gate.complete(Unit)
                world.settled()
                assertEquals("the parked build paid after its deadline", 0, world.funds.submits.get())
                assertTrue("the parked build's finally released the claim a newer holder took", newer.isLocked)
            } finally {
                if (newer.isLocked) newer.unlock()
            }
        }

    @Test
    fun `a bundle Pay that waits for its funds is still waiting after the build limit of its ended run`() =
        runBlocking {
            val world = BundleChat(PEER)
            world.plan = "WaitForFunds"
            val vm = world.screen()
            world.type(vm)
            assertEquals("fixture: not the one-transaction question", BundleSeams.PAID_ACTION, world.questionAction(vm))
            vm.confirmPaidAction()
            HandshakeHarness.awaitIdle(vm)
            val waiting = world.row() ?: throw AssertionError("fixture: the Pay that waits for its funds saved no row")
            assertEquals("fixture: the row does not wait", MessageStatus.SENDING.name, waiting.status)
            assertEquals("fixture: the waiting row was paid", 0, world.funds.submits.get())

            pass(SEND_BUILD_LIMIT_MS + LATE_MS)

            assertNotEquals(
                "the build limit of a run that had ended settled the waiting row as \"took too long\"",
                ChatSendCopy.FAILED_BUILD_TOO_LONG,
                world.row()?.failureReason,
            )
            assertEquals(
                "the waiting row stopped waiting at the build limit of an ended run",
                MessageStatus.SENDING.name,
                world.row()?.status,
            )
        }

    @Test
    fun `the build limit of an ended run does not settle the row a newer run of it owns and is building`() =
        runBlocking {
            val world = BundleChat(PEER)
            world.plan = "WaitForFunds"
            val vm = world.screen()
            world.type(vm)
            assertEquals("fixture: not the one-transaction question", BundleSeams.PAID_ACTION, world.questionAction(vm))
            vm.confirmPaidAction()
            HandshakeHarness.awaitIdle(vm)
            val id = world.row()?.id ?: throw AssertionError("fixture: the Pay that waits for its funds saved no row")

            // Ten minutes on the funds are spendable: a block resumes the row, and its run is held in its build.
            pass(TEN_MINUTES_MS)
            world.plan = "Fundable"
            val gate = CompletableDeferred<Unit>()
            world.funds.holdBuilds = gate
            world.block(vm)
            withTimeout(HandshakeHarness.TIMEOUT_MS) { world.funds.buildEntered.await() }
            assertTrue("fixture: the resumed run does not hold the contact's claim", BundleScene.claim(PEER).isLocked)

            // Past the first run's limit, well before the newer run's.
            pass(SEND_BUILD_LIMIT_MS - TEN_MINUTES_MS + LATE_MS)
            try {
                assertEquals("fixture: the row is another one", id, world.row()?.id)
                assertNotEquals(
                    "the ended run's build limit settled the row while a newer run of it was building",
                    MessageStatus.FAILED.name,
                    world.row()?.status,
                )
                assertTrue("the ended run's build limit released the newer run's claim", BundleScene.claim(PEER).isLocked)
            } finally {
                world.funds.holdBuilds = null
                gate.complete(Unit)
                world.settled()
            }
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127435)
        const val LATE_MS = 60_000L
        const val TEN_MINUTES_MS = 10L * 60_000L
    }
}
