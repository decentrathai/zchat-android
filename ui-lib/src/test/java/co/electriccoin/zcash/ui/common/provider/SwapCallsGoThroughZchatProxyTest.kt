package co.electriccoin.zcash.ui.common.provider

import co.electriccoin.zcash.ui.common.datasource.SWAP_REFERRAL
import co.electriccoin.zcash.ui.common.datasource.appFeesFor
import co.electriccoin.zcash.ui.common.model.near.QuoteRequest
import co.electriccoin.zcash.ui.common.model.near.RecipientType
import co.electriccoin.zcash.ui.common.model.near.RefundType
import co.electriccoin.zcash.ui.common.model.near.SubmitDepositTransactionRequest
import co.electriccoin.zcash.ui.common.model.near.SwapType
import io.ktor.client.HttpClient
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Instant

/**
 * ZC-2073 (high, money): the app's 1Click (NEAR Intents) calls carried a hard-coded partner key that belongs to
 * another wallet developer. 1Click pays the app fee (appFees) to the Developer Wallet of the key's owner, so the 50 bps
 * our users paid on the 16 Nov live swap went to that developer, and using another developer's key breaks the 1Click
 * terms.
 *
 * Wanted (2.13.1):
 * - no request KtorNearApiProvider builds carries an Authorization header, and no partner key (a JWT, "eyJ…") is left
 *   in the provider's source or the build files: our own key lives only on ZChat's server;
 * - the quote, the deposit submit and the status check go to ZChat's swap proxy, whose base URL is the build value
 *   ZCHAT_SWAP_PROXY_URL (gradle.properties) = https://api.zsend.xyz/swap/1click; the server adds our key there;
 * - the public token list (/v0/tokens, no key, no fee, nothing of the wallet) stays a direct call to 1Click;
 * - control: the quote body the proxy receives still pays the app fee to the given account, 50 bps, referral "zchat".
 *
 * Requests are captured by [TorLikeServers]' engine, once through the real provider with Tor on and once through a
 * plain client over the same engine (the direct path's plugins, without OkHttp's network).
 */
class SwapCallsGoThroughZchatProxyTest {
    private val proxy = "https://api.zsend.xyz/swap/1click"

    private val feeAccount = "zchat-fee-test.near"

    private val quote =
        QuoteRequest(
            dry = true,
            swapType = SwapType.EXACT_INPUT,
            slippageTolerance = 100,
            originAsset = "nep141:zec.omft.near",
            depositType = RefundType.ORIGIN_CHAIN,
            destinationAsset = "nep141:eth-usdc.omft.near",
            amount = BigDecimal("100000000"),
            refundTo = "t1-refund-fixture",
            refundType = RefundType.ORIGIN_CHAIN,
            recipient = "0xrecipient-fixture",
            recipientType = RecipientType.DESTINATION_CHAIN,
            deadline = Instant.fromEpochMilliseconds(1_800_000_000_000),
            appFees = appFeesFor(feeAccount),
            referral = SWAP_REFERRAL
        )

    private class PlainProvider(
        private val servers: TorLikeServers
    ) : HttpClientProvider {
        override suspend fun create(): HttpClient =
            HttpClient(servers.engineFactory) {
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
                expectSuccess = true
            }
    }

    /** Runs the four calls; their answers are not under test (a parse failure is expected and ignored). */
    private fun callAll(provider: HttpClientProvider) {
        val api = KtorNearApiProvider(provider)
        runBlocking {
            runCatching { api.getSupportedTokens() }
            runCatching { api.requestQuote(quote) }
            runCatching { api.submitDepositTransaction(SubmitDepositTransactionRequest("txhash-fixture", "deposit-fixture")) }
            runCatching { api.checkSwapStatus("deposit-fixture") }
        }
    }

    private fun bothTransports(check: (label: String, servers: TorLikeServers) -> Unit) {
        val tor = TorLikeServers { 400 to """{"error":"fixture"}""" }
        callAll(tor.provider(torOn = true))
        check("Tor on", tor)
        val plain = TorLikeServers { 400 to """{"error":"fixture"}""" }
        callAll(PlainProvider(plain))
        check("direct", plain)
    }

