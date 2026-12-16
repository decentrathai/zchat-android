package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.state
import co.electriccoin.zcash.ui.screen.chat.viewmodel.TakeToStoreWindowChat.Companion.A_TEXT
import co.electriccoin.zcash.ui.screen.chat.viewmodel.TakeToStoreWindowChat.Companion.UNSTORED
import co.electriccoin.zcash.ui.screen.chat.viewmodel.TakeToStoreWindowChat.Companion.WAIT_MS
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
 * Coverage (Fable review of round 7, finding 5; the under-delivery side is ZC-2643). The ZC-2639 owner `unstored:<row>`
 * must not refuse an allowance whose message is going out or went out:
 *
 * 1. While send A runs in its take-to-store window (LiveSenders.isLive, ChatViewModel ~:2527), a reader on another screen
 *    (the Accept's count of the contact's chat request) neither refuses nor withdraws A's allowance; A, sent, holds it on
 *    disk owned by its stored row.
 * 2. The process dies after A's row is stored (`commitPendingMessage`, the fresh row's write since ZC-2642) and before its
 *    owner is rewritten plainly (adoptStoredZbootOwner): after the restart the `unstored:<A>` allowance, whose row IS on
 *    disk, still stands and the Accept counts our ZBOOT.
 *
 * World: [TakeToStoreWindowChat]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AnUnstoredOwnerAllowanceStandsWhileLiveOrStoredCoverageTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ReRoutedFirstMessageChat.resetProcessState()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        ReRoutedFirstMessageChat.resetProcessState()
        LiveSenders.resetForTest()
    }

    @Test
    fun `1 - a reader on another screen does not withdraw the allowance of a live send in its take-to-store window`() =
        runBlocking {
            val two = TakeToStoreWindowChat("usynthetic2643livewindowread")
            two.start()
            two.payAAndHoldItAfterItsTake()
            val ownerA = two.store.ownerRow()
            assertTrue("fixture: A's allowance is not owned by its unstored row ($ownerA)", ownerA?.startsWith(UNSTORED) == true)
            assertTrue("fixture: A's row reached the disk before its hold", two.rowsOnDisk().isEmpty())

            val accept = ZbootOwnerRowStore.acceptTransactions(two.vmB, two.peer)
            assertEquals(
                "a reader on another screen refused the allowance of send A, live in its take-to-store window (owner $ownerA)",
                2,
                accept,
            )
            assertTrue("a reader on another screen withdrew the allowance of a live send", two.peer in two.world.quoted)
            assertEquals("a reader on another screen changed the live send's owner row", ownerA, two.store.ownerRow())

            two.releaseA()
            awaitIdle(two.vmA, two.vmB)
            assertTrue("fixture: A was not paid after its hold (state ${state(two.vmA)})", two.world.proposals() >= 2)
            val owner = two.store.ownerRow()
            assertTrue(
                "send A, sent, does not hold its allowance owned by its stored row (allowance on disk: " +
                    "${two.peer in two.world.quoted}; owner $owner; owner rows ${two.store.ownerRows})",
                two.peer in two.world.quoted && two.store.rowOnDisk(owner),
            )
        }

    @Test
    fun `2 - after a death between the row store and the owner rewrite, the allowance of the stored row still stands`() =
        runBlocking {
            val one = TakeToStoreWindowChat("usynthetic2643storedunstored")
            val death =
                TakeToStoreWindowChat.Death(one.store.prefs) { method, args ->
                    method == "commitPendingMessage" && (args?.get(0) as? ZchatPreferences.PendingMessageData)?.peerAddress == one.peer
                }
            one.start(death.prefs)
            one.heldA.release.complete(Unit)
            one.send(one.vmA, A_TEXT)
            val stored = PaymentHarness.eventually(WAIT_MS) { death.died }
            assertTrue("fixture: the send never stored its row (state ${state(one.vmA)})", stored)

            val owner = one.store.ownerRow()
            assertTrue("fixture: the allowance is not on disk after the death", one.peer in one.world.quoted)
            assertTrue("fixture: the owner was rewritten before the death ($owner)", owner?.startsWith(UNSTORED) == true)
            assertTrue("fixture: the row is not on disk after the death", one.store.rowOnDisk(owner?.removePrefix(UNSTORED)))

            val fresh = one.restart()
            assertEquals(
                "ZC-2643 (under-delivery): after a restart, the allowance owned by `unstored:` whose row IS on disk is refused: " +
                    "the Accept no longer counts the ZBOOT the stored message's question quoted (owner $owner, allowance on " +
                    "disk ${one.peer in one.world.quoted})",
                2,
                ZbootOwnerRowStore.acceptTransactions(fresh, one.peer),
            )
            assertTrue("after a restart the stored row's allowance was withdrawn", one.peer in one.world.quoted)
        }
}
