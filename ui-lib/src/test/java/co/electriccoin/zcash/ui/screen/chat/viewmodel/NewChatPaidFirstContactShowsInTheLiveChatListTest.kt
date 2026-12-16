package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.Synchronizer
import cash.z.ecc.android.sdk.model.BlockHeight
import co.electriccoin.zcash.ui.common.model.NetworkUpgradeTestApi
import co.electriccoin.zcash.ui.common.repository.Transaction
import co.electriccoin.zcash.ui.common.repository.TransactionRepository
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences.PendingMessageData
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.Conversation
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2954 (high; owner 26 Nov, Fold, release build): a new chat started and paid in New Chat does not appear in the chat
 * list until a tab switch and a sent message; it must appear at once.
 *
 * The chat list is a ChatViewModel that stays alive under New Chat (AndroidChat). It reads the store's pending rows once,
 * at its start (loadPendingMessagesFromPrefs), and redraws only on its inputs; its follower of the store
 * (followStoredSends) takes only settled relay sends. New Chat's paid first contact (ZchatComposeVM's onSubmitStarting,
 * `commitPendingMessage`) writes its `pending_` row to the store only, so with the transaction list unchanged the list's
 * next emission never has the new chat.
 *
 * Wanted: after the Pay, with no new transaction, the live list's displayed state holds a conversation with the contact,
 * in Tunnel and in Shielded. Real ZchatComposeVM over [NewChatBundleWorld] (its real one-transaction send), and the list's
 * ChatViewModel with its REAL render flow and displayChatList, its pending rows and the live followers its init starts
 * (observeLocalMessages and every `follow*` listener). Both screens share one row store that raises
 * [ZchatPreferences.markPendingRowsChanged] on each write, as ZchatPreferencesImpl does. Every value is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NewChatPaidFirstContactShowsInTheLiveChatListTest {
    private val sendScopes = SendHarnessScopes()
    private val world = NewChatBundleWorld()
    private val listScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private companion object {
        const val T0 = 1_900_000_000_000L
        const val SHOW_WAIT_MS = 3_000L
        val PEER: String = NewChatBundleWorld.PEER_ADDRESS
        val ME: String = NewChatBundleWorld.SELF_ADDRESS
    }

    @Before
    fun setUp() {
        NetworkUpgradeTestApi.resetIfPresent()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        listScope.cancel()
        NostrChatBridge.unregisterPublisher()
        world.close()
        sendScopes.close()
        Dispatchers.resetMain()
        NetworkUpgradeTestApi.resetIfPresent()
    }

    @Test
    fun `a Tunnel first contact paid in New Chat is on the live chat list at once`() =
        runBlocking {
            val (list, shown) = payInNewChat(ConversationMode.TUNNEL)
            assertListed(ConversationMode.TUNNEL, shown)
            list.stop()
        }

    @Test
    fun `a Shielded first contact paid in New Chat is on the live chat list at once`() =
        runBlocking {
            val (list, shown) = payInNewChat(ConversationMode.VAULT)
            assertListed(ConversationMode.VAULT, shown)
            list.stop()
        }

    /** Control: the same stored row, read the way a new list reads it (its start), is listed: the row itself is listable. */
    @Test
    fun `control - the Tunnel row New Chat stored is listed once the list reads the store again`() =
        runBlocking {
            reloadedRowIsListed(ConversationMode.TUNNEL)
        }

    @Test
    fun `control - the Shielded row New Chat stored is listed once the list reads the store again`() =
        runBlocking {
            reloadedRowIsListed(ConversationMode.VAULT)
        }

    private suspend fun reloadedRowIsListed(mode: ConversationMode) {
        val (list, _) = payInNewChat(mode)
        list.reload()
        val shown = withTimeoutOrNull(SHOW_WAIT_MS) { while (!list.showsPeer()) delay(20) } != null
        assertTrue("fixture: the ${mode.name} row New Chat stored is not listable even from the list's start", shown)
        list.stop()
    }

    private fun assertListed(
        mode: ConversationMode,
        shown: Boolean,
    ) = assertTrue(
        "ZC-2954: the ${mode.name} chat paid in New Chat is not on the live chat list (the list's next emission has no " +
            "conversation with the contact while its transaction list is unchanged)",
        shown,
    )

    /** The list alive, New Chat pays a first contact; returns the list and whether it showed the contact in time. */
    private suspend fun payInNewChat(mode: ConversationMode): Pair<ListVm, Boolean> {
        val rows = SharedRows()
        val list = ListVm(rows, mode)
        list.start()
        assertTrue("fixture: the list already shows the new contact", !list.showsPeer())

        val compose = world.typed(mode)
        useStore(compose, rows.over(world.store.proxy))
        world.tap(compose)
        val asked = NewChatPriceQuestion.require(compose).action.name
        assertEquals("fixture: not the one-transaction question", BundleSeams.PAID_ACTION, asked)
        NewChatPriceQuestion.pay(compose)
        world.settle(compose)
        assertEquals("fixture: the first contact was not submitted once", 1, world.proposals.submitted.size)
        assertTrue(
            "fixture: New Chat committed no pending_ row for the contact",
            rows.commits.any { it.peerAddress == PEER && it.id.startsWith("pending_") },
        )
        assertTrue("fixture: the row New Chat wrote is not in the store", rows.rows.values.any { it.peerAddress == PEER })

        val shown = withTimeoutOrNull(SHOW_WAIT_MS) { while (!list.showsPeer()) delay(20) } != null
        return list to shown
    }

    // ---------------------------------------------------------------- fixture

    /** The pending-row store both screens share; every write raises the process-wide version, as ZchatPreferencesImpl. */
    private class SharedRows {
        val rows = ConcurrentHashMap<String, PendingMessageData>()
        val commits: MutableList<PendingMessageData> = Collections.synchronizedList(mutableListOf())

        fun all(): List<PendingMessageData> = rows.values.sortedBy { it.timestampMillis }

        /** [inner] for everything but the pending rows, which live in [rows]. */
        fun over(inner: ZchatPreferences): ZchatPreferences =
            Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { p, method, args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.get(0)
                    "toString" -> "SharedRowsStore"
                    "getPendingMessages" -> all()
                    "addPendingMessage", "commitPendingMessage" -> {
                        val row = args!![0] as PendingMessageData
                        rows[row.id] = row
                        commits += row
                        ZchatPreferences.markPendingRowsChanged()
                        null
                    }
                    "removePendingMessage" -> {
                        rows.remove(args!![0] as String)
                        ZchatPreferences.markPendingRowsChanged()
                        null
                    }
                    "removePendingMessages" -> {
                        (args!![0] as Set<*>).forEach { rows.remove(it) }
                        ZchatPreferences.markPendingRowsChanged()
                        null
                    }
                    "clearPendingMessages" -> {
                        rows.clear()
                        ZchatPreferences.markPendingRowsChanged()
                        null
                    }
                    else ->
                        try {
                            method.invoke(inner, *(args ?: emptyArray()))
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }
            } as ZchatPreferences
    }

    /** The chat list's view model, alive under New Chat, over [rows]. */
    private inner class ListVm(
        private val rows: SharedRows,
        private val mode: ConversationMode,
    ) {
        val live = MutableStateFlow<ChatListState>(ChatListState.Loading)
        val display = MutableStateFlow<ChatListState>(ChatListState.Loading)
        private val pending = MutableStateFlow(listOf<ChatMessage>())
        private val jobs = mutableListOf<Job>()
        private var vm: ChatViewModel? = null

        private val prefs =
            ScanPrefs(
                mapOf(
                    "getDisappearingTtls" to { _ -> MutableStateFlow(emptyMap<String, Any>()) },
                    "getDisplayName" to { _ -> "Synthetic Contact" },
                    "getExpiredMessageIds" to { _ -> emptySet<String>() },
                    "getOrPutMessageExpiryAnchorMillis" to { a -> a[1] },
                    "getOrPutPendingTxFirstSeenMillis" to { a -> a[1] },
                    "getConversationMode" to { _ -> mode },
                    "getConversationModeOrNull" to { _ -> mode },
                    "getPendingMessages" to { _ -> rows.all() },
                    "getNostrReactions" to { _ -> emptyList<Any>() },
                    "getHiddenMessageIds" to { _ -> emptySet<String>() },
                ),
            )

        suspend fun start() {
            val vm = PaymentHarness.paymentViewModel(PaymentPrefs(PEER), PaymentSeam(PEER))
            PaymentHarness.setField(vm, "zchatPreferences", rows.over(prefs.proxy))
            PaymentHarness.setField(vm, "contactBook", ScanPassHarness.noContacts())
            PaymentHarness.setField(vm, "transactionRepository", repository())
            PaymentHarness.setField(vm, "synchronizerProvider", ScanPassHarness.synchronizerProvider(synchronizer()))
            PaymentHarness.setField(vm, "_currentUserAddress", MutableStateFlow<String?>(ME))
            PaymentHarness.setField(vm, "decryptedTextCache", ConcurrentHashMap<String, String>())
            PaymentHarness.setField(vm, "decryptFailedPeers", ConcurrentHashMap.newKeySet<String>())
            PaymentHarness.setField(vm, "hiddenMessages", MutableStateFlow<Set<String>>(emptySet()))
            PaymentHarness.setField(vm, "restoreRecheck", MutableStateFlow(0))
            PaymentHarness.setField(vm, "peerStatuses", MutableStateFlow<Map<String, Any>>(emptyMap()))
            PaymentHarness.setField(vm, "pendingMessages", pending)
            PaymentHarness.setField(vm, "_chatListState", live)
            PaymentHarness.setField(vm, "ttlClock", { T0 + 120_000 })

            val render =
                ChatViewModel::class.java.declaredMethods
                    .first { it.name == "conversationRenderFlow" && it.parameterCount == 2 }
                    .apply { isAccessible = true }

            // The transaction list never changes: one empty, fully scanned list.
            @Suppress("UNCHECKED_CAST")
            val pass = invoke { render.invoke(vm, flowOf(emptyList<Transaction>() to true), ME) } as Flow<List<Conversation>>
            listScope.launch {
                pass.collect { conversations ->
                    live.value = ChatListState.Success(conversations = conversations, currentUserAddress = ME)
                }
            }
            val firstPass = withTimeoutOrNull(SHOW_WAIT_MS) { while (live.value !is ChatListState.Success) delay(10) } != null
            assertTrue("fixture: the list's first pass did not finish", firstPass)
            listScope.launch { vm.displayChatList().collect { display.value = it } }

            // The live followers its init starts: the local-message reader and every store follower.
            val followers =
                ChatViewModel::class.java.declaredMethods.filter {
                    it.parameterCount == 0 && (it.name == "observeLocalMessages" || it.name.startsWith("follow"))
                }
            assertTrue("fixture: the list has no store follower", followers.any { it.name == "followStoredSends" })
            for (follower in followers) {
                follower.isAccessible = true
                (invoke { follower.invoke(vm) } as? Job)?.let { jobs += it }
            }
            this.vm = vm
            val displayed = withTimeoutOrNull(SHOW_WAIT_MS) { while (display.value !is ChatListState.Success) delay(10) } != null
            assertTrue("fixture: the list displayed nothing", displayed)
        }

        /** What a new list does at its start: read the store's pending rows. */
        fun reload() = invoke { PaymentHarness.loadPendingMessagesFromPrefs(vm!!) }

        fun stop() {
            jobs.forEach { it.cancel() }
            listScope.coroutineContext[Job]?.children?.forEach { it.cancel() }
        }

        fun showsPeer(): Boolean = (display.value as? ChatListState.Success)?.conversations?.any { it.peerAddress == PEER } == true
    }

    /** New Chat's store, swapped after it was built: every call but the pending rows still reaches the world's store. */
    private fun useStore(
        vm: ZchatComposeVM,
        store: ZchatPreferences,
    ) = ZchatComposeVM::class.java
        .getDeclaredField("zchatPreferences")
        .apply { isAccessible = true }
        .set(vm, store)

    private fun invoke(call: () -> Any?): Any? =
        try {
            call()
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }

    private fun repository(): TransactionRepository =
        Proxy.newProxyInstance(TransactionRepository::class.java.classLoader, arrayOf(TransactionRepository::class.java)) {
            p,
            method,
            args,
            ->
            when (method.name) {
                "getMemos" -> emptyList<String>()
                "hashCode" -> System.identityHashCode(p)
                "equals" -> p === args?.get(0)
                "toString" -> "UnchangedRepository"
                else -> error("unexpected TransactionRepository.${method.name}")
            }
        } as TransactionRepository

    private fun synchronizer(): Synchronizer =
        Proxy.newProxyInstance(Synchronizer::class.java.classLoader, arrayOf(Synchronizer::class.java)) {
            p,
            method,
            args,
            ->
            when (method.name) {
                "getFullyScannedHeight", "getNetworkHeight" -> MutableStateFlow(BlockHeight.new(ScanPassHarness.SCANNED))
                "hashCode" -> System.identityHashCode(p)
                "equals" -> p === args?.get(0)
                "toString" -> "UnchangedSynchronizer"
                else -> error("unexpected Synchronizer.${method.name}")
            }
        } as Synchronizer
}
