package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeAccountDataSource
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * ZC-2621 (c), ZC-2622 — a Shielded chat with a new contact (no key of ours, no relay key of theirs) whose first-message
 * question is open when the chat becomes Tunnel (the contact's mode change lands, or another screen switched it). The Pay
 * then runs `sendMessage(costConfirmed = true)`, which the Tunnel route takes (ChatViewModel.handleNostrRouteIfApplicable,
 * ~:7586): the message is queued for the relays and the bootstrap starts our KEX, which meets the automatic-setup consent
 * gate (~:6544, :6763).
 *
 * Built on [FirstMessagePlanChat] (the real ChatViewModel send path, the real use case and repository over
 * [HandshakeSeam]). On top: the standing handshake consent ([consent], given by an Allow), the quoted-ZBOOT allowance on
 * disk ([quoted]), and the relays ([relaysUp]: a publisher that records and acks). Every address is synthetic.
 */
internal class ReRoutedFirstMessageChat(
    val peer: String,
    @Volatile var consent: Boolean,
) {
    val chat = FirstMessagePlanChat(peer)

    /** The quoted-ZBOOT allowance on disk (R10B-1, ZC-590), by contact. */
    val quoted: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** What went over the relays, as (plaintext, recipient key). */
    val published: MutableList<Pair<String, String>> = CopyOnWriteArrayList()

    var mode: ConversationMode
        get() = chat.fixture.mode
        set(value) {
            chat.fixture.mode = value
        }

    /** Payments the send asked the SDK to build (each one would be paid). */
    fun proposals(): Int = chat.proposals()

    val prefs: ZchatPreferences =
        Proxy.newProxyInstance(
            ZchatPreferences::class.java.classLoader,
            arrayOf(ZchatPreferences::class.java),
        ) { p, method, args ->
            when (method.name) {
                "hasConsentedToHandshakeSpend" -> consent
                "setConsentedToHandshakeSpend" -> {
                    consent = true
                    true
                }
                "isZbootQuoted" -> args!![0] in quoted
                "setZbootQuoted" -> {
                    if (args!![1] as Boolean) quoted += args[0] as String else quoted -= args[0] as String
                    true
                }
                "hasAcknowledgedMessageCost" -> true
                "toString" -> "ReRoutedFirstMessageChat"
                "hashCode" -> System.identityHashCode(p)
                "equals" -> p === args?.get(0)
                else ->
                    try {
                        method.invoke(chat.prefs, *(args ?: emptyArray()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
            }
        } as ZchatPreferences

    /** The chat screen's ViewModel; the selected account (a ZChat account) holds [ironwoodZat] of confirmed Ironwood. */
    suspend fun viewModel(ironwoodZat: Long = FUNDED_ZAT): ChatViewModel {
        val vm = chat.viewModel(FirstMessagePlanApi.ScriptedCheck("Fundable"))
        PaymentHarness.setField(vm, "zchatPreferences", prefs)
        val base = syntheticZashiAccount()
        val funded =
            base.copy(unified = base.unified.copy(ironwood = WalletBalance(Zatoshi(ironwoodZat), Zatoshi(0), Zatoshi(0))))
        PaymentHarness.setField(vm, "accountDataSource", Zc101FakeAccountDataSource(funded))
        // The Tunnel waiting bubble strips a reply tag; a constructor-free allocation leaves its prefix unset.
        PaymentHarness.setField(vm, "replyRefPrefix", "\u0001RPL:")
        return vm
    }

    /** The relays are up: a publisher that records each publish and reports one ack. */
    fun relaysUp() {
        NostrChatBridge.registerPublisher { text, to ->
            published += text to to
            NostrChatBridge.PublishResult(1, "synthetic-rumor-${published.size}")
        }
    }

    companion object {
        const val FUNDED_ZAT = 1_000_000L

        private val PROCESS_WIDE =
            listOf("unsentZbootQuotes", "unsavedZbootWithdrawals", "nostrBootInFlight", "acceptedFirstMessages", "tunnelPendingPayloads")

        fun state(vm: ChatViewModel): SendMessageState = HandshakeHarness.sendMessageState(vm)

        fun priceQuestion(vm: ChatViewModel): SendMessageState.NeedsPaidActionConfirmation? =
            state(vm) as? SendMessageState.NeedsPaidActionConfirmation

        fun consentQuestion(vm: ChatViewModel): SendMessageState.NeedsHandshakeSpendConsent? =
            state(vm) as? SendMessageState.NeedsHandshakeSpendConsent

        /** Freezes `paidQuestionClock` and every other `…Clock` function field of [vm] to [clock]. */
        fun installClocks(
            vm: ChatViewModel,
            clock: () -> Long,
        ): Boolean {
            val fields =
                ChatViewModel::class.java.declaredFields.filter {
                    !Modifier.isStatic(it.modifiers) && it.name.endsWith("Clock") && Function0::class.java.isAssignableFrom(it.type)
                }
            fields.forEach {
                it.isAccessible = true
                it.set(vm, clock)
            }
            return fields.any { it.name == "paidQuestionClock" }
        }

        /** What ChatViewModel keeps process-wide about quoted ZBOOTs, accepted first messages and owed KEXes. */
        fun resetProcessState() {
            AutoSpendVm.resetProcessState()
            AutoSpendVm.setHistoryRead(true)
            FirstMessagePlanChat.resetOwedKexState()
            for (name in PROCESS_WIDE) {
                val field =
                    ChatViewModel::class.java.declaredFields.firstOrNull { it.name == name && Modifier.isStatic(it.modifiers) }
                        ?: continue
                field.isAccessible = true
                (field.get(null) as? MutableCollection<*>)?.clear()
                (field.get(null) as? MutableMap<*, *>)?.clear()
            }
            NostrChatBridge.unregisterPublisher()
        }

        /** Whether ChatViewModel's process-wide [name] set or map still holds [peer]. */
        fun processWideHolds(
            name: String,
            peer: String,
        ): Boolean {
            val field =
                ChatViewModel::class.java.declaredFields.firstOrNull { it.name == name && Modifier.isStatic(it.modifiers) }
                    ?: throw AssertionError("fixture: ChatViewModel has no process-wide $name")
            field.isAccessible = true
            return when (val v = field.get(null)) {
                is Collection<*> -> peer in v
                is Map<*, *> -> v.containsKey(peer)
                else -> throw AssertionError("fixture: $name is ${v?.javaClass}")
            }
        }
    }
}
