package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * ZC-4069 (NU8 hotfix on 2.13.1, work/nu8-hotfix), review round 2 on 4232c69cf5 (GPT 6.3 items 2 and 3, Fable F1, F3
 * and F5). The lasting ZIP 219 refusal of an automatic handshake leg (SaplingDepositException: the payment would add
 * value to the Sapling pool) must stop that leg without ever paying, and without disturbing anything else:
 *
 * - GPT 2: when clearing the owed mark is not saved, later blocks retry the CLEAR, never the payment (no new proposal),
 *   and the mark goes once the store saves it.
 * - GPT 3: a refusal of the KEX for our old key, settled after a newer Reset replaced the key, leaves the newer Reset's
 *   obligation owed.
 * - Fable F1: a refusal found by a block's retry never replaces the state of another send in flight; it is told once as
 *   a one-shot notice instead.
 * - Fable F3: the refusal that reaches the KEX through the submit's own failure shape (SubmitResult.Failure whose
 *   description is the sentence, then SubmitRejectedException without a cause) is still the lasting refusal.
 * - Fable F5: an automatic ZBOOT refused the same way is not built again on every block.
 *
 * Drives the real ViewModel through the real use case and repository ([ResetOwedChat]). Every address and key is
 * synthetic. The refusal type is reached by name.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OwedKexSaplingDepositReviewNu8Test {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc4069saplingreview02"
        const val REFUSAL = "co.electriccoin.zcash.ui.common.model.SaplingDepositException"
        val PROCESS_STATE = listOf("saplingDepositRefusedPeers", "saplingDepositUnclearedKex", "saplingDepositTold")
    }

    private fun refusal(): Throwable = Class.forName(REFUSAL).getConstructor().newInstance() as Throwable

    /** Fable F2 (final round): "<name>: setup step not sent, nothing paid." then why, short enough for a toast. */
    private fun assertSetupStepNotice(
        why: String,
        text: String?,
    ) {
        assertTrue("$why: $text", text != null && ": setup step not sent, nothing paid. " in text)
    }

    @Suppress("UNCHECKED_CAST")
    private fun refusedPeers(): Map<String, Any> =
        ChatViewModel::class.java.getDeclaredField("saplingDepositRefusedPeers").let {
            it.isAccessible = true
            it.get(null) as Map<String, Any>
        }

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
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        clearProcessState()
        NostrChatBridge.unregisterPublisher()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        clearProcessState()
    }

    private suspend fun confirmReset(
        chat: ResetOwedChat,
        vm: ChatViewModel,
    ) {
        vm.resetSecureSession(PEER)
        awaitIdle(vm)
        chat.reset.assertAskedFirst(vm)
        vm.confirmPaidAction()
        awaitIdle(vm)
    }

    @Test
    fun `GPT 2 - a refused KEX whose cleared mark was not saved retries the clear, never the payment`() =
        runBlocking {
            val chat = ResetOwedChat(PEER, failEveryKexWith = { refusal() })
            chat.refusedClears += "setKexOwed"
            val vm = chat.viewModel()
            confirmReset(chat, vm)
            assertEquals("fixture sanity: the confirmed KEX was tried once", 1, chat.seam.kexProposals.get())
            assertTrue("fixture sanity: the clear was not saved", PEER in chat.kexOwed)

            repeat(3) {
                chat.tick(vm)
                awaitIdle(vm)
            }
            chat.openChat(vm)
            awaitIdle(vm)
            assertEquals("a block built the refused KEX again while its clear was not saved", 1, chat.seam.kexProposals.get())

            chat.refusedClears.clear()
            chat.tick(vm)
            awaitIdle(vm)
            assertFalse("the clear was not written again once the store saves", PEER in chat.kexOwed)
            assertEquals("the clear's retry built a KEX", 1, chat.seam.kexProposals.get())
            assertEquals("nothing may be submitted", 0, chat.seam.submitted.size)
        }

    @Test
    fun `GPT 3 - a refusal settled after a newer Reset replaced the key keeps that Reset's KEX owed`() =
        runBlocking {
            lateinit var chat: ResetOwedChat
            chat =
                ResetOwedChat(
                    PEER,
                    failEveryKexWith = {
                        // A newer confirmed Reset replaces our key while this KEX is being built (its mark stays "reset").
                        if (chat.seam.kexProposals.get() == 1) {
                            val newer = E2EEncryption.generateKeyPair()
                            chat.store.setE2EOurKeys(PEER, newer.publicKey, newer.privateKey)
                        }
                        refusal()
                    },
                )
            val vm = chat.viewModel()
            confirmReset(chat, vm)
            assertEquals("fixture sanity: the first KEX was tried once", 1, chat.seam.kexProposals.get())
            assertTrue("the stale refusal cleared the newer Reset's owed KEX", PEER in chat.kexOwed)
            assertEquals(
                "the newer Reset's reason must stay",
                ZchatPreferences.KEX_OWED_REASON_RESET,
                chat.kexOwedReason[PEER],
            )
            assertEquals("nothing may be submitted", 0, chat.seam.submitted.size)
            // Fable F4 (final round): a stale refusal records no block for the contact.
            assertFalse("a stale refusal blocked the newer Reset's legs", PEER in refusedPeers())
        }

    @Test
    fun `F1 - a block's refusal never replaces another send's state and is told once as a notice`() =
        runBlocking {
            val chat = ResetOwedChat(PEER, failEveryKexWith = { refusal() })
            // A KEX a confirmed Reset owes (no attempt yet in this process): the next block pays it.
            chat.kexOwed += PEER
            chat.kexOwedReason[PEER] = ZchatPreferences.KEX_OWED_REASON_RESET
            // As after the Reset's wipe: the contact's key is gone, so the exchange is not complete and the KEX is due.
            chat.peerKeys.remove(PEER)
            val vm = chat.viewModel()
            awaitIdle(vm)
            val state =
                ChatViewModel::class.java.getDeclaredField("_sendMessageState").let {
                    it.isAccessible = true
                    @Suppress("UNCHECKED_CAST")
                    it.get(vm) as MutableStateFlow<SendMessageState>
                }
            state.value = SendMessageState.Sending

            chat.tick(vm)
            awaitIdle(vm)
            assertEquals("fixture sanity: the block tried the owed KEX", 1, chat.seam.kexProposals.get())
            assertEquals("the block's refusal replaced the state of the send in flight", SendMessageState.Sending, state.value)
            val notice = withTimeoutOrNull(2_000) { vm.storageNotices.first() }
            // GPT r3 item A: the owed KEX's notice names the contact and its step, never the anonymous sentence.
            assertSetupStepNotice("the refusal was not told as a one-shot notice", notice)
            assertFalse("the refused KEX is still marked owed", PEER in chat.kexOwed)
        }

    @Test
    fun `F3 - the refusal that comes back through the submit's failure is the lasting refusal too`() =
        runBlocking {
            val chat = ResetOwedChat(PEER, failEveryKexSubmitWith = refusal().message)
            val vm = chat.viewModel()
            confirmReset(chat, vm)
            assertEquals("fixture sanity: the confirmed KEX was built once", 1, chat.seam.kexProposals.get())
            repeat(3) {
                chat.tick(vm)
                awaitIdle(vm)
            }
            assertEquals("the KEX was built again on a later block", 1, chat.seam.kexProposals.get())
            assertFalse("the refused KEX is still marked owed", PEER in chat.kexOwed)
            assertSetupStepNotice(
                "the chat must say why nothing was sent",
                (HandshakeHarness.sendMessageState(vm) as? SendMessageState.Error)?.message,
            )
        }

    @Test
    fun `F5 - an automatic ZBOOT refused as a Sapling deposit is not built again on every block`() =
        runBlocking {
            val chat = ResetOwedChat(PEER, failEveryZbootWith = { refusal() })
            val vm = chat.viewModel()
            confirmReset(chat, vm)
            assertEquals("fixture sanity: the Reset's KEX went", 1, chat.seam.submittedOf("KEX"))
            chat.kexAckFromContact(vm, E2EEncryption.generateKeyPair(), txId = "synthetic-zc4069-kexack-01")
            awaitIdle(vm)
            chat.tick(vm)
            awaitIdle(vm)
            val first = chat.seam.zbootProposals.get()
            assertTrue("fixture sanity: the ZBOOT was tried", first >= 1)

            repeat(3) {
                chat.tick(vm)
                awaitIdle(vm)
            }
            assertEquals("the refused ZBOOT was built again on a later block", first, chat.seam.zbootProposals.get())
            assertEquals("nothing may be submitted for the ZBOOT", 0, chat.seam.submittedOf("ZBOOT"))
        }

    /** The ZBOOT of a Reset whose KEX went, refused as a Sapling deposit at the contact's answer or the next block. */
    private suspend fun refusedZboot(): Pair<ResetOwedChat, ChatViewModel> {
        val chat = ResetOwedChat(PEER, failEveryZbootWith = { refusal() })
        val vm = chat.viewModel()
        confirmReset(chat, vm)
        assertEquals("fixture sanity: the Reset's KEX went", 1, chat.seam.submittedOf("KEX"))
        chat.kexAckFromContact(vm, E2EEncryption.generateKeyPair(), txId = "synthetic-zc4069-kexack-02")
        awaitIdle(vm)
        chat.tick(vm)
        awaitIdle(vm)
        assertTrue("fixture sanity: the ZBOOT was tried", chat.seam.zbootProposals.get() >= 1)
        return chat to vm
    }

    @Test
    fun `GPT r2 item 3 - a refused setup step after a paid KEX names the contact and never says nothing was paid`() =
        runBlocking {
            val (_, vm) = refusedZboot()
            val told =
                (HandshakeHarness.sendMessageState(vm) as? SendMessageState.Error)?.message
                    ?: withTimeoutOrNull(2_000) { vm.storageNotices.first() }
            val text = told ?: ""
            assertSetupStepNotice("the refused step was not told as the chat setup's step", text)
            assertFalse("the KEX of this setup was paid; the notice must not say nothing was paid: $text", "Nothing was paid" in text)
        }

    @Test
    fun `GPT r2 item 2 - the contact's new key lifts the block, so its next setup step is built again`() =
        runBlocking {
            val (chat, vm) = refusedZboot()
            repeat(2) {
                chat.tick(vm)
                awaitIdle(vm)
            }
            val blocked = chat.seam.zbootProposals.get()
            // The contact's key changes (a new key exchange): what was refused may now be built differently.
            chat.peerKeys[PEER] = E2EEncryption.generateKeyPair().publicKey
            repeat(2) {
                chat.tick(vm)
                awaitIdle(vm)
            }
            assertTrue(
                "the block outlived the contact's new key: no ZBOOT built after it",
                chat.seam.zbootProposals.get() > blocked,
            )
            assertEquals("nothing may be submitted for the ZBOOT", 0, chat.seam.submittedOf("ZBOOT"))
        }

    @Test
    fun `GPT r3 item B - a refusal records the state its attempt started in, so a key changed meanwhile is not blocked`() =
        runBlocking {
            lateinit var chat: ResetOwedChat
            var changed = false
            chat =
                ResetOwedChat(
                    PEER,
                    failEveryZbootWith = {
                        // The contact's key changes while this ZBOOT is built: the refusal is the old state's.
                        if (!changed) {
                            changed = true
                            chat.peerKeys[PEER] = E2EEncryption.generateKeyPair().publicKey
                        }
                        refusal()
                    },
                )
            val vm = chat.viewModel()
            confirmReset(chat, vm)
            assertEquals("fixture sanity: the Reset's KEX went", 1, chat.seam.submittedOf("KEX"))
            chat.kexAckFromContact(vm, E2EEncryption.generateKeyPair(), txId = "synthetic-zc4069-kexack-03")
            awaitIdle(vm)
            // The first ZBOOT goes at the contact's answer or, failing that, at the next block; counted right after it.
            if (chat.seam.zbootProposals.get() == 0) {
                chat.tick(vm)
                awaitIdle(vm)
            }
            val first = chat.seam.zbootProposals.get()
            assertTrue("fixture sanity: the ZBOOT was tried and the key changed during it", first >= 1 && changed)

            repeat(2) {
                chat.tick(vm)
                awaitIdle(vm)
            }
            assertTrue(
                "the refusal of the old key's ZBOOT blocked the new key's ZBOOT: none built after it",
                chat.seam.zbootProposals.get() > first,
            )
            assertEquals("nothing may be submitted for the ZBOOT", 0, chat.seam.submittedOf("ZBOOT"))
        }
}
