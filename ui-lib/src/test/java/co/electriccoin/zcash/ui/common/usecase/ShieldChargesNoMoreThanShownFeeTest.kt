package co.electriccoin.zcash.ui.common.usecase

import cash.z.ecc.android.sdk.Synchronizer
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.NavigationRouter
import co.electriccoin.zcash.ui.common.datasource.AccountDataSource
import co.electriccoin.zcash.ui.common.datasource.MessageAvailabilityDataSource
import co.electriccoin.zcash.ui.common.datasource.ProposalDataSource
import co.electriccoin.zcash.ui.common.datasource.ProposalDataSourceImpl
import co.electriccoin.zcash.ui.common.model.NetworkUpgradeTestApi
import co.electriccoin.zcash.ui.common.model.ShieldTransparentFixture
import co.electriccoin.zcash.ui.common.model.SubmitResult
import co.electriccoin.zcash.ui.common.model.SweepProposalBytes
import co.electriccoin.zcash.ui.common.model.SynchronizerError
import co.electriccoin.zcash.ui.common.model.ZashiAccount
import co.electriccoin.zcash.ui.common.provider.ShieldFundsInfoProvider
import co.electriccoin.zcash.ui.common.provider.SynchronizerProvider
import co.electriccoin.zcash.ui.common.repository.ZashiProposalRepository
import co.electriccoin.zcash.ui.common.repository.ZashiProposalRepositoryImpl
import co.electriccoin.zcash.ui.screen.error.NavigateToErrorUseCase
import co.electriccoin.zcash.ui.screen.home.shieldfunds.ShieldFundsInfoVM
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.Collections
import kotlin.reflect.KClass
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ZC-2997 (high, money; Grok + Gemini reviews): the shield flow quotes a one-UTXO ZIP 317 fee
 * (WalletAccount.shieldingFee, TransparentInfo.utxoCount is never set so it is always 1) and ShieldFundsUseCase submits
 * whatever proposal the SDK returns, with no check of its fee. 100,000 zat in 10 UTXOs: shown 15,000, charged 60,000.
 *
 * Rule: never charge beyond what was shown. Pinned through the real ShieldFundsUseCase, ZashiProposalRepositoryImpl
 * and ProposalDataSourceImpl over a synthetic synchronizer whose proposeShielding returns a hand-encoded proposal
 * with the stated fee; submitTransaction is recorded, never run.
 * (a) a proposal whose fee exceeds the shown fee (WalletAccount.shieldingFee) is not submitted, and the user is shown
 *     the real fee (it is in the error args or the route opened);
 * (b) ShieldFundsInfoVM (ShieldFundsInfoView, the sheet with the Shield button) shows the proposal's own fee once a
 *     proposal can be built: its constructor may take ZashiProposalRepository / ProposalDataSource /
 *     SynchronizerProvider / AccountDataSource, or a new class built from those;
 * (c) a proposal whose fee is at or above the transparent balance is not submitted even when the shown fee matches
 *     it (21,000 zat in 3 UTXOs, fee 25,000): too small to shield.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ShieldChargesNoMoreThanShownFeeTest {
    private lateinit var collector: CoroutineScope

    @Before
    fun setUp() {
        NetworkUpgradeTestApi.resetIfPresent()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        collector = CoroutineScope(Dispatchers.Main)
    }

    @After
    fun tearDown() {
        collector.cancel()
        Dispatchers.resetMain()
        NetworkUpgradeTestApi.resetIfPresent()
    }

    @Test
    fun `a proposal charging more than the shown fee is not submitted and the real fee is shown`() =
        runBlocking {
            // 100,000 zat in 10 UTXOs; the account does not know the count, so it shows the one-UTXO fee 15,000.
            val account = ShieldTransparentFixture.zashi(transparent = 100_000)
            val wiring = Wiring(account, proposal(utxos = 10, each = 10_000, fee = 60_000))

            wiring.shield()

            assertEquals(
                0,
                wiring.submits.size,
                "ZC-2997: shown fee ${account.shieldingFee.value} zat, but the 60,000 zat proposal was submitted",
            )
            val told = wiring.whatTheUserSaw()
            assertTrue("60000" in told, "the shield stopped but did not show the real fee 60,000; saw: $told")
        }

    @Test
    fun `control - a proposal at the shown fee is submitted`() =
        runBlocking {
            val account = ShieldTransparentFixture.zashi(transparent = 100_000)
            val wiring = Wiring(account, proposal(utxos = 1, each = 100_000, fee = 15_000))

            wiring.shield()

            assertEquals(1, wiring.submits.size, "a shield at the shown fee 15,000 must go through")
        }

    @Test
    fun `a balance at or below the proposal fee is too small to shield and is not submitted`() =
        runBlocking {
            // 21,000 zat in 3 UTXOs: ZIP 317 fee 25,000, and the account knows the count, so it shows 25,000.
            val account = ShieldTransparentFixture.zashi(transparent = 21_000, utxos = 3)
            val wiring = Wiring(account, proposal(utxos = 3, each = 7_000, fee = 25_000))

            wiring.shield()

            assertEquals(
                0,
                wiring.submits.size,
                "ZC-2997: a 25,000 zat fee on 21,000 zat transparent was submitted (too small to shield)",
            )
        }

    @Test
    fun `the Shield sheet shows the proposal's own fee`() =
        runBlocking {
            val account = ShieldTransparentFixture.zashi(transparent = 100_000)
            val wiring = Wiring(account, proposal(utxos = 10, each = 10_000, fee = 60_000))
            val vm = wiring.build(ShieldFundsInfoVM::class.java, depth = 0)
            collector.launch { vm.state.collect { } }

            val shown =
                withTimeoutOrNull(TIMEOUT_MS) { vm.state.first { it?.shieldingFee == Zatoshi(60_000) } }
            assertEquals(
                Zatoshi(60_000),
                shown?.shieldingFee,
                "ZC-2997: the Shield sheet quotes ${vm.state.value?.shieldingFee} before the tap; the proposal " +
                    "charges 60,000 (proposal.totalFeeRequired())",
            )
            assertEquals(0, wiring.submits.size, "showing the fee must not shield")
        }

    // --------------------------------------------------------------- harness

    private class Wiring(
        account: ZashiAccount,
        private val proposal: Proposal,
    ) {
        val submits: MutableList<Any?> = Collections.synchronizedList(mutableListOf())

        val router = RoutesRouter()

        val navigateToError = NavigateToErrorUseCase(router)

        val accountDataSource: AccountDataSource = Zc101FakeAccountDataSource(account)

        private val synchronizerProvider =
            object : SynchronizerProvider {
                private val sdk: Synchronizer =
                    Proxy.newProxyInstance(Synchronizer::class.java.classLoader, arrayOf(Synchronizer::class.java)) { p, m, a ->
                        when (m.name) {
                            "toString" -> "Zc2997Synchronizer"
                            "hashCode" -> System.identityHashCode(p)
                            "equals" -> p === a!![0]
                            "proposeShielding" -> proposal
                            else -> throw UnsupportedOperationException("unexpected Synchronizer call: ${m.name}")
                        }
                    } as Synchronizer

                override val error: StateFlow<SynchronizerError?> = MutableStateFlow(null)
                override val synchronizer: StateFlow<Synchronizer?> = MutableStateFlow(sdk)

                override suspend fun getSynchronizer(): Synchronizer = sdk

                override fun resetSynchronizer() = Unit
            }

        /** The real data source; submitTransaction is recorded and answered Success, never run. */
        private val proposalDataSource: ProposalDataSource =
            ProposalDataSourceImpl(synchronizerProvider).let { real ->
                Proxy.newProxyInstance(ProposalDataSource::class.java.classLoader, arrayOf(ProposalDataSource::class.java)) { p, m, a ->
                    when (m.name) {
                        "toString" -> "Zc2997ProposalDataSource"
                        "hashCode" -> System.identityHashCode(p)
                        "equals" -> p === a!![0]
                        "submitTransaction" -> {
                            submits += a?.firstOrNull()
                            SubmitResult.Success(listOf("synthetic-shield-txid"))
                        }
                        else ->
                            try {
                                m.invoke(real, *(a ?: emptyArray()))
                            } catch (e: InvocationTargetException) {
                                throw e.targetException
                            }
                    }
                } as ProposalDataSource
            }

        private val repository: ZashiProposalRepository =
            ZashiProposalRepositoryImpl(
                accountDataSource = accountDataSource,
                proposalDataSource = proposalDataSource,
                zashiSpendingKeyDataSource = Zc101FakeZashiSpendingKeyDataSource(),
            )

        private val pool: List<Any> by lazy {
            listOf(
                accountDataSource,
                GetSelectedWalletAccountUseCase(accountDataSource),
                InfoProvider,
                router,
                navigateToError,
                repository,
                proposalDataSource,
                synchronizerProvider,
                NoMessages,
                Zc101FakeKeystoneProposalRepository(),
            )
        }

        val useCase: ShieldFundsUseCase by lazy { build(ShieldFundsUseCase::class.java, depth = 0) }

        suspend fun shield() {
            useCase(closeCurrentScreen = false)
            withTimeoutOrNull(TIMEOUT_MS) {
                while (submits.isEmpty() && router.routes.isEmpty()) delay(POLL_MS)
            }
            delay(SETTLE_MS)
        }

        fun whatTheUserSaw(): String = "${navigateToError.requireCurrentArgs()} ${router.routes}"

        /** [type] through its widest public constructor, each parameter from [pool] or built from it. */
        fun <T> build(
            type: Class<T>,
            depth: Int,
        ): T {
            val ctor =
                type.constructors.filter { !it.isSynthetic }.maxByOrNull { it.parameterCount }
                    ?: throw AssertionError("${type.simpleName} has no public constructor")
            val args =
                ctor.parameterTypes.map { p ->
                    pool.firstOrNull { p.isInstance(it) }
                        ?: if (depth < MAX_DEPTH && !p.isInterface && p.name.startsWith("co.electriccoin.")) {
                            build(p, depth + 1)
                        } else {
                            throw AssertionError(
                                "missing seam (ZC-2997): ${type.simpleName} takes ${p.simpleName}, which the test cannot " +
                                    "supply; take ZashiProposalRepository, ProposalDataSource, SynchronizerProvider or " +
                                    "AccountDataSource (or a class built from them)",
                            )
                        }
                }
            @Suppress("UNCHECKED_CAST")
            return ctor.newInstance(*args.toTypedArray()) as T
        }
    }

    private class RoutesRouter : NavigationRouter {
        val routes: MutableList<Any> = Collections.synchronizedList(mutableListOf())

        override fun forward(vararg routes: Any) {
            this.routes.addAll(routes)
        }

        override fun replace(vararg routes: Any) {
            this.routes.addAll(routes)
        }

        override fun replaceAll(vararg routes: Any) {
            this.routes.addAll(routes)
        }

        override fun back() = Unit

        override fun backTo(route: KClass<*>) = Unit

        override fun backToRoot() = Unit

        override fun observePipeline(): Flow<co.electriccoin.zcash.ui.NavigationCommand> = kotlinx.coroutines.flow.emptyFlow()
    }

    private object InfoProvider : ShieldFundsInfoProvider {
        override suspend fun get() = true

        override suspend fun store(value: Boolean) = Unit

        override fun observe(): Flow<Boolean> = flowOf(true)

        override suspend fun clear() = Unit

        override suspend fun flip() = Unit
    }

    private object NoMessages : MessageAvailabilityDataSource {
        override val canShowMessage: Flow<Boolean> = flowOf(false)
        override val canShowShieldMessage: Flow<Boolean> = flowOf(false)

        override fun onMessageShown() = Unit

        override fun onShieldingInitiated() = Unit
    }

    private companion object {
        const val TIMEOUT_MS = 3_000L
        const val POLL_MS = 5L
        const val SETTLE_MS = 200L
        const val MAX_DEPTH = 2

        /** A one-step shielding proposal: [utxos] transparent inputs of [each] zat into Orchard, paying [fee]. */
        fun proposal(
            utxos: Int,
            each: Long,
            fee: Long,
        ): Proposal =
            SweepProposalBytes
                .proposal(
                    inputs = List(utxos) { SweepProposalBytes.Input(SweepProposalBytes.TRANSPARENT, each) },
                    fee = fee,
                    paymentPools = listOf(SweepProposalBytes.ORCHARD),
                ).also { check(it.totalFeeRequired() == Zatoshi(fee)) { "fixture: proposal fee" } }
    }
}
