package co.electriccoin.zcash.ui.screen.chat.viewmodel

import androidx.lifecycle.viewModelScope
import cash.z.ecc.android.sdk.Synchronizer
import cash.z.ecc.android.sdk.model.Memo
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.TransactionId
import cash.z.ecc.android.sdk.model.UnifiedSpendingKey
import cash.z.ecc.android.sdk.model.WalletAddress
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.type.AddressType
import co.electriccoin.zcash.ui.common.datasource.ProposalDataSource
import co.electriccoin.zcash.ui.common.datasource.Zip321TransactionProposal
import co.electriccoin.zcash.ui.common.model.FeeProbe
import co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_IRONWOOD
import co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_ORCHARD
import co.electriccoin.zcash.ui.common.model.PlanProbe
import co.electriccoin.zcash.ui.common.model.ProposalInputOutpoint
import co.electriccoin.zcash.ui.common.model.SubmitResult
import co.electriccoin.zcash.ui.common.model.SynchronizerError
import co.electriccoin.zcash.ui.common.model.WalletAccount
import co.electriccoin.zcash.ui.common.provider.SynchronizerProvider
import co.electriccoin.zcash.ui.common.repository.Transaction
import co.electriccoin.zcash.ui.common.repository.TransactionRepository
import co.electriccoin.zcash.ui.common.repository.ZashiProposalRepositoryImpl
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptEnvironment
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptLedger
import co.electriccoin.zcash.ui.common.sendattempt.WalletSendAttemptEnvironment
import co.electriccoin.zcash.ui.common.usecase.GetDefaultUnifiedAddressUseCase
import co.electriccoin.zcash.ui.common.usecase.GetSelectedWalletAccountUseCase
import co.electriccoin.zcash.ui.common.usecase.PrefillZchatUseCase
import co.electriccoin.zcash.ui.common.usecase.ValidateAddressUseCase
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeKeystoneProposalRepository
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeZashiSpendingKeyDataSource
import co.electriccoin.zcash.ui.common.usecase.Zc101RecordingNavigationRouter
import co.electriccoin.zcash.ui.common.usecase.Zc101RecordingProposalDataSource
import co.electriccoin.zcash.ui.common.usecase.Zc101SuspendingBiometricRepository
import co.electriccoin.zcash.ui.screen.chat.crypto.SeedDerivedE2EKeyProvider
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.Contact
import co.electriccoin.zcash.ui.screen.chat.model.ContactBook
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.ZchatComposeState
import co.electriccoin.zcash.ui.screen.chat.usecase.CreateChunkedMessageProposalUseCase
import co.electriccoin.zcash.ui.screen.chat.usecase.zip317ChatPrice
import co.electriccoin.zcash.ui.screen.chat.usecase.zip321Amounts
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-1274 test 19 (New Chat twin) and test 20: a real ZchatComposeVM over the real use case and repository, as in
 * NewChatAsksTheExactPriceBeforeItPaysTest. Probes are priced like SDK 3.0.0 ([zip317ChatPrice]) and read from the same
 * proposal bytes the build answers ([BundleSeams.probeOf]: Ironwood payments per index, Ironwood change); the store keeps
 * what a send writes (keys, markers, paid records, covered-setup records) and logs every call. Synthetic only.
 *
 * ZC-2284: New Chat's one transaction needs what the in-chat one has: the seed the relay identity of KZ derives from
 * ([FixtureSeedWalletProvider], the SDK's public test seed) and the send-attempt ledger every bundle records in (fail
 * closed without it): the in-memory twin [ledger] under the app's own [WalletSendAttemptEnvironment] over [accounts].
 * They reach ZchatComposeVM as the named constructor parameters `persistableWalletProvider` and `sendAttempts` (the
 * names ChatViewModel uses), which the implementer adds to ZchatComposeVM and its Koin definition.
 *
 * ZC-2329: SPEC draft 3 section 2.2 sends a first contact as one transaction only after this process has read its own
 * restored history ([SeedDerivedE2EKeyProvider.processOwnHistoryRead], and the history pass's own flag that
 * [AutoSpendVm.setHistoryRead] raises). The world has read it: it raises both flags when it is made and puts back what
 * it found in [close], so no result depends on which test ran before.
 */
