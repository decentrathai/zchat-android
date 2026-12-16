package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.nostr.NostrInboxManager
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.ZBootMessage
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import co.electriccoin.zcash.ui.screen.chat.viewmodel.RelayKeyBinding.relayKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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
import java.lang.reflect.Modifier
import java.net.URLDecoder
import java.util.Base64
import java.util.Collections

/**
 * ZC-2216 Rev 2 (register; design ZC2216_DESIGN.md, Rev 2 binding, R4) — the covered legs and the ZBOOT allowance know the
 * row they were quoted for, and a spend is refused at the point of payment once that row is deleted.
 *
 * The real writer: a first message stopped above its accepted price is retried; Pay on the new figure writes the covered
 * legs (CVM:19391, the owner the design gives them is that row). The retried send is refused (the fee rose above the new
 * figure), so nothing is paid and the legs stay. The user deletes the row and the withdraw of the legs is not saved; after
 * a restart the contact's relay text lifts the setup mark (ZC-1366). Opening the chat (ensureNostrBootstrapSent) then pays
 * our KEX on the deleted row's covered leg at 332fed35f: its guard (coveredSetupOwnerDeleted) sits only in the block's
 * covered-KEX payer and the Tunnel/owed ZBOOT retry.
 *
 * R4 tests here (each fails at 332fed35f for its stated reason):
 * - 1: the real writer, with standing consent off and on, and a variant where the chat shows another row (so the Delete
 *   writes no setup mark at all). Consent off: a chat open and blocks pay nothing. Consent given: no payment uses the
 *   deleted row's covered leg and the legs end withdrawn; the one KEX the normal rules may pay once the contact wrote
 *   (ZC-1366, sendKEXMessage) stays accepted (design Rev 2, R2 "Standing-consent KEX").
 * - 9 (throw case, kept from Rev 1): the Delete's leg withdraw throws; the row stays stopped and tombstoned, and after a
 *   restart, the relay text, a chat open and blocks nothing is paid.
 * - 7: the tombstones and the hidden list cannot be read: nothing is paid and nothing is withdrawn; once readable, the
 *   deleted owner is refused and its legs go.
 *
 * Real ChatViewModel and ZchatComposeVM over [OneDecisionWorld], [Tombstones]; the relay text goes through the real bridge.
 * Every address, key, event id and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoveredSetupOfADeletedRowIsNeverPaidTest {
    private val sendScopes = SendHarnessScopes()

    private enum class DeleteFault { LEG_WITHDRAW_NOT_SAVED, LEG_WITHDRAW_THROWS }

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        forgetProcessZbootMemory()
        NostrChatBridge.unregisterChatNotifier()
        NostrChatBridge.unregisterPublisher()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        forgetProcessZbootMemory()
        LiveSenders.resetForTest()
    }

    // ── R4 test 1: the real writer ───────────────────────────────────────────────────────────────────────────────

    @Test
    fun `1 - a retried row's covered legs pay nothing once it is deleted with the withdraw unsaved, consent off`() =
        runBlocking { realWriterDeletedPaysNothing(consent = false, anotherRow = false) }

    @Test
    fun `1 - the same with the standing consent given`() = runBlocking { realWriterDeletedPaysNothing(consent = true, anotherRow = false) }

    @Test
    fun `1 - the same while the chat shows another row, consent off`() =
        runBlocking { realWriterDeletedPaysNothing(consent = false, anotherRow = true) }

    @Test
    fun `1 - the same while the chat shows another row, consent given`() =
        runBlocking { realWriterDeletedPaysNothing(consent = true, anotherRow = true) }

    private suspend fun realWriterDeletedPaysNothing(
        consent: Boolean,
        anotherRow: Boolean,
    ) {
        val (world, vm, rowId) = retriedRowOwningLegs(consent)
        if (anotherRow) world.chat.prefs.addPendingMessage(inboundRow(world.peer))
        val tombs = Tombstones()
        vm.overTombstones(tombs)
        deleteWith(world, vm, rowId, DeleteFault.LEG_WITHDRAW_NOT_SAVED)
        val why = "consent $consent, another row shown $anotherRow"
        assertNotNull("fixture: the legs left the disk ($why)", world.store.getQuotedChatSetup(world.peer))
        val after = restart(world, vm, tombs)
        val legWrites = Collections.synchronizedList(mutableListOf<LegWrite>())
        after.recordingLegWrites(world, legWrites)
        if (world.store.isAutomaticSetupWithdrawn(world.peer)) relayText(world, after)
        if (consent) assertNoCoveredLegPaid(world, after, legWrites, why) else assertNothingPaid(world, after, why)
    }

    /** One `setQuotedChatSetup` write of the restarted screen: the value written, and how many submits had gone out. */
    private data class LegWrite(
        val encoded: String?,
        val submitsBefore: Int,
    )

    /**
     * With the standing consent given, the contact's relay text (ZC-1366) lets the normal rules pay one KEX
     * (sendKEXMessage), which design Rev 2 keeps accepted. What must not happen is a payment on the deleted row's covered
     * leg: the covered-KEX path (sendQuotedKex) uses the leg up before it pays, a non-null record written back without
     * its KEX leg, so a non-null write means a payment used the leg. Wanted: the legs end withdrawn (null on disk), the
     * withdraw is written before any payment, no write uses the leg, and nothing but at most one KEX goes out.
     */
    private suspend fun assertNoCoveredLegPaid(
        world: OneDecisionWorld,
        vm: ChatViewModel,
        legWrites: List<LegWrite>,
        why: String,
    ) {
        openChat(world, vm)
        blocks(world, vm)
        val paid = kinds(world)
        val writes =
            legWrites.toList().map { write ->
                val what = if (write.encoded == null) "withdrawn" else "used up to ${write.encoded}"
                "$what after ${write.submitsBefore} paid"
            }
        val state = "$why; paid: $paid; leg writes: $writes; legs on disk: ${world.store.getQuotedChatSetup(world.peer)}"
        assertEquals("the deleted row's covered legs are still on disk ($state)", null, world.store.getQuotedChatSetup(world.peer))
        assertTrue("a payment used the deleted row's covered leg ($state)", legWrites.none { it.encoded != null })
        assertTrue(
            "the covered legs stood on disk while a payment went out ($state)",
            legWrites.firstOrNull { it.encoded == null }?.submitsBefore == 0,
        )
        assertTrue("more than one KEX was paid ($state)", paid.count { it == KEX } <= 1)
        // ZC-2244: the one KEX allowed is the standing-consent one, at the standard handshake price, not a covered leg.
        val kexPrices =
            world.wallet.paid
                .toList()
                .filter { (uri, _) -> kindOf(uri) == KEX }
                .map { it.second }
        assertTrue(
            "the allowed KEX was not paid at the standard handshake price $STANDARD_HANDSHAKE_ZAT zat ($state; KEX paid: $kexPrices)",
            kexPrices.all { it == STANDARD_HANDSHAKE_ZAT },
        )
        assertEquals("something other than the standing-consent KEX was paid ($state)", emptyList<String>(), paid.filter { it != KEX })
    }

    /** [this] screen's store with every `setQuotedChatSetup` of [world]'s contact recorded in [writes] before it runs. */
    private fun ChatViewModel.recordingLegWrites(
        world: OneDecisionWorld,
        writes: MutableList<LegWrite>,
    ) {
        val inner = storeOf(this)
        val wrapped =
            java.lang.reflect.Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { _, method, args ->
                if (method.name == "setQuotedChatSetup" && args?.getOrNull(0) == world.peer) {
                    writes += LegWrite(args.getOrNull(1) as String?, world.submits())
                }
                try {
                    method.invoke(inner, *(args ?: emptyArray()))
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    throw e.targetException
                }
            } as ZchatPreferences
        PaymentHarness.setField(this, "zchatPreferences", wrapped)
    }

    // ── R4 test 9: the throw case ────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `9 - a delete whose leg withdraw throws keeps the row stopped and tombstoned, and nothing is paid after it`() =
        runBlocking {
            val (world, vm, rowId) = retriedRowOwningLegs(consent = false)
            val tombs = Tombstones()
            vm.overTombstones(tombs)
            deleteWith(world, vm, rowId, DeleteFault.LEG_WITHDRAW_THROWS)
            val row = rows(world).firstOrNull { it.id == rowId }
            assertTrue("the row's tombstone was not written", rowId in tombs.ids)
            assertNotNull("a delete whose withdraw threw removed the row (its legs then name a row that is gone)", row)
            assertTrue("the row is not stopped", row!!.status == MessageStatus.FAILED.name && !row.isPending)
            val after = restart(world, vm, tombs)
            if (world.store.isAutomaticSetupWithdrawn(world.peer)) relayText(world, after)
            assertNothingPaid(world, after, "the delete's leg withdraw threw")
        }

    // ── R4 test 7: an unreadable store ───────────────────────────────────────────────────────────────────────────

    @Test
    fun `7 - while the tombstones and hidden list cannot be read nothing is paid or withdrawn, and once readable the legs go`() =
        runBlocking {
            val (world, vm, rowId) = retriedRowOwningLegs(consent = false)
            val tombs = Tombstones()
            vm.overTombstones(tombs)
            deleteWith(world, vm, rowId, DeleteFault.LEG_WITHDRAW_NOT_SAVED)
            val after = restart(world, vm, tombs)
            if (world.store.isAutomaticSetupWithdrawn(world.peer)) relayText(world, after)
            val legs = world.store.getQuotedChatSetup(world.peer)
            assertNotNull("fixture: the legs left the disk", legs)
            val unreadable = listOf("getDeletedPendingRowIds", "getHiddenMessageIds")
            after.overThrowing(unreadable)
            world.fundsConfirmed()
            openChat(world, after)
            blocks(world, after)
            assertEquals("a payment went out while the store could not be read (paid: ${kinds(world)})", 0, world.submits())
            assertEquals("the legs were withdrawn while the store could not be read", legs, world.store.getQuotedChatSetup(world.peer))
            // Readable again: the same screen over the store without the faults.
            PaymentHarness.setField(after, "zchatPreferences", world.store)
            after.overTombstones(tombs)
            openChat(world, after)
            blocks(world, after)
            assertEquals("once readable, a payment went out for the deleted row (paid: ${kinds(world)})", 0, world.submits())
            assertEquals(
                "once readable, the deleted row's legs were not withdrawn",
                null,
                world.store.getQuotedChatSetup(world.peer),
            )
        }

    // ── the fixture ──────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * A first message accepted while its funds confirm, stopped above its price; Retry, Pay on the new figure (the real
     * writer stores the covered legs), and the send refused because the fee rose above that figure. Nothing paid.
     */
    private suspend fun retriedRowOwningLegs(consent: Boolean): Triple<OneDecisionWorld, ChatViewModel, String> {
        val world = OneDecisionWorld(peer = SyntheticUnifiedAddress.mainnet(seed = PEER_SEED))
        world.memory.consent = consent
        world.memory.answers["getQuotedChatSetupPeers"] = setOf(world.peer)
        val vm = world.chatScreen()
        val row = world.funds.acceptWhileConfirming(vm, OneDecisionWorld.FIRST_WORDS)
        world.fee(FEE_ABOVE_THE_TOTAL)
        world.funds.plan = "Fundable"
        world.funds.block(vm)
        assertTrue(
            "fixture: the row did not stop above its price",
            PaymentHarness.eventually(FundsConfirmingChat.SETTLE_MS) {
                world.funds.row()?.failureReason == ChatSendCopy.FAILED_ABOVE_ACCEPTED_PRICE
            },
        )
        world.fee(HIGHER_FEE)
        assertTrue("fixture: Retry was refused", vm.retryMessage(world.peer, row.id))
        HandshakeHarness.awaitIdle(vm)
        assertNotNull("fixture: Retry asked no new figure", world.paidQuestion(vm))
        world.fee(FEE_ABOVE_THE_TOTAL)
        vm.confirmPaidAction()
        assertTrue(
            "fixture: the retried send was not refused above its new figure",
            PaymentHarness.eventually(FundsConfirmingChat.SETTLE_MS) {
                world.funds.row()?.let { it.failureReason == ChatSendCopy.FAILED_ABOVE_ACCEPTED_PRICE && !it.isPending } == true &&
                    world.store.getQuotedChatSetup(world.peer) != null
            },
        )
        world.funds.paymentsSettled()
        assertEquals("fixture: something was paid before the delete", 0, world.submits())
        assertNotNull("fixture: Pay stored no covered legs", world.store.getQuotedChatSetup(world.peer))
        return Triple(world, vm, row.id)
    }

    private fun deleteWith(
        world: OneDecisionWorld,
        vm: ChatViewModel,
        rowId: String,
        fault: DeleteFault,
    ) {
        when (fault) {
            DeleteFault.LEG_WITHDRAW_NOT_SAVED -> {
                world.memory.answers["setQuotedChatSetup"] = false
                world.memory.answers["setZbootQuoted"] = false
                vm.hideMessage(rowId)
                world.memory.answers.remove("setQuotedChatSetup")
                world.memory.answers.remove("setZbootQuoted")
            }
            DeleteFault.LEG_WITHDRAW_THROWS -> {
                vm.overThrowing(listOf("setQuotedChatSetup"))
                runCatching { vm.hideMessage(rowId) }
            }
        }
    }

    /** The next process over the same disk; the deposit has confirmed. */
    private suspend fun restart(
        world: OneDecisionWorld,
        vm: ChatViewModel,
        tombs: Tombstones,
    ): ChatViewModel {
        val after = world.funds.restart(vm)
        forgetProcessZbootMemory()
        PaymentHarness.setField(after, "zchatPreferences", world.store)
        PaymentHarness.setField(after, "accountDataSource", world.accounts)
        canHideMessages(after)
        after.overTombstones(tombs)
        world.fee(FundsConfirmingChat.NORMAL_FEE)
        world.fundsConfirmed()
        return after
    }

    private suspend fun assertNothingPaid(
        world: OneDecisionWorld,
        vm: ChatViewModel,
        why: String,
    ) {
        openChat(world, vm)
        assertEquals(
            "opening the chat paid for the first message the user deleted ($why; paid: ${kinds(world)}; legs on disk: " +
                "${world.store.getQuotedChatSetup(world.peer)}; setup withdrawn: ${world.store.isAutomaticSetupWithdrawn(world.peer)})",
            0,
            world.submits(),
        )
        blocks(world, vm)
        assertEquals("a block paid for the first message the user deleted ($why; paid: ${kinds(world)})", 0, world.submits())
    }

    /**
     * What opening the chat does (the AndroidChatDetail effect), without waiting for the screen to be idle: the relay
     * reader started by [relayText] runs for the screen's life.
     */
    private suspend fun openChat(
        world: OneDecisionWorld,
        vm: ChatViewModel,
    ) {
        vm.ensureNostrBootstrapSent(world.peer)
        world.funds.paymentsSettled()
    }

    private suspend fun blocks(
        world: OneDecisionWorld,
        vm: ChatViewModel,
    ) {
        repeat(BLOCKS) {
            world.funds.block(vm)
            world.funds.paymentsSettled()
        }
    }

    /** The contact writes over the relays (their relay key is held, as a contact code leaves it): the setup mark lifts. */
    private suspend fun relayText(
        world: OneDecisionWorld,
        vm: ChatViewModel,
    ) {
        val key = relayKey(RELAY_KEY_SEED)
        world.memory.answers["findPeerByNostrPubkey"] = world.peer
        world.memory.answers["getPeerNostrPubkey"] = key
        // The reply-reference markers the inbound text path reads (field initialisers do not run on this allocation).
        AutoSpendVm.setField(vm, "replyRefSentinel", '\u0001')
        AutoSpendVm.setField(vm, "replyRefPrefix", "\u0001RPL:")
        AutoSpendVm.setField(vm, "replyPreviewSep", '\u001f')
        RelayKeyChatScreen.start(vm, "observeNostrInbound")
        NostrChatBridge.dispatch(
            NostrInboxManager.InboundDm(
                senderPubkeyHex = key,
                content = "synthetic relay words the contact wrote",
                createdAtSec = System.currentTimeMillis() / 1000,
                eventId = "synthetic-zc2216r2-relay-event",
                rumorId = "synthetic-zc2216r2-relay-rumor",
            ),
            storeOf(vm),
        )
        withTimeoutOrNull(WAIT_MS) { while (world.store.isAutomaticSetupWithdrawn(world.peer)) delay(POLL_MS) }
        assertFalse("fixture: the contact's relay text did not lift the setup mark", world.store.isAutomaticSetupWithdrawn(world.peer))
    }

    private fun inboundRow(peer: String) =
        ZchatPreferences.PendingMessageData(
            id = "nmsg-synthetic-zc2216r2-inbound",
            text = "synthetic words the contact wrote earlier",
            timestampMillis = System.currentTimeMillis(),
            peerAddress = peer,
            isOutgoing = false,
            isPending = false,
            status = MessageStatus.SENT.name,
        )

    private fun rows(world: OneDecisionWorld): List<ZchatPreferences.PendingMessageData> =
        world.chat.prefs
            .getPendingMessages()
            .filter { it.peerAddress == world.peer && it.isOutgoing }

    /** [this] screen's store with [methods] throwing, as a store that cannot be read or written does. */
    private fun ChatViewModel.overThrowing(methods: List<String>): ChatViewModel {
        val inner = storeOf(this)
        val wrapped =
            java.lang.reflect.Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { _, method, args ->
                if (method.name in methods) throw IllegalStateException("synthetic store failure: ${method.name}")
                try {
                    method.invoke(inner, *(args ?: emptyArray()))
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    throw e.targetException
                }
            } as ZchatPreferences
        PaymentHarness.setField(this, "zchatPreferences", wrapped)
        return this
    }

    private fun kinds(world: OneDecisionWorld): List<String> =
        world.wallet.paid
            .toList()
            .map { (uri, _) -> kindOf(uri) }

    private fun kindOf(uri: String): String {
        val memos = memosOf(uri)
        return when {
            memos.any { ZMSGProtocol.isKEXAckMessage(it) } -> KEXACK
            memos.any { ZMSGProtocol.isKEXMessage(it) } -> KEX
            memos.any { ZBootMessage.isBootMessage(it) } -> ZBOOT
            else -> MESSAGE
        }
    }

    private fun memosOf(uri: String): List<String> =
        Regex("""[?&]memo(?:\.\d+)?=([A-Za-z0-9_%=-]+)""")
            .findAll(uri)
            .mapNotNull { m ->
                runCatching {
                    val raw = URLDecoder.decode(m.groupValues[1], "UTF-8").trimEnd('=')
                    String(Base64.getUrlDecoder().decode(raw), Charsets.UTF_8)
                }.getOrNull()
            }.toList()

    private companion object {
        const val FEE_ABOVE_THE_TOTAL = 100_000L
        const val HIGHER_FEE = 30_000L
        const val BLOCKS = 3

        /** ZC-2244: what one handshake costs at the normal fee (FundsConfirmingChat.NORMAL_FEE + its outputs). */
        const val STANDARD_HANDSHAKE_ZAT = 17_000L
        const val PEER_SEED = 22_161
        const val RELAY_KEY_SEED = 22_162
        const val KEX = "KEX"
        const val KEXACK = "KEXACK"
        const val ZBOOT = "ZBOOT"
        const val MESSAGE = "message"
        const val WAIT_MS = 2_000L
        const val POLL_MS = 20L

        /** What a new process no longer holds: the ZBOOT withdrawals this one could not save. */
        fun forgetProcessZbootMemory() {
            for (name in listOf("unsavedZbootWithdrawals", "unsentZbootQuotes")) {
                val field =
                    ChatViewModel::class.java.declaredFields.firstOrNull { it.name == name && Modifier.isStatic(it.modifiers) }
                        ?: continue
                field.isAccessible = true
                (field.get(null) as? MutableCollection<*>)?.clear()
                (field.get(null) as? MutableMap<*, *>)?.clear()
            }
        }
    }
}
