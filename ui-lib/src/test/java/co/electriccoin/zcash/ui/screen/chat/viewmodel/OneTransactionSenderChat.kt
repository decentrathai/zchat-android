package co.electriccoin.zcash.ui.screen.chat.viewmodel

import androidx.lifecycle.ViewModelStore
import cash.z.ecc.android.sdk.model.Memo
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.UnifiedSpendingKey
import cash.z.ecc.android.sdk.model.WalletAddress
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.datasource.OnTransactionsStored
import co.electriccoin.zcash.ui.common.datasource.ProposalDataSource
import co.electriccoin.zcash.ui.common.datasource.StoredTransaction
import co.electriccoin.zcash.ui.common.datasource.Zip321TransactionProposal
import co.electriccoin.zcash.ui.common.model.FeeProbe
import co.electriccoin.zcash.ui.common.model.ProposalChange
import co.electriccoin.zcash.ui.common.model.SubmitResult
import co.electriccoin.zcash.ui.common.model.WalletAccount
import co.electriccoin.zcash.ui.common.repository.ZashiProposalRepositoryImpl
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeAccountDataSource
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeKeystoneProposalRepository
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeZashiSpendingKeyDataSource
import co.electriccoin.zcash.ui.common.usecase.Zc101RecordingNavigationRouter
import co.electriccoin.zcash.ui.common.usecase.Zc101RecordingProposalDataSource
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupKind
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.HandshakePaidRecord
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.usecase.CreateChunkedMessageProposalUseCase
import co.electriccoin.zcash.ui.screen.chat.usecase.zip321Amounts
import kotlinx.coroutines.CompletableDeferred
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-1274 sender REDs (tests 19-34): one new contact over the REAL ChatViewModel send path (the in-chat first message),
 * the real use case and repository, and the in-memory twin of the send-attempt ledger installed as `sendAttempts`
 * ([LedgerWorld.install]). Built on [FirstMessagePlanChat] (drafts, owed marks, rows) like [FundsConfirmingChat]; this adds
 * - [store]: the markers a bundle writes ([BundleStore]: isOwnBootSent, sentNostrBootPubkey, the paid records, the owed
 *   reason, the covered-setup records) with refusals, throws and after-write hooks per method;
 * - [funds]: the SDK seam ([BundleFunds]): every request, the proposal bytes it builds (Ironwood payments per index unless
 *   a test changes [BundleFunds.shape]), `onStored` with a stored id and its expiry, held or failing builds and submits;
 * - [block], [chatOpen], [restart] (what a tip, a chat open and the end of the process do).
 * No seam name is needed to drive it (OneTransactionSenderSeams.kt lists the new names the tests read). Synthetic only.
 */
