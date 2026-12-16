package co.electriccoin.zcash.ui.common.swap

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ZC-2282 (owner W-206): the gate every Swap and NEAR Pay entry asks is `IsSwapAvailableUseCase(isPlayBuild)`.
 * The Google Play build (store flavor, io.zchat, `BuildConfig.IS_PLAY_BUILD` true) hides Swap on every install; the
 * foss build keeps it everywhere. The build flag alone decides: no country, no Play Billing, no other input.
 */
class IsSwapAvailableFollowsThePlayBuildFlagTest {
    @Test
    fun `the Play build hides Swap on every install`() =
        runBlocking {
            val gate = SwapGateApi.isSwapAvailableUseCase(isPlayBuild = true)
            assertFalse("Play build: Swap and NEAR Pay must be unavailable", SwapGateApi.available(gate))
            assertFalse("Play build: a second ask must give the same answer", SwapGateApi.available(gate))
        }

    @Test
    fun `the foss build keeps Swap`() =
        runBlocking {
            assertTrue("foss build: Swap must stay available", SwapGateApi.available(SwapGateApi.isSwapAvailableUseCase(false)))
        }

    @Test
    fun `the gate takes the build flag and nothing else (no country source)`() {
        val ctors = SwapGateApi.cls("IsSwapAvailableUseCase").constructors.filter { !it.isSynthetic }
        assertEquals(
            "W-206: IsSwapAvailableUseCase must be built from the build flag alone",
            listOf(listOf("boolean")),
            ctors.map { c -> c.parameterTypes.map { it.name } },
        )
        val countrySeam = runCatching { Class.forName("${SwapGateApi.PKG}.PlayCountrySource") }.isSuccess
        assertFalse("W-206: no PlayCountrySource (the per-country gate was replaced)", countrySeam)
    }
}
