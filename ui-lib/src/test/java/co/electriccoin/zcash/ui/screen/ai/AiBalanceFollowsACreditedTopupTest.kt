package co.electriccoin.zcash.ui.screen.ai

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2356 (owner report 20 Nov 2026, HONOR, $1 AI top-up): Top-up history showed the deposit as Credited while the
 * balance header kept the old figure until the user left the AI tab and came back. [AiTabVM.loadTopupHistory] sets only
 * the history; the only other refresh is the 20 s poll of [AiTabVM.startTopupPoll] (15 minutes, in the view model).
 *
 * Wanted: when the history the tab loads holds a deposit credited after the balance was last read, the tab asks the
 * server for the balance in the same pass, so the header shows the server's new figure without leaving the AI tab
 * (money-path rule 4: the figure comes from the server, never added up here).
 *
 * The real AiTabVM and AiApiClient over a MockWebServer; no poll is started. Hosts, access keys and the txid are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AiBalanceFollowsACreditedTopupTest {
    private val server = MockWebServer()
    private lateinit var main: ExecutorCoroutineDispatcher
    private val balanceCalls = AtomicInteger()

    @Volatile private var credited = false

    @Volatile private var serverDeposits = "[]"

    @Before
    fun setUp() {
        main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (request.path.orEmpty().substringBefore('?')) {
                        AiTabAccessFixture.CHALLENGE_PATH -> json(AiTabAccessFixture.CHALLENGE_ANSWER)
                        AiTabAccessFixture.SIGN_IN_PATH ->
                            json("""{"userId":"$USER_ID","token":"$ACCESS_KEY","created":false}""")
                        "/api/v1/ai/balance" -> {
                            balanceCalls.incrementAndGet()
                            val usd = if (credited) AFTER_USD else BEFORE_USD
                            json("""{"balanceUsd":$usd,"freeTrialAvailable":false,"onFreeTrial":false}""")
                        }
                        "/api/v1/ai/models" -> json(MODELS)
                        "/api/v1/ai/topup/status" -> json("""{"deposits":$serverDeposits}""")
                        else -> json("{}")
                    }
            }
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        Dispatchers.resetMain()
        main.close()
    }

    @Test
    fun `a history refresh that shows a newly credited deposit updates the balance header in the same pass`() =
        runBlocking {
            val store = AiTabAccessFixture.bareStore()
            val client = client()
            val tab = AiTabVM(store, bareImageStore(), client, AiTabAccessFixture.access(store, client))
            try {
                assertTrue("the tab never signed up: ${tab.state.value.error}", await { tab.state.value.token == ACCESS_KEY })
                assertTrue("fixture: the balance never loaded", await { tab.state.value.balanceLoaded })
                assertEquals("fixture: the balance before the top-up", BEFORE_USD, tab.state.value.balanceUsd, 0.0)
                val callsBefore = balanceCalls.get()

                // The watcher credits the deposit; the user opens Top-up history on the AI tab.
                val now = Instant.now().toString()
                serverDeposits =
                    """[{"id":"dep-synthetic-2356","zecTxId":"synthetic-topup-txid-2356","zatoshi":"122359",""" +
                    """"usdCredited":$CREDITED_USD,"status":"credited","createdAt":"$now","creditedAt":"$now"}]"""
                credited = true
                tab.loadTopupHistory()

                assertTrue("fixture: the history never loaded", await { tab.topupHistory.value is TopupHistoryState.Data })
                val rows = (tab.topupHistory.value as TopupHistoryState.Data).deposits
                assertEquals("fixture: the history shows the credited deposit", listOf("credited"), rows.map { it.status })

                val updated = await { tab.state.value.balanceUsd == AFTER_USD }
                assertTrue(
                    "Top-up history shows a deposit credited now, but the balance header still shows " +
                        "${tab.state.value.balanceUsd} (server: $AFTER_USD); balance calls after the history load: " +
                        "${balanceCalls.get() - callsBefore} (loadTopupHistory never refreshes the balance)",
                    updated,
                )
                assertTrue("the new figure is not the server's", tab.state.value.balanceLoaded && !tab.state.value.balanceStale)
            } finally {
                withTimeoutOrNull(WAIT_SECONDS * MILLIS) { tab.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
                client.close()
            }
        }

    // ---------------------------------------------------------------------------------------------- helpers

    /** The image store is not used here: the real class, allocated without its constructor (no Android files). */
    private fun bareImageStore(): AiImageStore {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(theUnsafe, AiImageStore::class.java) as AiImageStore
    }

    private fun client(): AiApiClient {
        val client = AiApiClient("https://ai.synthetic.invalid")
        AiApiClient::class.java
            .getDeclaredField("baseUrl")
            .apply { isAccessible = true }
            .set(client, server.url("/").toString().trimEnd('/'))
        return client
    }

    private suspend fun await(condition: () -> Boolean): Boolean =
        withTimeoutOrNull(WAIT_SECONDS * MILLIS) {
            while (!condition()) delay(POLL_MS)
            true
        } ?: false

    private fun json(body: String): MockResponse = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private companion object {
        const val USER_ID = "acct_SYNTHETIC-2356"
        const val ACCESS_KEY = "synthetic-access-key-2356"
        const val BEFORE_USD = 0.5
        const val CREDITED_USD = 0.998987
        const val AFTER_USD = 1.498987
        const val WAIT_SECONDS = 10L
        const val MILLIS = 1_000L
        const val POLL_MS = 20L
        const val MODELS =
            """{"data":[{"id":"synthetic-text-1","zchat_model_type":"text",""" +
                """"zchat_pricing":{"inputPer1mUsd":1.0,"outputPer1mUsd":2.0}}]}"""
    }
}
