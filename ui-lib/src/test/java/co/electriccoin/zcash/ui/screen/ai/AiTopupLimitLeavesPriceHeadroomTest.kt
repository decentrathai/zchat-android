package co.electriccoin.zcash.ui.screen.ai

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2540 follow-up (high, money; Fable review of ae40cbc1e, finding 1): the custom top-up limit equals the server's
 * credit cap, with no room for the price.
 *
 * The backend credits one deposit only up to $10,000 and values the ZEC at the price it reads at credit time, not at
 * the quote's price. The deposit watcher takes its own price (NEAR, cross-checked with CoinGecko) and accepts sources
 * up to 25% apart; the app also rounds the ZEC request HALF_UP. So a $10,000 quote can be valued above $10,000 when
 * it arrives, and that deposit is poisoned: the user's ZEC is never credited.
 *
 * Wanted:
 * 1. Headroom: MAX_CUSTOM_TOPUP_USD x (1 + 25%) <= $10,000, so the limit is at most 8,000 (now 1,000):
 *    customUsdTier("1000") == 1000, customUsdTier("1001") == null (ZC-2556: owner W-230.1 sets $1,000).
 * 2. A server tier above the limit is never offered: AiApiClient.topupAddress drops it.
 * 3. customUsdOverLimit agrees with customUsdTier: over the limit always means no tier.
 * All hosts, addresses and memos are synthetic.
 */
class AiTopupLimitLeavesPriceHeadroomTest {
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
    fun `the custom limit leaves room for a 25 percent price difference under the server's credit cap`() {
        // Integer math: limit x (100 + 25) <= cap x 100.
        val worstCaseUsdTimes100 = MAX_CUSTOM_TOPUP_USD * (PERCENT + PRICE_CROSS_SOURCE_TOLERANCE_PERCENT)
        assertTrue(
            worstCaseUsdTimes100 <= SERVER_CREDIT_CAP_USD * PERCENT,
            "ZC-2540: a \$$MAX_CUSTOM_TOPUP_USD quote valued at a price up to " +
                "$PRICE_CROSS_SOURCE_TOLERANCE_PERCENT% higher exceeds the server's \$$SERVER_CREDIT_CAP_USD credit " +
                "cap, and that deposit is never credited; the limit must be at most " +
                "${SERVER_CREDIT_CAP_USD * PERCENT / (PERCENT + PRICE_CROSS_SOURCE_TOLERANCE_PERCENT)}",
        )
    }

    @Test
    fun `1,000 USD quotes 1,000 and 1,001 USD gives no quote`() {
        assertEquals(1_000, customUsdTier("1000"), "ZC-2556 W-230.1: \$1,000 is the largest custom top-up")
        val above = customUsdTier("1001")
        assertNull(above, "ZC-2556 W-230.1: '1001' USD must give no tier (no quote, no Pay), got $above")
    }

    @Test
    fun `server tiers above the custom limit are not offered`() =
        runBlocking {
            val client = AiApiClient("https://ai.synthetic.invalid")
            AiApiClient::class.java
                .getDeclaredField("baseUrl")
                .apply { isAccessible = true }
                .set(client, server.url("/").toString().trimEnd('/'))
            server.enqueue(
                MockResponse()
                    .setResponseCode(HTTP_OK)
                    .setHeader("Content-Type", "application/json; charset=utf-8")
                    .setBody(TOPUP_BODY),
            )

            val result = client.topupAddress("synthetic-bearer-token")
            val tiers = (result as? TopupAddressResult.Success)?.tiers ?: fail("expected Success, got $result")

            assertEquals(
                listOf(5, 100, 1_000),
                tiers,
                "ZC-2540: a server tier above MAX_CUSTOM_TOPUP_USD ($MAX_CUSTOM_TOPUP_USD) quotes a deposit the " +
                    "server may not credit; topupAddress must drop it",
            )
        }

    @Test
    fun `the over-limit hint shows exactly when there is no quote for being too large`() {
        for (typed in listOf("", "0.5", "1000")) {
            assertFalse(customUsdOverLimit(typed), "ZC-2540: '$typed' is not over the limit")
        }
        for (typed in listOf("1001", "99999999999")) {
            assertTrue(customUsdOverLimit(typed), "ZC-2540: '$typed' USD is over the limit")
        }
        for (typed in listOf("", "0.5", "1", "100", "1000", "1000.99", "1001", "7500", "10000", "99999999999")) {
            if (customUsdOverLimit(typed)) {
                val tier = customUsdTier(typed)
                assertNull(tier, "ZC-2540: '$typed' is over the limit but still quotes $tier")
            }
        }
    }

    private companion object {
        // Backend: ~/zchat/apps/backend/src/server.ts ADMIN_CREDIT_MAX_MICRO_USD = 10_000n * 1_000_000n ($10,000),
        // the most one deposit is credited.
        const val SERVER_CREDIT_CAP_USD = 10_000L

        // Watcher: ~/zchat/apps/ai-topup-watcher/src/watcher.ts PRICE_CROSS_SOURCE_TOLERANCE = 0.25 (lines 251 and
        // 266-297): the credit-time price may differ from the quote's price by up to 25%.
        const val PRICE_CROSS_SOURCE_TOLERANCE_PERCENT = 25L
        const val PERCENT = 100L

        const val HTTP_OK = 200
        const val TOPUP_BODY =
            """{"address":"synthetic-address","memo":"synthetic-memo",""" +
                """"tiers":[5,100,1000,1001,20000],"zecUsdPrice":714.86}"""
    }
}
