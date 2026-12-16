package co.electriccoin.zcash.ui.screen.ai

import co.electriccoin.zcash.ui.regression.PolSourceFiles
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.text.NumberFormat
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2556 (owner decision W-230.1): the largest AI top-up is $1,000 equivalent at the start.
 *
 * Wanted:
 * 1. MAX_CUSTOM_TOPUP_USD == 1,000; customUsdTier("1000") == 1000, "1001" and "7500" give no tier (no quote, no Pay).
 * 2. customUsdOverLimit("1001") is true.
 * 3. AiApiClient.topupAddress drops server tiers above $1,000.
 * 4. The over-limit hint still takes its amount from the constant through the locale integer formatter
 *    (en "1,000", es "1.000"), never a number written into the text.
 * All hosts, addresses and memos are synthetic.
 */
class AiTopupMaximumIsOneThousandUsdTest {
    private lateinit var server: MockWebServer

    private val sheet by lazy { PolSourceFiles.main("screen/ai/AiTopupSheet.kt").readText() }
    private val en by lazy { PolSourceFiles.res("common/values/ai_strings.xml").readText() }
    private val es by lazy { PolSourceFiles.res("common/values-es/ai_strings.xml").readText() }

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
    fun `the AI top-up maximum is 1,000 USD`() {
        assertEquals(1_000L, MAX_CUSTOM_TOPUP_USD, "ZC-2556 W-230.1: the AI top-up maximum is \$1,000")
    }

    @Test
    fun `1,000 USD quotes 1,000 and 1,001 or 7,500 USD give no quote`() {
        assertEquals(1_000, customUsdTier("1000"), "ZC-2556: \$1,000 is the largest custom top-up")
        for (typed in listOf("1001", "7500")) {
            val tier = customUsdTier(typed)
            assertNull(tier, "ZC-2556 W-230.1: '$typed' USD must give no tier (no quote, no Pay), got $tier")
        }
    }

    @Test
    fun `1,001 USD is over the limit`() {
        assertTrue(customUsdOverLimit("1001"), "ZC-2556 W-230.1: '1001' USD is over the \$1,000 limit")
    }

    @Test
    fun `server tiers above 1,000 USD are not offered`() =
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
                listOf(5, 10, 20, 100, 500, 1_000),
                tiers,
                "ZC-2556 W-230.1: a server tier above \$1,000 must not be offered",
            )
        }

    @Test
    fun `the over-limit hint takes its amount from the constant in the locale's integer format`() {
        assertTrue(
            Regex(
                """R\.string\.ai_max_topup\s*,\s*NumberFormat\.getIntegerInstance\(\s*formatLocale\s*\)""" +
                    """\.format\(\s*MAX_CUSTOM_TOPUP_USD\s*\)""",
            ).containsMatchIn(sheet),
            "ZC-2556: AiTopupSheet.kt must fill ai_max_topup from MAX_CUSTOM_TOPUP_USD via the integer formatter",
        )
        for ((name, xml) in listOf("values" to en, "values-es" to es)) {
            val text = stringValue(xml, "ai_max_topup") ?: fail("$name/ai_strings.xml needs ai_max_topup")
            assertTrue("%1\$s" in text, "ZC-2556: $name ai_max_topup must take the amount as %1\$s: '$text'")
            assertNull(
                Regex("""\d""").find(text.replace("%1\$s", "")),
                "ZC-2556: $name ai_max_topup must not write a number: '$text'",
            )
        }
        assertEquals("1,000", NumberFormat.getIntegerInstance(Locale.ENGLISH).format(1_000L))
        assertEquals("1.000", NumberFormat.getIntegerInstance(Locale.forLanguageTag("es-ES")).format(1_000L))
    }

    private fun stringValue(
        xml: String,
        key: String
    ): String? =
        Regex("""<string\s+name="${Regex.escape(key)}"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .find(xml)
            ?.groupValues
            ?.get(1)

    private companion object {
        const val HTTP_OK = 200
        const val TOPUP_BODY =
            """{"address":"synthetic-address","memo":"synthetic-memo",""" +
                """"tiers":[5,10,20,100,500,1000,1001,7500],"zecUsdPrice":714.86}"""
    }
}
