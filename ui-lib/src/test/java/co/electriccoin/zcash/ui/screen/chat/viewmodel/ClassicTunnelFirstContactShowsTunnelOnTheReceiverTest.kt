package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.datasource.InsufficientFundsException
import co.electriccoin.zcash.ui.common.model.NetworkUpgradeTestApi
import co.electriccoin.zcash.ui.common.usecase.GetDefaultUnifiedAddressUseCase
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.crypto.HistoricalOwnKeyLedger
import co.electriccoin.zcash.ui.screen.chat.crypto.SeedDerivedE2EKeyProvider
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.TunnelPendingAccept
import co.electriccoin.zcash.ui.screen.chat.model.ZBootMessage
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import co.electriccoin.zcash.ui.screen.chat.usecase.CreateChunkedMessageProposalUseCase
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakePassFixture.Companion.NEW
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-2959 (owner test 26 Nov, every phone fresh-installed with the build; the same symptom on 24 Nov): the Fold starts a
 * Tunnel chat with the Seeker from New Chat; the Seeker's chat header says "Mode: Shielded". ZC-2805 (57fa8e839) and
 * ZC-2876/2877 (e3fcd7100) cover only the first contact sent as ONE transaction (FirstContactBundle "KZ": INIT, KEX, ZBOOT).
 *
 * The gap: before this process has read its own history (a fresh install), our E2E key for the contact waits
 * (SeedDerivedE2EKeyProvider.isKeyCreationWaitingForHistory), so New Chat offers no bundle and sends the classic legs: a
 * plain v4 INIT (no mode on it), then the covered KEX. Our ZBOOT can go only after the contact's KEXACK, i.e. after the
 * receiver's Accept, so nothing the receiver reads before Accept says Tunnel, and an unfunded Accept never brings it.
 *
 * Decision (orchestrator, ZC-2959; no new wire format): a Tunnel first contact always goes as the existing one-transaction
 * bundle (INIT + KEX + ZBOOT). When it cannot be built yet (our key waits for history), New Chat's Pay WAITS: it pays
 * nothing and leaves one honest waiting row for the contact at the total the user accepted. Once history is read, the
 * app's own block resume (ChatViewModel.onChainTip -> resumeFundsWaitRows, the path every waiting first message takes)
 * sends that row as the one bundle, once, within the accepted total. The receiver (the real history pass) then shows
 * Tunnel before Accept and after an unfunded Accept.
 *
 * Sender, New Chat side: the real ZchatComposeVM over [NewChatBundleWorld] with both history flags down; the rows it
 * wrote are read back from its store's calls. Sender, chat side: the waiting row is handed, as on disk, to the real
 * ChatViewModel over [BundleChat] (Tunnel; the same synthetic account, so the row's accepting account is the selected
 * one), whose key provider reads [SeedDerivedE2EKeyProvider.processOwnHistoryRead] as production's does. Receiver: the
 * real history pass of [HandshakePassFixture] with the stores of [TunnelFirstContactRightAfterAcceptShowsTunnelAndNoSender
 * ChipTest]. No ZBOOT is invented: whatever the sender submits is what the receiver reads.
 *
 * Controls (green before and after the fix): the same New Chat with history read goes as one transaction and shows the
 * Tunnel-pending label before Accept and after an unfunded one; a Shielded first contact sent the classic way (history
 * not read) never shows Tunnel; a waiting one-transaction row is sent by the block resume once history is read (the
 * fixture of the chat side works on today's build).
 *
 * compat-2124: every memo here is a format 2.12.4 already reads (v4 INIT, v4 KEX, v3 ZBOOT); the waiting row uses only
 * fields this build already stores. Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClassicTunnelFirstContactShowsTunnelOnTheReceiverTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val worlds = mutableListOf<NewChatBundleWorld>()

    private companion object {
        /** One note that pays the classic message, then the key exchange and the relay identity from its change. */
        const val FUNDABLE_NOTE = 60_000L

        /** The sender's own address: Bech32m-valid, as the receiver's history pass requires. */
        val SENDER = SyntheticUnifiedAddress.mainnet(seed = 295901)
    }

    private val ownHistoryReadBefore = SeedDerivedE2EKeyProvider.processOwnHistoryRead.get()

    @Before
    fun setUp() {
        NetworkUpgradeTestApi.resetIfPresent()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        BundleChat.resetProcess()
        NostrChatBridge.unregisterPublisher()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        worlds.forEach { it.close() }
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        BundleChat.resetProcess()
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(ownHistoryReadBefore)
        NetworkUpgradeTestApi.resetIfPresent()
    }

    /** The transactions the sender put on the wire for its first contact, each its memos, oldest first. */
    private class Wire(
        val transactions: List<List<String>>,
        val askedAs: String,
        /** The sender's E2E public key for the contact (the key its KEX carries). */
        val senderKey: String,
    ) {
        fun describe(): String =
            transactions.mapIndexed { i, memos -> "tx${i + 1}=" + memos.map(::kindOf) }.joinToString(", ")

        private fun kindOf(memo: String): String =
            when {
                ZMSGProtocol.isKEXMessage(memo) -> "KEX"
                ZMSGProtocol.isKEXAckMessage(memo) -> "KEXACK"
                ZBootMessage.isBootMessage(memo) -> "ZBOOT"
                memo.startsWith("ZMODE|") -> "ZMODE"
                isInitFrom(memo, SENDER) -> "INIT"
                memo.startsWith("ZMSG|") -> "ZMSG"
                else -> "other"
            }
    }

    private val urlDecoder = java.util.Base64.getUrlDecoder()

    /** Every memo of a ZIP 321 request, decoded, in index order. */
    private fun memosOf(zip321Uri: String): List<String> =
        Regex("""[?&]memo(?:\.(\d+))?=([A-Za-z0-9_-]+)""")
            .findAll(zip321Uri)
            .map { (it.groupValues[1].ifEmpty { "0" }.toInt()) to it.groupValues[2] }
            .sortedBy { it.first }
            .map { String(urlDecoder.decode(it.second), Charsets.UTF_8) }
            .toList()

    /**
     * New Chat to the receiver in [mode], Pay, and what went on the wire. [classic]: this process has not read its own
     * history yet, so New Chat offers no one-transaction first contact (as NewChatClassicPathPaysNothingWhenThePlanIsNot
     * FundableTest's fundable control).
     */
    private suspend fun sent(
        mode: ConversationMode,
        classic: Boolean,
    ): Wire {
        val notes = if (classic) listOf(FUNDABLE_NOTE) else listOf(NewChatBundleWorld.ONE_NOTE)
        val world = NewChatBundleWorld(notes, selfAddress = SENDER).also { worlds += it }
        if (classic) {
            SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(false)
            AutoSpendVm.setHistoryRead(false)
        }
        val vm = world.typed(mode)
        world.tap(vm)
        val asked = NewChatPriceQuestion.require(vm).action.name
        NewChatPriceQuestion.pay(vm)
        world.settle(vm)
        val submitted = world.proposals.submitted.size
        assertTrue("fixture: New Chat submitted nothing after Pay (asked $asked)", submitted > 0)
        val txs =
            world.proposals.proposed
                .take(submitted)
                .map(::memosOf)
                .toMutableList()
        val storedPub = world.store.value("ourPub", NewChatBundleWorld.PEER_ADDRESS) as String?
        val storedPriv = world.store.value("ourPriv", NewChatBundleWorld.PEER_ADDRESS) as String?
        val keys =
            if (storedPub != null && storedPriv != null) {
                co.electriccoin.zcash.ui.screen.chat.crypto
                    .E2EKeyPair(storedPub, storedPriv)
            } else {
                E2EEncryption.generateKeyPair()
            }
        if (txs.flatten().none(ZMSGProtocol::isKEXMessage)) {
            // The covered key exchange the chat pays next (ZC-1334: never before the message's own submit started).
            txs +=
                listOf(
                    FirstContactBundleBuilder.kexMemo(
                        NewChatBundleWorld.CONV_ID,
                        SENDER,
                        keys.publicKey,
                        keys.privateKey,
                        null,
                        null,
                    ),
                )
        }
        world.close()
        worlds -= world
        return Wire(txs, asked, keys.publicKey)
    }

    private class Receiver(
        val f: HandshakePassFixture,
        val s: BundleStores,
        val wire: Wire,
    ) {
        fun labelShown(): Boolean =
            TunnelPendingAccept.showsTunnelPendingAccept(
                holdStands = f.prefs.awaitingAccept[SENDER] != null,
                acceptSlotBoot = s.slotStore.getAcceptWaitingBoot(SENDER),
                claimStands = s.maps.claims[SENDER] != null,
                legacyMarkStands = s.maps.legacy[SENDER] != null,
                storedMode = s.maps.modes[SENDER],
                ownBootSentPubkey = s.maps.sentNostrBoot[SENDER],
            )

        /** The header as AndroidChat draws it: the Tunnel-pending label, else the stored mode word (unset reads Shielded). */
        fun headerSaysTunnel(): Boolean = labelShown() || (s.maps.modes[SENDER] ?: ConversationMode.VAULT) == ConversationMode.TUNNEL

        fun state(): String =
            "wire: ${wire.describe()} (asked ${wire.askedAs}); receiver: hold=${f.prefs.awaitingAccept[SENDER] != null}, " +
                "acceptSlot=${s.slotStore.getAcceptWaitingBoot(SENDER) != null}, mode=${s.maps.modes[SENDER]}, " +
                "relayBound=${s.maps.nostr[SENDER] != null}, proposals=${f.seam.proposalRequests.get()}, submits=${f.seam.submits.get()}"
    }

    /** The receiver after reading [wire] (transaction n mined at NEW + 10 + n); with [unfunded], its Accept cannot pay. */
    private suspend fun received(
        wire: Wire,
        unfunded: Boolean = false,
    ): Receiver {
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        val f = HandshakePassFixture(scheduler, SENDER)
        if (unfunded) {
            // The SDK refuses the answer's build, as on a wallet that cannot pay it (AcceptWithTooLittleSpendableTells...).
            HandshakePassFixture::class.java.getDeclaredField("seam").apply { isAccessible = true }.set(
                f,
                HandshakeSeam(
                    SENDER,
                    failFirstProposalWith = InsufficientFundsException(have = Zatoshi(22_000L), need = Zatoshi(27_000L)),
                ),
            )
        }
        val s = BundleStores(f).also { it.install() }
        s.realAcceptSlot = true
        f.open()
        val labels = wire.transactions.indices.map { "zc2959-tx$it" }
        labels.forEachIndexed { i, label -> f.received(label, "unused placeholder", minedAt = NEW + 10 + i) }
        f.bundleMemos(labels.zip(wire.transactions).toMap())
        f.pass()
        val r = Receiver(f, s, wire)
        assertEquals(
            "fixture: the receiver is not waiting for Accept of the sender's key (${r.state()})",
            wire.senderKey,
            f.prefs.awaitingAccept[SENDER],
        )
        assertEquals("fixture: something was paid before Accept (${r.state()})", 0, f.seam.submits.get())
        return r
    }

    private suspend fun Receiver.unfundedAccept() {
        f.vm.acceptInboundKexRequest(SENDER)
        f.idle()
        assertEquals("fixture: the unfunded Accept submitted something (${state()})", 0, f.seam.submits.get())
        f.pass()
        assertEquals("fixture: a pass after the unfunded Accept submitted something (${state()})", 0, f.seam.submits.get())
    }

    // ---- ZC-2959: a Tunnel first contact waits for its key, then goes as the one-transaction bundle ----

    /** What New Chat's Pay left behind while history was unread: the question it answered, its submits, its rows. */
    private class Waiting(
        val askedAs: String,
        val askedTotal: Long,
        val submitted: List<List<String>>,
        val rows: List<ZchatPreferences.PendingMessageData>,
    ) {
        fun describe(): String =
            "asked $askedAs at $askedTotal; submitted ${submitted.size}: " +
                submitted.map { memos -> memos.map(Zip321Request::kindOf) } +
                "; rows " + rows.map(::rowOf)

        private fun rowOf(row: ZchatPreferences.PendingMessageData): String =
            "${row.id.take(12)}(${row.status}, waits=${row.waitsForFunds()}, accepted=${row.acceptedPriceZatoshi}, " +
                "mode=${row.acceptedMode}, bundle=${row.firstContactBundle})"
    }

    /** The rows a store holds after the pending-row calls it was sent (add, commit, remove), in call order. */
    private fun rowsWritten(store: NewChatBundleWorld.Store): List<ZchatPreferences.PendingMessageData> {
        val rows = linkedMapOf<String, ZchatPreferences.PendingMessageData>()
        synchronized(store.calls) { store.calls.toList() }.forEach { (name, args) ->
            when (name) {
                "addPendingMessage", "commitPendingMessage" ->
                    (args.firstOrNull() as? ZchatPreferences.PendingMessageData)?.let { rows[it.id] = it }
                "removePendingMessage" -> rows.remove(args.firstOrNull() as? String)
                "removePendingMessages" -> (args.firstOrNull() as? Set<*>)?.forEach { rows.remove(it) }
                "clearPendingMessages" -> rows.clear()
            }
        }
        return rows.values.toList()
    }

    /** Tunnel New Chat to the contact with this process's own history not read yet (a fresh install), and Pay. */
    private suspend fun paidBeforeHistoryRead(): Waiting {
        val world = NewChatBundleWorld(listOf(NewChatBundleWorld.ONE_NOTE), selfAddress = SENDER).also { worlds += it }
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(false)
        AutoSpendVm.setHistoryRead(false)
        val vm = world.typed(ConversationMode.TUNNEL)
        world.tap(vm)
        val question = NewChatPriceQuestion.require(vm)
        NewChatPriceQuestion.pay(vm)
        world.settle(vm)
        val submitted = world.proposals.submitted.size
        val waiting =
            Waiting(
                askedAs = question.action.name,
                askedTotal = question.totalCost.value,
                submitted =
                    world.proposals.proposed
                        .take(submitted)
                        .map(::memosOf),
                rows = rowsWritten(world.store).filter { it.peerAddress == NewChatBundleWorld.PEER_ADDRESS },
            )
        world.close()
        worlds -= world
        return waiting
    }

    /** What New Chat must leave while history is unread: nothing submitted, one waiting row at the asked total. */
    private fun assertWaits(waiting: Waiting) {
        assertEquals(
            "a Tunnel New Chat paid before this process read its own history: our E2E key waits for history, so the " +
                "one-transaction bundle cannot be built yet and Pay must pay nothing (${waiting.describe()})",
            0,
            waiting.submitted.size,
        )
        assertEquals(
            "a Tunnel New Chat waiting for history left no single row for the contact (${waiting.describe()})",
            1,
            waiting.rows.size,
        )
        val row = waiting.rows.single()
        assertTrue("the row New Chat left is not an honest waiting row (${waiting.describe()})", row.waitsForFunds())
        assertEquals(
            "the waiting row does not hold the total the user accepted (${waiting.describe()})",
            waiting.askedTotal,
            row.acceptedPriceZatoshi,
        )
        assertEquals("the waiting row was not accepted in Tunnel (${waiting.describe()})", ConversationMode.TUNNEL.name, row.acceptedMode)
    }

    /** What the chat side paid for the waiting row: every submitted request and its paid figure, and our KEX key. */
    private class Resumed(
        val chat: BundleChat,
        val beforeHistoryRead: Int,
    ) {
        val sent: List<String> get() = chat.submittedUris()

        fun describe(): String =
            "submitted before history read: $beforeHistoryRead; after: ${sent.map(Zip321Request::kinds)} paid " +
                "${sent.indices.map(chat::paidBySubmit)}; row ${chat.row()?.let { "${it.status}, waits=${it.waitsForFunds()}" }}"
    }

    /**
     * The waiting [row], as on disk, read by the chat screen's block resume (ChatViewModel.onChainTip ->
     * resumeFundsWaitRows): one block while history is still unread, then history is read (the history pass's two
     * flags) and two more blocks.
     */
    private suspend fun resumedOnceHistoryIsRead(row: ZchatPreferences.PendingMessageData): Resumed {
        val chat = BundleChat(NewChatBundleWorld.PEER_ADDRESS, mode = ConversationMode.TUNNEL)
        chat.chat.prefs.commitPendingMessage(row)
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(false)
        AutoSpendVm.setHistoryRead(false)
        val vm = chat.screen()
        @Suppress("UNCHECKED_CAST")
        (
            ChatViewModel::class.java
                .getDeclaredField("_currentUserAddress")
                .apply { isAccessible = true }
                .get(vm) as MutableStateFlow<String?>
        ).value = SENDER
        // Production's key provider: our key for the contact is made only once this process has read its own history.
        PaymentHarness.setField(
            vm,
            "seedKeyProvider",
            SeedDerivedE2EKeyProvider(
                chat.store.proxy,
                { null },
                { true },
                HistoricalOwnKeyLedger.PROCESS,
                { SeedDerivedE2EKeyProvider.processOwnHistoryRead.get() },
            ),
        )
        PaymentHarness.loadPendingMessagesFromPrefs(vm)
        chat.block(vm)
        chat.settled()
        val before = chat.funds.submits.get()
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(true)
        AutoSpendVm.setHistoryRead(true)
        repeat(2) {
            chat.block(vm)
            chat.settled()
        }
        return Resumed(chat, before)
    }

    /** Once history is read: exactly one submit, the one-transaction bundle, at no more than the accepted total. */
    private fun assertOneBundleWithin(
        resumed: Resumed,
        accepted: Long,
    ) {
        assertEquals("a block paid the waiting row before history was read (${resumed.describe()})", 0, resumed.beforeHistoryRead)
        assertEquals(
            "once history was read, the waiting Tunnel first contact was not sent as exactly one transaction (${resumed.describe()})",
            1,
            resumed.sent.size,
        )
        assertTrue(
            "the waiting Tunnel first contact did not go as the one-transaction bundle INIT + KEX + ZBOOT (${resumed.describe()})",
            Zip321Request.isBundle(resumed.sent.single(), withZboot = true),
        )
        assertTrue(
            "the bundle paid more than the total the user accepted ($accepted; ${resumed.describe()})",
            resumed.chat.paidBySubmit(0) <= accepted,
        )
    }

    private fun wireOf(
        resumed: Resumed,
        askedAs: String,
    ): Wire =
        Wire(
            listOf(memosOf(resumed.sent.single())),
            askedAs,
            resumed.chat.ourKey() ?: throw AssertionError("the bundle left no E2E key of ours (${resumed.describe()})"),
        )

    @Test
    fun `ZC-2959 a Tunnel New Chat before history is read pays nothing and leaves one waiting row at the asked total`() =
        runBlocking {
            assertWaits(paidBeforeHistoryRead())
        }

    @Test
    fun `ZC-2959 once history is read the waiting Tunnel first contact goes once as the one-transaction bundle within its total`() =
        runBlocking {
            val waiting = paidBeforeHistoryRead()
            assertWaits(waiting)
            val row = waiting.rows.single()
            assertOneBundleWithin(resumedOnceHistoryIsRead(row), checkNotNull(row.acceptedPriceZatoshi))
        }

    @Test
    fun `ZC-2959 a Tunnel first contact that waited for history shows Tunnel on the receiver before Accept and after an unfunded Accept`() =
        runBlocking {
            val waiting = paidBeforeHistoryRead()
            assertWaits(waiting)
            val row = waiting.rows.single()
            val resumed = resumedOnceHistoryIsRead(row)
            assertOneBundleWithin(resumed, checkNotNull(row.acceptedPriceZatoshi))
            val wire = wireOf(resumed, waiting.askedAs)
            val before = received(wire)
            assertTrue(
                "the receiver of a Tunnel first contact that waited for history says 'Mode: Shielded' before Accept (${before.state()})",
                before.headerSaysTunnel(),
            )
            val after = received(wire, unfunded = true)
            after.unfundedAccept()
            assertTrue(
                "after an Accept that paid nothing, the receiver of a Tunnel first contact that waited for history says " +
                    "'Mode: Shielded' (${after.state()})",
                after.headerSaysTunnel(),
            )
        }

    // ---- Controls: green before and after the fix ----

    @Test
    fun `control - the same New Chat sent as one transaction shows Tunnel before Accept and after an unfunded Accept`() =
        runBlocking {
            val wire = sent(ConversationMode.TUNNEL, classic = false)
            assertEquals("fixture: New Chat did not send one transaction (${wire.describe()})", 1, wire.transactions.size)
            val before = received(wire)
            assertTrue(
                "the one-transaction Tunnel first contact does not show Tunnel before Accept (${before.state()})",
                before.headerSaysTunnel(),
            )
            val after = received(wire, unfunded = true)
            after.unfundedAccept()
            assertTrue(
                "the one-transaction Tunnel first contact does not show Tunnel after an unfunded Accept (${after.state()})",
                after.headerSaysTunnel(),
            )
        }

    @Test
    fun `control - a Shielded first contact sent as separate transactions never shows Tunnel`() =
        runBlocking {
            val wire = sent(ConversationMode.VAULT, classic = true)
            val r = received(wire)
            assertTrue("a Shielded first contact shows Tunnel on the receiver (${r.state()})", !r.headerSaysTunnel())
            val unfunded = received(wire, unfunded = true)
            unfunded.unfundedAccept()
            assertTrue("a Shielded first contact shows Tunnel after an unfunded Accept (${unfunded.state()})", !unfunded.headerSaysTunnel())
        }

    @Test
    fun `control - a waiting one-transaction row is sent by the block resume once history is read and shows Tunnel`() =
        runBlocking {
            val accepted = 200_000L
            val row =
                ZchatPreferences.PendingMessageData(
                    id = "pending_zc2959_control",
                    text = NewChatBundleWorld.MESSAGE,
                    timestampMillis = System.currentTimeMillis(),
                    peerAddress = NewChatBundleWorld.PEER_ADDRESS,
                    status = MessageStatus.SENDING.name,
                    sendAmountZatoshi = CreateChunkedMessageProposalUseCase.DEFAULT_AMOUNT_PER_OUTPUT.value,
                    submitTracked = true,
                    acceptedPriceZatoshi = accepted,
                    acceptedAccountKey = GetDefaultUnifiedAddressUseCase.accountKeyOf(walletWith(orchard = 0, ironwood = 0)),
                    acceptedMode = ConversationMode.TUNNEL.name,
                    firstContactBundle = "KZ",
                )
            val resumed = resumedOnceHistoryIsRead(row)
            assertOneBundleWithin(resumed, accepted)
            val before = received(wireOf(resumed, "control"))
            assertTrue("the resumed bundle does not show Tunnel before Accept (${before.state()})", before.headerSaysTunnel())
        }
}
