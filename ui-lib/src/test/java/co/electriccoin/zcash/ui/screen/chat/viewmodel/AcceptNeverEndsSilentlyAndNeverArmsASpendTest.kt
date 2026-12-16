package co.electriccoin.zcash.ui.screen.chat.viewmodel

import androidx.lifecycle.viewModelScope
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.datasource.AccountDataSource
import co.electriccoin.zcash.ui.common.datasource.InsufficientFundsException
import co.electriccoin.zcash.ui.common.model.WalletAccount
import co.electriccoin.zcash.ui.common.model.ZashiAccount
import co.electriccoin.zcash.ui.keystone.KeystoneCloseFixture
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.model.zecDisplay
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2802 (high) and ZC-2803 (medium), owner test 24 Nov 2026 (O2-O11; lane ledger step 0, A5 and B/C). On the HONOR debug
 * wallet (0 spendable, 3,000 unconfirmed) Accept on a Tunnel first-contact request logged "KEXACK kept queued: the wallet
 * cannot pay one handshake yet — not asking, nothing sent" and the screen did not change (no toast, dump within 3 s). After
 * funding, "Allow handshake transactions?" appeared and its Allow paid that queued answer (17,000, as quoted).
 *
 * Contracts pinned here (Fable plan critique v1, changes 3, 4, 5; money-path rules 1 and 2):
 * 1. No Accept tap ends silently. After each exit of the Accept path the screen holds a state that says why: a
 *    [SendMessageState] other than Idle (a notice or a question), or the chat's waiting line
 *    ([ChatViewModel.acceptWaitingForFunds]). Every exit, with the line it was read at on 4461ae0de:
 *    - no waiting key (CVM:4897): reachable (another screen settled the request between the banner's draw and the tap);
 *    - Open chat (CVM:4904): reachable by a race only (the banner is hidden in Open; the mode changes under the banner);
 *    - replaced key (CVM:4915): reachable (a new key arrived under the banner);
 *    - address not loaded (CVM:4919): reachable (banner drawn from the store before the own address loads);
 *    - claim mark not saved (CVM:4930): reachable (an own mined answer with no settled answer, store refuses the mark);
 *    - no key pair (CVM:5452): reachable (our key pair for the chat is gone from the store);
 *    - Keystone after its one-time notice (CVM:6821): reachable (the second Accept with a Keystone account selected);
 *    - funds gate (CVM:6832): reachable, the owner's case.
 *    Not listed because they already say why: the key-change hold (ZC-739) and a true-price Pay on a changed request.
 * 2. The funds gate's state names the price from the same source as the question (the figure "Allow handshake
 *    transactions?" quotes for this one answer on a funded wallet, never a literal 17,000: the lower fee W-238 is coming),
 *    what is spendable, and whether funds are confirming or must be added. It never promises that the answer goes by itself.
 * 3. That state arms nothing (Fable change 3, W-137): an Accept at 0 ZEC leaves no Accept wait, and funding pays nothing
 *    without a new tap. The question appears after funding and only its Allow pays, exactly once.
 * 4. While an answer is being sent (funds spendable, the build under way) a second tap does not say the funds-wait text and
 *    arms no wait. Accept is disabled from reactive state. Seam: `ChatViewModel.acceptsInFlight: StateFlow<Set<String>>`,
 *    the contacts whose Accept answer is in flight, process-wide (the list and detail view models share the claim,
 *    CVM:22265). It emits on the claim and on every release: after not-sent, an exception, a cancelled scope, and a
 *    release by the other view model. AndroidChat draws the Accept button's enabled state from it.
 * 5. The 1 s guard (CVM:9622) stays: an Allow inside it grants nothing and the question stays open, so its Allow is the
 *    visibly inactive button (pinned at the dialog by AnAllowRightAfterTheHandshakeQuestionOpensGrantsNothingTest);
 *    after the window, one Allow pays once. Never a late grant.
 *
 * The in-flight case of ZC-1338 (a run waiting for a block while funds confirm) keeps its words: that is a funds wait,
 * not a send in flight; its tests (and those of ZC-1375, ZC-1391, ZC-1392) are unchanged.
 *
 * Real ChatViewModel over [OpenChatTunnelOfferPhone] ([LedgerWorld]); no wire or stored format is involved. Every address,
 * key and transaction id is synthetic.
 */
class AcceptNeverEndsSilentlyAndNeverArmsASpendTest {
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

    // ---- 1. Every exit says why ----

    @Test
    fun `exit 4897 - no waiting key - the tap says why`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            phone.hold.remove(phone.world.peer)
            tapAndAssertSaysWhy(phone, vm, "no waiting key (CVM:4897)") {
                assertTrue("fixture: the hold was not read (exit 4897 not reached)", "getInboundKexAwaitingAccept" in storeCalls)
                assertNull(
                    "fixture: the tap remembered an Accept, past exit 4897",
                    companionOrInstanceMap("acceptedChatRequests")[phone.world.peer],
                )
            }
        }

    @Test
    fun `exit 4904 - Open chat - the tap says why`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            phone.modes[phone.world.peer] = ConversationMode.OPEN
            tapAndAssertSaysWhy(phone, vm, "Open chat (CVM:4904)") {
                assertTrue("fixture: the hold was not read (exit 4904 not reached)", "getInboundKexAwaitingAccept" in storeCalls)
                assertNull(
                    "fixture: the tap passed the Open check (exit 4904 not the one taken)",
                    companionOrInstanceMap("acceptedChatRequests")[phone.world.peer],
                )
            }
        }

    @Test
    fun `exit 4915 - replaced key - the tap says why`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            phone.world.base.peerKeys[phone.world.peer] = E2EEncryption.generateKeyPair().publicKey
            tapAndAssertSaysWhy(phone, vm, "replaced key (CVM:4915)") { assertPassedTheOpenCheckOnly(phone, "replaced key (CVM:4915)") }
        }

    @Test
    fun `exit 4919 - own address not loaded - the tap says why`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            val address = ChatViewModel::class.java.getDeclaredField("_currentUserAddress").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (address.get(vm) as MutableStateFlow<String?>).value = null
            tapAndAssertSaysWhy(phone, vm, "own address not loaded (CVM:4919)") {
                assertPassedTheOpenCheckOnly(phone, "own address not loaded (CVM:4919)")
            }
        }

    @Test
    fun `exit 4930 - claim mark not saved - the tap says why`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            val key = phone.hold.getValue(phone.world.peer)
            ownAnswerVerdicts()[phone.world.peer] = ownAnswerVerdict(key, settled = false)
            storeOver = {
                when (it) {
                    "getKeyClaim" -> Answer(null)
                    "markKeyClaim" -> Answer(false)
                    else -> null
                }
            }
            tapAndAssertSaysWhy(phone, vm, "claim mark not saved (CVM:4930)") {
                assertTrue("fixture: the claim mark was not tried (exit 4930 not reached): $storeCalls", "markKeyClaim" in storeCalls)
                assertFalse("fixture: the tap went on to the answer after the claim mark", "getE2EOurPublicKey" in storeCalls)
            }
        }

    @Test
    fun `exit 5452 - no key pair of ours - the tap says why`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            phone.world.base.ourKeys
                .remove(phone.world.peer)
            tapAndAssertSaysWhy(phone, vm, "no key pair of ours (CVM:5452)") {
                assertTrue("fixture: the answer's key pair was not read (exit 5452 not reached)", "getE2EOurPublicKey" in storeCalls)
            }
        }

    @Test
    fun `exit 6821 - Keystone after its one-time notice - the tap says why`() =
        runBlocking {
            val (phone, vm) = heldRequestChat(OneAccount(KeystoneCloseFixture.keystone(selected = true)), consent = false)
            vm.acceptInboundKexRequest(phone.world.peer)
            HandshakeHarness.awaitIdle(vm)
            val first = HandshakeHarness.sendMessageState(vm)
            assertEquals(
                "fixture: the first Accept with a Keystone account selected did not show the one-time notice (CVM:6821)",
                SendMessageState.Error(ChatSendCopy.KEYSTONE_AUTOMATIC_SETUP),
                first,
            )
            tapAndAssertSaysWhy(phone, vm, "Keystone after its one-time notice (CVM:6821)") {
                assertTrue(
                    "fixture: the answer's key pair was not read (the Keystone gate not reached)",
                    "getE2EOurPublicKey" in storeCalls,
                )
            }
        }

    @Test
    fun `exit 6832 - the funds gate - the tap says why`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = false, spendable = 0L)
            tapAndAssertSaysWhy(phone, vm, "funds gate (CVM:6832)") {
                assertTrue("fixture: the answer's key pair was not read (the funds gate not reached)", "getE2EOurPublicKey" in storeCalls)
                assertTrue(
                    "fixture: the answer was not queued at the funds gate",
                    queuedSetups().any { it.toString().contains(phone.world.peer) },
                )
            }
        }

    // ---- 2. What the funds gate says ----

    @Test
    fun `the funds gate names the question's price, what is spendable, and that ZEC must be added`() =
        runBlocking {
            val price = priceTheQuestionQuotes()
            for (spendable in listOf(0L, SMALL_SPENDABLE)) {
                clearProcessMemory()
                val (phone, vm) = tunnelChat(consent = false, spendable = spendable, modeUnset = true)
                val message = fundsGateMessage(phone, vm, "spendable $spendable, nothing confirming")
                assertNamesFigure("the price the question quotes", price, message)
                assertNamesFigure("what is spendable", spendable, message)
                assertFalse("nothing is confirming, yet the notice speaks of confirming ZEC: $message", CONFIRM.containsMatchIn(message))
                assertFalse(
                    "the notice promises the answer goes by itself, which arms a spend: $message",
                    BY_ITSELF.containsMatchIn(message),
                )
            }
        }

    @Test
    fun `the funds gate with ZEC confirming says it is confirming, with the price and what is spendable`() =
        runBlocking {
            val price = priceTheQuestionQuotes()
            val (phone, vm) = tunnelChat(consent = false, spendable = 0L, confirming = CONFIRMING, modeUnset = true)
            val message = fundsGateMessage(phone, vm, "spendable 0, $CONFIRMING confirming")
            assertNamesFigure("the price the question quotes", price, message)
            assertNamesFigure("what is spendable", 0L, message)
            assertTrue("ZEC is confirming and the notice does not say so: $message", CONFIRM.containsMatchIn(message))
            assertFalse("the notice promises the answer goes by itself, which arms a spend: $message", BY_ITSELF.containsMatchIn(message))
        }

    // ---- 3. No armed spend; 5. the guard ----

    @Test
    fun `an Accept at 0 ZEC arms nothing - funding pays nothing, the question appears, only its Allow pays`() =
        runBlocking {
            val accounts = AcceptWaitPhone.SwitchableAccounts(AcceptWaitPhone.wallet(0L, 0L))
            val (phone, vm) = heldRequestChat(accounts, consent = false, modeUnset = true)
            val contactKey = phone.hold.getValue(phone.world.peer)
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })
            val seam = phone.world.seam

            vm.acceptInboundKexRequest(phone.world.peer)
            HandshakeHarness.awaitIdle(vm)
            assertEquals("an Accept at 0 ZEC built an answer", 0, seam.proposals.get())
            assertFalse(
                "an Accept at 0 ZEC left an Accept wait: ZEC arriving within the hour would pay with no new tap (W-137)",
                acceptsWaitingForFunds().containsKey(phone.world.peer),
            )
            // The chat screen shows its notice and consumes it (AndroidChat: Toast, then resetSendState()).
            vm.resetSendState()

            accounts.set(AcceptWaitPhone.wallet(FUNDED, 0L))
            for (height in AcceptWaitPhone.START_TIP until AcceptWaitPhone.START_TIP + BLOCKS) {
                AcceptWaitPhone.tip(vm, height)
                HandshakeHarness.awaitIdle(vm)
            }
            assertEquals("funding alone built the answer, with no new tap", 0, seam.proposals.get())
            assertEquals("funding alone paid the answer, with no new tap", 0, seam.submits.get())
            assertFalse("funding alone wrote the standing consent", phone.world.base.consent)
            val ask = HandshakeHarness.sendMessageState(vm)
            assertTrue(
                "after funding \"Allow handshake transactions?\" did not appear: $ask",
                ask is SendMessageState.NeedsHandshakeSpendConsent,
            )
            ask as SendMessageState.NeedsHandshakeSpendConsent
            assertEquals("the question does not quote the one answer", 1, ask.pendingPeers)

            // 5. Allow inside the guard window: nothing granted, the question (its Allow visibly inactive) stays.
            vm.grantHandshakeSpendConsent(ask.questionId)
            HandshakeHarness.awaitIdle(vm)
            assertEquals("an Allow inside the guard window paid", 0, seam.submits.get())
            assertFalse("an Allow inside the guard window wrote the consent", phone.world.base.consent)
            assertEquals("an Allow inside the guard window closed the question", ask, HandshakeHarness.sendMessageState(vm))

            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vm.grantHandshakeSpendConsent(ask.questionId)
            assertTrue("Allow after the window did not pay the answer", PaymentHarness.eventually(SETTLE_MS) { seam.submits.get() >= 1 })
            HandshakeHarness.awaitIdle(vm)
            AcceptWaitPhone.tip(vm, AcceptWaitPhone.START_TIP + BLOCKS)
            HandshakeHarness.awaitIdle(vm)
            assertEquals("Allow did not pay exactly the one answer the question quoted", ask.pendingPeers, seam.submits.get())
            assertEquals("the answer is not for the accepted key", contactKey, phone.world.prefs.sentKexAck[phone.world.peer])
        }

    // ---- 4. In flight ----

    @Test
    fun `a tap while the answer is being sent says sending, not the funds wait, and arms no wait`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            val seam = phone.world.seam
            val release = CompletableDeferred<Unit>()
            seam.holdProposals = release
            vm.acceptInboundKexRequest(phone.world.peer)
            assertTrue("fixture: the answer's build was not reached", PaymentHarness.eventually(SETTLE_MS) { seam.proposals.get() == 1 })
            vm.resetSendState()

            vm.acceptInboundKexRequest(phone.world.peer)
            PaymentHarness.eventually(SETTLE_MS) { HandshakeHarness.sendMessageState(vm) != SendMessageState.Idle }
            val state = HandshakeHarness.sendMessageState(vm)
            val armed = vm.acceptWaitingForFunds(phone.world.peer)
            release.complete(Unit)
            HandshakeHarness.awaitIdle(vm)

            assertTrue("a tap while the answer is being sent ended silently: $state", state is SendMessageState.Error)
            val message = (state as SendMessageState.Error).message
            assertNotEquals(
                "a tap while the answer is being sent (funds spendable) says the funds-wait text",
                ChatSendCopy.KEX_ANSWER_WAITS_FOR_FUNDS,
                message,
            )
            assertFalse("a tap while the answer is being sent speaks of confirming ZEC: $message", CONFIRM.containsMatchIn(message))
            assertNull("a tap while the answer is being sent armed an Accept wait", armed)
            assertEquals("the second tap paid a second answer", 1, seam.submits.get())
        }

    @Test
    fun `Accept is disabled while the answer is in flight and enabled again after not-sent`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            val seam = phone.world.seam
            val release = CompletableDeferred<Unit>()
            seam.holdProposals = release
            seam.failNextProposalWith = InsufficientFundsException(have = Zatoshi(SDK_HAVE), need = Zatoshi(SDK_NEED))
            val seen = record(vm)

            vm.acceptInboundKexRequest(phone.world.peer)
            assertTrue("fixture: the answer's build was not reached", PaymentHarness.eventually(SETTLE_MS) { seam.proposals.get() == 1 })
            assertTrue("Accept is not disabled while its answer is in flight: $seen", inFlight(vm, phone.world.peer))
            release.complete(Unit)
            HandshakeHarness.awaitIdle(vm)

            assertEquals("fixture: the not-sent build paid", 0, seam.submits.get())
            assertFalse("Accept stays disabled after a not-sent answer: $seen", inFlight(vm, phone.world.peer))
            val claimedThenReleased = seen.any { phone.world.peer in it } && phone.world.peer !in seen.last()
            assertTrue("the release after not-sent was not emitted: $seen", claimedThenReleased)
        }

    @Test
    fun `Accept is enabled again after an exception`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            val seam = phone.world.seam
            val fail = AtomicBoolean(true)
            val thrown = AtomicBoolean(false)
            storeOver = {
                if (it == "getReceivedKexConvId" && fail.get()) {
                    thrown.set(true)
                    throw IllegalStateException("synthetic: the store failed")
                }
                null
            }
            vm.acceptInboundKexRequest(phone.world.peer)
            HandshakeHarness.awaitIdle(vm)
            assertTrue("fixture: the exception was not raised in the answer's path", thrown.get())
            assertEquals("fixture: a build was reached despite the exception", 0, seam.proposals.get())

            assertFalse("Accept stays disabled after an exception", inFlight(vm, phone.world.peer))
            fail.set(false)
            vm.acceptInboundKexRequest(phone.world.peer)
            HandshakeHarness.awaitIdle(vm)
            assertEquals("the Accept after the exception did not build the answer", 1, seam.proposals.get())
        }

    @Test
    fun `Accept is enabled again after its scope is cancelled`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            val seam = phone.world.seam
            val release = CompletableDeferred<Unit>()
            seam.holdProposals = release
            val seen = record(vm)
            vm.acceptInboundKexRequest(phone.world.peer)
            assertTrue("fixture: the answer's build was not reached", PaymentHarness.eventually(SETTLE_MS) { seam.proposals.get() == 1 })
            assertTrue("Accept is not disabled while its answer is in flight: $seen", inFlight(vm, phone.world.peer))

            // The screen goes away (its view model's scope is cancelled) while the build waits.
            vm.viewModelScope.cancel()
            val released = PaymentHarness.eventually(SETTLE_MS) { !inFlight(vm, phone.world.peer) }
            release.complete(Unit)
            HandshakeHarness.awaitIdle()

            assertTrue("Accept stays disabled after its scope was cancelled: $seen", released)
        }

    @Test
    fun `Accept on the other screen is disabled while one screen sends and enabled again by its release`() =
        runBlocking {
            val (phone, list) = tunnelChat(consent = true, spendable = FUNDED)
            val detail = phone.screen().also { installStore(it, phone) }
            val seam = phone.world.seam
            val release = CompletableDeferred<Unit>()
            seam.holdProposals = release
            val seenOnDetail = record(detail)

            list.acceptInboundKexRequest(phone.world.peer)
            assertTrue("fixture: the answer's build was not reached", PaymentHarness.eventually(SETTLE_MS) { seam.proposals.get() == 1 })
            assertTrue(
                "Accept on the chat screen is not disabled while the list's answer is in flight: $seenOnDetail",
                inFlight(detail, phone.world.peer),
            )
            release.complete(Unit)
            HandshakeHarness.awaitIdle(list, detail)

            assertEquals("fixture: the answer was not paid once", 1, seam.submits.get())
            assertFalse(
                "Accept on the chat screen stays disabled after the list released the answer: $seenOnDetail",
                inFlight(detail, phone.world.peer),
            )
        }

    @Test
    fun `the chat screen draws the Accept button's enabled state from acceptsInFlight`() {
        val path = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/AndroidChat.kt"
        val src = ChatResourceText.source(path)
        val at = src.indexOf("onAcceptChatRequest = { viewModel.acceptInboundKexRequest(peerAddress) }")
        assertTrue("fixture: $path has no Accept banner call", at >= 0)
        assertTrue(
            "$path never reads acceptsInFlight: the Accept button stays enabled while its answer is in flight",
            src.contains("acceptsInFlight"),
        )
    }

    // ---- fixture ----

    private class Answer(
        val value: Any?,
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

    /**
     * A Tunnel chat (or, with [modeUnset], a chat whose mode is not set yet, as on the phone on 24 Nov: its question
     * quoted the one answer) whose contact's paid key exchange is held for Accept; the selected account's Ironwood funds
     * as given.
     */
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

    /** Every store method [installStore]'s view models called, by name. */
    private val storeCalls: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    /** A test's answers for some store methods (an [Answer], or a throw); null: the phone's store answers. */
    @Volatile private var storeOver: (String) -> Answer? = { null }

    /** [vm]'s store records each call in [storeCalls], answers [storeOver]'s answers and the phone's store for the rest. */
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

    /** The tap passed the Open check (its Accept is remembered, CVM:4908) and stopped before the asked-key record (CVM:4922). */
    private fun assertPassedTheOpenCheckOnly(
        phone: OpenChatTunnelOfferPhone,
        exit: String,
    ) {
        assertEquals(
            "fixture: $exit not reached: the tap did not pass the Open check",
            phone.hold[phone.world.peer],
            companionOrInstanceMap("acceptedChatRequests")[phone.world.peer],
        )
        assertFalse("fixture: $exit not reached: the tap recorded the asked key", "setKexAskedKey" in storeCalls)
    }

    private fun queuedSetups(): Collection<*> = companionField("queuedAutomaticSetups") as Collection<*>

    private suspend fun tapAndAssertSaysWhy(
        phone: OpenChatTunnelOfferPhone,
        vm: ChatViewModel,
        exit: String,
        // Fixture checks that the tap reached [exit], run before the contract is asserted.
        reached: () -> Unit = {},
    ) {
        vm.resetSendState()
        storeCalls.clear()
        vm.acceptInboundKexRequest(phone.world.peer)
        HandshakeHarness.awaitIdle(vm)
        val state = HandshakeHarness.sendMessageState(vm)
        val waitingLine = vm.acceptWaitingForFunds(phone.world.peer)
        assertEquals(
            "$exit: the tap paid",
            0,
            phone.world.seam.submits
                .get(),
        )
        reached()
        assertTrue(
            "$exit: Accept ended silently (state $state, no waiting line): the user tapped and nothing on screen says why",
            state != SendMessageState.Idle || waitingLine != null,
        )
    }

    /** What "Allow handshake transactions?" quotes for this one answer on a funded wallet: the price's one source. */
    private suspend fun priceTheQuestionQuotes(): Long {
        val (phone, vm) = tunnelChat(consent = false, spendable = FUNDED, modeUnset = true)
        vm.acceptInboundKexRequest(phone.world.peer)
        HandshakeHarness.awaitIdle(vm)
        val ask = HandshakeHarness.sendMessageState(vm)
        assertTrue("fixture: a funded wallet's Accept was not asked the question: $ask", ask is SendMessageState.NeedsHandshakeSpendConsent)
        assertEquals(
            "fixture: the question asked about a build",
            0,
            phone.world.seam.proposals
                .get(),
        )
        clearProcessMemory()
        return (ask as SendMessageState.NeedsHandshakeSpendConsent).estimatedCost.value
    }

    private suspend fun fundsGateMessage(
        phone: OpenChatTunnelOfferPhone,
        vm: ChatViewModel,
        wallet: String,
    ): String {
        vm.acceptInboundKexRequest(phone.world.peer)
        HandshakeHarness.awaitIdle(vm)
        assertEquals(
            "fixture: the funds gate let a build through ($wallet)",
            0,
            phone.world.seam.proposals
                .get(),
        )
        val state = HandshakeHarness.sendMessageState(vm)
        assertTrue("Accept at the funds gate ($wallet) ended silently: $state", state is SendMessageState.Error)
        return (state as SendMessageState.Error).message
    }

    private fun assertNamesFigure(
        what: String,
        zatoshi: Long,
        message: String,
    ) {
        val figure = zecDisplay(Zatoshi(zatoshi), Locale.ROOT)
        val named = Regex("""(?<![\d.,])${Regex.escape(figure)}(?![\d])""").containsMatchIn(message)
        assertTrue("the funds-gate notice does not name $what ($figure ZEC): $message", named)
    }

    private fun inFlightFlow(vm: ChatViewModel): StateFlow<*> {
        val getter =
            ChatViewModel::class.java.methods.firstOrNull { it.name == "getAcceptsInFlight" && it.parameterCount == 0 }
                ?: throw AssertionError(
                    "ChatViewModel has no acceptsInFlight: Accept cannot be disabled from state that emits on claim and release",
                )
        return getter.invoke(vm) as StateFlow<*>
    }

    private fun inFlight(
        vm: ChatViewModel,
        peer: String,
    ): Boolean = (inFlightFlow(vm).value as Set<*>).contains(peer)

    /** Every value [vm]'s acceptsInFlight emits from now on. */
    private fun record(vm: ChatViewModel): MutableList<Set<*>> {
        val seen = java.util.Collections.synchronizedList(mutableListOf<Set<*>>())
        val flow = inFlightFlow(vm)
        val scope = CoroutineScope(Dispatchers.Unconfined)
        scopes += scope
        scope.launch { flow.collect { seen += it as Set<*> } }
        return seen
    }

    private val scopes = mutableListOf<CoroutineScope>()

    private fun clearProcessMemory() {
        scopes.forEach { it.cancel() }
        scopes.clear()
        storeOver = { null }
        AcceptWaitPhone.clearProcessMemory()
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        companionField("keystoneAutomaticSetupExplained").let { (it as AtomicBoolean).set(false) }
        (companionField("kexAckInFlight") as MutableSet<*>).clear()
    }

    private companion object {
        const val FUNDED = 1_000_000L
        const val SMALL_SPENDABLE = 5_000L
        const val CONFIRMING = 30_000L
        const val SDK_HAVE = 11_000L
        const val SDK_NEED = 12_000L
        const val BLOCKS = 3L
        const val SETTLE_MS = 5_000L
        const val CLOCK_START_MS = 1_000_000L
        val CONFIRM = Regex("""confirm""", RegexOption.IGNORE_CASE)
        val BY_ITSELF = Regex("""by itself""", RegexOption.IGNORE_CASE)

        fun companionField(name: String): Any? {
            val field = ChatViewModel::class.java.getDeclaredField(name)
            field.isAccessible = true
            return field.get(null)
        }

        @Suppress("UNCHECKED_CAST")
        fun acceptsWaitingForFunds(): Map<String, *> = companionOrInstanceMap("acceptsWaitingForFunds")

        @Suppress("UNCHECKED_CAST")
        fun ownAnswerVerdicts(): MutableMap<String, Any> = companionOrInstanceMap("ownAnswerVerdicts") as MutableMap<String, Any>

        @Suppress("UNCHECKED_CAST")
        fun companionOrInstanceMap(name: String): MutableMap<String, *> = companionField(name) as ConcurrentHashMap<String, *>

        fun ownAnswerVerdict(
            key: String,
            settled: Boolean,
        ): Any {
            val type = Class.forName("co.electriccoin.zcash.ui.screen.chat.viewmodel.ChatViewModel\$OwnAnswerVerdict")
            val constructor = type.getDeclaredConstructor(String::class.java, Boolean::class.javaPrimitiveType)
            constructor.isAccessible = true
            return constructor.newInstance(key, settled)
        }

        /** Freezes `paidQuestionClock` and every other `…Clock` function field of [vm] to [clock]. */
        fun installClocks(
            vm: ChatViewModel,
            clock: () -> Long,
        ): Boolean {
            val fields =
                ChatViewModel::class.java.declaredFields.filter {
                    it.name.endsWith("Clock") && Function0::class.java.isAssignableFrom(it.type)
                }
            fields.forEach {
                it.isAccessible = true
                it.set(vm, clock)
            }
            return fields.any { it.name == "paidQuestionClock" }
        }
    }
}
