package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.keystone.TwoAccountDataSource
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupKind
import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupQueue
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatNoteCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.HANDSHAKE_RESEND_COOLDOWN_MS
import co.electriccoin.zcash.ui.screen.chat.model.HandshakePaidRecord
import co.electriccoin.zcash.ui.screen.chat.model.QueuedAutomaticSetup
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fable review of 354542010 (FABLE_REVIEW_354542010.md) and the GPT review it adjudicated (GPT_REVIEW_354542010.md).
 * Owner W-262: a Call or Reconnect tap's on-chain setup is paid only on an answer that named its count and price; "If you
 * cancel, nothing is paid"; ZC-1352: a withdrawn automatic setup (the unsent first message deleted) stays withdrawn
 * until the user's own Pay.
 *
 * ZC-2893 (high) — a tap that does not end in Pay lifts the withdrawal (userStartsSetupAgain), so a later automatic
 * trigger pays our ZBOOT on-chain under the standing consent with no question. A Tunnel, consent on, the setup withdrawn:
 * - w1 Reconnect, our KEX paid < 1 h ago (CVM:3123): the cooldown text; the contact answers; blocks and a chat open pay 0;
 * - w2 Call, the same (its KEX leg that asked nothing, CVM:2610, and its ZBOOT leg, CVM:6664);
 * - w3 Reconnect, the exchange complete, our ZBOOT paid < 1 h ago (CVM:3089): the hour passes; blocks pay 0;
 * - w4 Reconnect while the contact's key is only a claim (CVM:3049): the claim is released; blocks pay 0;
 * - w5 Reconnect on a Keystone account (CVM:3041): the ZChat account selected again; blocks pay 0;
 * - w6 Call with our current identity already delivered (CVM:6664 alone): the withdrawal stays.
 * (The handshake-Retry site, CVM:3078, needs the send-attempt ledger fixture: not covered here.)
 * ZC-2899 (high) — Not now on contact A's tap question, a restart, then Allow in chat B quoting N: A and B pay <= N.
 * ZC-2900 (high, orchestrator decision) — Pay on a tap's KEX question quoted 1 pays 1; our ZBOOT stays held after the
 *   contact answers and goes on-chain only on its own priced question.
 * ZC-2901 (medium, coverage) — Not now, a restart: blocks and a chat open pay nothing; Pay after it pays its quote once.
 * ZC-2902 (cap part) — the stored marks full (MAX_STORED), Not now on a new contact's tap question, a restart: it is
 *   still held, a block or chat open pays nothing.
 * ZC-2903 (high) — Reconnect, Pay, its build fails: the re-armed marker of our current identity is put back, so the next
 *   block and chat open pay nothing.
 * ZC-2904 (medium, orchestrator decision) — Not now on a ZBOOT tap question also holds our KEXACK: the contact's same-key
 *   KEX we never answered is not answered on-chain under the standing consent.
 *
 * GUARDS (green at HEAD): the fixture reaches the payers the cases watch (gw1..gw3, ge1). Every address, key and id is
 * synthetic; no assertion prints a key or an address.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ATapLiftsNothingWithoutPayAndAllowPaysOnlyItsQuoteTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        endProcess()
        NostrChatBridge.unregisterPublisher()
        ClaimMarkChat.clearTunnelQueue()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        ClaimMarkChat.clearTunnelQueue()
        sendScopes.close()
        Dispatchers.resetMain()
        endProcess()
    }

    // ---- ZC-2893 ----

    @Test
    fun `w1 - ZC-2893 - Reconnect - KEX paid within the hour - cooldown text - the withdrawal stays, nothing paid later`() =
        runBlocking {
            val setup = kexCooldown(withdrawn = true, seed = 289301)
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertCooldownTextOnly(setup, Tap.RECONNECT)
            assertStillWithdrawn(setup, "the Reconnect tap that ended in the cooldown text")
            contactAnswers(setup)
            blocksAndChatOpen(setup)
            assertEquals(
                "after a Reconnect tap that ended in the cooldown text, the contact's answer let a block or chat open pay " +
                    "${setup.seam.proposalRequests.get()} on-chain setup(s) of the withdrawn chat unasked (ZC-2893)",
                0,
                setup.seam.proposalRequests.get(),
            )
        }

    @Test
    fun `w2 - ZC-2893 - Call - KEX paid within the hour - nothing asked - the withdrawal stays, nothing paid later`() =
        runBlocking {
            val setup = kexCooldown(withdrawn = true, seed = 289302)
            tap(setup, Tap.CALL)
            settle(setup)
            assertEquals("fixture: the Call tap paid inside the KEX cooldown", 0, setup.seam.proposalRequests.get())
            assertFalse("fixture: the Call tap opened a price question", question(setup) != null)
            assertStillWithdrawn(setup, "the Call tap whose KEX leg asked nothing and paid nothing")
            contactAnswers(setup)
            blocksAndChatOpen(setup)
            assertEquals(
                "after a Call tap that paid nothing, the contact's answer let a block or chat open pay " +
                    "${setup.seam.proposalRequests.get()} on-chain setup(s) of the withdrawn chat unasked (ZC-2893)",
                0,
                setup.seam.proposalRequests.get(),
            )
        }

    @Test
    fun `w3 - ZC-2893 - Reconnect - ZBOOT paid within the hour - cooldown text - the withdrawal stays after the hour`() =
        runBlocking {
            val setup = complete(seed = 289303)
            setup.prefs.setupWithdrawn += setup.peer
            val identity = ZbootSetup.currentIdentity(setup.vm)
            setup.prefs.paidRecords[zbootSlot(setup)] = HandshakePaidRecord.encode(identity, minutesAgo(10))
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertCooldownTextOnly(setup, Tap.RECONNECT)
            assertStillWithdrawn(setup, "the Reconnect tap that ended in the ZBOOT cooldown text")
            // The hour passes.
            setup.prefs.paidRecords[zbootSlot(setup)] =
                HandshakePaidRecord.encode(identity, System.currentTimeMillis() - 2 * HANDSHAKE_RESEND_COOLDOWN_MS)
            blocksAndChatOpen(setup)
            assertEquals(
                "after a Reconnect tap that ended in the cooldown text, a block or chat open after the hour paid " +
                    "${setup.seam.proposalRequests.get()} ZBOOT(s) of the withdrawn chat unasked (ZC-2893)",
                0,
                setup.seam.proposalRequests.get(),
            )
        }

    @Test
    fun `w4 - ZC-2893 - Reconnect while the key is a claim - the withdrawal stays after the claim is released`() =
        runBlocking {
            val setup = complete(seed = 289304)
            setup.prefs.setupWithdrawn += setup.peer
            setup.maps.claims[setup.peer] = setup.prefs.e2ePeerKey.getValue(setup.peer)
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertEquals("fixture: the Reconnect tap paid while the key is a claim", 0, setup.seam.proposalRequests.get())
            assertTrue("fixture: the claim tap did not end in its text (state ${kind(setup)})", state(setup) is SendMessageState.Success)
            assertStillWithdrawn(setup, "the Reconnect tap that sent nothing while the key is a claim")
            setup.maps.claims.remove(setup.peer)
            blocksAndChatOpen(setup)
            assertEquals(
                "after a Reconnect tap that sent nothing while the key was a claim, a block or chat open paid " +
                    "${setup.seam.proposalRequests.get()} ZBOOT(s) of the withdrawn chat unasked (ZC-2893)",
                0,
                setup.seam.proposalRequests.get(),
            )
        }

    @Test
    fun `w5 - ZC-2893 - Reconnect on a Keystone account - the withdrawal stays after the ZChat account is selected`() =
        runBlocking {
            val setup = complete(seed = 289305)
            setup.prefs.setupWithdrawn += setup.peer
            val field = ChatViewModel::class.java.getDeclaredField("accountDataSource").apply { isAccessible = true }
            val before = field.get(setup.vm)
            field.set(setup.vm, TwoAccountDataSource.keystoneSelected())
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertEquals("fixture: the Reconnect tap paid on a Keystone account", 0, setup.seam.proposalRequests.get())
            assertTrue("fixture: the Keystone tap did not end in its text (state ${kind(setup)})", state(setup) is SendMessageState.Error)
            assertStillWithdrawn(setup, "the Reconnect tap refused on a Keystone account")
            field.set(setup.vm, before)
            blocksAndChatOpen(setup)
            assertEquals(
                "after a Reconnect tap refused on a Keystone account, a block or chat open paid " +
                    "${setup.seam.proposalRequests.get()} ZBOOT(s) of the withdrawn chat unasked (ZC-2893)",
                0,
                setup.seam.proposalRequests.get(),
            )
        }

    @Test
    fun `w6 - ZC-2893 - Call with our current identity delivered - nothing sent - the withdrawal stays`() =
        runBlocking {
            val setup = complete(seed = 289306)
            setup.prefs.setupWithdrawn += setup.peer
            setup.maps.sentNostrBoot[setup.peer] = ZbootSetup.currentIdentity(setup.vm)
            tap(setup, Tap.CALL)
            settle(setup)
            assertEquals("fixture: the Call tap paid with our identity delivered", 0, setup.seam.proposalRequests.get())
            assertStillWithdrawn(setup, "the Call tap that sent nothing (our identity already delivered)")
        }

    @Test
    fun `gw1 - GUARD - withdrawn, KEX paid within the hour, no tap - the contact answers - nothing paid`() =
        runBlocking {
            val setup = kexCooldown(withdrawn = true, seed = 289311)
            contactAnswers(setup)
            blocksAndChatOpen(setup)
            assertEquals("fixture: a withdrawn chat paid with no tap", 0, setup.seam.proposalRequests.get())
        }

    @Test
    fun `gw2 - GUARD - not withdrawn, KEX paid within the hour, no tap - the contact answers - a block pays our ZBOOT`() =
        runBlocking {
            val setup = kexCooldown(withdrawn = false, seed = 289312)
            contactAnswers(setup)
            blocksAndChatOpen(setup)
            assertEquals(
                "fixture: with the setup not withdrawn the contact's answer let no block pay our ZBOOT (w1, w2 would be vacuous)",
                1,
                setup.seam.proposalRequests.get(),
            )
        }

    @Test
    fun `gw3 - GUARD - not withdrawn, the exchange complete, no tap - a block pays our ZBOOT`() =
        runBlocking {
            val setup = complete(seed = 289313)
            blocksAndChatOpen(setup)
            assertEquals("fixture: no block paid our ZBOOT (w3..w5 would be vacuous)", 1, setup.seam.proposalRequests.get())
        }

    // ---- ZC-2899 ----

    @Test
    fun `a1 - ZC-2899 - Not now on A's tap, a restart, Allow in chat B - A and B pay no more than B's question quoted`() =
        runBlocking {
            val setup = incomplete(seed = 289901)
            val b = secondChat(setup, ConversationMode.VAULT)
            // B's KEX was answered Not now on an earlier Allow question (a stored mark).
            setup.prefs.declinedSetups += "KEX\t$b\t"
            tap(setup, Tap.CALL)
            assertNotNull("fixture: A's Call tap opened no price question (state ${kind(setup)})", question(setup))
            setup.vm.dismissPaidAction()
            awaitIdle(setup.vm)
            val after = restart(setup)
            chatOpen(after, b)
            settle(after)
            assertEquals("fixture: chat B paid before its Allow", 0, after.seam.proposalRequests.get())
            val asked = state(after) as? SendMessageState.NeedsHandshakeSpendConsent
            assertNotNull("fixture: chat B's open raised no Allow question (state ${kind(after)})", asked)
            val quoted = asked!!.pendingPeers
            assertTrue("fixture: chat B's question quotes nothing", quoted >= 1)
            after.vm.grantHandshakeSpendConsent()
            awaitIdle(after.vm)
            chatOpen(after, b)
            blocksAndChatOpen(after)
            assertTrue(
                "Allow on chat B's question of $quoted transaction(s) was followed by ${after.seam.proposalRequests.get()} paid: " +
                    "contact A's Not now hold, which the question did not quote, was cleared and paid (ZC-2899)",
                after.seam.proposalRequests.get() <= quoted,
            )
            assertTrue(
                "after Allow in chat B, contact A's tap hold no longer asks under the standing consent (ZC-2899)",
                AutomaticSetupQueue.asksUnderConsent(QueuedAutomaticSetup(AutomaticSetupKind.KEX, setup.peer), after.store.proxy),
            )
        }

    // ---- ZC-2900 ----

    @Test
    fun `k1 - ZC-2900 - Call - Pay on the KEX question of 1 - the contact answers - our ZBOOT stays held until its own Pay`() =
        runBlocking { kexOnlyPayKeepsTheZbootHeld(Tap.CALL, 290001) }

    @Test
    fun `k2 - ZC-2900 - Reconnect - Pay on the KEX question of 1 - the contact answers - our ZBOOT stays held until its own Pay`() =
        runBlocking { kexOnlyPayKeepsTheZbootHeld(Tap.RECONNECT, 290002) }

    // ---- ZC-2901 (coverage) ----

    @Test
    fun `r1 - ZC-2901 - Not now, a restart - blocks, a chat open and the contact's answer pay nothing`() =
        runBlocking {
            val setup = incomplete(seed = 290101)
            tap(setup, Tap.CALL)
            assertNotNull("fixture: the Call tap opened no price question (state ${kind(setup)})", question(setup))
            setup.vm.dismissPaidAction()
            awaitIdle(setup.vm)
            val after = restart(setup)
            blocksAndChatOpen(after)
            assertEquals("after Not now and a restart, a block or chat open paid", 0, after.seam.proposalRequests.get())
            contactAnswers(after)
            blocksAndChatOpen(after)
            assertEquals(
                "after Not now and a restart, the contact's answer let a block or chat open pay",
                0,
                after.seam.proposalRequests.get(),
            )
        }

    @Test
    fun `r2 - ZC-2901 - Not now, a restart, a tap, Pay - the quote is paid once and the stored hold ends`() =
        runBlocking {
            val setup = incomplete(seed = 290102)
            tap(setup, Tap.CALL)
            assertNotNull("fixture: the Call tap opened no price question (state ${kind(setup)})", question(setup))
            setup.vm.dismissPaidAction()
            awaitIdle(setup.vm)
            val after = restart(setup)
            tap(after, Tap.CALL)
            settle(after)
            assertEquals("after a restart the Call tap paid before its question", 0, after.seam.proposalRequests.get())
            val asked = question(after)
            assertNotNull("after a restart the Call tap opened no price question (state ${kind(after)})", asked)
            val quoted = asked!!.onChainMessages
            after.vm.confirmPaidAction()
            awaitIdle(after.vm)
            settle(after)
            assertEquals("Pay after a restart on a question of $quoted paid", quoted, after.seam.proposalRequests.get())
            blocksAndChatOpen(after)
            assertEquals("after Pay after a restart, blocks and a chat open paid in all", quoted, after.seam.proposalRequests.get())
            assertFalse(
                "Pay after a restart left the stored KEX hold asking",
                AutomaticSetupQueue.asksUnderConsent(QueuedAutomaticSetup(AutomaticSetupKind.KEX, setup.peer), after.store.proxy),
            )
        }

    // ---- ZC-2902 (cap) ----

    @Test
    fun `c1 - ZC-2902 - stored marks full - Not now on a new contact's tap, a restart - still held, nothing paid`() =
        runBlocking {
            val setup = incomplete(seed = 290201)
            repeat(MAX_STORED) { setup.prefs.declinedSetups += "KEX\tusyntheticzc2902cap${"%03d".format(it)}\t" }
            tap(setup, Tap.CALL)
            assertNotNull("fixture: the Call tap opened no price question (state ${kind(setup)})", question(setup))
            setup.vm.dismissPaidAction()
            awaitIdle(setup.vm)
            val after = restart(setup)
            assertTrue(
                "with the stored marks full, the new contact's Not now hold was not stored: after a restart it no longer asks " +
                    "under the standing consent (ZC-2902)",
                AutomaticSetupQueue.asksUnderConsent(QueuedAutomaticSetup(AutomaticSetupKind.KEX, setup.peer), after.store.proxy),
            )
            blocksAndChatOpen(after)
            assertEquals(
                "with the stored marks full, after Not now and a restart a block or chat open paid " +
                    "${after.seam.proposalRequests.get()} unasked (ZC-2902)",
                0,
                after.seam.proposalRequests.get(),
            )
        }

    // ---- ZC-2903 ----

    @Test
    fun `d1 - ZC-2903 - Reconnect, Pay, its build fails - our current identity's marker is back, nothing paid later`() =
        runBlocking {
            val setup = complete(seed = 290301, failFirstBuild = true)
            deliverOverRelays(setup, 290301)
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertEquals("fixture: the Reconnect tap built before its question", 0, setup.seam.proposalRequests.get())
            assertNotNull("fixture: the Reconnect tap opened no question (state ${kind(setup)})", question(setup))
            setup.vm.confirmPaidAction()
            awaitIdle(setup.vm)
            settle(setup)
            assertEquals("fixture: the Pay's sender built nothing", 1, setup.seam.proposalRequests.get())
            assertEquals("fixture: the Pay's sender's build did not fail", 0, setup.seam.submits.get())
            blocksAndChatOpen(setup)
            assertEquals(
                "after the Reconnect Pay's build failed, a block or chat open paid ${setup.seam.submits.get()} re-delivery of " +
                    "our current identity under the standing consent (ZC-2903)",
                0,
                setup.seam.submits.get(),
            )
        }

    // ---- ZC-2904 ----

    @Test
    fun `e1 - ZC-2904 - Not now on a ZBOOT tap question - the contact's same-key KEX - our KEXACK is not paid unasked`() =
        runBlocking {
            val setup = complete(seed = 290401)
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertNotNull("fixture: the Reconnect tap opened no ZBOOT question (state ${kind(setup)})", question(setup))
            setup.vm.dismissPaidAction()
            awaitIdle(setup.vm)
            sameKeyKexUnanswered(setup)
            blocksAndChatOpen(setup)
            assertFalse(
                "after Not now on the tap's question, our KEXACK to the contact's same-key KEX was paid under the standing " +
                    "consent (ZC-2904)",
                setup.prefs.sentKexAck.containsKey(setup.peer),
            )
            assertEquals("after Not now on the tap's question, a block or chat open paid", 0, setup.seam.proposalRequests.get())
        }

    @Test
    fun `ge1 - GUARD - no tap - the contact's same-key KEX - a chat open pays our KEXACK`() =
        runBlocking {
            val setup = complete(seed = 290402)
            sameKeyKexUnanswered(setup)
            blocksAndChatOpen(setup)
            assertTrue(
                "fixture: with no tap no chat open paid our KEXACK (e1 would be vacuous)",
                setup.prefs.sentKexAck.containsKey(setup.peer),
            )
        }

    // ---- cases ----

    private enum class Tap(
        val label: String,
    ) {
        CALL("Call"),
        RECONNECT("Reconnect"),
    }

    private suspend fun kexOnlyPayKeepsTheZbootHeld(
        tap: Tap,
        seed: Int,
    ) {
        val setup = incomplete(seed = seed)
        tap(setup, tap)
        settle(setup)
        val asked = question(setup)
        assertNotNull("fixture: the ${tap.label} tap opened no price question (state ${kind(setup)})", asked)
        assertEquals("fixture: the ${tap.label} tap's KEX question quotes", 1, asked!!.onChainMessages)
        setup.vm.confirmPaidAction()
        awaitIdle(setup.vm)
        settle(setup)
        assertEquals("Pay on the ${tap.label} tap's KEX question of 1 paid", 1, setup.seam.proposalRequests.get())
        contactAnswers(setup)
        blocksAndChatOpen(setup)
        assertEquals(
            "Pay on the ${tap.label} tap's KEX question of 1 ended our ZBOOT's hold too: once the contact answered, a block or " +
                "chat open paid ${setup.seam.proposalRequests.get()} in all, our ZBOOT unasked (ZC-2900)",
            1,
            setup.seam.proposalRequests.get(),
        )
        tap(setup, Tap.RECONNECT)
        settle(setup)
        assertEquals("the ZBOOT's Reconnect tap paid before its question", 1, setup.seam.proposalRequests.get())
        assertNotNull("the ZBOOT's Reconnect tap opened no price question (state ${kind(setup)})", question(setup))
        setup.vm.confirmPaidAction()
        awaitIdle(setup.vm)
        settle(setup)
        assertEquals("Pay on the ZBOOT's own question paid in all", 2, setup.seam.proposalRequests.get())
    }

    private fun assertStillWithdrawn(
        setup: Setup,
        what: String,
    ) = assertTrue(
        "$what lifted the withdrawn automatic setup with no Pay (ZC-2893, ZC-1352)",
        setup.peer in setup.prefs.setupWithdrawn,
    )

    private fun assertCooldownTextOnly(
        setup: Setup,
        tap: Tap,
    ) {
        assertEquals("fixture: the ${tap.label} tap paid inside the cooldown", 0, setup.seam.proposalRequests.get())
        assertTrue(
            "fixture: the ${tap.label} tap did not end in the cooldown text (state ${kind(setup)})",
            state(setup) is SendMessageState.Success,
        )
    }

    // ---- steps ----

    private suspend fun tap(
        setup: Setup,
        tap: Tap,
    ) {
        when (tap) {
            Tap.CALL -> setup.vm.ensureNostrBootstrapSent(setup.peer, force = true)
            Tap.RECONNECT -> setup.vm.reSendOurIdentity(setup.peer)
        }
        awaitIdle(setup.vm)
    }

    /** The chat opens (AndroidChatDetail: the bootstrap, not forced, and the responder's key-reply retry). */
    private suspend fun chatOpen(
        setup: Setup,
        peer: String = setup.peer,
    ) {
        setup.vm.ensureNostrBootstrapSent(peer)
        awaitIdle(setup.vm)
        setup.vm.retryKexAckIfResponder(peer)
        awaitIdle(setup.vm)
    }

    /** The contact's KEXACK landed: we hold the contact's key (the exchange complete). */
    private fun contactAnswers(setup: Setup) {
        setup.prefs.e2ePeerKey[setup.peer] = E2EEncryption.generateKeyPair().publicKey
    }

    /** The contact sent a KEX with the key we already hold, and we never answered it (an owed KEXACK). */
    private fun sameKeyKexUnanswered(setup: Setup) {
        val key = setup.prefs.e2ePeerKey.getValue(setup.peer)
        setup.prefs.receivedKex[setup.peer] = key
        setup.prefs.receivedKexConvId[setup.peer] = HandshakeHarness.CONV_ID
        assertFalse("fixture: our KEXACK was sent already", setup.prefs.sentKexAck.containsKey(setup.peer))
    }

    private fun state(setup: Setup): SendMessageState = setup.vm.sendMessageState.value

    /** The state's kind only (its fields may name amounts; never keys or addresses). */
    private fun kind(setup: Setup): String = state(setup).javaClass.simpleName

    private fun question(setup: Setup) = (state(setup) as? SendMessageState.NeedsPaidActionConfirmation)?.confirmation

    /** Three blocks, each with the block retry (retryPendingTunnelZboots), then a chat open, then [settle]. */
    private suspend fun blocksAndChatOpen(setup: Setup) {
        repeat(3) {
            setup.heights.advance()
            awaitIdle(setup.vm)
            val tip = setup.heights.height.value!!
            tick(setup.vm, tip.value)
            awaitIdle(setup.vm)
        }
        chatOpen(setup)
        settle(setup)
    }

    /** Three blocks land, then up to [SETTLE_MS] for a payment. */
    private suspend fun settle(setup: Setup) {
        repeat(3) {
            setup.heights.advance()
            awaitIdle(setup.vm)
        }
        withTimeoutOrNull(SETTLE_MS) { while (setup.seam.proposalRequests.get() < 2) delay(POLL_MS) }
        awaitIdle(setup.vm)
    }

    private fun tick(
        vm: ChatViewModel,
        height: Long,
    ) {
        val method =
            ChatViewModel::class.java.declaredMethods.first { it.name == "retryPendingTunnelZboots" && it.parameterCount == 1 }
        method.isAccessible = true
        try {
            method.invoke(vm, height)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    /** A restart: the process state goes (the question's sets and its "read" flag included), a new screen over the store. */
    private suspend fun restart(setup: Setup): Setup {
        endProcess()
        NostrChatBridge.unregisterPublisher()
        val heights = HeightFeed()
        return Setup(setup.chat, setup.store, heights, setup.seam, screenOf(setup.store, setup.seam, heights))
    }

    private fun endProcess() {
        LedgerProcess.reset()
        AutoSpendVm.setHistoryRead(true)
        AutomaticSetupQueue.clearAll()
        for (field in AutomaticSetupQueue::class.java.declaredFields) {
            field.isAccessible = true
            (runCatching { field.get(AutomaticSetupQueue) }.getOrNull() as? AtomicBoolean)?.set(false)
        }
    }

    // ---- fixture ----

    /** [ClaimMarkChat]'s store with the pin, the moved mark, the rotation index, per-contact own-boot marks and ids. */
    private class MarkStore(
        val chat: ClaimMarkChat,
    ) {
        val explicit: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val moved: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val rotation = AtomicInteger(0)
        val ownBoot = ConcurrentHashMap<String, Boolean>()

        /** Each chat's conversation id (the fixture contact's is HandshakeHarness.CONV_ID). */
        val convs = ConcurrentHashMap<String, String>().apply { put(chat.peer, HandshakeHarness.CONV_ID) }

        val proxy: ZchatPreferences =
            Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { p, method, args ->
                val a = args ?: emptyArray()
                val other = (a.getOrNull(0) as? String)?.takeIf { it != chat.peer && convs.containsKey(it) }
                when {
                    method.name == "hashCode" -> System.identityHashCode(p)
                    method.name == "equals" -> p === a.getOrNull(0)
                    method.name == "toString" -> "MarkStore"
                    other != null &&
                        method.name in
                        setOf("ownConversationId", "ownConversationIdForStart", "getConversationId") -> convs.getValue(other)
                    other != null &&
                        method.name in
                        setOf("getOrCreateConversationId", "getOrCreateConversationIdForMessage") -> convs.getValue(other) to false
                    method.name == "getPeerByConversationId" -> convs.entries.firstOrNull { it.value == a[0] }?.key
                    method.name == "isConversationModeExplicit" -> a[0] in explicit
                    method.name == "setConversationModeExplicit" -> {
                        explicit += a[0] as String
                        typed(method)
                    }
                    method.name == "clearConversationModeExplicit" -> {
                        explicit -= a[0] as String
                        typed(method)
                    }
                    method.name == "advancePeerModeChangeSince" -> true
                    method.name == "getModeSwitchRecord" -> ZchatPreferences.ModeSwitchRecord(0L, a[0] in moved)
                    method.name == "setModeMovedToPaidByPeer" -> {
                        if (a[1] as Boolean) moved += a[0] as String else moved -= a[0] as String
                        typed(method)
                    }
                    method.name == "getNostrRotationIndex" -> rotation.get()
                    method.name == "setNostrRotationIndex" -> {
                        rotation.set(a[0] as Int)
                        typed(method)
                    }
                    method.name == "isOwnBootSent" -> ownBoot[a[0] as String] ?: false
                    method.name == "setOwnBootSent" -> {
                        ownBoot[a[0] as String] = a[1] as Boolean
                        typed(method)
                    }
                    method.name == "getAllPeerToConvIdMappings" -> HashMap(convs)
                    else ->
                        try {
                            method.invoke(chat.store, *a)
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }
            } as ZchatPreferences

        private fun typed(method: Method): Any? = if (method.returnType == java.lang.Boolean.TYPE) true else null
    }

    private class Setup(
        val chat: ClaimMarkChat,
        val store: MarkStore,
        val heights: HeightFeed,
        val seam: HandshakeSeam,
        val vm: ChatViewModel,
    ) {
        val peer: String get() = chat.peer
        val prefs: HandshakePrefs get() = chat.prefs
        val maps: ClaimMarkMaps get() = chat.maps
    }

    private suspend fun base(
        seed: Int,
        failFirstBuild: Boolean = false,
    ): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = false)
        val store = MarkStore(chat)
        chat.maps.modes[chat.peer] = ConversationMode.TUNNEL
        val heights = HeightFeed()
        val seam =
            HandshakeSeam(chat.peer, failFirstProposalWith = if (failFirstBuild) IllegalStateException(SYNTHETIC_BUILD_FAILURE) else null)
        assertTrue("fixture: the standing consent is given", chat.prefs.consent)
        return Setup(chat, store, heights, seam, screenOf(store, seam, heights))
    }

    /** A Tunnel with our E2E key and not the contact's (no KEX of ours sent), no relay key, the relays unreachable. */
    private suspend fun incomplete(seed: Int): Setup =
        base(seed).also { setup ->
            assertFalse("fixture: the exchange is incomplete", setup.prefs.e2ePeerKey.containsKey(setup.peer))
            assertFalse("fixture: no contact relay key", setup.maps.nostr.containsKey(setup.peer))
        }

    /** [incomplete], our KEX paid 10 minutes ago (its cooldown runs), [withdrawn] or not. */
    private suspend fun kexCooldown(
        withdrawn: Boolean,
        seed: Int,
    ): Setup =
        incomplete(seed).also { setup ->
            setup.store.ownBoot[setup.peer] = true
            setup.prefs.paidRecords[HandshakePaidRecord.slot(AutomaticSetupKind.KEX, setup.peer)] =
                HandshakePaidRecord.encode(setup.prefs.ourKeys.publicKey, minutesAgo(10))
            if (withdrawn) setup.prefs.setupWithdrawn += setup.peer
        }

    /** A Tunnel we started, the exchange complete, our KEX sent, our ZBOOT never delivered, no relay key. */
    private suspend fun complete(
        seed: Int,
        failFirstBuild: Boolean = false,
    ): Setup =
        base(seed, failFirstBuild).also { setup ->
            setup.store.ownBoot[setup.peer] = true
            setup.prefs.e2ePeerKey[setup.peer] = E2EEncryption.generateKeyPair().publicKey
            assertFalse("fixture: no contact relay key", setup.maps.nostr.containsKey(setup.peer))
            assertFalse("fixture: our ZBOOT was never delivered", setup.maps.sentNostrBoot.containsKey(setup.peer))
        }

    /** The relays took our current identity earlier (the delivered marker set); then the relay key gone, no relays. */
    private suspend fun deliverOverRelays(
        setup: Setup,
        seed: Int,
    ) {
        setup.maps.nostr[setup.peer] = relayKey(seed % 97)
        setup.chat.relays(acks = 1)
        setup.vm.ensureNostrBootstrapSent(setup.peer)
        awaitIdle(setup.vm)
        NostrChatBridge.unregisterPublisher()
        assertTrue("fixture: the relays took our ZBOOT earlier", setup.maps.sentNostrBoot.containsKey(setup.peer))
        setup.maps.nostr.remove(setup.peer)
        assertEquals("fixture: nothing built yet", 0, setup.seam.proposalRequests.get())
    }

    /** A second chat in [mode], our key held, not the contact's, its own conversation id; returns its address. */
    private fun secondChat(
        setup: Setup,
        mode: ConversationMode,
    ): String {
        val second = SyntheticUnifiedAddress.mainnet(seed = 289950)
        setup.prefs.ourKeyStore[second] = setup.prefs.ourKeys.publicKey to setup.prefs.ourKeys.privateKey
        setup.maps.modes[second] = mode
        setup.store.convs[second] = "HSKB2899"
        return second
    }

    /** A screen over [store] and [seam] with the bootstrap paths' fields wired (as ClaimMarkChat.viewModel). */
    private suspend fun screenOf(
        store: MarkStore,
        seam: HandshakeSeam,
        heights: HeightFeed,
    ): ChatViewModel {
        val vm = HandshakeHarness.chatViewModelWith(store.proxy, seam, heights)
        AutoSpendVm.wireBootstrapFields(vm)
        AutoSpendVm.setField(vm, "noteCopy", EnglishCopy)
        AutoSpendVm.setField(vm, "pendingMessages", MutableStateFlow(emptyList<ChatMessage>()))
        AutoSpendVm.setField(vm, "messageProcessors", ConcurrentHashMap<String, Any>())
        AutoSpendVm.setField(vm, "decryptedTextCache", ConcurrentHashMap<String, String>())
        AutoSpendVm.setField(vm, "messageQueue", mutableListOf<Any?>())
        AutoSpendVm.setField(vm, "_chatListState", MutableStateFlow<ChatListState>(ChatListState.Loading))
        AutoSpendVm.setField(vm, "_showCostDisclaimer", MutableStateFlow(false))
        AutoSpendVm.setField(vm, "_blockHeight", MutableStateFlow<Long?>(null))
        AutoSpendVm.setField(vm, "replyRefSentinel", '\u0001')
        AutoSpendVm.setField(vm, "replyRefPrefix", "\u0001RPL:")
        AutoSpendVm.setField(vm, "replyPreviewSep", '\u001f')
        val sendState = MutableStateFlow<SendMessageState>(SendMessageState.Idle)
        AutoSpendVm.setField(vm, "_sendMessageState", sendState)
        AutoSpendVm.setField(vm, "sendMessageState", sendState)
        return vm
    }

    private companion object {
        const val SETTLE_MS = 2_000L
        const val POLL_MS = 10L

        /** AutomaticSetupQueue's stored-mark cap. */
        const val MAX_STORED = 256
        const val SYNTHETIC_BUILD_FAILURE = "synthetic: the wallet could not build this transaction"

        fun minutesAgo(minutes: Long): Long = System.currentTimeMillis() - minutes * 60_000L

        fun zbootSlot(setup: Setup): String = HandshakePaidRecord.slot(AutomaticSetupKind.ZBOOT, setup.peer)

        val EnglishCopy =
            ChatNoteCopy { id, args ->
                val text = ChatResourceText.english(id)
                if (args.isEmpty()) text else String.format(text, *args)
            }
    }
}
