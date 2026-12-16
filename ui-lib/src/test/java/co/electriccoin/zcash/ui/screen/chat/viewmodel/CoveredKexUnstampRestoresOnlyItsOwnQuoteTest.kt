package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.fixture.AccountFixture
import co.electriccoin.zcash.ui.common.usecase.GetDefaultUnifiedAddressUseCase
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.QuotedChatSetup
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.LEG
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.OTHER_LEG
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.OWNER_ROW
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.kinds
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-2252 (medium; Fable and GPT follow-up review of 03106e31e) — a covered KEX that provably sent nothing puts its leg
 * back only into its own quote.
 *
 * At 03106e31e the unstamp of `sendKexOnce` writes `(quotedChatSetup(peer) ?: QuotedChatSetup(account, ownerRow)).copy(kex
 * = coveredLeg)`: whatever record stands then gets account A's leg, and a record is made again for an owner row that is
 * gone. Wanted (money-path rules 1 and 2): A's leg goes back only into a quote of A's own owner row and account; another
 * quote is left as it is, and no record is made for an owner row no longer on disk.
 * - account B's quote (another account, another owner row, another KEX leg) was installed while A's KEX was built, and
 *   the build failed (nothing sent): B's quote is unchanged;
 * - the same with no KEX leg in B's quote;
 * - A's owner row left the disk while its KEX was built, and the build failed: no record is made for it.
 *
 * The build is refused once, after the stamp used A's leg (checked); the change is made inside that build. Real
 * ChatViewModel over [OneDecisionWorld] ([OwnedCoveredLegChat]); everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoveredKexUnstampRestoresOnlyItsOwnQuoteTest {
    private val sendScopes = SendHarnessScopes()

    private enum class Change { QUOTE_OF_B, QUOTE_OF_B_WITHOUT_KEX, OWNER_ROW_GONE }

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
    fun `a failed covered KEX leaves account B's quote installed meanwhile unchanged`() =
        runBlocking { failedKexLeavesOthersAlone(Change.QUOTE_OF_B, PEER_SEED) }

    @Test
    fun `a failed covered KEX puts no leg into account B's quote without a KEX leg`() =
        runBlocking { failedKexLeavesOthersAlone(Change.QUOTE_OF_B_WITHOUT_KEX, PEER_SEED + 1) }

    @Test
    fun `a failed covered KEX makes no record again for an owner row no longer on disk`() =
        runBlocking { failedKexLeavesOthersAlone(Change.OWNER_ROW_GONE, PEER_SEED + 2) }

    private suspend fun failedKexLeavesOthersAlone(
        change: Change,
        peerSeed: Int,
    ) {
        val (world, vm) = OwnedCoveredLegChat.world(peerSeed)
        val a = OwnedCoveredLegChat.selectedKey(world)
        OwnedCoveredLegChat.ownerRowOnDisk(world, a)
        world.store.setQuotedChatSetup(world.peer, QuotedChatSetup(kex = LEG, account = a, ownerRow = OWNER_ROW).encode())
        val b =
            GetDefaultUnifiedAddressUseCase.accountKeyOf(
                world.accounts.account.value
                    .copy(sdkAccount = AccountFixture.new(accountUuid = UUID.fromString(ACCOUNT_B))),
            )
        val quoteOfB =
            when (change) {
                Change.QUOTE_OF_B -> QuotedChatSetup(kex = OTHER_LEG, account = b, ownerRow = OTHER_ROW).encode()
                Change.QUOTE_OF_B_WITHOUT_KEX -> QuotedChatSetup(message = OTHER_LEG, account = b, ownerRow = OTHER_ROW).encode()
                Change.OWNER_ROW_GONE -> null
            }
        if (quoteOfB != null) world.chat.prefs.addPendingMessage(otherRow(world, b))
        val refused = AtomicBoolean(false)
        val legUsedAtTheBuild = AtomicBoolean(false)
        world.wallet.feeFor = { _ ->
            if (refused.compareAndSet(false, true)) {
                legUsedAtTheBuild.set(QuotedChatSetup.decode(world.store.getQuotedChatSetup(world.peer))?.kex == null)
                when (change) {
                    Change.OWNER_ROW_GONE -> world.chat.prefs.removePendingMessage(OWNER_ROW)
                    else -> world.store.setQuotedChatSetup(world.peer, quoteOfB)
                }
                throw IllegalStateException("synthetic proposal refusal: nothing is built")
            }
            FundsConfirmingChat.NORMAL_FEE
        }
        OwnedCoveredLegChat.openChat(world, vm)
        val legs = world.store.getQuotedChatSetup(world.peer)
        val state = "$change; paid: ${kinds(world)}; quote on disk: ${QuotedChatSetup.decode(legs)?.let { "kex ${it.kex}" } ?: "none"}"
        assertTrue("fixture: the covered KEX was never built ($state)", refused.get())
        assertTrue("fixture: the stamp had not used A's leg when the build ran ($state)", legUsedAtTheBuild.get())
        assertEquals("fixture: something was paid ($state)", 0, world.submits())
        if (change == Change.OWNER_ROW_GONE) {
            assertNull("a record was made again for an owner row no longer on disk ($state)", legs)
        } else {
            assertEquals("the failed covered KEX of account A changed account B's quote ($state)", quoteOfB, legs)
        }
    }

    private fun otherRow(
        world: OneDecisionWorld,
        accountKey: String,
    ) = ZchatPreferences.PendingMessageData(
        id = OTHER_ROW,
        text = "synthetic words of account B's row",
        timestampMillis = System.currentTimeMillis(),
        peerAddress = world.peer,
        isOutgoing = true,
        isPending = false,
        status = MessageStatus.FAILED.name,
        acceptedAccountKey = accountKey,
    )

    private companion object {
        const val PEER_SEED = 22_520
        const val OTHER_ROW = "pending_synthetic_zc2252_other"
        const val ACCOUNT_B = "22520000-0000-4000-8000-00000000000b"
    }
}