internal class BundleChat(
    val peer: String,
    mode: ConversationMode = ConversationMode.VAULT,
    relayKeyKnown: Boolean = false,
) {
    val chat = FirstMessagePlanChat(peer)
    val ledgerWorld = LedgerWorld(peer).also { it.scriptAccountHash(ACCOUNT) }
    val ledger: LedgerDouble get() = ledgerWorld.ledger
    val funds = BundleFunds(peer)
    val store = BundleStore(chat.prefs)

    /** What the plan check answers: Fundable, WaitForFunds, NotFundable. */
    @Volatile var plan: String = "Fundable"
    private var height = FundsConfirmingChat.START_HEIGHT

    init {
        chat.fixture.mode = mode
        if (relayKeyKnown) {
            store.peerRelayKey = PEER_RELAY_KEY
            NostrChatBridge.registerPublisher { _, _ -> NostrChatBridge.PublishResult(1, "synthetic-bundle-rumor") }
        }
        store.timeline = ledgerWorld.timeline
    }

    suspend fun screen(): ChatViewModel {
        val vm = chat.viewModel(null, leaveCheckNull = true)
        FirstMessagePlanApi.install(vm, planCheck())
        PaymentHarness.setField(vm, "zchatPreferences", store.proxy)
        PaymentHarness.setField(vm, "createChunkedMessageProposal", useCase())
        AutoSpendVm.setField(vm, "addressCache", NoOpAddressCache.proxy)
        ledgerWorld.install(vm)
        canHideMessages(vm)
        // What a Tunnel text's relay route reads (as LedgerWorld.openVm sets them).
        PaymentHarness.setField(vm, "replyRefSentinel", '\u0001')
        PaymentHarness.setField(vm, "replyRefPrefix", "\u0001RPL:")
        PaymentHarness.setField(vm, "replyPreviewSep", '\u001f')
        return vm
    }

    /** Types [text] and taps Send; true when the screen accepted it. */
    suspend fun type(
        vm: ChatViewModel,
        text: String = TEXT,
    ): Boolean = chat.typeAndSend(vm, text)

    /** The open question, or null. */
    fun question(vm: ChatViewModel): SendMessageState.NeedsPaidActionConfirmation? =
        HandshakeHarness.sendMessageState(vm) as? SendMessageState.NeedsPaidActionConfirmation

    fun questionAction(vm: ChatViewModel): String? = question(vm)?.confirmation?.action?.name

    fun questionTotal(vm: ChatViewModel): Long? = question(vm)?.confirmation?.totalCost?.value

    /** Pay on the open question, then waits until the payments stop. */
    suspend fun pay(vm: ChatViewModel) {
        vm.confirmPaidAction()
        HandshakeHarness.awaitIdle(vm)
        settled()
    }

    /** Types, is asked, pays; returns the total the question showed (fails when nothing was asked). */
    suspend fun sendFirstContact(
        vm: ChatViewModel,
        text: String = TEXT,
    ): Long {
        type(vm, text)
        val total =
            questionTotal(vm)
                ?: throw AssertionError("a first message was not asked its price: ${HandshakeHarness.sendMessageState(vm)}")
        pay(vm)
        return total
    }

    fun block(vararg screens: ChatViewModel) {
        height++
        for (vm in screens) {
            PaymentHarness.setBlockHeight(vm, height)
            chat.tick(vm, height)
        }
    }

    /** A chat open: the owed-KEX retry and the Tunnel bootstrap, as the screen runs them. */
    suspend fun chatOpen(vm: ChatViewModel) {
        vm.retryOwedKeyExchange(peer)
        vm.ensureNostrBootstrapSent(peer, false)
        HandshakeHarness.awaitIdle(vm)
    }

    /**
     * ZC-2285: a chat open while [BundleFunds.holdBuilds] parks a build. The same calls as [chatOpen], but it never waits on
     * the process-wide send scope (the parked build runs there and waits on the test's own gate); it waits only a quiet
     * time for a build of its own to start.
     */
    suspend fun chatOpenDuringHold(vm: ChatViewModel) {
        val before = funds.proposed.size
        vm.retryOwedKeyExchange(peer)
        vm.ensureNostrBootstrapSent(peer, false)
        PaymentHarness.eventually(FundsConfirmingChat.QUIET_MS) { funds.proposed.size > before }
    }

    fun leave(vm: ChatViewModel) {
        ViewModelStore().apply { put("chat", vm) }.clear()
    }

    /** The process ended: every job and process-wide set gone, only the stores and the ledger are left. */
    suspend fun restart(vararg oldScreens: ChatViewModel): ChatViewModel {
        oldScreens.forEach(::leave)
        HandshakeHarness.cancelHeldAcceptSends()
        LedgerProcess.reset()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        LiveSenders.resetForTest()
        return screen().also(PaymentHarness::loadPendingMessagesFromPrefs)
    }

    /** Waits until no further submit or proposal arrives. */
    suspend fun settled() {
        while (true) {
            val before = funds.proposed.size to funds.submits.get()
            PaymentHarness.eventually(FundsConfirmingChat.QUIET_MS) { (funds.proposed.size to funds.submits.get()) != before }
            if ((funds.proposed.size to funds.submits.get()) == before) return
        }
    }

    fun row(): ZchatPreferences.PendingMessageData? =
        chat.prefs.getPendingMessages().firstOrNull { it.peerAddress == peer && it.isOutgoing && it.id.startsWith("pending_") }

    fun bundleEntries(): List<EntryView> = ledger.all().filter(BundleEntries::isBundle)

    fun bundleEntry(kind: String): EntryView? = bundleEntries().singleOrNull { it.kind == kind }

    /** What was paid in total by the n-th submitted request (its outputs and its fee). */
    fun paidBySubmit(n: Int): Long = funds.paidFigures[n]

    /** Requests that were submitted (handed to the SDK past onStored). */
    fun submittedUris(): List<String> = funds.submittedUris.toList()

    fun kexSlot(): String = HandshakePaidRecord.slot(AutomaticSetupKind.KEX, peer)

    fun zbootSlot(): String = HandshakePaidRecord.slot(AutomaticSetupKind.ZBOOT, peer)

    fun ourKey(): String? = chat.prefs.getE2EOurPublicKey(peer)

    private fun planCheck(): Any {
        val iface = FirstMessagePlanApi.cls(FirstMessagePlanApi.CHECK)
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { p, method, args ->
            when (method.name) {
                "check" -> FirstMessagePlanApi.answer(plan)
                "toString" -> "BundlePlan"
                "hashCode" -> System.identityHashCode(p)
                "equals" -> p === args?.get(0)
                else -> throw UnsupportedOperationException("unexpected plan check call: ${method.name}")
            }
        }
    }

    private suspend fun useCase(): CreateChunkedMessageProposalUseCase {
        val accounts = Zc101FakeAccountDataSource(syntheticZashiAccount())
        return CreateChunkedMessageProposalUseCase(
            keystoneProposalRepository = Zc101FakeKeystoneProposalRepository(),
            zashiProposalRepository =
                ZashiProposalRepositoryImpl(
                    accountDataSource = accounts,
                    proposalDataSource = funds,
                    zashiSpendingKeyDataSource = Zc101FakeZashiSpendingKeyDataSource(),
                ).also { SendHarnessScopes.current().own(it) },
            accountDataSource = accounts,
            navigationRouter = Zc101RecordingNavigationRouter(),
            biometricRepository = HandshakeHarness.ApprovingBiometricRepository,
        )
    }

    companion object {
        const val ACCOUNT = "0123456789abcdef"
        const val TEXT = "synthetic first words in one transaction"
        val PEER_RELAY_KEY = "cd".repeat(32)

        /** Clears process state before and after a sender test. */
        fun resetProcess() {
            LedgerProcess.reset()
            AutoSpendVm.setHistoryRead(true)
            FirstMessagePlanChat.resetOwedKexState()
            LiveSenders.resetForTest()
            NostrChatBridge.unregisterPublisher()
        }
    }
}