    @Test
    fun `no swap request carries an Authorization header`() =
        bothTransports { label, servers ->
            assertEquals(4, servers.requests.size, "$label: expected the four swap requests, got ${servers.attempts}")
            servers.requests.forEach { request ->
                assertNull(
                    request.headers[HttpHeaders.Authorization],
                    "$label: ${request.method} ${request.url.substringBefore('?')} carries an Authorization header " +
                        "(a partner key in the app pays our app fee to the key's owner)"
                )
            }
        }

    @Test
    fun `quote, deposit submit and status go to ZChat's swap proxy, the token list stays direct`() =
        bothTransports { label, servers ->
            assertEquals(
                listOf(
                    "GET https://1click.chaindefuser.com/v0/tokens",
                    "POST $proxy/v0/quote",
                    "POST $proxy/v0/deposit/submit",
                    "GET $proxy/v0/status?depositAddress=deposit-fixture",
                ),
                servers.requests.map { "${it.method} ${it.url}" },
                "$label: the swap calls and where they went"
            )
        }

    @Test
    fun `control - the quote the proxy receives pays the app fee to the given account, 50 bps, referral zchat`() =
        bothTransports { label, servers ->
            val sent =
                servers.requests.firstOrNull { it.url.endsWith("/v0/quote") }?.bytes
                    ?: fail("$label: no quote request was sent")
            val body = Json.parseToJsonElement(sent.decodeToString()).jsonObject
            val fees = body["appFees"]?.jsonArray ?: fail("$label: the quote has no appFees")
            assertEquals(1, fees.size, "$label: one app fee")
            assertEquals(feeAccount, fees[0].jsonObject["recipient"]?.jsonPrimitive?.content, "$label: fee recipient")
            assertEquals(50, fees[0].jsonObject["fee"]?.jsonPrimitive?.int, "$label: fee in bps")
            assertEquals("zchat", body["referral"]?.jsonPrimitive?.content, "$label: referral")
        }

    @Test
    fun `the provider source and the build files hold no partner key`() {
        val files =
            listOf(
                "ui-lib/src/main/java/co/electriccoin/zcash/ui/common/provider/NearApiProvider.kt",
                "ui-lib/build.gradle.kts",
                "gradle.properties",
            )
        files.forEach { path ->
            val text = source(path).readText()
            // "eyJ" is the base64 of `{"`, the start of every JWT header.
            assertFalse("eyJ" in text, "$path holds a JWT literal (a partner key in the app)")
        }
        val provider = source(files[0]).readText()
        assertFalse("Authorization" in provider, "NearApiProvider still sets an Authorization header")
        assertFalse("AUTH_TOKEN" in provider, "NearApiProvider still has AUTH_TOKEN")
    }

    @Test
    fun `the proxy base URL is the build value ZCHAT_SWAP_PROXY_URL`() {
        val properties = Properties().apply { source("gradle.properties").inputStream().use { load(it) } }
        assertEquals(proxy, properties.getProperty("ZCHAT_SWAP_PROXY_URL"), "gradle.properties ZCHAT_SWAP_PROXY_URL")
        val buildFile = source("ui-lib/build.gradle.kts").readText()
        assertTrue("\"ZCHAT_SWAP_PROXY_URL\"" in buildFile, "ui-lib/build.gradle.kts does not put ZCHAT_SWAP_PROXY_URL into BuildConfig")
    }

    /** [path] from the repository root (the folder with settings.gradle.kts): the test runs in ui-lib or the root. */
    private fun source(path: String): File {
        val root =
            listOf(File("."), File(".."))
                .firstOrNull { File(it, "settings.gradle.kts").isFile }
                ?: fail("repository root not found from ${File(".").absolutePath}")
        return File(root, path).takeIf { it.isFile } ?: fail("source not found: $path")
    }
}
