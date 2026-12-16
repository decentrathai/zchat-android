package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.viewmodel.TakeToStoreWindowChat.Companion.B_TEXT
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
 * ZC-2645 (money; money-path rule 2; Fable review of round 7, finding 2). Two overlapping fresh first messages to one new
 * contact, each question quoting our ZBOOT. Send A's take wrote the allowance owned by `unstored:<A>` (ZC-2639) and A's row
 * is not stored yet (A is held at its row write, `commitPendingMessage`, ChatViewModel ~:22760). Send B's take finds that
 * allowance standing (A is live) and re-owns it as plain `<B>` (takeUnsentZbootQuote, ~:22286), though B's row is not
 * stored either. The process dies before either row is stored. After the restart the allowance is owned by a plain row id
 * that is not on disk: `owningRowDeleted` answers false for it, the allowance stands, the Accept of the contact's chat
 * request counts our ZBOOT on-chain (`chatRequestAcceptTransactions` 2, not 1) and the contact's KEXACK pays our ZBOOT
 * (about 17,000 zat) for two messages that never went out.
 *
 * Wanted: after the restart no allowance stands for messages none of whose rows reached the disk. Pinned on the Accept's
 * count, the allowance on disk and its owner row.
 *
 * World: [TakeToStoreWindowChat] (A held after its take; B on a second screen); the death is every store call after B's
 * take re-owned the allowance under a row id that is not on disk, in either form (plain `<B>` or `unstored:<B>`).
 * Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AReOwnedAllowanceOfTwoUnstoredSendsDoesNotStandAfterARestartTest {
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
    fun `an allowance re-owned by a second unstored send does not stand after a death before either row is stored`() =
        runBlocking {
            val two = TakeToStoreWindowChat("usynthetic2645reownedunstored")
            val inner = two.store.prefs
            val death =
                TakeToStoreWindowChat.Death(inner) { method, args ->
                    // B's re-own in either form (plain `<B>` or `unstored:<B>`) for a row not on disk; A's own first
                    // write (the first owner recorded) is not a re-own.
                    val row = (args?.getOrNull(1) as? String ?: "").removePrefix(UNSTORED)
                    val forPeer = method == "setZbootQuotedRow" && args?.get(0) == two.peer
                    val rows = two.store.ownerRows
                    val first = synchronized(rows) { rows.firstOrNull { !it.isNullOrEmpty() } }?.removePrefix(UNSTORED)
                    val reOwn = row.isNotEmpty() && row != first
                    forPeer && reOwn && inner.getPendingMessages().none { it.id == row }
                }
            two.start(death.prefs)

            two.payAAndHoldItAfterItsTake()
            val ownerA = two.store.ownerRow()
            assertTrue("fixture: A's take wrote no allowance", two.peer in two.world.quoted)
            assertTrue("fixture: A's allowance is not owned by its unstored row ($ownerA)", ownerA?.startsWith(UNSTORED) == true)
            assertTrue("fixture: A's row reached the disk before its hold (${two.rowsOnDisk()})", two.rowsOnDisk().isEmpty())

            two.send(two.vmB, B_TEXT)
            assertTrue(
                "fixture: B's take never re-owned A's standing allowance under its own unstored row (owner rows " +
                    "${two.store.ownerRows})",
                PaymentHarness.eventually(WAIT_MS) { death.died },
            )
            two.releaseA()
            PaymentHarness.eventually(QUIET_MS) { false }

            val owner = two.store.ownerRow()
            assertTrue("fixture: a row reached the disk before the death (${two.rowsOnDisk()})", two.rowsOnDisk().isEmpty())
            assertEquals("fixture: something was paid before the death", 0, two.world.proposals())
            assertTrue("fixture: the allowance is not on disk after the death", two.peer in two.world.quoted)

            val fresh = two.restart()
            val accept = ZbootOwnerRowStore.acceptTransactions(fresh, two.peer)
            assertEquals(
                "after a restart, the quoted-ZBOOT allowance that send B's take re-owned from send A (both rows never " +
                    "stored, the process died first) still stands: the Accept of the contact's request counts $accept " +
                    "transactions (our ZBOOT on-chain included), so the contact's KEXACK pays about 17,000 zat for two " +
                    "messages that never went out (allowance on disk: ${two.peer in two.world.quoted}; owner row $owner, on " +
                    "disk ${two.store.rowOnDisk(owner)}; owner rows written ${two.store.ownerRows}; rows on disk " +
                    "${two.rowsOnDisk().size})",
                1,
                accept,
            )
        }

    private companion object {
        const val QUIET_MS = 300L
    }
}