/** The kill of a process at one exact point: a cancellation every catch on the send path rethrows. */
internal fun killHere(): Nothing = throw LedgerProcess.Killed()

/**
 * The store of a [BundleChat]: the markers, paid records and owed reason a bundle writes, over [FirstMessagePlanChat]'s
 * prefs (drafts, owed marks, rows, keys). Every call is in [calls]; [refused] makes a Boolean write answer false (and a
 * row commit throw, as the checked commit does), [throwing] makes a call throw, [afterWrite] runs after a write landed.
 */
internal class BundleStore(
    private val inner: ZchatPreferences,
) {
    val calls: MutableList<Pair<String, List<Any?>>> = Collections.synchronizedList(mutableListOf())
    val ownBootSent = ConcurrentHashMap<String, Boolean>()
    val sentBoot = ConcurrentHashMap<String, String>()
    val paidRecords = ConcurrentHashMap<String, String>()
    val reasons = ConcurrentHashMap<String, String>()
    val quotedSetup = ConcurrentHashMap<String, String>()

    /** ZC-2316 (W-205, seam 10): the contacts whose first-contact question was cancelled, as the app's store keeps them. */
    val declinedFirstContacts = ConcurrentHashMap<String, Boolean>()
    val hidden: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val refused: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val throwing: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val afterWrite = ConcurrentHashMap<String, (List<Any?>) -> Unit>()

    /** Per-method answers that replace the store's own (a test's world: an own address, a complete exchange). */
    val answers = ConcurrentHashMap<String, (List<Any?>) -> Any?>()

    /** A row commit carrying a submit record is refused (the row's submit record of step 4). */
    @Volatile var refuseSubmitRecord = false

    @Volatile var exchangeComplete = false

    @Volatile var peerRelayKey: String? = null

    @Volatile var timeline: MutableList<String>? = null

    fun called(name: String): List<List<Any?>> = synchronized(calls) { calls.filter { it.first == name }.map { it.second } }

    /** Every value [name] was written with as its second argument, in order. */
    fun written(name: String): List<Any?> = called(name).map { it.getOrNull(1) }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    val proxy: ZchatPreferences =
        Proxy.newProxyInstance(
            ZchatPreferences::class.java.classLoader,
            arrayOf(ZchatPreferences::class.java),
        ) { p, method, args ->
            fun arg(i: Int) = args!![i]
            val name = method.name
            when (name) {
                "toString" -> return@newProxyInstance "BundleStore"
                "hashCode" -> return@newProxyInstance System.identityHashCode(p)
                "equals" -> return@newProxyInstance p === args?.get(0)
            }
            val list = args?.toList() ?: emptyList()
            calls += name to list
            if (name in throwing) throw IllegalStateException("synthetic: the store cannot do $name")
            answers[name]?.let { return@newProxyInstance it(list) }
            val isWrite = WRITES.any { name.startsWith(it) }
            if (isWrite) timeline?.add("prefs:$name")
            if (isWrite && name in refused) {
                return@newProxyInstance if (method.returnType == java.lang.Boolean.TYPE) false else null
            }
            if (refuseSubmitRecord && (name == "commitPendingMessage" || name == "addPendingMessage")) {
                val row = arg(0) as ZchatPreferences.PendingMessageData
                if (row.submitStartedAtMillis != null) throw IllegalStateException("synthetic: the submit record was not written")
            }
            val result =
                when (name) {
                    "isOwnBootSent" -> ownBootSent[arg(0) as String] ?: false
                    "setOwnBootSent" -> {
                        ownBootSent[arg(0) as String] = arg(1) as Boolean
                        true
                    }
                    "getSentNostrBootPubkey" -> sentBoot[arg(0) as String]
                    "setSentNostrBootPubkey" -> {
                        (arg(1) as String?)?.let { sentBoot[arg(0) as String] = it } ?: sentBoot.remove(arg(0) as String)
                        true
                    }
                    "getHandshakePaidRecord" -> paidRecords[arg(0) as String]
                    "setHandshakePaidRecord" -> {
                        (arg(1) as String?)?.let { paidRecords[arg(0) as String] = it } ?: paidRecords.remove(arg(0) as String)
                        true
                    }
                    "getKexOwedReason" -> reasons[arg(0) as String]
                    "setKexOwedReason" -> {
                        (arg(1) as String?)?.let { reasons[arg(0) as String] = it } ?: reasons.remove(arg(0) as String)
                        true
                    }
                    "getQuotedChatSetup" -> quotedSetup[arg(0) as String]
                    "getQuotedChatSetupPeers" -> quotedSetup.keys.toSet()
                    "setQuotedChatSetup" -> {
                        (arg(1) as String?)?.let { quotedSetup[arg(0) as String] = it } ?: quotedSetup.remove(arg(0) as String)
                        true
                    }
                    "isFirstContactDeclined" -> declinedFirstContacts[arg(0) as String] ?: false
                    "setFirstContactDeclined" -> {
                        if (arg(1) as Boolean) {
                            declinedFirstContacts[arg(0) as String] = true
                        } else {
                            declinedFirstContacts.remove(arg(0) as String)
                        }
                        true
                    }
                    "getPeerNostrPubkey" -> peerRelayKey
                    "isE2EKeyExchangeComplete" -> exchangeComplete
                    "getHiddenMessageIds" -> HashSet(hidden)
                    "hideMessage" -> {
                        hidden += arg(0) as String
                        true
                    }
                    "hideMessages" -> {
                        @Suppress("UNCHECKED_CAST")
                        hidden += arg(0) as Set<String>
                        true
                    }
                    else ->
                        try {
                            method.invoke(inner, *(args ?: emptyArray()))
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }
            afterWrite[name]?.invoke(list)
            result
        } as ZchatPreferences

    private companion object {
        val WRITES = listOf("set", "mark", "clear", "add", "commit", "remove", "restore", "save", "delete", "store", "record", "hide")
    }
}

/**
 * The SDK seam of a [BundleChat]. Every request is in [proposed]; each build answers a real proposal ([shape] decides its
 * payments' pools by index and its change; the fee is [fee] plus [feeDelta]); the probe is that same proposal read through
 * [BundleSeams.probeOf]. The three-argument submit hands the stored id to `onStored` first (a throw there submits
 * nothing), then counts the submit; [holdSubmits] and [holdBuilds] keep them open; [beforeStored] runs before `onStored`.
 */
internal class BundleFunds(
    private val peer: String,
    private val recording: Zc101RecordingProposalDataSource = Zc101RecordingProposalDataSource(),
) : ProposalDataSource by recording {
    val probed: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val proposed: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val submittedUris: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val stored: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val paidFigures: MutableList<Long> = Collections.synchronizedList(mutableListOf())
    val submits = AtomicInteger(0)

    @Volatile var fee: Long = FundsConfirmingChat.NORMAL_FEE

    /** Added to the fee of every real build (the price moved after the question). */
    @Volatile var feeDelta: Long = 0L

    /** The payments (index, pool) and change of the proposal for a request of n payments. */
    @Volatile var shape: (Int) -> Pair<List<Pair<Int?, Int>>, List<ProposalChange>> = { n ->
        BundleProposalBytes.ironwood(n) to listOf(ProposalChange(500_000L, co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_IRONWOOD))
    }

    /** Applies to real builds only (the probe keeps [shape]). */
    @Volatile var builtShape: ((Int) -> Pair<List<Pair<Int?, Int>>, List<ProposalChange>>)? = null

    @Volatile var probeAnswer: (() -> FeeProbe)? = null

    /** While set, every real build throws it (nothing is stored or submitted). */
    @Volatile var failBuildsWith: Exception? = null

    @Volatile var holdBuilds: CompletableDeferred<Unit>? = null
    val buildEntered = CompletableDeferred<Unit>()

    @Volatile var holdSubmits: CompletableDeferred<Unit>? = null
    val submitEntered = CompletableDeferred<Unit>()

    @Volatile var beforeStored: (() -> Unit)? = null

    @Volatile var outcome: (Int, List<String>) -> SubmitResult = { _, ids -> SubmitResult.Success(ids) }

    @Volatile var expiry: Long = SendAttemptHarness.H + IdsHandshakeSeam.EXPIRY_AHEAD

    private val built = Collections.synchronizedMap(IdentityHashMap<Proposal, Pair<String, Long>>())
    private val nextId = AtomicInteger(FIRST_ID)

    private fun payments(uri: String): Int = zip321Amounts(uri).size

    private fun bytesFor(
        uri: String,
        realBuild: Boolean,
    ): ByteArray {
        val (payments, change) = ((if (realBuild) builtShape else null) ?: shape)(payments(uri))
        return BundleProposalBytes.bytes(payments, change, fee + if (realBuild) feeDelta else 0L)
    }

    override suspend fun probeZip321Fee(
        account: WalletAccount,
        zip321Uri: String,
    ): FeeProbe {
        probed += zip321Uri
        probeAnswer?.let { return it() }
        return BundleSeams.probeOf(BundleProposalBytes.proposal(bytesFor(zip321Uri, realBuild = false)))
    }

    override suspend fun createZip321Proposal(
        account: WalletAccount,
        zip321Uri: String,
        allowMultiPayment: Boolean,
    ): Zip321TransactionProposal {
        proposed += zip321Uri
        buildEntered.complete(Unit)
        holdBuilds?.await()
        failBuildsWith?.let { throw it }
        val proposal = BundleProposalBytes.proposal(bytesFor(zip321Uri, realBuild = true))
        built[proposal] = zip321Uri to (zip321Amounts(zip321Uri).sum() + proposal.totalFeeRequired().value)
        return Zip321TransactionProposal(
            destination = WalletAddress.Unified.new(peer),
            amount = Zatoshi(1_000L),
            memo = Memo("synthetic-bundle-memo"),
            proposal = proposal,
        )
    }

    override suspend fun submitTransaction(
        proposal: Proposal,
        usk: UnifiedSpendingKey,
        onStored: OnTransactionsStored,
    ): SubmitResult {
        val id = SendAttemptHarness.txId(nextId.getAndIncrement())
        stored += id
        beforeStored?.invoke()
        try {
            onStored(listOf(StoredTransaction(id, expiry)))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return SubmitResult.SentUnconfirmed(listOf(id), "the stored ids were not recorded")
        }
        return counted(proposal, listOf(id))
    }

    override suspend fun submitTransaction(
        proposal: Proposal,
        usk: UnifiedSpendingKey,
    ): SubmitResult {
        val id = SendAttemptHarness.txId(nextId.getAndIncrement())
        stored += id
        return counted(proposal, listOf(id))
    }

    private suspend fun counted(
        proposal: Proposal,
        ids: List<String>,
    ): SubmitResult {
        val (uri, paid) = built[proposal] ?: ("unknown" to 0L)
        submittedUris += uri
        paidFigures += paid
        val n = submits.incrementAndGet()
        submitEntered.complete(Unit)
        holdSubmits?.await()
        return outcome(n, ids)
    }

    companion object {
        const val FIRST_ID = 9_101
    }
}
