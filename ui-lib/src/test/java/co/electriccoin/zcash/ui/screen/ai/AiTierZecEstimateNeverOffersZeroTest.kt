package co.electriccoin.zcash.ui.screen.ai

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

/**
 * ZC-2525 (money): `aiTierZecEstimateZatoshi` returns 0 (not null) for a 0 USD tier and for a price so large that
 * the tier rounds to 0 zatoshi (5 USD at 1e12 USD/ZEC). The top-up sheet then shows "≈ 0 ZEC" and a Pay button
 * with a 0-amount ZIP-321 request: the user pays the network fee and gets no credit.
 *
 * Wanted: `null` for any tier <= 0 and for any result of 0 zatoshi, so the sheet shows
 * `R.string.ai_tier_zec_unavailable` and no Pay button. The server's tier list ([AiApiClient.topupAddress]) keeps
 * only tiers > 0, so a 0 or negative tier never reaches the sheet as a choice.
 *
 * The guard cases pin literal zatoshi counts (tier / price, HALF_UP to 8 decimals) so the fix cannot shift the
 * rounding. All hosts and tokens are synthetic.
 */
class AiTierZecEstimateNeverOffersZeroTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `a zero USD tier gives null, not a zero amount`() {
        assertNull(aiTierZecEstimateZatoshi(0, 714.86))
    }

    @Test
    fun `a price so large that the tier rounds to zero zatoshi gives null`() {
        assertNull(aiTierZecEstimateZatoshi(5, 1e12))
        assertNull(aiTierZecEstimateZatoshi(1, 1e9))
    }

    @Test
    fun `guard - normal and boundary values keep their exact zatoshi counts`() {
        assertEquals(699_438L, aiTierZecEstimateZatoshi(5, 714.86))
        assertEquals(139_887_530_426L, aiTierZecEstimateZatoshi(1_000_000, 714.86))
        assertEquals(2_100_000_000_000_000L, aiTierZecEstimateZatoshi(21_000_000, 1.0))
        // 1 USD at 2e8 USD/ZEC is 0.000000005 ZEC: HALF_UP gives 1 zatoshi, which is not zero.
        assertEquals(1L, aiTierZecEstimateZatoshi(1, 2e8))
    }

    @Test
    fun `guard - results above the ZEC supply give null`() {
        assertNull(aiTierZecEstimateZatoshi(21_000_001, 1.0))
        assertNull(aiTierZecEstimateZatoshi(5, 1e-9))
    }

    @Test
    fun `the parsed server tier list drops zero and negative tiers`() =
        runBlocking {
            val client = AiApiClient("https://ai.synthetic.invalid")
            AiApiClient::class.java
                .getDeclaredField("baseUrl")
                .apply { isAccessible = true }
                .set(client, server.url("/").toString().trimEnd('/'))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json; charset=utf-8")
                    .setBody(TIERS_BODY),
            )

            val result = client.topupAddress("synthetic-bearer-token")
            val success = result as? TopupAddressResult.Success ?: fail("expected Success, got $result")

            assertEquals(listOf(5, 20), success.tiers)
        }

    private companion object {
        const val TIERS_BODY =
            """{"address":"synthetic-address","memo":"synthetic-memo","tiers":[0,-5,5,20],"zecUsdPrice":714.86}"""
    }
}
