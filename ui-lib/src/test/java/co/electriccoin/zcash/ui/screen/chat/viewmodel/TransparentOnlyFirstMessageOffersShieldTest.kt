package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.model.NetworkUpgradeTestApi
import co.electriccoin.zcash.ui.common.model.ShieldTransparentFixture
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeAccountDataSource
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.PoolType
import co.electriccoin.zcash.ui.screen.chat.model.PrivacyStatus
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.model.ZchatComposeState
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.viewmodel.FirstMessagePlanChat.Companion.restored
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2984 (high), owner decision W-276. A wallet whose only ZEC is transparent (100,000 zat, one UTXO, no Ironwood) gets
 * "Not sent: your wallet can't pay for both transactions of a first message ... Add ZEC and try again." for a first
 * message: ChatViewModel.sendMessage runs the first-message plan check (NotFundable: nothing in Ironwood) before
 * shieldedFundsRefusal(), which would have said "Shield your funds"; New Chat (ZchatComposeVM) has no shielded-funds check
 * at all. The shield dialog (AndroidChat, SendMessageState.NeedsOrchardShielding) then has only OK. The user is told to add
 * ZEC that is already in the wallet and is offered no way to shield it.
 *
 * Wanted:
 * - chat screen: a first message from a transparent-only wallet shows the shielding refusal (NeedsOrchardShielding),
 *   never FIRST_MESSAGE_PLAN_UNFUNDABLE; nothing is paid and the typed text is handed back;
 * - firstMessagePlanRefusal(plan, row) (signature kept) answers NotFundable with a shield text when the wallet holds
 *   transparent (or Sapling) funds and nothing in Ironwood or Orchard: a ChatSendCopy constant whose name contains SHIELD
 *   (SHIELD_NEEDED, or new constants with EN + ES resources mapped in ChatSendCopy.localizedResource), for the box and for
 *   a row alike;
 * - New Chat: the same wallet is refused with a shield text (a ChatSendCopy SHIELD constant), not "Add ZEC", and pays
 *   nothing;
 * - the shield dialog offers a Shield action (a button whose onClick shields, or opens the Spendable sheet that shows the
 *   fee and what you get), beside its dismiss.
 *
 * Real ChatViewModel send path ([FirstMessagePlanChat]) with the plan check scripted NotFundable (what the real check
 * answers with no Ironwood), and the real ZchatComposeVM over [NewChatBundleWorld] with no Ironwood notes. All addresses
 * are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransparentOnlyFirstMessageOffersShieldTest {
    private val sendScopes = SendHarnessScopes()
    private val worlds = mutableListOf<NewChatBundleWorld>()

    @Before
    fun setUp() {
        NetworkUpgradeTestApi.resetIfPresent()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        worlds.forEach { it.close() }
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        NetworkUpgradeTestApi.resetIfPresent()
    }

    // ------------------------------------------------------------------ chat screen

    @Test
    fun `ZC-2984 a first message from a transparent-only wallet shows the shielding refusal, not Add ZEC`() =
        runBlocking {
            val chat = FirstMessagePlanChat(PEER)
            val vm = transparentOnlyChat(chat)

            chat.typeAndSend(vm, TYPED)
            val state = HandshakeHarness.sendMessageState(vm)

            assertEquals(0, chat.proposals(), "a refused first message paid something")
            assertNotEquals<Any?>(
                ChatSendCopy.FIRST_MESSAGE_PLAN_UNFUNDABLE,
                (state as? SendMessageState.Error)?.message,
                "a wallet holding $TRANSPARENT transparent zat is told to add ZEC instead of shielding it",
            )
            assertTrue(
                state is SendMessageState.NeedsOrchardShielding,
                "a transparent-only first message must show the shielding refusal (NeedsOrchardShielding); the state is $state",
            )
            assertEquals(
                Zatoshi(TRANSPARENT),
                state.transparentBalance,
                "the shield dialog names the transparent funds",
            )
            assertEquals(PEER to TYPED, restored(vm) ?: (PEER to chat.drafts[PEER]), "the typed text was lost")
        }

    @Test
    fun `ZC-2984 the first-message plan refusal names shielding for a transparent-only wallet, in the box and on a row`() =
        runBlocking {
            val chat = FirstMessagePlanChat(PEER)
            val vm = transparentOnlyChat(chat)
            val notFundable = FirstMessagePlanApi.answer("NotFundable")

            for (row in listOf(false, true)) {
                val text = planRefusal(vm, notFundable, row)
                assertNotEquals(ChatSendCopy.FIRST_MESSAGE_PLAN_UNFUNDABLE, text, "row=$row: \"Add ZEC\" for funds the wallet holds")
                assertNotEquals(ChatSendCopy.FIRST_MESSAGE_PLAN_UNFUNDABLE_ROW, text, "row=$row: \"Add ZEC\" for funds the wallet holds")
                assertShieldCopy(text, "firstMessagePlanRefusal(NotFundable, row=$row)")
            }
        }

    /** Control: with nothing transparent and nothing shielded, "Add ZEC" stays right. */
    @Test
    fun `control - an empty wallet still gets the unfundable text`() =
        runBlocking {
            val chat = FirstMessagePlanChat(PEER)
            val vm = transparentOnlyChat(chat, transparent = 0)

            assertEquals(
                ChatSendCopy.FIRST_MESSAGE_PLAN_UNFUNDABLE,
                planRefusal(vm, FirstMessagePlanApi.answer("NotFundable"), row = false),
            )
        }

    // ------------------------------------------------------------------ New Chat

    @Test
    fun `ZC-2984 New Chat from a transparent-only wallet is refused with a shield text and pays nothing`() =
        runBlocking {
            val failures = mutableListOf<String>()
            for (mode in listOf(ConversationMode.VAULT, ConversationMode.TUNNEL)) {
                val world = NewChatBundleWorld(notes = emptyList()).also { worlds += it }
                world.accounts.account.value = ShieldTransparentFixture.zashi(transparent = TRANSPARENT)
                val vm = world.typed(mode)
                world.tap(vm)
                val asked = NewChatPriceQuestion.open(vm)
                if (asked != null) {
                    failures += "$mode: New Chat asked ${asked.action.name} at ${asked.totalCost.value} zat with nothing in Ironwood"
                    NewChatPriceQuestion.pay(vm)
                    world.settle(vm)
                }
                if (world.proposals.submitted.isNotEmpty()) failures += "$mode: New Chat submitted ${world.proposals.submitted.size}"
                val shown = (vm.state.value as? ZchatComposeState.Error)?.message
                if (shown == null || !isShieldCopy(shown)) {
                    failures += "$mode: New Chat shows ${shown?.let { "\"$it\"" } ?: vm.state.value.javaClass.simpleName}, " +
                        "not a shield text, for $TRANSPARENT transparent zat"
                }
            }
            assertTrue(failures.isEmpty(), failures.joinToString("; "))
        }

    // ------------------------------------------------------------------ the shield dialog

    @Test
    fun `ZC-2984 the shield dialog offers a Shield action beside its dismiss`() {
        val source = ChatResourceText.source(ANDROID_CHAT)
        val start = source.indexOf("sendMessageState is co.electriccoin.zcash.ui.screen.chat.model.SendMessageState.NeedsOrchardShielding")
        assertTrue(start >= 0, "fixture: the NeedsOrchardShielding dialog is not found in AndroidChat.kt")
        val end = source.indexOf("if (showModePicker)", start).takeIf { it > start } ?: (start + DIALOG_WINDOW)
        val dialog = source.substring(start, end)
        val actions =
            Regex("""onClick\s*=\s*\{(.*?)\}""", RegexOption.DOT_MATCHES_ALL)
                .findAll(dialog)
                .map { it.groupValues[1].replace("dismissOrchardShieldingWarning", "") }
                .toList()
        assertTrue(
            actions.any { Regex("(?i)shield|SpendableBalanceArgs").containsMatchIn(it) },
            "the shield dialog has only OK: no button shields the funds or opens the Spendable sheet (fee and what you get)",
        )
    }

    // ------------------------------------------------------------------ harness

    private suspend fun transparentOnlyChat(
        chat: FirstMessagePlanChat,
        transparent: Long = TRANSPARENT,
    ): ChatViewModel {
        val vm = chat.viewModel(FirstMessagePlanApi.ScriptedCheck("NotFundable"))
        PaymentHarness.setField(
            vm,
            "accountDataSource",
            Zc101FakeAccountDataSource(ShieldTransparentFixture.zashi(transparent = transparent)),
        )
        AutoSpendVm.setField(
            vm,
            "_chatListState",
            MutableStateFlow<ChatListState>(
                ChatListState.Success(
                    conversations = emptyList(),
                    currentUserAddress = HandshakeHarness.SELF,
                    privacyStatus =
                        PrivacyStatus(
                            poolType = PoolType.MIXED,
                            transparentBalance = Zatoshi(transparent),
                        ),
                ),
            ),
        )
        return vm
    }

    private fun planRefusal(
        vm: ChatViewModel,
        plan: Any,
        row: Boolean,
    ): String {
        val method =
            ChatViewModel::class.java.declaredMethods.firstOrNull {
                it.name == "firstMessagePlanRefusal" && it.parameterCount == 2 && it.parameterTypes[1] == Boolean::class.javaPrimitiveType
            } ?: fail("ChatViewModel.firstMessagePlanRefusal(plan, row: Boolean) does not exist")
        method.isAccessible = true
        return try {
            method.invoke(vm, plan, row) as String
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    /** A ChatSendCopy String constant whose name contains SHIELD, and the text it holds. */
    private val shieldCopies: Map<String, String> by lazy {
        ChatSendCopy::class.java.fields
            .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java && "SHIELD" in it.name }
            .associate { it.name to (it.get(null) as String) }
    }

    private fun isShieldCopy(text: String): Boolean = text in shieldCopies.values

    private fun assertShieldCopy(
        text: String,
        what: String,
    ) {
        assertTrue(isShieldCopy(text), "$what is \"$text\", not a ChatSendCopy SHIELD text (${shieldCopies.keys})")
        assertNotNull(ChatSendCopy.localizedResource(text), "$what: \"$text\" has no string resource (app-texts rule 1)")
    }

    private companion object {
        const val PEER = "usynthetictransparentonlypeer01"
        const val TYPED = "synthetic first words from a transparent-only wallet"
        const val TRANSPARENT = 100_000L
        const val ANDROID_CHAT = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/AndroidChat.kt"
        const val DIALOG_WINDOW = 6_000
    }
}
