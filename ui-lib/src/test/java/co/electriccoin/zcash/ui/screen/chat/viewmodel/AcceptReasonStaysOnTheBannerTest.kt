package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.datasource.AccountDataSource
import co.electriccoin.zcash.ui.common.model.SubmitResult
import co.electriccoin.zcash.ui.common.model.WalletAccount
import co.electriccoin.zcash.ui.common.model.ZashiAccount
import co.electriccoin.zcash.ui.keystone.KeystoneCloseFixture
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupKind
import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupQueue
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.QueuedAutomaticSetup
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.usecase.ConfirmedKexAnswer
import co.electriccoin.zcash.ui.screen.chat.usecase.KexAnswerPrice
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-2823 (high), Fable review of 98dc1bc25 (lane 2, ZC-2802/ZC-2803), findings 1, 2, 3, 4, 6 and 7. The owner's own
 * symptom ("Accept does nothing") is still reachable after the fix; these are the cases it left.
 *
 * Contracts pinned here (money-path rules 1, 3; app-texts rules 2, 7):
 * 1. No Accept tap ends silently, including the fall-through of tellWhyAcceptSentNothing (`else -> null`). After each of
 *    these taps the screen holds a state that says why: a [SendMessageState] other than Idle, the chat's waiting line
 *    ([ChatViewModel.acceptWaitingForFunds]) or the banner's Accept line (contract 2):
 *    - a failed build under the standing consent (lightwalletd unreachable; a store exception before the build);
 *    - a Keystone account selected under the standing consent (the gate returns true before its one-time notice);
 *    - the funds gate under the standing consent, for a setup that still asks (ZC1013-X1, a "Not now" before the consent);
 *    - ANSWERED_BY_OUR_KEX (our reconnect key exchange answers the adopted key);
 *    - Pay on a true-price question whose request changed (it only logs today);
 *    - a second tap whose answer's sent-mark is not saved (the storage notice is shown once per process).
 * 2. Every Accept reason is the request banner's persistent line, not only a toast. Seam:
 *    `ChatViewModel.acceptNotices: StateFlow<Map<String, String>>`, read-only, per contact: the ChatSendCopy text (English;
 *    the screen localizes it as every send notice) that says why that contact's last Accept tap sent nothing, kept after the
 *    toast was consumed ([ChatViewModel.resetSendState]); and while [ChatViewModel.acceptsInFlight] holds the contact, a
 *    "being sent" line, so a held build is never a dead grey button with no words (finding 7). ChatDetailView's
 *    chat-request banner draws it as its `notice` (the `acceptNotice` parameter), AndroidChat passes it through
 *    localizedSendNotice, and the Accept button keeps `enabled = !acceptInFlight`.
 *    Text length (Android 12+ cuts a text toast at two lines): a notice longer than 80 characters must be on that line.
 * 3. The funds gate says "confirming" only when what is spendable plus what is pending covers the price the question
 *    quotes. The owner's wallet on 24 Nov: 0 spendable, 3,000 pending, price 17,000: "Add ZEC", never "Tap Accept again once
 *    your balance covers it" (it never will). 0 spendable + 30,000 pending: confirming (control).
 * 4. "Nothing paid" (or "Not sent") only after a proven NOTHING_SENT. After MAY_HAVE_BEEN_SENT (the SDK stored the answer
 *    and the submit was then rejected with its id) the tap says it may have been sent / is being checked, also when the consent
 *    was withdrawn meanwhile and the stored transaction leaves less than one handshake spendable (Fable finding 2's chain).
 *
 * Fixture: real ChatViewModel over [OpenChatTunnelOfferPhone] ([LedgerWorld]), the fixtures of
 * AcceptNeverEndsSilentlyAndNeverArmsASpendTest. Every address, key and transaction id is synthetic; no wire or stored
 * format is involved.
 */
class AcceptReasonStaysOnTheBannerTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LedgerTests.setUp(sendScopes)
        clearProcessMemory()
    }

    @After
    fun tearDown() {
        clearProcessMemory()
        LedgerTests.tearDown(sendScopes)
    }

    // ---- 1. No silent end, including the fall-through ----

    @Test
    fun `a failed build under the standing consent - lightwalletd unreachable - says why`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            phone.world.seam.failNextProposalWith = RuntimeException("synthetic: UNAVAILABLE, lightwalletd unreachable")
            val seen = tap(phone, vm)
            assertEquals("fixture: the build was not reached", 1, proposals(phone))
            assertSaysWhy("failed build, lightwalletd unreachable", phone, seen)
        }

    @Test
    fun `a failed build under the standing consent - store exception - says why`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            val thrown = AtomicBoolean(false)
            storeOver = {
                if (it == "getReceivedKexConvId") {
                    thrown.set(true)
                    throw IllegalStateException("synthetic: the store failed")
                }
                null
            }
            val seen = tap(phone, vm)
            assertTrue("fixture: the exception was not raised in the answer's path", thrown.get())
            assertEquals("fixture: a build was reached despite the exception", 0, proposals(phone))
            assertSaysWhy("failed build, store exception", phone, seen)
        }

    @Test
    fun `Keystone under the standing consent says why on every tap`() =
        runBlocking {
            val (phone, vm) = heldRequestChat(OneAccount(KeystoneCloseFixture.keystone(selected = true)), consent = true)
            val first = tap(phone, vm)
            assertSaysWhy("Keystone under the standing consent, first tap", phone, first)
            val second = tap(phone, vm)
            assertSaysWhy("Keystone under the standing consent, second tap", phone, second)
        }

    @Test
    fun `the funds gate under the standing consent for a setup that still asks says why`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = 0L)
            // ZC1013-X1: the user answered "Not now" to this answer before turning the standing consent on.
            AutomaticSetupQueue.askAgain += QueuedAutomaticSetup(AutomaticSetupKind.KEXACK, phone.world.peer)
            val seen = tap(phone, vm)
            assertEquals("fixture: the funds gate let a build through", 0, proposals(phone))
            assertTrue("fixture: the answer's key pair was not read (the gate not reached)", "getE2EOurPublicKey" in storeCalls)
            assertSaysWhy("funds gate under the consent, setup that asks", phone, seen)
        }

    @Test
    fun `ANSWERED_BY_OUR_KEX says why`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            val key = phone.hold.getValue(phone.world.peer)
            // ZC-660: the user adopted this key ("Accept the new key") and our reconnect key exchange to it is owed.
            storeOver = {
                when (it) {
                    "isKexOwed" -> Answer(true)
                    "getKexOwedReason" -> Answer(ZchatPreferences.KEX_OWED_REASON_RECONNECT)
                    "getAcceptedKey" -> Answer(key)
                    else -> null
                }
            }
            val seen = tap(phone, vm)
            assertTrue("fixture: the adopted key was not read (ANSWERED_BY_OUR_KEX not reached)", "getAcceptedKey" in storeCalls)
            assertEquals("fixture: an answer was built although our key exchange answers it", 0, proposals(phone))
            assertSaysWhy("ANSWERED_BY_OUR_KEX", phone, seen)
        }

    @Test
    fun `Pay on a true-price question whose request changed says why`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            val askedAbout = E2EEncryption.generateKeyPair().publicKey
            val seen = tap(phone, vm, ConfirmedKexAnswer(KexAnswerPrice(Zatoshi(TRUE_PRICE)), askedAbout))
            assertEquals("fixture: Pay on a changed request built an answer", 0, proposals(phone))
            assertSaysWhy("Pay on a changed request", phone, seen)
        }

    /** Grok 98dc1bc25 Important 1: Allow on a question whose request changed (CVM:4916) only logs and returns. */
    @Test
    fun `Allow on a changed request pays nothing and leaves its reason on the banner`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            val askedAbout = E2EEncryption.generateKeyPair().publicKey
            tap(phone, vm, ConfirmedKexAnswer(KexAnswerPrice(Zatoshi(TRUE_PRICE)), askedAbout))
            assertEquals("Allow on a changed request built an answer", 0, proposals(phone))
            assertEquals("Allow on a changed request paid", 0, submits(phone))
            vm.resetSendState()
            assertNotNull(
                "Allow on a changed request left no reason on the request banner: the user answered the price and nothing says why",
                acceptLine(vm, phone.world.peer),
            )
        }

    /**
     * Grok 98dc1bc25 Important 3: a second tap (a double tap before the button disables) while the claim is held, on the same
     * view model with no stored wait, sets SendMessageState.Error over Sending (CVM:4994, 5093); the tree never replaces
     * Sending with a notice. The state stays Sending, the "being sent" words go to the banner line, Accept stays disabled.
     */
    @Test
    fun `a second tap while the claim is held never replaces Sending and Accept stays disabled`() =
        runBlocking {
            assertSendingSurvives("second tap") { phone, vm -> vm.acceptInboundKexRequest(phone.world.peer) }
        }

    @Test
    fun `a resumed Accept while the claim is held never replaces Sending and Accept stays disabled`() =
        runBlocking {
            assertSendingSurvives("resume without a tap") { phone, vm -> vm.acceptInboundKexRequest(phone.world.peer, userTap = false) }
        }

    @Test
    fun `a second tap whose sent-mark is not saved says why`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            storeOver = { if (it == "setSentKexAckPubkey") Answer(false) else null }
            val first = tap(phone, vm)
            assertEquals(
                "fixture: the first tap whose sent-mark was not saved did not show the storage notice",
                SendMessageState.Error(ChatSendCopy.STORAGE_PAUSED_PAID_STEP),
                first.state,
            )
            val second = tap(phone, vm)
            assertTrue("fixture: the second tap did not try the sent-mark", "setSentKexAckPubkey" in storeCalls)
            assertSaysWhy("second storage-paused tap", phone, second)
        }

    // ---- 2. The persistent line ----

    @Test
    fun `the funds-gate reason stays as the banner's line after its toast`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = false, spendable = 0L)
            val seen = tap(phone, vm)
            val toast = (seen.state as? SendMessageState.Error)?.message
            assertNotNull("fixture: the funds gate showed no notice: ${seen.state}", toast)
            vm.resetSendState()
            val line = acceptLine(vm, phone.world.peer)
            assertEquals("the funds-gate reason is only a toast: once it is gone the banner says nothing", toast, line)
            assertNotNull("the banner's line is not the funds-gate text: $line", ChatSendCopy.acceptFundsGateFigures(line!!))
        }

    @Test
    fun `every Accept reason is the banner's line, and a notice over 80 characters is drawn there`() =
        runBlocking {
            val cases =
                listOf<Pair<String, suspend (OpenChatTunnelOfferPhone, ChatViewModel) -> Unit>>(
                    "no waiting key" to { p, _ -> p.hold.remove(p.world.peer) },
                    "replaced key" to { p, _ -> p.world.base.peerKeys[p.world.peer] = E2EEncryption.generateKeyPair().publicKey },
                    "own address not loaded" to { _, v ->
                        val address = ChatViewModel::class.java.getDeclaredField("_currentUserAddress").apply { isAccessible = true }
                        @Suppress("UNCHECKED_CAST")
                        (address.get(v) as MutableStateFlow<String?>).value = null
                    },
                    "no key pair of ours" to { p, _ ->
                        p.world.base.ourKeys
                            .remove(p.world.peer)
                    },
                    "failed build" to { p, _ -> p.world.seam.failNextProposalWith = RuntimeException("synthetic: UNAVAILABLE") },
                )
            val failures = mutableListOf<String>()
            for ((case, arrange) in cases) {
                clearProcessMemory()
                val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
                arrange(phone, vm)
                val seen = tap(phone, vm)
                val toast = (seen.state as? SendMessageState.Error)?.message
                vm.resetSendState()
                val line = acceptLine(vm, phone.world.peer)
                when {
                    line == null -> failures += "$case: no banner line after the toast (toast: $toast)"
                    toast != null && toast.length > TOAST_LIMIT && line != toast ->
                        failures += "$case: a ${toast.length}-character notice is a toast only (cut at two lines): $toast"
                }
            }
            assertTrue("Accept reasons that do not stay on the request banner:\n" + failures.joinToString("\n"), failures.isEmpty())
        }

    @Test
    fun `while the answer is in flight the banner says it is being sent`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            val seam = phone.world.seam
            val release = CompletableDeferred<Unit>()
            seam.holdProposals = release
            vm.acceptInboundKexRequest(phone.world.peer)
            assertTrue("fixture: the answer's build was not reached", PaymentHarness.eventually(SETTLE_MS) { seam.proposals.get() == 1 })
            val inFlight = (vm.acceptsInFlight.value).contains(phone.world.peer)
            vm.resetSendState()
            val line =
                try {
                    acceptLine(vm, phone.world.peer)
                } finally {
                    release.complete(Unit)
                    HandshakeHarness.awaitIdle(vm)
                }
            assertTrue("fixture: acceptsInFlight does not hold the contact while its build is held", inFlight)
            assertNotNull("Accept is grey while its answer is in flight and the banner says nothing (a dead button)", line)
            assertTrue("the in-flight line does not say the answer is being sent: $line", BEING_SENT.containsMatchIn(line!!))
        }

    @Test
    fun `ChatDetailView draws the Accept line in the request banner and keeps Accept disabled in flight`() {
        val path = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/view/ChatDetailView.kt"
        val src = ChatResourceText.source(path)
        val start = src.indexOf("if (awaitingChatAccept &&")
        assertTrue("fixture: $path has no chat-request banner", start >= 0)
        val end = src.indexOf("R.string.chat_request_accept)", start)
        assertTrue("fixture: $path's request banner has no Accept button", end > start)
        val banner = src.substring(start, end)
        assertTrue(
            "the request banner's Accept button is not disabled while its answer is in flight (enabled = !acceptInFlight)",
            banner.contains("enabled = !acceptInFlight"),
        )
        val notice = banner.substringAfter("notice =", "").substringBefore("actions =")
        assertTrue("fixture: the request banner has no notice", notice.isNotBlank())
        assertTrue(
            "the request banner's notice never draws acceptNotice: every Accept reason is a toast only",
            notice.contains("acceptNotice"),
        )
    }

    @Test
    fun `AndroidChat passes the contact's Accept line, localized, to the chat screen`() {
        val path = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/AndroidChat.kt"
        val src = ChatResourceText.source(path)
        assertTrue("$path never reads acceptNotices", src.contains("acceptNotices"))
        val at = src.indexOf("acceptNotice =")
        assertTrue("$path passes no acceptNotice to the chat screen", at >= 0)
        val argument = src.substring(at, minOf(src.length, at + ARGUMENT_WINDOW))
        assertTrue(
            "$path passes the Accept line without localizedSendNotice (English on a Spanish phone): $argument",
            argument.contains("localizedSendNotice"),
        )
    }

    // ---- 3. Confirming only when pending covers the price ----

    @Test
    fun `0 spendable and 3,000 pending against the price says add ZEC, never confirming`() =
        runBlocking {
            val price = priceTheQuestionQuotes()
            assertTrue("fixture: the price ($price) is covered by $SMALL_PENDING pending", price > SMALL_PENDING)
            val (phone, vm) = tunnelChat(consent = false, spendable = 0L, confirming = SMALL_PENDING, modeUnset = true)
            val message = fundsGateMessage(phone, vm)
            val figures = ChatSendCopy.acceptFundsGateFigures(message)
            assertNotNull("fixture: the notice is not the funds-gate text: $message", figures)
            assertFalse(
                "0 spendable + $SMALL_PENDING pending can never pay $price, yet the notice says to wait for it to confirm: $message",
                figures!!.third || CONFIRM.containsMatchIn(message),
            )
        }

    @Test
    fun `0 spendable and 30,000 pending against the price says confirming`() =
        runBlocking {
            val price = priceTheQuestionQuotes()
            assertTrue("fixture: the price ($price) is above $COVERING_PENDING pending", price <= COVERING_PENDING)
            val (phone, vm) = tunnelChat(consent = false, spendable = 0L, confirming = COVERING_PENDING, modeUnset = true)
            val message = fundsGateMessage(phone, vm)
            val figures = ChatSendCopy.acceptFundsGateFigures(message)
            assertNotNull("fixture: the notice is not the funds-gate text: $message", figures)
            assertTrue("pending ZEC covers the price and the notice does not say it is confirming: $message", figures!!.third)
        }

    // ---- 4. Nothing paid only when proven ----

    @Test
    fun `after MAY_HAVE_BEEN_SENT the tap says it may have been sent, never nothing paid`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            val seen = tapWhoseAnswerMayHaveBeenSent(phone, vm) {}
            assertMayHaveBeenSent("consent on", phone, vm, seen)
        }

    @Test
    fun `after MAY_HAVE_BEEN_SENT with the consent withdrawn and the note locked the tap never says nothing paid`() =
        runBlocking {
            val accounts = AcceptWaitPhone.SwitchableAccounts(AcceptWaitPhone.wallet(FUNDED, 0L))
            val (phone, vm) = heldRequestChat(accounts, consent = true)
            val seen =
                tapWhoseAnswerMayHaveBeenSent(phone, vm) {
                    // While the SDK holds the stored answer: the consent is withdrawn and the stored transaction locks the note.
                    phone.world.base.consent = false
                    accounts.set(AcceptWaitPhone.wallet(0L, 0L))
                }
            assertMayHaveBeenSent("consent withdrawn, note locked", phone, vm, seen)
        }

    // ---- fixture ----

    private class Answer(
        val value: Any?,
    )

    private class Seen(
        val state: SendMessageState,
        val waiting: String?,
        val line: String?,
    )

    /** One selected account (a Keystone account here), as each read finds it. */
    private class OneAccount(
        private val account: WalletAccount,
    ) : AccountDataSource {
        override val allAccounts: StateFlow<List<WalletAccount>?> = MutableStateFlow(listOf(account))
        override val selectedAccount = flowOf<WalletAccount?>(account)
        override val zashiAccount = flowOf<ZashiAccount?>(null)

        override suspend fun getAllAccounts(): List<WalletAccount> = listOf(account)

        override suspend fun getSelectedAccount(): WalletAccount = account

        override suspend fun getZashiAccount(): ZashiAccount = error("not used in this test")

        override suspend fun selectAccount(account: Account) = Unit

        override suspend fun selectAccount(account: WalletAccount) = Unit

        override suspend fun importKeystoneAccount(
            ufvk: String,
            seedFingerprint: String,
            index: Long,
        ): Account = error("not used in this test")

        override suspend fun requestNextShieldedAddress() = Unit
    }

    private suspend fun tunnelChat(
        consent: Boolean,
        spendable: Long,
        confirming: Long = 0L,
        modeUnset: Boolean = false,
    ): Pair<OpenChatTunnelOfferPhone, ChatViewModel> =
        heldRequestChat(AcceptWaitPhone.SwitchableAccounts(AcceptWaitPhone.wallet(spendable, confirming)), consent, modeUnset)

    private suspend fun heldRequestChat(
        accounts: AccountDataSource,
        consent: Boolean,
        modeUnset: Boolean = false,
    ): Pair<OpenChatTunnelOfferPhone, ChatViewModel> {
        val mode = if (modeUnset) ConversationMode.VAULT else ConversationMode.TUNNEL
        val phone = OpenChatTunnelOfferPhone(LedgerWorld(mode = mode, consent = consent, accountSource = accounts))
        phone.heldKex(mode)
        if (modeUnset) phone.modes.remove(phone.world.peer)
        val vm = phone.screen()
        PaymentHarness.setField(vm, "synchronizerProvider", HeightFeed().provider)
        installStore(vm, phone)
        return phone to vm
    }

    private val storeCalls: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    @Volatile private var storeOver: (String) -> Answer? = { null }

    private fun installStore(
        vm: ChatViewModel,
        phone: OpenChatTunnelOfferPhone,
    ) {
        val base = phone.proxy
        val proxy =
            Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { _, method, args ->
                storeCalls += method.name
                storeOver(method.name)?.let { return@newProxyInstance it.value }
                try {
                    method.invoke(base, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            } as ZchatPreferences
        PaymentHarness.setField(vm, "zchatPreferences", proxy)
    }

    /** One Accept tap (a fresh screen state), and what the screen shows after it. */
    private suspend fun tap(
        phone: OpenChatTunnelOfferPhone,
        vm: ChatViewModel,
        confirmed: ConfirmedKexAnswer? = null,
    ): Seen {
        vm.resetSendState()
        storeCalls.clear()
        if (confirmed == null) vm.acceptInboundKexRequest(phone.world.peer) else vm.acceptInboundKexRequest(phone.world.peer, confirmed)
        HandshakeHarness.awaitIdle(vm)
        return seen(phone, vm)
    }

    private fun proposals(phone: OpenChatTunnelOfferPhone): Int =
        phone.world.seam.proposals
            .get()

    private fun submits(phone: OpenChatTunnelOfferPhone): Int =
        phone.world.seam.submits
            .get()

    private fun seen(
        phone: OpenChatTunnelOfferPhone,
        vm: ChatViewModel,
    ): Seen =
        Seen(
            HandshakeHarness.sendMessageState(vm),
            vm.acceptWaitingForFunds(phone.world.peer),
            acceptLineOrNull(vm, phone.world.peer),
        )

    private fun assertSaysWhy(
        case: String,
        phone: OpenChatTunnelOfferPhone,
        seen: Seen,
    ) {
        assertEquals("$case: the tap paid", 0, submits(phone))
        assertTrue(
            "$case: Accept ended silently (state ${seen.state}, no waiting line, no banner line): the user tapped and " +
                "nothing on screen says why",
            seen.state != SendMessageState.Idle || seen.waiting != null || seen.line != null,
        )
    }

    /** The first Accept's build is held (claim held); a send shows Sending; [again] runs a second Accept on the same screen. */
    private suspend fun assertSendingSurvives(
        case: String,
        again: (OpenChatTunnelOfferPhone, ChatViewModel) -> Unit,
    ) {
        val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
        val seam = phone.world.seam
        val release = CompletableDeferred<Unit>()
        seam.holdProposals = release
        vm.acceptInboundKexRequest(phone.world.peer)
        assertTrue("fixture: the answer's build was not reached", PaymentHarness.eventually(SETTLE_MS) { seam.proposals.get() == 1 })
        val state = ChatViewModel::class.java.getDeclaredField("_sendMessageState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (state.get(vm) as MutableStateFlow<SendMessageState>).value = SendMessageState.Sending
        val after: SendMessageState
        val heldAfter: Boolean
        val line: String?
        try {
            again(phone, vm)
            PaymentHarness.eventually(SHORT_SETTLE_MS) { HandshakeHarness.sendMessageState(vm) != SendMessageState.Sending }
            after = HandshakeHarness.sendMessageState(vm)
            heldAfter = vm.acceptsInFlight.value.contains(phone.world.peer)
            line = acceptLineOrNull(vm, phone.world.peer)
        } finally {
            release.complete(Unit)
            HandshakeHarness.awaitIdle(vm)
        }
        assertTrue("$case: Accept became tappable while its claim is held", heldAfter)
        assertEquals("$case: a notice replaced Sending while the answer is in flight", SendMessageState.Sending, after)
        if (line != null) {
            assertTrue("$case: the banner line while in flight does not say being sent: $line", BEING_SENT.containsMatchIn(line))
        }
        assertEquals("$case: a second answer was paid", 1, seam.submits.get())
    }

    /** A funded tap under the consent whose answer the SDK stores and whose submit is then rejected (may have been sent). */
    private suspend fun tapWhoseAnswerMayHaveBeenSent(
        phone: OpenChatTunnelOfferPhone,
        vm: ChatViewModel,
        whileHeld: () -> Unit,
    ): Seen {
        val seam = phone.world.seam
        val key = phone.hold.getValue(phone.world.peer)
        // The SDK stored the answer and the submit was then rejected with its id: SubmitRejectedException(nothingStored = false),
        // which memoFailureProvesNothingSent does not count as proof (MAY_HAVE_BEEN_SENT). A GrpcFailure would settle as PENDING.
        seam.outcome = { _, ids -> SubmitResult.Failure(ids, REJECT_CODE, "synthetic: rejected after it was stored") }
        val held = CompletableDeferred<Unit>()
        seam.holdSubmits = held
        vm.resetSendState()
        vm.acceptInboundKexRequest(phone.world.peer)
        assertTrue("fixture: the answer's submit was not reached", PaymentHarness.eventually(SETTLE_MS) { seam.submits.get() == 1 })
        whileHeld()
        held.complete(Unit)
        HandshakeHarness.awaitIdle(vm)
        assertEquals("fixture: the answer was not stored once", 1, seam.stored.size)
        assertTrue(
            "fixture: the request was settled (PENDING), not the MAY_HAVE_BEEN_SENT path",
            phone.hold[phone.world.peer] == key,
        )
        return seen(phone, vm)
    }

    private fun assertMayHaveBeenSent(
        case: String,
        phone: OpenChatTunnelOfferPhone,
        vm: ChatViewModel,
        seen: Seen,
    ) {
        val texts = listOfNotNull((seen.state as? SendMessageState.Error)?.message, seen.line, acceptLineOrNull(vm, phone.world.peer))
        assertTrue(
            "$case: an answer that may have been sent ended silently (state ${seen.state}): the user cannot tell it may be out",
            texts.isNotEmpty(),
        )
        for (text in texts) {
            assertFalse(
                "$case: the answer may have been sent (stored, then rejected) and the tap says nothing was paid / not sent: $text",
                NOTHING_PAID.containsMatchIn(text),
            )
            assertTrue("$case: the tap does not say the answer may have been sent or is being checked: $text", MAYBE.containsMatchIn(text))
        }
    }

    private suspend fun priceTheQuestionQuotes(): Long {
        val (phone, vm) = tunnelChat(consent = false, spendable = FUNDED, modeUnset = true)
        vm.acceptInboundKexRequest(phone.world.peer)
        HandshakeHarness.awaitIdle(vm)
        val ask = HandshakeHarness.sendMessageState(vm)
        assertTrue("fixture: a funded wallet's Accept was not asked the question: $ask", ask is SendMessageState.NeedsHandshakeSpendConsent)
        clearProcessMemory()
        return (ask as SendMessageState.NeedsHandshakeSpendConsent).estimatedCost.value
    }

    private suspend fun fundsGateMessage(
        phone: OpenChatTunnelOfferPhone,
        vm: ChatViewModel,
    ): String {
        val seen = tap(phone, vm)
        assertEquals("fixture: the funds gate let a build through", 0, proposals(phone))
        assertTrue("fixture: Accept at the funds gate showed no notice: ${seen.state}", seen.state is SendMessageState.Error)
        return (seen.state as SendMessageState.Error).message
    }

    private fun acceptNoticesFlow(vm: ChatViewModel): StateFlow<*>? =
        ChatViewModel::class.java.methods
            .firstOrNull { it.name == "getAcceptNotices" && it.parameterCount == 0 }
            ?.invoke(vm) as StateFlow<*>?

    private fun acceptLineOrNull(
        vm: ChatViewModel,
        peer: String,
    ): String? = (acceptNoticesFlow(vm)?.value as Map<*, *>?)?.get(peer) as String?

    private fun acceptLine(
        vm: ChatViewModel,
        peer: String,
    ): String? {
        val flow =
            acceptNoticesFlow(vm) ?: throw AssertionError(
                "ChatViewModel has no acceptNotices: the request banner has no read-only line for why Accept sent nothing " +
                    "(every reason is a toast, gone after about 3.5 s and cut at two lines)",
            )
        return (flow.value as Map<*, *>)[peer] as String?
    }

    private fun clearProcessMemory() {
        storeOver = { null }
        AcceptWaitPhone.clearProcessMemory()
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        AutomaticSetupQueue.askAgain.clear()
        companionField("keystoneAutomaticSetupExplained").let { (it as AtomicBoolean).set(false) }
        (companionField("kexAckInFlight") as MutableSet<*>).clear()
        (companionField("storagePausedKexAckPeers") as MutableSet<*>).clear()
        (companionField("acceptedChatRequests") as ConcurrentHashMap<*, *>).clear()
    }

    private companion object {
        const val FUNDED = 1_000_000L
        const val SMALL_PENDING = 3_000L
        const val COVERING_PENDING = 30_000L
        const val TRUE_PRICE = 17_000L
        const val SETTLE_MS = 5_000L
        const val SHORT_SETTLE_MS = 1_500L
        const val REJECT_CODE = 18
        const val TOAST_LIMIT = 80
        const val ARGUMENT_WINDOW = 240
        val CONFIRM = Regex("""confirm""", RegexOption.IGNORE_CASE)
        val BEING_SENT = Regex("""being sent""", RegexOption.IGNORE_CASE)
        val NOTHING_PAID = Regex("""nothing (was )?(sent or )?paid|nothing paid|not sent|no se pag|no se envi""", RegexOption.IGNORE_CASE)
        val MAYBE = Regex("""may (already )?have been sent|being checked|checking""", RegexOption.IGNORE_CASE)

        fun companionField(name: String): Any? {
            val field = ChatViewModel::class.java.getDeclaredField(name)
            field.isAccessible = true
            return field.get(null)
        }
    }
}
