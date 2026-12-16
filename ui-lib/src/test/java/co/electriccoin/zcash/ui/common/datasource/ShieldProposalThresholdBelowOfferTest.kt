package co.electriccoin.zcash.ui.common.datasource

import cash.z.ecc.android.sdk.Synchronizer
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.model.NetworkUpgradeTestApi
import co.electriccoin.zcash.ui.common.model.ShieldTransparentFixture.zashi
import co.electriccoin.zcash.ui.common.model.SynchronizerError
import co.electriccoin.zcash.ui.common.provider.SynchronizerProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2984 (high), owner decision W-276: a wallet offered Shield must be able to shield. At HEAD
 * `ProposalDataSourceImpl.createShieldProposal` asks the SDK with `shieldingThreshold = 100,000`
 * (DEFAULT_SHIELDING_THRESHOLD), so once Shield is offered above the ZIP 317 fee (15,000 for one UTXO) a 20,000 zat
 * transparent balance gets no proposal ("transparent balance is zero or below `shieldingThreshold`").
 *
 * Wanted: the threshold the SDK is asked with is no more than the balance being shielded whenever that balance is above
 * the shield fee. The synchronizer here records the threshold and answers no proposal. All addresses are synthetic.
 */
class ShieldProposalThresholdBelowOfferTest {
    private val thresholds = mutableListOf<Zatoshi>()

    private val provider =
        object : SynchronizerProvider {
            override val error: StateFlow<SynchronizerError?> = MutableStateFlow(null)

            private val recording: Synchronizer =
                Proxy.newProxyInstance(
                    Synchronizer::class.java.classLoader,
                    arrayOf(Synchronizer::class.java),
                ) { proxy, method, args ->
                    when (method.name) {
                        "toString" -> "ThresholdRecordingSynchronizer"
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args!![0]
                        "proposeShielding" -> {
                            thresholds += args!!.filterIsInstance<Zatoshi>().first()
                            null
                        }
                        else -> throw UnsupportedOperationException("unexpected Synchronizer call: ${method.name}")
                    }
                } as Synchronizer

            override val synchronizer: StateFlow<Synchronizer?> = MutableStateFlow(recording)

            override suspend fun getSynchronizer(): Synchronizer = recording

            override fun resetSynchronizer() = Unit
        }

    @Before
    fun setUp() {
        NetworkUpgradeTestApi.resetIfPresent()
    }

    @After
    fun tearDown() {
        NetworkUpgradeTestApi.resetIfPresent()
    }

    @Test
    fun `a 20,000 zat transparent balance in one UTXO is asked for with a threshold it meets`() =
        runBlocking {
            val transparent = 20_000L
            runCatching { ProposalDataSourceImpl(provider).createShieldProposal(zashi(transparent = transparent)) }

            val threshold = assertNotNull(thresholds.singleOrNull(), "createShieldProposal did not ask the SDK once")
            assertTrue(
                threshold.value <= transparent,
                "the SDK is asked to shield only above ${threshold.value} zat, so the offered Shield of $transparent zat " +
                    "(ZIP 317 fee 15,000) gets no proposal",
            )
        }
}
