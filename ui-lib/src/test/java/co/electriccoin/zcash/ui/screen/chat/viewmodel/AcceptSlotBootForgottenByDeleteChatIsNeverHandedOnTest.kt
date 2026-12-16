package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair
import co.electriccoin.zcash.ui.screen.chat.model.Conversation
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageAuthentication
import co.electriccoin.zcash.ui.screen.chat.model.UnverifiedChip
import co.electriccoin.zcash.ui.screen.chat.model.ZBootMessage
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.RELAY
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.hex
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.nostr
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakePassFixture.Companion.NEW
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException

/**
 * ZC-2890 (Fable's review of the ZC-2876 fix e3fcd7100): the ZBOOT this process kept beside an Accept hold
 * (ChatViewModel.acceptSlotBootsInProcess, written beside holdAcceptWaitingBoot in routeIncomingBoot, read by
 * settleChatRequest) must not outlive what the stored Accept slot no longer holds.
 *
 * - Delete chat (hideChat, which calls forgetHeldBoots) drops the stored slot; the hold itself stays. When the contact
 *   re-sends its KEX with the same key and the user accepts, the forgotten relay ZBOOT must not be handed on: no relay key
 *   bound by it, the chat not moved to Tunnel by it.
 * - A slot write the store refused (holdAcceptWaitingBoot false, e.g. its size cap) holds nothing: no in-process copy of it
 *   may be handed on at settle either.
 *
 * ZC-2891 (test gaps of the ZC-2876/ZC-2877 fix):
 * - two keys in the chat's first pass, with no key stored: markRowsBeforeContactKex marks no row (the chip stays);
 * - a same-key KEX mined at a later height exempts no row above the lowest KEX height;
 * - a version >= 4 (relay-signed) ZBOOT of the bundle is not collected for the KEX handler: no Accept slot, no relay key;
 * - in the positive ZC-2876 case the relay key is not bound before Accept.
 *
 * Fixtures as [TunnelFirstContactRightAfterAcceptShowsTunnelAndNoSenderChipTest]. Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AcceptSlotBootForgottenByDeleteChatIsNeverHandedOnTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 289001)

    private companion object {
        const val CONV = "ZC2890A1"
        const val RELAY_SEED = 2890
        const val TEXT = "synthetic first contact 2890"
        const val LATER = "synthetic later row 2890"
        const val BUNDLE = "kz-2890"
    }

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        NostrChatBridge.unregisterPublisher()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
    }

    private class World(
        val f: HandshakePassFixture,
        val s: BundleStores,
        val contact: E2EKeyPair,
    ) {
        val contactKey: String get() = contact.publicKey
    }

    /**
     * The receiver with a fresh fixture: [bundle] (the memos of the transaction [BUNDLE] mined at NEW + 10, built for the
     * contact's key pair) plus [extra] transactions, and [before] run on the stores before the first pass. Passes are left
     * to the test.
     */
    private suspend fun world(
        bundle: (E2EKeyPair) -> List<String>,
        before: BundleStores.() -> Unit = {},
        extra: HandshakePassFixture.(contact: E2EKeyPair) -> Map<String, List<String>> = { emptyMap() },
    ): World {
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        val f = HandshakePassFixture(scheduler, peer)
        val s = BundleStores(f).also { it.install() }
        s.realAcceptSlot = true
        s.before()
        f.open()
        val contact = E2EEncryption.generateKeyPair()
        f.received(BUNDLE, "unused placeholder", minedAt = NEW + 10)
        f.bundleMemos(mapOf(BUNDLE to bundle(contact)) + f.extra(contact))
        return World(f, s, contact)
    }

    private fun World.state(): String =
        "hold=${f.prefs.awaitingAccept[peer] != null}, contactKeyStored=${f.prefs.e2ePeerKey[peer] == contactKey}, " +
            "acceptSlot=${s.slotStore.getAcceptWaitingBoot(peer) != null}, slotWrites=${s.called("holdAcceptWaitingBoot").size}, " +
            "forgets=${s.called("forgetHeldBoots").size}, mode=${s.maps.modes[peer]}, relayBound=${s.maps.nostr[peer] != null}, " +
            "proposals=${f.seam.proposalRequests.get()}, submits=${f.seam.submits.get()}"

    /** Accept's tap, run to its end, for the held key; the fixture checks that it paid exactly its one answer. */
    private suspend fun World.accept() {
        assertEquals("fixture: the contact's key is not waiting for Accept (${state()})", contactKey, f.prefs.awaitingAccept[peer])
        val before = f.seam.proposalRequests.get()
        f.vm.acceptInboundKexRequest(peer)
        f.idle()
        assertEquals("fixture: Accept did not propose exactly one transaction (${state()})", before + 1, f.seam.proposalRequests.get())
    }

    /** The first contact (message and KEX, no ZBOOT in the transaction) read, and its ZBOOT delivered over the relays. */
    private suspend fun relayHeld(before: BundleStores.() -> Unit = {}): Pair<World, String> {
        val w = world(bundle = { listOf(BundleMemos.message(CONV, peer, TEXT), BundleMemos.kex(CONV, peer, it)) }, before = before)
        w.f.pass()
        assertEquals("fixture: the contact's key was not stored (${w.state()})", w.contactKey, w.f.prefs.e2ePeerKey[peer])
        assertEquals("fixture: the contact's key does not wait for Accept (${w.state()})", w.contactKey, w.f.prefs.awaitingAccept[peer])
        val boot = BundleMemos.zboot(CONV, w.contact, relayKey(RELAY_SEED))
        assertTrue("fixture: the relay ZBOOT was adopted while its key waits for Accept (${w.state()})", w.f.relayBoot(boot) == null)
        assertTrue("fixture: the relay ZBOOT bound a relay key before Accept (${w.state()})", w.s.maps.nostr[peer] == null)
        return w to boot
    }

    // ---- ZC-2890: the in-process copy of the Accept slot ----

    @Test
    fun `ZC-2890 a relay ZBOOT held in the Accept slot and forgotten by Delete chat is not handed on when the re-sent KEX is accepted`() =
        runBlocking {
            val (w, _) = relayHeld()
            assertNotNull(
                "fixture: the relay ZBOOT is not held in the Accept slot (${w.state()})",
                w.s.slotStore.getAcceptWaitingBoot(peer),
            )
            w.f.vm.hideChat(peer)
            w.f.hidden += BUNDLE
            assertTrue("fixture: Delete chat did not forget the held ZBOOT (${w.state()})", w.s.called("forgetHeldBoots").isNotEmpty())
            assertTrue("fixture: Delete chat left the stored Accept slot (${w.state()})", w.s.slotStore.getAcceptWaitingBoot(peer) == null)
            // The contact re-sends its key exchange with the same key.
            w.f.received("kex-again", "unused placeholder", minedAt = NEW + 20)
            w.f.bundleMemos(mapOf("kex-again" to listOf(BundleMemos.kex(CONV, peer, w.contact))))
            w.f.pass()
            w.accept()
            assertTrue(
                "a relay ZBOOT forgotten by Delete chat bound its relay key at Accept of the re-sent KEX " +
                    "(the process-wide Accept-slot copy outlived forgetHeldBoots): ${w.state()}",
                w.s.maps.nostr[peer] == null,
            )
            assertTrue(
                "a relay ZBOOT forgotten by Delete chat moved the chat to Tunnel at Accept: ${w.state()}",
                w.s.maps.modes[peer] != ConversationMode.TUNNEL,
            )
        }

    @Test
    fun `ZC-2890 a ZBOOT whose Accept slot write was refused is not handed on at Accept`() =
        runBlocking {
            val (w, _) = relayHeld(before = { answers["holdAcceptWaitingBoot"] = { false } })
            assertTrue("fixture: no Accept slot write was tried (${w.state()})", w.s.called("holdAcceptWaitingBoot").isNotEmpty())
            assertTrue("fixture: the refused slot write holds a ZBOOT (${w.state()})", w.s.slotStore.getAcceptWaitingBoot(peer) == null)
            w.accept()
            assertTrue(
                "a ZBOOT the Accept slot refused (holdAcceptWaitingBoot false) was handed on at Accept from the process-wide copy " +
                    "and bound its relay key: ${w.state()}",
                w.s.maps.nostr[peer] == null,
            )
            assertTrue(
                "a ZBOOT the Accept slot refused moved the chat to Tunnel at Accept: ${w.state()}",
                w.s.maps.modes[peer] != ConversationMode.TUNNEL,
            )
        }

    // ---- ZC-2891: gaps of the ZC-2876 / ZC-2877 tests ----

    @Suppress("UNCHECKED_CAST")
    private fun World.live(conversations: List<Conversation>): List<Conversation> {
        val method =
            ChatViewModel::class.java.declaredMethods
                .single { it.name == "conversationsWithLiveStatus" && it.parameterCount == 4 }
                .apply { isAccessible = true }
        return try {
            method.invoke(f.vm, conversations, emptyMap<String, String>(), emptyMap<String, Long>(), System.currentTimeMillis())
                as List<Conversation>
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun World.row(text: String) =
        (
            f.lastConversations.orEmpty().firstOrNull { it.peerAddress == peer }
                ?: throw AssertionError("fixture: the pass listed no chat for the contact")
        ).messages.firstOrNull { !it.isOutgoing && it.text == text }

    private fun World.chipOn(text: String): Pair<UnverifiedChip?, String> {
        val conversation =
            live(f.lastConversations.orEmpty()).firstOrNull { it.peerAddress == peer }
                ?: throw AssertionError("fixture: the pass listed no chat for the contact")
        val row =
            conversation.messages.firstOrNull { !it.isOutgoing && it.text == text }
                ?: throw AssertionError("fixture: the row '$text' is not listed: ${conversation.messages.map { it.text }}")
        val chip =
            MessageAuthentication.unverifiedChip(
                isOutgoing = row.isOutgoing,
                authenticated = row.authenticated,
                isE2EReady = conversation.isE2EReady,
                preSession = row.preSession,
                isPaymentRequest = row.paymentRequest != null,
                senderSessionExists = conversation.senderChipSessionExists,
            )
        return chip to "isE2EReady=${conversation.isE2EReady}, preSession=${row.preSession}, authenticated=${row.authenticated}"
    }

    @Test
    fun `ZC-2891 two keys in the chat's first pass with no key stored - no row is marked pre-session`() =
        runBlocking {
            val other = E2EEncryption.generateKeyPair()
            val w =
                world(
                    bundle = { listOf(BundleMemos.message(CONV, peer, TEXT), BundleMemos.kex(CONV, peer, it)) },
                    extra = { _ ->
                        this.received("other-key", "unused placeholder", minedAt = NEW + 12)
                        mapOf("other-key" to listOf(BundleMemos.kex(CONV, peer, other)))
                    },
                )
            var checked = 0
            for (run in 1..4) {
                val keyBefore = w.f.prefs.e2ePeerKey[peer]
                w.f.pass(times = 1)
                if (keyBefore == null) {
                    val row = w.row(TEXT) ?: throw AssertionError("fixture: run $run did not list the row '$TEXT' (${w.state()})")
                    assertTrue(
                        "run $run (no key stored before it, two keys among the chat's KEX sightings) marked the first message " +
                            "pre-session: ${w.state()}",
                        !row.preSession,
                    )
                    checked++
                }
                if (w.f.prefs.e2ePeerKey[peer] != null) break
            }
            assertTrue("fixture: no run began with no key stored (${w.state()})", checked > 0)
        }

    @Test
    fun `ZC-2891 a same-key KEX at a later height does not exempt a row above the lowest KEX height`() =
        runBlocking {
            val w =
                world(
                    bundle = {
                        listOf(
                            BundleMemos.message(CONV, peer, TEXT),
                            BundleMemos.kex(CONV, peer, it),
                            BundleMemos.zboot(CONV, it, relayKey(RELAY_SEED)),
                        )
                    },
                    extra = { contact ->
                        this.received("same-key-later", "unused placeholder", minedAt = NEW + 20)
                        mapOf("same-key-later" to listOf(BundleMemos.message(CONV, peer, LATER), BundleMemos.kex(CONV, peer, contact)))
                    },
                )
            for (run in 1..4) {
                val keyBefore = w.f.prefs.e2ePeerKey[peer]
                w.f.pass(times = 1)
                val row = w.row(LATER)
                if (row != null) {
                    assertTrue(
                        "run $run (key stored before it: ${keyBefore != null}) marked a row mined above the lowest KEX height, " +
                            "in a later transaction with a same-key KEX, pre-session: ${w.state()}",
                        !row.preSession,
                    )
                }
            }
            w.accept()
            val (now, whyNow) = w.chipOn(LATER)
            assertEquals("a row above the lowest KEX height has no chip right after Accept ($whyNow)", UnverifiedChip.SENDER, now)
            w.f.pass()
            val (later, whyLater) = w.chipOn(LATER)
            assertEquals("a row above the lowest KEX height has no chip after Accept and a pass ($whyLater)", UnverifiedChip.SENDER, later)
        }

    /** A version-4 ZBOOT under [CONV], signed with the relay identity of [seed], announcing that identity's key. */
    private fun v4Boot(seed: Int): String {
        val key = relayKey(seed)
        val signed = ZBootMessage.signedDataFor(CONV, key, RELAY, 1L)
        val digest =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(signed.toByteArray(Charsets.UTF_8))
        return ZBootMessage(CONV, key, RELAY, hex(nostr(seed).signHashSchnorr(digest)), epoch = 1L, version = 4).serialize()
    }

    @Test
    fun `ZC-2891 a version 4 ZBOOT of the bundle is not collected for the KEX handler - no Accept slot, no relay key`() =
        runBlocking {
            val v4 = v4Boot(RELAY_SEED)
            val w = world(bundle = { listOf(BundleMemos.message(CONV, peer, TEXT), BundleMemos.kex(CONV, peer, it), v4) })
            w.f.pass()
            assertEquals("fixture: the contact's key does not wait for Accept (${w.state()})", w.contactKey, w.f.prefs.awaitingAccept[peer])
            assertTrue(
                "a version-4 ZBOOT of the bundle was written to the Accept slot (${w.state()})",
                w.s.called("holdAcceptWaitingBoot").none { it.getOrNull(1) == v4 },
            )
            assertTrue(
                "a version-4 ZBOOT of the bundle fills the Accept slot (${w.state()})",
                w.s.slotStore.getAcceptWaitingBoot(peer) == null,
            )
            assertTrue("a version-4 ZBOOT of the bundle bound a relay key before Accept (${w.state()})", w.s.maps.nostr[peer] == null)
            w.accept()
            assertTrue("a version-4 ZBOOT of the bundle bound a relay key at Accept (${w.state()})", w.s.maps.nostr[peer] == null)
            w.f.pass()
            assertTrue(
                "a version-4 ZBOOT of the bundle bound a relay key after Accept and a pass (${w.state()})",
                w.s.maps.nostr[peer] == null,
            )
        }

    @Test
    fun `ZC-2891 the positive ZC-2876 case binds no relay key before Accept and the held one at Accept`() =
        runBlocking {
            val w =
                world(
                    bundle = {
                        listOf(
                            BundleMemos.message(CONV, peer, TEXT),
                            BundleMemos.kex(CONV, peer, it),
                            BundleMemos.zboot(CONV, it, relayKey(RELAY_SEED)),
                        )
                    },
                )
            w.f.pass()
            assertNotNull(
                "fixture: the bundle ZBOOT is not held in the Accept slot (${w.state()})",
                w.s.slotStore.getAcceptWaitingBoot(peer),
            )
            assertTrue("the bundle ZBOOT bound its relay key before Accept (${w.state()})", w.s.maps.nostr[peer] == null)
            w.accept()
            assertTrue(
                "Accept did not hand on the held bundle ZBOOT (ZC-2876 positive case): ${w.state()}",
                w.s.maps.nostr[peer] == relayKey(RELAY_SEED),
            )
        }
}
