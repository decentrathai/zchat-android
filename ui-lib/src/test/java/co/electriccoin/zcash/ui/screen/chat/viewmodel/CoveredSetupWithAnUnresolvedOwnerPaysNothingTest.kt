package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.fixture.AccountFixture
import co.electriccoin.zcash.ui.screen.chat.model.QuotedChatSetup
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.KEX
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.LEG
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.OWNER_ROW
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.calledFrom
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.kinds
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.overHook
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2231 (high; GPT cross-family review of the ZC-2216 Rev 2 fix, confirmed against 8f4350183; direction from the Fable
 * review: design Rev 2 R1 amended, the account stays beside the owner) — covered legs pay only the account that paid
 * their question, and an owned record whose account cannot be resolved pays nothing, under any selected account.
 *
 * At 8f4350183 `QuotedChatSetup.encode` drops the account beside an owner row, and `ChatViewModel.coveredSetupIsOf`
 * reads `setup.account ?: setup.ownerRow?.let(::ownerRowAccount) ?: return true`: an owned record "belongs" to every
 * account when its owner row is not on disk, names no acceptedAccountKey (a plain Retry that was refused leaves its row
 * FAILED with none), or the row read throws (runCatching -> null). A block or a chat open then pays the covered KEX out
 * of whichever account is selected.
 * Wanted (money-path rule 2):
 * - legs written under account X beside owner row R keep X (field 4): selected Z pays nothing on a block or a chat open,
 *   and the legs stay; under X the leg still pays (guard);
 * - an owned record that names no account, whose owner row resolves none or cannot be read, pays nothing (fail closed)
 *   and stays on disk.
 *
 * Guards (green at 8f4350183): an owner row that names another account pays nothing; one that names the selected account
 * pays the covered KEX once; legs of X pay under X. Ownerless records keep today's behaviour
 * (CoveredSetupOwnerKeepsLegitimateSpendsTest 8). The writer keeping X is pinned in CoveredSetupNamesItsOwnerRowTest 2a.
 *
 * Real ChatViewModel over [OneDecisionWorld] ([OwnedCoveredLegChat]); everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoveredSetupWithAnUnresolvedOwnerPaysNothingTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        OwnedCoveredLegChat.forgetProcessZbootMemory()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        OwnedCoveredLegChat.forgetProcessZbootMemory()
        LiveSenders.resetForTest()
    }

    @Test
    fun `covered legs whose owner row is not on disk pay nothing on a chat open and stay`() =
        runBlocking {
            val (world, vm) = OwnedCoveredLegChat.world(PEER_SEED)
            assertNothingPaidAndLegsStay(world, vm, "the owner row is not on disk")
        }

    @Test
    fun `covered legs whose owner row names no account pay nothing on a chat open and stay`() =
        runBlocking {
            val (world, vm) = OwnedCoveredLegChat.world(PEER_SEED + 1)
            OwnedCoveredLegChat.ownerRowOnDisk(world, accountKey = null)
            assertNothingPaidAndLegsStay(world, vm, "the owner row names no account")
        }

    @Test
    fun `covered legs whose owner row's account cannot be read pay nothing on a chat open and stay`() =
        runBlocking {
            val (world, vm) = OwnedCoveredLegChat.world(PEER_SEED + 2)
            OwnedCoveredLegChat.ownerRowOnDisk(world, OwnedCoveredLegChat.selectedKey(world))
            val thrown = AtomicInteger()
            // The rows read for the owner's account throws; the owner's deleted check (owningRowDeleted) still reads them.
            vm.overHook { name, _, _ ->
                if (name == "getPendingMessages" && calledFrom("coveredSetupIsOf") && !calledFrom("owningRowDeleted")) {
                    thrown.incrementAndGet()
                    throw IllegalStateException("synthetic store failure: the owner row's account not read")
                }
            }
            assertNothingPaidAndLegsStay(world, vm, "the owner row's account read throws") {
                assertTrue("fixture: the owner row's account read never threw", thrown.get() > 0)
            }
        }

    @Test
    fun `guard - covered legs whose owner row names another account pay nothing under the selected one`() =
        runBlocking {
            val (world, vm) = OwnedCoveredLegChat.world(PEER_SEED + 3)
            OwnedCoveredLegChat.ownerRowOnDisk(world, accountKey = "synthetic0another0account0key")
            assertNothingPaidAndLegsStay(world, vm, "the owner row names another account")
        }

    @Test
    fun `guard - covered legs whose owner row names the selected account pay the covered KEX once`() =
        runBlocking {
            val (world, vm) = OwnedCoveredLegChat.world(PEER_SEED + 4)
            OwnedCoveredLegChat.ownerRowOnDisk(world, OwnedCoveredLegChat.selectedKey(world))
            OwnedCoveredLegChat.openChat(world, vm)
            val paid = kinds(world)
            assertEquals("fixture: the owner's own account did not pay the covered KEX once (paid: $paid)", listOf(KEX), paid)
        }

    @Test
    fun `legs paid under account X beside an owner row that names no account pay nothing once account Z is selected`() =
        runBlocking {
            val (world, vm) = legsOfXBesideARetriedRow(PEER_SEED + 5)
            world.accounts.account.value = accountZ(world)
            assertNothingPaidAndLegsStay(world, vm, "legs of X, owner row FAILED with no account, account Z selected")
        }

    @Test
    fun `guard - legs paid under account X beside an owner row that names no account still pay under X`() =
        runBlocking {
            val (world, vm) = legsOfXBesideARetriedRow(PEER_SEED + 6)
            repeat(BLOCKS) {
                world.funds.block(vm)
                world.funds.paymentsSettled()
            }
            OwnedCoveredLegChat.openChat(world, vm)
            val paid = kinds(world)
            assertEquals("account X's own covered KEX was not paid once under X (paid: $paid)", listOf(KEX), paid)
        }

    /**
     * What a Retry's Pay under X leaves once its run was refused before the KEX and a plain Retry was refused again: the
     * legs, written under X beside the row, and the row FAILED with neither an accepted price nor an accepted account.
     */
    private suspend fun legsOfXBesideARetriedRow(peerSeed: Int): Pair<OneDecisionWorld, ChatViewModel> {
        val (world, vm) = OwnedCoveredLegChat.world(peerSeed)
        val x = OwnedCoveredLegChat.selectedKey(world)
        world.store.setQuotedChatSetup(world.peer, QuotedChatSetup(kex = LEG, account = x, ownerRow = OWNER_ROW).encode())
        OwnedCoveredLegChat.ownerRowOnDisk(world, accountKey = null)
        return world to vm
    }

    /** Another account of the same wallet, with the same funds. */
    private fun accountZ(world: OneDecisionWorld) =
        world.accounts.account.value
            .copy(sdkAccount = AccountFixture.new(accountUuid = UUID.fromString(ACCOUNT_Z)))

    private suspend fun assertNothingPaidAndLegsStay(
        world: OneDecisionWorld,
        vm: ChatViewModel,
        why: String,
        fixture: () -> Unit = {},
    ) {
        val legs = world.store.getQuotedChatSetup(world.peer)
        OwnedCoveredLegChat.openChat(world, vm)
        repeat(BLOCKS) {
            world.funds.block(vm)
            world.funds.paymentsSettled()
        }
        fixture()
        val state = "$why; paid: ${kinds(world)}; legs on disk: ${world.store.getQuotedChatSetup(world.peer)}"
        assertEquals("covered legs of an owner row whose account is not known were paid ($state)", 0, world.submits())
        assertEquals(
            "covered legs of an owner row whose account is not known left the disk ($state)",
            legs,
            world.store.getQuotedChatSetup(world.peer),
        )
    }

    private companion object {
        const val PEER_SEED = 22_310
        const val BLOCKS = 2
        const val ACCOUNT_Z = "22310000-0000-4000-8000-00000000000a"
    }
}
