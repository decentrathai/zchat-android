package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.datasource.AccountDataSource
import co.electriccoin.zcash.ui.common.datasource.ProposalDataSource
import co.electriccoin.zcash.ui.common.datasource.Zip321TransactionProposal
import co.electriccoin.zcash.ui.common.model.SaplingDepositException
import co.electriccoin.zcash.ui.common.model.WalletAccount
import co.electriccoin.zcash.ui.common.model.ZashiAccount
import co.electriccoin.zcash.ui.common.repository.ZashiProposalRepositoryImpl
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeAccountDataSource
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeKeystoneProposalRepository
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeZashiSpendingKeyDataSource
import co.electriccoin.zcash.ui.common.usecase.Zc101RecordingNavigationRouter
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.nostr.NOSTRIdentity
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import co.electriccoin.zcash.ui.screen.chat.usecase.CreateChunkedMessageProposalUseCase
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-4087 (NU8 hotfix on 2.13.1, work/nu8-hotfix; deferred from ZC-4069 review round 3 on 8c0c069bd0). A contact whose
 * automatic setup step was refused as a ZIP 219 Sapling deposit is blocked only for a block's own automatic attempt.
 * Every tap and every answer the user or a member asks for still builds, and when its own build is refused it tells its
 * own honest reason (one of the two Sapling-deposit sentences, or the named setup-step notice), never silence:
 *
 * - the Accept banner's KEXACK to that contact;
 * - the notice's Retry of the contact's failed setup;
 * - the group key grant answering that member's request;
 * - the user's own message to that contact.
 *
 * The block is the real one: ChatViewModel's own recorder writes it for the contact in the state that stands now, and
 * the fixture checks it still blocks before the tap. Drives the real ViewModel through the real use case and
 * repository. Every address and key is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SaplingDepositBlockedContactTapsStillRunNu8Test {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()

    private companion object {
        const val MESSAGE_PEER = "usyntheticzc4087blockedmessage01"
        const val OTHER_ACCOUNT = "4087a000-0000-4000-8000-000000004087"
        val PROCESS_STATE = listOf("saplingDepositRefusedPeers", "saplingDepositUnclearedKex", "saplingDepositTold")
    }

    private fun refusal(): Exception = SaplingDepositException()

    private fun clearProcessState() {
        for (name in PROCESS_STATE) {
            val field =
                ChatViewModel::class.java.declaredFields.firstOrNull { it.name == name && Modifier.isStatic(it.modifiers) }
                    ?: continue
            field.isAccessible = true
            (field.get(null) as? MutableMap<*, *>)?.clear()
            (field.get(null) as? MutableCollection<*>)?.clear()
        }
    }

    @Before
    fun setUp() {
        GroupLedgerTests.setUp(sendScopes, scheduler)
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        clearProcessState()
    }

    @After
    fun tearDown() {
        GroupLedgerTests.tearDown(sendScopes)
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        clearProcessState()
    }

    /** Blocks [peer] as the refused automatic step would (the real recorder, the state now), and checks it stands. */
    private fun block(
        vm: ChatViewModel,
        peer: String,
    ) {
        val record =
            ChatViewModel::class.java.getDeclaredMethod("recordSaplingDepositBlock", String::class.java, String::class.java)
        record.isAccessible = true
        record.invoke(vm, peer, refusal().message)
        val stands = ChatViewModel::class.java.getDeclaredMethod("saplingDepositStillBlocks", String::class.java)
        stands.isAccessible = true
        assertEquals("fixture sanity: the contact's Sapling-deposit block does not stand", true, stands.invoke(vm, peer))
    }

    /** Whether [peer]'s block still stands for [vm] (the gate's own check). */
    private fun stands(
        vm: ChatViewModel,
        peer: String,
    ): Boolean {
        val m = ChatViewModel::class.java.getDeclaredMethod("saplingDepositStillBlocks", String::class.java)
        m.isAccessible = true
        return m.invoke(vm, peer) as Boolean
    }

    /** Fable F1 and F2 (final round): the named step notice, "<name>: setup step not sent, nothing paid." then why. */
    private fun assertStepNotice(
        what: String,
        text: String?,
        step: String = "setup",
    ) {
        assertTrue("$what did not tell its own $step-step notice: $text", text != null && ": $step step not sent, nothing paid. " in text)
    }

    /** What the screen tells after a refused tap: its error, or else a one-shot notice. */
    private suspend fun told(vm: ChatViewModel): String? =
        (HandshakeHarness.sendMessageState(vm) as? SendMessageState.Error)?.message
            ?: withTimeoutOrNull(2_000) { vm.storageNotices.first() }

    private fun assertHonestDepositReason(
        what: String,
        text: String?,
    ) {
        assertNotNull("$what was refused as a Sapling deposit and nothing told the user why", text)
        val honest =
            text in listOf(SaplingDepositException.MESSAGE, SaplingDepositException.CHANGE_MESSAGE) ||
                ChatSendCopy.saplingStepRefusedParts(text!!) != null
        assertTrue("$what told something other than its own Sapling-deposit reason: $text", honest)
    }

    // --- the Accept banner's KEXACK ---

    private suspend fun acceptPhone(): Pair<OpenChatTunnelOfferPhone, ChatViewModel> {
        val phone =
            OpenChatTunnelOfferPhone(
                LedgerWorld(mode = ConversationMode.TUNNEL, consent = true, accountSource = OpenChatTunnelOfferPhone.funded()),
            )
        phone.heldKex(ConversationMode.TUNNEL)
        val vm = phone.screen()
        phone.world.seam.proposalFeeDelta = 0L
        block(vm, phone.world.peer)
        return phone to vm
    }

    @Test
    fun `Accept - the banner's KEXACK to a blocked contact is still built and paid`() =
        runBlocking {
            val (phone, vm) = acceptPhone()

            phone.call(vm, "acceptInboundKexRequest")
            awaitIdle(vm)

            val built =
                phone.world.seam.proposals
                    .get()
            assertTrue("the Accept tap built nothing for a blocked contact", built >= 1)
            val paid =
                phone.world.seam.submits
                    .get()
            assertEquals("the Accept tap did not pay its one answer", 1, paid)
            // Fable F4 (final round): a send to the contact ends its block.
            assertFalse("the sent answer left the contact blocked", stands(vm, phone.world.peer))
        }

    @Test
    fun `Accept - a refused KEXACK tells its own Sapling-deposit reason and pays nothing`() =
        runBlocking {
            val (phone, vm) = acceptPhone()
            phone.world.seam.failEveryProposalWith = refusal()

            phone.call(vm, "acceptInboundKexRequest")
            awaitIdle(vm)

            val built =
                phone.world.seam.proposals
                    .get()
            assertTrue("the Accept tap built nothing for a blocked contact", built >= 1)
            val paid =
                phone.world.seam.submits
                    .get()
            assertEquals("a refused answer was paid", 0, paid)
            assertStepNotice("the Accept tap's KEXACK", told(vm))
        }

    // --- the notice's Retry ---

    private suspend fun retryWorld(): Triple<LedgerWorld, ChatViewModel, Long> {
        val world = LedgerWorld(mode = ConversationMode.TUNNEL, accountSource = fundedAccounts())
        val vm = world.openVm()
        val marker = world.kexProvenNotSent(vm)
        block(vm, world.peer)
        return Triple(world, vm, marker)
    }

    @Test
    fun `Retry - the notice's Retry for a blocked contact asks, then builds and pays one KEX`() =
        runBlocking {
            val (world, vm, marker) = retryWorld()
            val before = world.seam.proposals.get()

            vm.retryHandshake(world.peer, marker)
            awaitIdle(vm)
            // Fable F4 (final round): the user's Retry ends the block.
            assertFalse("the Retry left the contact blocked", stands(vm, world.peer))
            assertEquals("the Retry for a blocked contact asked nothing", "HANDSHAKE_RETRY", world.question(vm))
            vm.confirmPaidAction()
            awaitIdle(vm)

            assertEquals("the confirmed Retry for a blocked contact built no KEX", before + 1, world.seam.proposals.get())
        }

    @Test
    fun `Retry - a refused Retry tells its own Sapling-deposit reason`() =
        runBlocking {
            val (world, vm, marker) = retryWorld()
            val before = world.seam.proposals.get()
            val submits = world.seam.submits.get()

            vm.retryHandshake(world.peer, marker)
            awaitIdle(vm)
            assertEquals("fixture sanity: the Retry asked", "HANDSHAKE_RETRY", world.question(vm))
            world.seam.failEveryProposalWith = refusal()
            vm.confirmPaidAction()
            awaitIdle(vm)

            assertTrue("the confirmed Retry built nothing", world.seam.proposals.get() > before)
            assertEquals("a refused Retry was paid", submits, world.seam.submits.get())
            assertStepNotice("the notice's Retry", told(vm))
        }

    // --- the group key grant ---

    private suspend fun grantWorld(): Triple<KeyGrantWorld, IdsHandshakeSeam, ChatViewModel> {
        val world = KeyGrantWorld(scheduler)
        val seam = IdsHandshakeSeam(MA3.A)
        seam.proposalFeeDelta = 0L
        val vm = world.chatVm(seam, ledger = true)
        block(vm, MA3.A)
        return Triple(world, seam, vm)
    }

    @Test
    fun `Group - the key grant answering a blocked member's request is still built and paid`() =
        runBlocking {
            val (world, seam, vm) = grantWorld()

            world.chain(vm, MA3.A, tx = 1)
            awaitIdle(vm)

            assertTrue("the grant to a blocked member was not built", seam.proposals.get() >= 1)
            assertEquals("the grant to a blocked member was not paid", 1, seam.submits.get())
            assertTrue("the paid grant is not recorded as answered", world.chainRequestId(1) in world.store.granted)
        }

    @Test
    fun `Group - a refused key grant tells its own Sapling-deposit reason and pays nothing`() =
        runBlocking {
            val (world, seam, vm) = grantWorld()
            seam.failEveryProposalWith = refusal()

            world.chain(vm, MA3.A, tx = 1)
            awaitIdle(vm)

            assertTrue("the grant to a blocked member was not built", seam.proposals.get() >= 1)
            assertEquals("a refused grant was paid", 0, seam.submits.get())
            // Nit N4 (final round): a group step says so.
            assertStepNotice("the member's key grant", told(vm), step = "group")
        }

    // --- the user's own message ---

    /** A Shielded chat with [MESSAGE_PEER] whose builds go through [refuse] (null: none refused). */
    private class MessageChat(
        val chat: FirstMessagePlanChat,
        val vm: ChatViewModel,
        val built: AtomicInteger,
        val messagesBuilt: AtomicInteger,
    )

    private class RefusingSeam(
        private val delegate: ProposalDataSource,
        private val built: AtomicInteger,
        private val messagesBuilt: AtomicInteger,
        @Volatile var refuse: (() -> Exception)? = null,
    ) : ProposalDataSource by delegate {
        override suspend fun createZip321Proposal(
            account: WalletAccount,
            zip321Uri: String,
            allowMultiPayment: Boolean,
        ): Zip321TransactionProposal {
            built.incrementAndGet()
            if (ZMSGProtocol.isV4Message(firstMemo(zip321Uri))) messagesBuilt.incrementAndGet()
            refuse?.let { throw it() }
            return delegate.createZip321Proposal(account, zip321Uri, allowMultiPayment)
        }
    }

    private fun relayKey(): String =
        NOSTRIdentity
            .fromSeed(ByteArray(64) { (it + 23).toByte() })
            .publicKey
            .joinToString("") { "%02x".format(it) }

    private fun withKnownRelay(store: ZchatPreferences): ZchatPreferences =
        Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { _, method, args ->
            if (method.name == "getPeerNostrPubkey" && args?.getOrNull(0) == MESSAGE_PEER) {
                relayKey()
            } else {
                try {
                    method.invoke(store, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
        } as ZchatPreferences

    private suspend fun messageChat(refuse: (() -> Exception)?): MessageChat {
        val chat = FirstMessagePlanChat(MESSAGE_PEER)
        val vm = chat.viewModel(FirstMessagePlanApi.ScriptedCheck("Fundable"))
        val base = syntheticZashiAccount()
        val funded =
            Zc101FakeAccountDataSource(
                base.copy(unified = base.unified.copy(ironwood = WalletBalance(Zatoshi(1_000_000L), Zatoshi(0), Zatoshi(0)))),
            )
        val built = AtomicInteger(0)
        val messagesBuilt = AtomicInteger(0)
        val seam = RefusingSeam(chat.fixture.seam, built, messagesBuilt, refuse)
        val useCase =
            CreateChunkedMessageProposalUseCase(
                keystoneProposalRepository = Zc101FakeKeystoneProposalRepository(),
                zashiProposalRepository =
                    ZashiProposalRepositoryImpl(
                        accountDataSource = funded,
                        proposalDataSource = seam,
                        zashiSpendingKeyDataSource = Zc101FakeZashiSpendingKeyDataSource(),
                    ).also(sendScopes::own),
                accountDataSource = funded,
                navigationRouter = Zc101RecordingNavigationRouter(),
                biometricRepository = HandshakeHarness.ApprovingBiometricRepository,
            )
        PaymentHarness.setField(vm, "accountDataSource", funded)
        PaymentHarness.setField(vm, "createChunkedMessageProposal", useCase)
        PaymentHarness.setField(vm, "zchatPreferences", withKnownRelay(chat.prefs))
        block(vm, MESSAGE_PEER)
        return MessageChat(chat, vm, built, messagesBuilt)
    }

    private suspend fun askAndConfirm(vm: ChatViewModel) {
        val asked = vm.sendMessage(MESSAGE_PEER, "synthetic zc4087")
        assertTrue("the message to a blocked contact was rejected before its price question", asked)
        awaitIdle(vm)
        val question = HandshakeHarness.sendMessageState(vm) as? SendMessageState.NeedsPaidActionConfirmation
        assertNotNull("the message to a blocked contact asked no price question", question)
        vm.confirmPaidAction()
        awaitIdle(vm)
    }

    @Test
    fun `Message - the user's message to a blocked contact is still built`() =
        runBlocking {
            val m = messageChat(refuse = null)

            askAndConfirm(m.vm)

            // The first message to a contact may be built more than once before its single submit (its bundle build).
            assertTrue("the user's message to a blocked contact was not built", m.messagesBuilt.get() >= 1)
        }

    @Test
    fun `Message - a refused message tells its own Sapling-deposit reason and pays nothing`() =
        runBlocking {
            val m = messageChat(refuse = { refusal() })

            askAndConfirm(m.vm)

            assertTrue("the user's send to a blocked contact built nothing", m.built.get() >= 1)
            val paid =
                m.chat.fixture.seam.submits
                    .get()
            assertEquals("a refused send was paid", 0, paid)
            assertHonestDepositReason("the user's message", told(m.vm))
        }

    // --- Fable F4 (final round): what lifts a block ---

    private suspend fun liftWorld(): Pair<ChatViewModel, MutableStateFlow<List<WalletAccount>?>> {
        val world = LedgerWorld(mode = ConversationMode.TUNNEL, accountSource = fundedAccounts())
        val vm = world.openVm()
        val accounts =
            ChatViewModel::class.java.getDeclaredField("accountDataSource").let {
                it.isAccessible = true
                it.get(vm) as AccountDataSource
            }

        @Suppress("UNCHECKED_CAST")
        val flow = accounts.allAccounts as MutableStateFlow<List<WalletAccount>?>
        block(vm, world.peer)
        return vm to flow
    }

    @Test
    fun `F4 - a change in the spendable balance lifts the block`() =
        runBlocking {
            val (vm, accounts) = liftWorld()
            val now = accounts.value!!.single() as ZashiAccount
            accounts.value =
                listOf(now.copy(unified = now.unified.copy(ironwood = WalletBalance(Zatoshi(2_000_000L), Zatoshi(0), Zatoshi(0)))))

            assertFalse("the block outlived a change in the spendable balance", stands(vm, LedgerWorld.PEER))
        }

    @Test
    fun `F4 - another selected account lifts the block`() =
        runBlocking {
            val (vm, accounts) = liftWorld()
            val now = accounts.value!!.single() as ZashiAccount
            val other = now.copy(sdkAccount = AccountFixture.new(accountUuid = UUID.fromString(OTHER_ACCOUNT)))
            accounts.value = listOf(now.copy(isSelected = false), other)

            assertFalse("the block outlived an account switch", stands(vm, LedgerWorld.PEER))
        }
}
