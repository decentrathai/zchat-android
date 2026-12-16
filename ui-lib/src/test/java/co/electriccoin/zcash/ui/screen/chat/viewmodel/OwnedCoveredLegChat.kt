package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.usecase.GetDefaultUnifiedAddressUseCase
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.QuotedChatSetup
import co.electriccoin.zcash.ui.screen.chat.model.ZBootMessage
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.net.URLDecoder
import java.util.Base64

/**
 * ZC-2231, ZC-2232, ZC-2233 (GPT cross-family review of the ZC-2216 Rev 2 fix) — one Tunnel chat whose covered legs
 * (QuotedChatSetup, `kex|message|zboot|account|ownerRow`) name an owner row, over [OneDecisionWorld]. The standing
 * consent is off, so the only KEX a chat open can pay is the covered one (sendQuotedKex). Every address, key, row id and
 * txid is synthetic.
 */
internal object OwnedCoveredLegChat {
    const val LEG = 17_000L
    const val OTHER_LEG = 18_000L
    const val OWNER_ROW = "pending_synthetic_zc2231_owner"
    const val KEX = "KEX"
    const val KEXACK = "KEXACK"
    const val ZBOOT = "ZBOOT"
    const val MESSAGE = "message"

    /** A Tunnel chat with funds, no standing consent, and covered legs (KEX only) naming [OWNER_ROW] as the writer leaves them. */
    suspend fun world(peerSeed: Int): Pair<OneDecisionWorld, ChatViewModel> {
        val world = OneDecisionWorld(peer = SyntheticUnifiedAddress.mainnet(seed = peerSeed))
        world.memory.consent = false
        world.memory.answers["getQuotedChatSetupPeers"] = setOf(world.peer)
        val vm = world.chatScreen()
        world.chat.fixture.mode = ConversationMode.TUNNEL
        world.fundsConfirmed()
        // R1: the account field is empty beside an owner row; the account is the row's.
        world.store.setQuotedChatSetup(world.peer, QuotedChatSetup(kex = LEG, ownerRow = OWNER_ROW).encode())
        return world to vm
    }

    /** The account the chat runs under now (accountKeyOf of the selected account). */
    fun selectedKey(world: OneDecisionWorld): String = GetDefaultUnifiedAddressUseCase.accountKeyOf(world.accounts.account.value)

    /**
     * The owner row on disk: an outgoing row that was never submitted and is not deleted, accepted under [accountKey]. It
     * keeps no accepted price, so it is not a waiting first message that owns the KEX itself (firstMessageOwnsKex).
     */
    fun ownerRowOnDisk(
        world: OneDecisionWorld,
        accountKey: String?,
    ) {
        world.chat.prefs.addPendingMessage(
            ZchatPreferences.PendingMessageData(
                id = OWNER_ROW,
                text = "synthetic words of the owner row",
                timestampMillis = System.currentTimeMillis(),
                peerAddress = world.peer,
                isOutgoing = true,
                isPending = false,
                status = MessageStatus.FAILED.name,
                acceptedAccountKey = accountKey,
            ),
        )
    }

    /** The chat open (the AndroidChatDetail effect) and the payments it started. */
    suspend fun openChat(
        world: OneDecisionWorld,
        vm: ChatViewModel,
    ) {
        world.openChat(vm)
        world.funds.paymentsSettled()
    }

    /** [vm]'s store with [hook] run on every call before it reaches the store underneath. */
    fun ChatViewModel.overHook(hook: (name: String, args: List<Any?>, inner: ZchatPreferences) -> Unit) {
        val inner = storeOf(this)
        val wrapped =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { _, method, args ->
                hook(method.name, args?.toList().orEmpty(), inner)
                try {
                    method.invoke(inner, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            } as ZchatPreferences
        PaymentHarness.setField(this, "zchatPreferences", wrapped)
    }

    /** Whether the current call runs inside a frame whose method is named [name] (or starts with it, for lambdas). */
    fun calledFrom(prefix: String): Boolean = Thread.currentThread().stackTrace.any { it.methodName.startsWith(prefix) }

    fun kinds(world: OneDecisionWorld): List<String> =
        world.wallet.paid.toList().map { (uri, _) ->
            val memos = memosOf(uri)
            when {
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

    /** What a new process no longer holds: the ZBOOT withdrawals this one could not save and the unsent ZBOOT quotes. */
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
