package co.electriccoin.zcash.ui.screen.chat.usecase

import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.datasource.ProposalDataSource
import co.electriccoin.zcash.ui.common.model.ZashiAccount
import co.electriccoin.zcash.ui.common.repository.ZashiProposalRepositoryImpl
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeAccountDataSource
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeKeystoneProposalRepository
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeZashiSpendingKeyDataSource
import co.electriccoin.zcash.ui.common.usecase.Zc101RecordingNavigationRouter
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.screen.chat.viewmodel.FirstMessagePlanApi.built
import co.electriccoin.zcash.ui.screen.chat.viewmodel.FirstMessagePlanApi.nameOf
import co.electriccoin.zcash.ui.screen.chat.viewmodel.FirstMessagePlanApi.outpoint
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals

/**
 * ZC-2962 (owner, 26 Nov, Fold, fresh wallet): a second new chat, started while the first payment and an incoming
 * deposit were confirming, said "not sent, nothing paid, add ZEC, then Retry" although about 0.006 ZEC was held. It
 * should have waited and sent by itself.
 *
 * Cause at 2458ed222: probeFirstMessagePlan reaches WaitForFunds only when a leg is Short. When both legs build from the
 * one spendable note and the KEX's change is below the message's own minimum, FirstMessagePlanFunding.decide answers
 * NotFundable (the ZC-1417 change rule) without looking at the Ironwood still confirming, which pays the message once
 * it confirms. Adding ZEC is not what this wallet needs; waiting is.
 *
 * Must hold: one 30,000 zat spendable note pays the KEX now (change 13,000 < the message's 17,000), and with 500,000
 * zat of Ironwood confirming (our own change, or a deposit) the plan is WaitForFunds, never NotFundable.
 *
 * Guard (green before and after): with nothing confirming the same probes stay NotFundable (adding ZEC is then right).
 * All addresses and txids are synthetic.
 */
class SameNoteLegsWaitForConfirmingZecTest {
    private companion object {
        const val PEER = "usyntheticzc2962samenote01"
        const val NOTE = 30_000L
        const val CONFIRMING = 500_000L
    }

    @Test
    fun `both legs on one note with our own change confirming wait for it, never ask for more ZEC`() =
        runBlocking {
            val plan = check(account(available = NOTE, changePending = CONFIRMING, valuePending = 0))
            assertEquals("WaitForFunds", nameOf(plan), "ZC-2962: confirming change that pays the message was answered $plan")
        }

    @Test
    fun `both legs on one note with a deposit confirming wait for it, never ask for more ZEC`() =
        runBlocking {
            val plan = check(account(available = NOTE, changePending = 0, valuePending = CONFIRMING))
            assertEquals("WaitForFunds", nameOf(plan), "ZC-2962: a confirming deposit that pays the message was answered $plan")
        }

    @Test
    fun `guard - both legs on one note with nothing confirming stay NotFundable`() =
        runBlocking {
            val plan = check(account(available = NOTE, changePending = 0, valuePending = 0))
            assertEquals("NotFundable", nameOf(plan))
        }

    // --------------------------------------------------------------- harness

    private suspend fun account(
        available: Long,
        changePending: Long,
        valuePending: Long,
    ): ZashiAccount {
        val base = syntheticZashiAccount()
        val ironwood = WalletBalance(Zatoshi(available), Zatoshi(changePending), Zatoshi(valuePending))
        return base.copy(unified = base.unified.copy(ironwood = ironwood))
    }

    private suspend fun check(account: ZashiAccount): Any? {
        val accounts = Zc101FakeAccountDataSource(account)
        val useCase =
            CreateChunkedMessageProposalUseCase(
                keystoneProposalRepository = Zc101FakeKeystoneProposalRepository(),
                zashiProposalRepository =
                    ZashiProposalRepositoryImpl(
                        accountDataSource = accounts,
                        proposalDataSource = sameNoteSeam(),
                        zashiSpendingKeyDataSource = Zc101FakeZashiSpendingKeyDataSource(),
                    ),
                accountDataSource = accounts,
                navigationRouter = Zc101RecordingNavigationRouter(),
                biometricRepository = HandshakeHarness.ApprovingBiometricRepository,
                isOwnAddress = { false },
            )
        return ProbeFirstMessagePlanUseCase(useCase).check(PEER, 1, Zatoshi(1_000))
    }
}

/**
 * ZC-2962 — a data source whose two plan probes (the KEX, then the message) both spend the one spendable 30,000 zat
 * note: the KEX leaves 13,000 change, below the 17,000 the message needs alone. Anything else it is asked throws.
 */
internal fun sameNoteSeam(): ProposalDataSource {
    val note = outpoint("aa", 0, 30_000)
    val kex = built(listOf(note), listOf(13_000))
    val message = built(listOf(note), listOf(13_000))
    var probes = 0
    return Proxy.newProxyInstance(
        ProposalDataSource::class.java.classLoader,
        arrayOf(ProposalDataSource::class.java),
    ) { p, method, args ->
        when (method.name) {
            "probeZip321Plan" -> if (probes++ % 2 == 0) kex else message
            "toString" -> "SameNoteSeam"
            "hashCode" -> System.identityHashCode(p)
            "equals" -> p === args?.get(0)
            else -> throw UnsupportedOperationException("unexpected ProposalDataSource call: ${method.name}")
        }
    } as ProposalDataSource
}