internal class NewChatBundleWorld(
    /** ZC-2780: the wallet's spendable Ironwood notes, oldest first (the account's balance is their sum). */
    notes: List<Long> = listOf(ONE_NOTE),
    /** ZC-2789: an unmoved old balance in [oldPool] (Orchard or Sapling), oldest first; default none. */
    oldNotes: List<Long> = emptyList(),
    oldPool: Int = PROPOSAL_POOL_ORCHARD,
    /** ZC-2959: the address the wallet answers as its own (a receiver's history pass needs a Bech32m-valid one). */
    val selfAddress: String = SELF_ADDRESS,
) {
    val vms = mutableListOf<ZchatComposeVM>()
    val accounts =
        ChangingAccountDataSource(
            walletWith(orchard = if (oldPool == PROPOSAL_POOL_ORCHARD) oldNotes.sum() else 0, ironwood = notes.sum()),
        )
    val proposals =
        Proposals(notes).also {
            it.oldNotes = oldNotes
            it.oldPool = oldPool
        }
    val navigationRouter = Zc101RecordingNavigationRouter()
    val store = Store()

    /** ZC-2329: the process flags as they were before this world, put back in [close]. */
    private val ownHistoryReadBefore = SeedDerivedE2EKeyProvider.processOwnHistoryRead.getAndSet(true)
    private val historyReadBefore = historyPassFlag()?.getAndSet(true)

    /** ZC-2284: the in-memory twin of the send-attempt ledger, and the environment New Chat records its bundle in. */
    val ledger = LedgerDouble()
    val sendAttempts: SendAttemptEnvironment =
        WalletSendAttemptEnvironment(
            ledger.proxy as? SendAttemptLedger ?: error("fixture: this build has no send-attempt ledger twin"),
            accounts,
        )

    fun close() {
        vms.forEach { it.viewModelScope.cancel() }
        kotlinx.coroutines.runBlocking {
            vms.toList().forEach { screen ->
                withTimeoutOrNull(5_000L) { screen.viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.join() }
            }
        }
        vms.clear()
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(ownHistoryReadBefore)
        historyReadBefore?.let { historyPassFlag()?.set(it) }
    }

    /** ZC-2329: ChatViewModel's process-wide "history pass read" flag (the one [AutoSpendVm.setHistoryRead] writes). */
    private fun historyPassFlag(): AtomicBoolean? =
        ChatViewModel::class.java
            .declaredFields
            .firstOrNull { it.name == "processHistoryRead" && Modifier.isStatic(it.modifiers) }
            ?.apply { isAccessible = true }
            ?.get(null) as? AtomicBoolean

    /** New Chat with the peer and [message] typed, in [mode]. */
    suspend fun typed(
        mode: ConversationMode,
        message: String = MESSAGE,
    ): ZchatComposeVM {
        store.storedMode = if (mode == ConversationMode.TUNNEL) null else mode
        val vm = build()
        vm.ready().onRecipientChange(PEER_ADDRESS)
        vm.ready().onMessageChange(message)
        if (vm.ready().selectedMode != mode) vm.ready().onModeSelect(mode)
        store.calls.clear()
        return vm
    }

    /**
     * ZC-2782: the wallet now holds [notes] (oldest first): the account's balance is their sum and every later probe and
     * build reads them, as a spend elsewhere between the question and Pay leaves the wallet.
     */
    fun spendableNow(vararg notes: Long) {
        proposals.notes = notes.toList()
        accounts.account.value = walletWith(orchard = 0, ironwood = notes.sum())
    }

    /**
     * ZC-2793: as [spendableNow], but the old balance ([Proposals.oldNotes] in [Proposals.oldPool]) stays: the user spent
     * Ironwood between the question and Pay, the Orchard or Sapling notes are untouched.
     */
    fun ironwoodNowKeepingOldPool(vararg notes: Long) {
        proposals.notes = notes.toList()
        val orchard = if (proposals.oldPool == PROPOSAL_POOL_ORCHARD) proposals.oldNotes.sum() else 0
        accounts.account.value = walletWith(orchard = orchard, ironwood = notes.sum())
    }

    suspend fun tap(vm: ZchatComposeVM) {
        vm.ready().onSendClick()
        settle(vm)
    }

    suspend fun settle(vm: ZchatComposeVM) {
        withTimeout(TIMEOUT_MS) {
            while (true) {
                val state = vm.state.value
                val busy = state is ZchatComposeState.Loading || NewChatPriceQuestion.askingPrice(state)
                val sending = state is ZchatComposeState.Ready && state.isSending
                if (NewChatPriceQuestion.open(vm) != null || navigationRouter.commands.isNotEmpty()) break
                if (!busy && !sending) break
                delay(POLL_MS)
            }
        }
        // Covered legs and anything a send launches after it navigated.
        delay(QUIET_MS)
    }

    fun ZchatComposeVM.ready(): ZchatComposeState.Ready =
        state.value as? ZchatComposeState.Ready ?: error("VM state was ${state.value}, expected Ready")

    private fun build(): ZchatComposeVM {
        val synchronizerProvider = AnsweringSynchronizerProvider(selfAddress)
        val getSelectedWalletAccount = GetSelectedWalletAccountUseCase(accounts)
        val vm =
            ZchatComposeVM(
                contactBook = EmptyContactBook(),
                getSelectedWalletAccount = getSelectedWalletAccount,
                getDefaultUnifiedAddress = GetDefaultUnifiedAddressUseCase(synchronizerProvider, getSelectedWalletAccount),
                createChunkedMessageProposal =
                    CreateChunkedMessageProposalUseCase(
                        keystoneProposalRepository = Zc101FakeKeystoneProposalRepository(),
                        zashiProposalRepository =
                            ZashiProposalRepositoryImpl(
                                accountDataSource = accounts,
                                proposalDataSource = proposals,
                                zashiSpendingKeyDataSource = Zc101FakeZashiSpendingKeyDataSource(),
                            ),
                        accountDataSource = accounts,
                        navigationRouter = Zc101RecordingNavigationRouter(),
                        biometricRepository = Zc101SuspendingBiometricRepository().apply { approve() },
                    ),
                navigationRouter = navigationRouter,
                prefillZchat = PrefillZchatUseCase(),
                transactionRepository = EmptyTransactionRepository(),
                zchatPreferences = store.proxy,
                validateAddress = ValidateAddressUseCase(synchronizerProvider),
                persistableWalletProvider = FixtureSeedWalletProvider,
                sendAttempts = sendAttempts,
            )
        vms += vm
        return vm
    }

    /** The store: answers what New Chat reads, keeps what a send writes, logs every call. */
    class Store {
        val calls: MutableList<Pair<String, List<Any?>>> = Collections.synchronizedList(mutableListOf())
        val values = ConcurrentHashMap<String, Any>()

        @Volatile var storedMode: ConversationMode? = ConversationMode.VAULT

        @Volatile var initSubmitted = false

        fun called(name: String): List<List<Any?>> = synchronized(calls) { calls.filter { it.first == name }.map { it.second } }

        private fun key(
            what: String,
            arg: Any?,
        ) = "$what:$arg"

        @Suppress("CyclomaticComplexMethod")
        val proxy: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { p, method, args ->
                fun arg(i: Int) = args!![i]
                when (method.name) {
                    "toString" -> return@newProxyInstance "NewChatBundleStore"
                    "hashCode" -> return@newProxyInstance System.identityHashCode(p)
                    "equals" -> return@newProxyInstance p === args?.get(0)
                }
                calls += method.name to (args?.toList() ?: emptyList())
                when (method.name) {
                    "getConversationModeOrNull" -> storedMode
                    "getConversationMode" -> storedMode ?: ConversationMode.VAULT
                    "setConversationMode" -> {
                        storedMode = arg(1) as ConversationMode
                        null
                    }
                    "hasAcknowledgedMessageCost", "hasConsentedToHandshakeSpend" -> true
                    "isE2EEnabled" -> false
                    "needsConversationInit" -> !initSubmitted
                    "markConversationInitSubmitted" -> {
                        initSubmitted = true
                        nothing(method.returnType, write = true)
                    }
                    "getOrCreateConversationIdForMessage", "getOrCreateConversationId" -> CONV_ID to !initSubmitted
                    "ownConversationId", "ownConversationIdForStart" -> CONV_ID
                    "setE2EOurKeys" -> {
                        values[key("ourPub", arg(0))] = arg(1) as String
                        values[key("ourPriv", arg(0))] = arg(2) as String
                        null
                    }
                    "getE2EOurPublicKey" -> values[key("ourPub", arg(0))]
                    "getE2EPrivateKey" -> values[key("ourPriv", arg(0))]
                    else -> stored(method, args)
                }
            } as ZchatPreferences

        /** A getX/isX reads what setX wrote for the same first argument; anything else reads empty. */
        private fun stored(
            method: java.lang.reflect.Method,
            args: Array<out Any?>?,
        ): Any? {
            val name = method.name
            val write = WRITES.any { name.startsWith(it) }
            if (name.startsWith("set") && args != null && args.size >= 2) {
                val k = key(name.removePrefix("set"), args[0])
                val v = args[1]
                if (v == null || v == false) values.remove(k) else values[k] = v
                return nothing(method.returnType, write = true)
            }
            for (prefix in listOf("get", "is")) {
                if (name.startsWith(prefix) && args != null && args.size == 1) {
                    values[key(name.removePrefix(prefix), args[0])]?.let { return it }
                }
            }
            return nothing(method.returnType, write)
        }

        private fun nothing(
            type: Class<*>,
            write: Boolean,
        ): Any? =
            when (type) {
                java.lang.Boolean.TYPE -> write
                Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Float.TYPE -> 0f
                java.lang.Double.TYPE -> 0.0
                List::class.java -> emptyList<Any>()
                Set::class.java -> emptySet<Any>()
                Map::class.java -> emptyMap<Any, Any>()
                else -> null
            }

        fun value(
            what: String,
            peer: String,
        ): Any? = values[key(what, peer)]

        private companion object {
            val WRITES = listOf("set", "mark", "clear", "add", "commit", "remove", "restore", "save", "record", "store")
        }
    }

    /**
     * Probes priced by [zip317ChatPrice] over the wallet's [notes], read from the proposal the build answers; every build
     * carries that fee plus [feeDelta]; every probe, build and submit is recorded and every submit succeeds. ZC-2780: a
     * request the notes cannot pay (short, or its change would be dust) probes [FeeProbe.Short], as the SDK refuses it;
     * [probeZip321Plan] answers the first-message plan check over the same notes, each note its own outpoint.
     */
    class Proposals(
        notes: List<Long> = listOf(ONE_NOTE),
        private val recording: Zc101RecordingProposalDataSource = Zc101RecordingProposalDataSource(),
    ) : ProposalDataSource by recording {
        /** ZC-2782: the notes every probe and build reads; [NewChatBundleWorld.spendableNow] changes them mid-test. */
        @Volatile var notes: List<Long> = notes

        /**
         * ZC-2789: an old Orchard or Sapling balance ([oldPool]), oldest first. A plan probe the Ironwood [notes] cannot
         * pay is answered from these, as SDK 3.0.0 funds a request from the first other pool that can
         * (`PoolSpendGating.kt`); the send door then refuses such a build. Default none: an Ironwood-only wallet.
         */
        @Volatile var oldNotes: List<Long> = emptyList()

        @Volatile var oldPool: Int = PROPOSAL_POOL_ORCHARD

        /**
         * ZC-2793: when true, a fee probe the Ironwood [notes] cannot pay is answered from [oldNotes] too, as SDK 3.0.0
         * funds it from the other pool (Orchard inputs flagged, the input pools read as [oldPool]). Default false: a fee
         * probe Ironwood cannot pay is Short, as before.
         */
        @Volatile var oldPoolPaysFeeProbe: Boolean = false

        /** ZC-2789: a plan probe whose request amounts match reports every input with no txid and no index. */
        @Volatile var unreadableInputs: (List<Long>) -> Boolean = { false }

        /** Every plan probe's request, in order. */
        val planProbed: MutableList<String> = Collections.synchronizedList(mutableListOf())

        val probed: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val proposed: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val submitted: MutableList<Proposal> = Collections.synchronizedList(mutableListOf())

        @Volatile var feeDelta = 0L

        private fun feeOf(uri: String): Long = (zip317ChatPrice(notes, zip321Amounts(uri)) as FeeProbe.Built).fee.value

        private fun proposalFor(
            uri: String,
            fee: Long,
        ): Proposal =
            BundleProposalBytes.proposal(BundleProposalBytes.bytes(BundleProposalBytes.ironwood(zip321Amounts(uri).size), fee = fee))

        override suspend fun probeZip321Fee(
            account: WalletAccount,
            zip321Uri: String,
        ): FeeProbe {
            probed += zip321Uri
            if (zip317ChatPrice(notes, zip321Amounts(zip321Uri)) !is FeeProbe.Built) {
                val old = zip317ChatPrice(oldNotes, zip321Amounts(zip321Uri)) as? FeeProbe.Built
                if (!oldPoolPaysFeeProbe || old == null) return FeeProbe.Short
                return old.copy(
                    usesOrchardInputs = oldPool == PROPOSAL_POOL_ORCHARD,
                    change = old.change?.map { it.copy(pool = oldPool) },
                    inputPools = old.inputPools?.map { oldPool },
                )
            }
            return BundleSeams.probeOf(proposalFor(zip321Uri, feeOf(zip321Uri)))
        }

        /** ZC-2780: the plan probe over [notes], oldest first: the notes it spends (one outpoint each) and its change. */
        override suspend fun probeZip321Plan(
            account: WalletAccount,
            zip321Uri: String,
        ): PlanProbe {
            val amounts = zip321Amounts(zip321Uri)
            planProbed += zip321Uri
            val ironwood = zip317ChatPrice(notes, amounts) as? FeeProbe.Built
            val (pool, from) =
                when {
                    ironwood != null -> PROPOSAL_POOL_IRONWOOD to notes
                    zip317ChatPrice(oldNotes, amounts) is FeeProbe.Built -> oldPool to oldNotes
                    else -> return PlanProbe.Short(need = null)
                }
            val built = (ironwood ?: zip317ChatPrice(from, amounts)) as FeeProbe.Built
            // The selector stops at the first prefix of the notes that pays: those are its inputs.
            val used = (1..from.size).first { zip317ChatPrice(from.take(it), amounts) is FeeProbe.Built }
            val readable = !unreadableInputs(amounts)
            val tag = if (pool == PROPOSAL_POOL_IRONWOOD) "synthetic-note" else "synthetic-old"
            val inputs =
                from.take(used).mapIndexed { i, note ->
                    ProposalInputOutpoint(
                        txIdHex = if (readable) "$tag-$i" else null,
                        pool = pool,
                        value = note,
                        index = if (readable) 0 else null,
                    )
                }
            val change = built.change.orEmpty().map { it.value }
            return PlanProbe.Built(
                built.fee,
                transactionCount = 1,
                usesOrchardInputs = pool == PROPOSAL_POOL_ORCHARD,
                inputs = inputs,
                change = change,
            )
        }

        override suspend fun createZip321Proposal(
            account: WalletAccount,
            zip321Uri: String,
            allowMultiPayment: Boolean,
        ): Zip321TransactionProposal {
            proposed += zip321Uri
            return Zip321TransactionProposal(
                destination = WalletAddress.Unified.new(PEER_ADDRESS),
                amount = Zatoshi(1_000L),
                memo = Memo(""),
                proposal = proposalFor(zip321Uri, feeOf(zip321Uri) + feeDelta),
            )
        }

        override suspend fun submitTransaction(
            proposal: Proposal,
            usk: UnifiedSpendingKey,
            onStored: co.electriccoin.zcash.ui.common.datasource.OnTransactionsStored,
        ): SubmitResult = submitTransaction(proposal, usk)

        override suspend fun submitTransaction(
            proposal: Proposal,
            usk: UnifiedSpendingKey,
        ): SubmitResult {
            submitted += proposal
            return SubmitResult.Success(txIds = listOf("synthetic-zc1274-txid-${submitted.size}"))
        }

        /** What the n-th submitted proposal paid: its request's outputs and its fee (requests and submits pair in order). */
        fun paid(n: Int): Long = zip321Amounts(proposed[n]).sum() + submitted[n].totalFeeRequired().value
    }

    private class AnsweringSynchronizerProvider(
        private val selfAddress: String,
    ) : SynchronizerProvider {
        private val answering =
            Proxy.newProxyInstance(Synchronizer::class.java.classLoader, arrayOf(Synchronizer::class.java)) { proxy, method, args ->
                when (method.name) {
                    "toString" -> "AnsweringSynchronizer"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args!![0]
                    "getUnifiedAddress" -> selfAddress
                    "validateAddress" -> AddressType.Unified
                    else -> throw UnsupportedOperationException("unexpected Synchronizer call: ${method.name}")
                }
            } as Synchronizer

        override val error: StateFlow<SynchronizerError?> = MutableStateFlow(null)
        override val synchronizer: StateFlow<Synchronizer?> = MutableStateFlow(answering)

        override suspend fun getSynchronizer(): Synchronizer = answering

        override fun resetSynchronizer() = Unit
    }

    private class EmptyTransactionRepository : TransactionRepository {
        override val transactions: Flow<List<Transaction>?> = flowOf(null)

        override suspend fun getMemos(transaction: Transaction): List<String> = emptyList()

        override fun observeTransaction(txId: String): Flow<Transaction?> = flowOf(null)

        override fun observeTransactionsByMemo(memo: String): Flow<List<TransactionId>?> = flowOf(null)

        override suspend fun getTransactions(): List<Transaction> = emptyList()

        override suspend fun getAllRecipientAddresses(transaction: Transaction): List<String> = emptyList()
    }

    private class EmptyContactBook : ContactBook {
        override fun addContact(contact: Contact) = Unit

        override fun removeContact(address: String) = Unit

        override fun getContact(address: String): Contact? = null

        override fun getAllContacts(): List<Contact> = emptyList()

        override fun hasContact(address: String): Boolean = false

        override fun updateContactName(
            address: String,
            newName: String,
        ) = Unit

        override fun clearAll() = Unit
    }

    companion object {
        const val ONE_NOTE = 443_002L
        const val TIMEOUT_MS = 10_000L
        const val POLL_MS = 5L
        const val QUIET_MS = 300L
        const val MESSAGE = "synthetic first hello in one transaction"
        const val CONV_ID = "SYNT1274"
        val PEER_ADDRESS = "u1synthetic" + "bndl".repeat(25)
        val SELF_ADDRESS = "u1synthetic" + "self".repeat(25)
    }
}
