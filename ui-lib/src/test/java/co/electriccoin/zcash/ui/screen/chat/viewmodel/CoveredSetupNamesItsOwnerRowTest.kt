package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.usecase.GetDefaultUnifiedAddressUseCase
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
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
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Collections

/**
 * ZC-2216 Rev 2, R4 test 2 and the R1 writer table — EXPECTS THE IMPLEMENTER'S API. The covered legs and the ZBOOT
 * allowance name the row they were quoted for:
 * - legs: the 5th field of the QuotedChatSetup record, `kex|message|zboot|account|ownerRow`, with `account` the account
 *   that paid, kept beside `ownerRow` (R1 as amended for ZC-2231: the account stays beside the owner);
 * - allowance: `setZbootQuotedRow(peer, rowId)`, written after `setZbootQuotedAccount` and before `setZbootQuoted(true)`
 *   (the accepted grant order, R1).
 *
 * Neither exists at 332fed35f, so this is pinned on what the store receives: the encoded record (a String) and the store
 * calls by method name (a proxy over ZchatPreferences sees `setZbootQuotedRow` once the interface has it). Both compile
 * without the API and fail because no owner is written.
 * - 2a: the Retry Pay of a stopped row (CVM:19391) writes legs owned by that row (`failed.id`).
 * - 2b: an in-chat (Shielded) first message taken from waiting (takeUnsentZbootQuote, CVM:21381) grants the allowance owned by
 *   its row (`pendingId`), in the grant order.
 * Not pinned here: the owner surviving the leg and allowance use-up and restore (CVM:15406-15417, 5946-5969, 15789); no
 * fixture in this suite reaches a use-up followed by a restore for a row that is not deleted.
 *
 * Every address, key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoveredSetupNamesItsOwnerRowTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        forgetProcessZbootMemory()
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

    @Test
    fun `2a - the Retry Pay of a stopped row writes covered legs that name that row`() =
        runBlocking {
            val world = OneDecisionWorld(peer = SyntheticUnifiedAddress.mainnet(seed = PEER_SEED))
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
                "fixture: Pay stored no covered legs",
                PaymentHarness.eventually(FundsConfirmingChat.SETTLE_MS) { world.store.getQuotedChatSetup(world.peer) != null },
            )
            world.funds.paymentsSettled()
            val stored = world.store.getQuotedChatSetup(world.peer)!!
            val parts = stored.split("|")
            assertEquals("the Retry Pay's covered legs name no owner row (stored: ${redact(stored)})", 5, parts.size)
            assertEquals("the covered legs name another owner than the retried row", row.id, parts[4])
            // ZC-2231 (design Rev 2 R1 amended, Fable/GPT): the account that paid stays beside the owner row.
            assertEquals(
                "the covered legs beside an owner row do not keep the account that paid (field 4: " +
                    "${if (parts[3].isEmpty()) "empty" else "another account"})",
                GetDefaultUnifiedAddressUseCase.accountKeyOf(world.accounts.account.value),
                parts[3],
            )
        }

    @Test
    fun `2b - an in-chat first message grants its ZBOOT allowance owned by its row, in the grant order`() =
        runBlocking {
            val world = OneDecisionWorld(peer = SyntheticUnifiedAddress.mainnet(seed = PEER_SEED))
            world.memory.answers["getQuotedChatSetupPeers"] = setOf(world.peer)
            val vm = world.chatScreen()
            val calls = Collections.synchronizedList(mutableListOf<Pair<String, List<Any?>>>())
            vm.recordingStoreCalls(calls, setOf("setZbootQuotedAccount", "setZbootQuotedRow", "setZbootQuoted"))
            val row = world.funds.acceptWhileConfirming(vm, OneDecisionWorld.FIRST_WORDS)
            world.fundsConfirmed()
            repeat(2) {
                world.funds.block(vm)
                world.funds.paymentsSettled()
            }
            val grants = calls.toList().filter { (name, args) -> args.firstOrNull() == world.peer }
            val names = grants.map { it.first }
            val granted = grants.indexOfFirst { it.first == "setZbootQuoted" && it.second.getOrNull(1) == true }
            assertTrue("fixture: no ZBOOT allowance was granted (calls: $names)", granted >= 0)
            val rowWrite = grants.indexOfFirst { it.first == "setZbootQuotedRow" }
            assertTrue("the allowance was granted with no owner row written (calls: $names)", rowWrite >= 0)
            assertEquals("the allowance names another owner than the first message's row", row.id, grants[rowWrite].second.getOrNull(1))
            assertTrue("the owner row was written after the allowance was granted (calls: $names)", rowWrite < granted)
            val account = grants.indexOfFirst { it.first == "setZbootQuotedAccount" }
            assertTrue("the owner row was written before the account (calls: $names)", account < 0 || account < rowWrite)
        }

    /** The record's legs and owner only, never its account key. */
    private fun redact(stored: String): String =
        stored
            .split("|")
            .mapIndexed { i, part -> if (i == 3 && part.isNotEmpty()) "<account>" else part }
            .joinToString("|")

    /** [this] screen's store with every call named in [names] recorded (name and arguments) before it runs. */
    private fun ChatViewModel.recordingStoreCalls(
        calls: MutableList<Pair<String, List<Any?>>>,
        names: Set<String>,
    ) {
        val inner = storeOf(this)
        val wrapped =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { _, method, args ->
                if (method.name in names) calls += method.name to args?.toList().orEmpty()
                try {
                    method.invoke(inner, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            } as ZchatPreferences
        PaymentHarness.setField(this, "zchatPreferences", wrapped)
    }

    private companion object {
        const val FEE_ABOVE_THE_TOTAL = 100_000L
        const val HIGHER_FEE = 30_000L
        const val PEER_SEED = 22_164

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
