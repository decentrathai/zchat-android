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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executors

/**
 * ZC-2355 (owner report 20 Nov 2026, HONOR, $1 AI top-up): right after the top-up ZEC send was submitted, Top-up
 * history showed nothing for minutes. The backend writes the deposit row only when it credits it (server.ts, status
 * credited at creation), and the app keeps no local entry, so a user who just paid sees "No top-ups yet".
 *
 * Wanted: the app records the submitted top-up send locally, and Top-up history shows it at once as a not-yet-credited
 * row (Pending / Confirming); the row survives an app restart; once the server lists the credited deposit with the same
 * txid, that row is shown once, as credited, with the server's figures.
 *
 * SEAM (reached by name so this file compiles before it exists): `AiPreferences.recordPendingTopup(zecTxId: String,
 * zatoshi: Long, sentAtMillis: Long)`, a public function that writes the submitted top-up into the AI store (so it
 * survives a restart and follows its wallet like the rest of that store). Whatever learns that the top-up send was
 * submitted (the send flow, the AI tab) calls it; [AiTabVM.loadTopupHistory] then merges these rows with the server's
 * list, matched by txid. The txid is compared as an opaque string.
 *
 * The real AiTabVM and AiApiClient over a MockWebServer; a "restart" is a new AiTabVM over the same store. Hosts,
 * access keys and the txid are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AiTopupShowsAPendingRowAtOnceTest {
    private val server = MockWebServer()
    private lateinit var main: ExecutorCoroutineDispatcher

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
                        "/api/v1/ai/balance" -> json("""{"balanceUsd":0.5,"freeTrialAvailable":false,"onFreeTrial":false}""")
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
    fun `a submitted top-up shows at once as a pending row, survives a restart and gives way to the credited row`() =
        runBlocking {
            val store = AiTabAccessFixture.bareStore()

            // The send was submitted; the server knows nothing of it yet.
            withTab(store) { tab ->
                recordPendingTopup(store, TXID, ZATOSHI, System.currentTimeMillis())
                val shown = historyOf(tab)
                val mine = shown.filter { it.zecTxId == TXID }
                assertEquals(
                    "Top-up history right after the send: ${shown.size} rows, none for the submitted top-up " +
                        "(the backend writes a row only at credit; the app keeps no local pending row)",
                    1,
                    mine.size,
                )
                assertPending("right after the send", mine.single())
            }

            // App restart: a new tab over the same store; the server still has nothing.
            withTab(store) { tab ->
                val mine = historyOf(tab).filter { it.zecTxId == TXID }
                assertEquals("the pending top-up row did not survive the app restart", 1, mine.size)
                assertPending("after the restart", mine.single())
            }

            // The watcher credited it: the server lists the deposit under the same txid.
            serverDeposits =
                """[{"id":"dep-synthetic-1","zecTxId":"$TXID","zatoshi":"$ZATOSHI","usdCredited":$CREDITED_USD,""" +
                """"status":"credited","createdAt":"2026-11-20T12:25:32.000Z","creditedAt":"2026-11-20T12:25:32.000Z"}]"""
            withTab(store) { tab ->
                val mine = historyOf(tab).filter { it.zecTxId == TXID }
                assertEquals("the credited deposit and the local pending row are both shown", 1, mine.size)
                assertEquals("credited", mine.single().status)
                assertEquals("the credited row keeps the server's figure", CREDITED_USD, mine.single().usdCredited, 0.0)
            }
        }

    // ---------------------------------------------------------------------------------------------- helpers

    private fun assertPending(
        moment: String,
        row: AiTopupEntry,
    ) {
        assertNotEquals("$moment: a row the server never credited says credited", "credited", row.status.lowercase())
        assertNotEquals("$moment: a submitted top-up says failed", "rejected", row.status.lowercase())
        assertEquals("$moment: the pending row's amount", ZATOSHI, row.zatoshi)
        assertTrue("$moment: a pending row shows a credited USD figure", row.usdCredited < 0.0)
    }

    /** The seam (see the class comment); an AssertionError while it does not exist. */
    private fun recordPendingTopup(
        store: AiPreferences,
        txid: String,
        zatoshi: Long,
        sentAtMillis: Long,
    ) {
        val method =
            AiPreferences::class.java.methods.firstOrNull {
                (it.name == SEAM || it.name.startsWith("$SEAM$")) && it.parameterCount == SEAM_PARAMETERS
            } ?: throw AssertionError(
                "AiPreferences.$SEAM(zecTxId, zatoshi, sentAtMillis) does not exist: the app keeps no local record of a " +
                    "submitted top-up send, so Top-up history shows nothing until the backend credits it (ZC-2355)",
            )
        try {
            method.invoke(store, txid, zatoshi, sentAtMillis)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private suspend fun historyOf(tab: AiTabVM): List<AiTopupEntry> {
        tab.loadTopupHistory()
        val loaded = await { tab.topupHistory.value !is TopupHistoryState.Loading }
        assertTrue("Top-up history never finished loading", loaded)
        val state = tab.topupHistory.value
        assertTrue("Top-up history failed: $state", state is TopupHistoryState.Data)
        return (state as TopupHistoryState.Data).deposits
    }

    private suspend fun withTab(
        store: AiPreferences,
        block: suspend (AiTabVM) -> Unit,
    ) {
        val client = client()
        val tab = AiTabVM(store, bareImageStore(), client, AiTabAccessFixture.access(store, client))
        try {
            assertTrue("the tab never signed up: ${tab.state.value.error}", await { tab.state.value.token == ACCESS_KEY })
            block(tab)
        } finally {
            withTimeoutOrNull(WAIT_SECONDS * MILLIS) { tab.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
            client.close()
        }
    }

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
        const val SEAM = "recordPendingTopup"
        const val SEAM_PARAMETERS = 3
        const val USER_ID = "acct_SYNTHETIC-2355"
        const val ACCESS_KEY = "synthetic-access-key-2355"
        const val TXID = "synthetic-topup-txid-2355"
        const val ZATOSHI = 122_359L
        const val CREDITED_USD = 0.998987
        const val WAIT_SECONDS = 10L
        const val MILLIS = 1_000L
        const val POLL_MS = 20L
        const val MODELS =
            """{"data":[{"id":"synthetic-text-1","zchat_model_type":"text",""" +
                """"zchat_pricing":{"inputPer1mUsd":1.0,"outputPer1mUsd":2.0}}]}"""
    }
}
