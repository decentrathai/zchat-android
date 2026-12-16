package co.electriccoin.zcash.ui.common.swap

import co.electriccoin.zcash.ui.common.datasource.AccountDataSource
import co.electriccoin.zcash.ui.common.provider.SynchronizerProvider
import co.electriccoin.zcash.ui.common.repository.KeystoneProposalRepository
import co.electriccoin.zcash.ui.common.repository.SwapRepository
import co.electriccoin.zcash.ui.common.repository.ZashiProposalRepository
import co.electriccoin.zcash.ui.common.usecase.RequestSwapQuoteUseCase
import co.electriccoin.zcash.ui.screen.error.NavigateToErrorUseCase
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.math.BigDecimal
import java.util.Collections
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * ZC-2282 (owner W-206), money-path rule 1: in the Google Play build Swap is hidden on every install, and nothing
 * is quoted and nothing is paid, even if a swap or pay screen is reached some other way. RequestSwapQuoteUseCase is
 * the one place every swap and NEAR Pay quote starts (SwapVM, PayVM); on refusal it asks NEAR for nothing, reserves
 * no address, builds no proposal (Zashi or Keystone) and opens no quote screen.
 *
 * The amount and address are synthetic; no network, wallet or SDK is touched.
 */
class SwapNothingQuotedOrPaidWhenHiddenTest {
    @Test
    fun `exact-input swap quote on Play asks NEAR for nothing and builds no proposal`() = assertNothingQuoted("requestExactInput")

    @Test
    fun `exact-output swap quote (NEAR Pay) on Play asks NEAR for nothing and builds no proposal`() =
        assertNothingQuoted("requestExactOutput")

    @Test
    fun `swap into ZEC quote on Play asks NEAR for nothing`() = assertNothingQuoted("requestExactInputIntoZec")

    private fun assertNothingQuoted(method: String) =
        runBlocking {
            SwapGateApi.requireGateParameter(RequestSwapQuoteUseCase::class.java)
            val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
            val router = SwapGateApi.router()
            val swapRepo = SwapGateApi.RecordingSwapRepository()
            val gate = SwapGateApi.isSwapAvailableUseCase(isPlayBuild = true)
            val useCase =
                SwapGateApi.build(
                    RequestSwapQuoteUseCase::class.java,
                    mapOf(
                        SwapGateApi.NavigationRouterType to router,
                        SwapRepository::class.java to swapRepo.proxy,
                        ZashiProposalRepository::class.java to SwapGateApi.recording(ZashiProposalRepository::class.java, calls),
                        KeystoneProposalRepository::class.java to SwapGateApi.recording(KeystoneProposalRepository::class.java, calls),
                        AccountDataSource::class.java to SwapGateApi.recording(AccountDataSource::class.java, calls),
                        SynchronizerProvider::class.java to SwapGateApi.recording(SynchronizerProvider::class.java, calls),
                        NavigateToErrorUseCase::class.java to allocate(NavigateToErrorUseCase::class.java),
                        gate.javaClass to gate,
                    ),
                )
            val m =
                useCase.javaClass.methods.firstOrNull { it.name == method && it.parameterCount == 4 }
                    ?: throw AssertionError("RequestSwapQuoteUseCase.$method(amount, address, canNavigateToSwapQuote) not found")
            val canNavigate: () -> Boolean = { true }
            // A gate-less build waits for a quote that never comes; the timeout ends it and the asserts below name it.
            withTimeoutOrNull(2_000L) {
                suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                    try {
                        m.invoke(useCase, BigDecimal("0.01"), "synthetic-swap-address", canNavigate, cont)
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
                }
            }
            val quoteCalls = swapRepo.calls.filter { it.startsWith("request") }
            assertEquals("Play: no NEAR quote may be requested", emptyList<String>(), quoteCalls)
            assertEquals("Play: no address reserved, no proposal built", emptyList<String>(), calls)
            assertFalse("Play: no quote screen: ${router.commands}", "forward(SwapQuoteArgs)" in router.commands)
        }

    private fun allocate(type: Class<*>): Any {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return checkNotNull(unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type))
    }
}
