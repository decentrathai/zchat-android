package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.QuotedChatSetup
import co.electriccoin.zcash.ui.screen.chat.model.ZBootMessage
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2217 (register; Fable's review of fix/2131-money at 3e1395f2f) — guards for the ZC-2191, ZC-2192 and ZC-2193 fixes.
 *
 * (a) A New Chat first message in Tunnel waits for its funds and owns covered legs and a quoted ZBOOT; its Delete dies
 * right after the tombstone. After the restart the first block's resumed stop (endTombstonedWaitingRow) writes the setup
 * mark, the ZBOOT withdraw and the covered-leg withdraw, and none of the commits is saved (each changes the live value
 * only, as a SharedPreferences commit() that fails does). Wanted: the row stays waiting and unpaid; at the next block the
 * writes are saved, and only then does the row end; nothing is paid, through further blocks and a chat open.
 *
 * (b) The same broken Delete with the seeded legs and ZBOOT quote; after the restart the user starts New Chat to the same
 * contact while the funds still confirm and taps Pay (the ZC-2193 lift of the setup mark). Wanted: once funded, exactly the
 * new message is paid, at most one KEX, the whole spend within the new question's accepted total, and nothing for the
 * deleted row (it stays unsent).
 *
 * Real ZchatComposeVM and ChatViewModel over [OneDecisionWorld], [Tombstones] and [ProcessDeath]; in (a) the setup mark, the
 * ZBOOT quote and the covered legs are held in two layers ([DurableMarks], as AnUnsavedZbootWithdrawalIsWrittenAgainByEveryLookTest
 * holds the quote). Every address, key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TombstonedRowWithdrawIsSavedBeforeItEndsTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val STORE_MARK_ROW_DELETED = "markPendingRowDeleted"
        const val BLOCKS = 3
        const val LEG = 17_000L
        const val SECOND_WORDS = "synthetic second first words"
        const val KEX = "KEX"
        const val ZBOOT = "ZBOOT"
        const val MESSAGE = "message"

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
    fun `a - a tombstoned waiting row whose withdraw is not saved keeps waiting unpaid and ends once a block saves it`() =
        runBlocking {
            val world = waitingTunnelFirstMessage()
            val rowId = world.funds.row()!!.id
            val marks = DurableMarks().apply { seed(world.peer) }
            val tombs = Tombstones()
            val vm = world.chatScreen().overTombstones(tombs).overDurableMarks(marks)
            dieAfterTheTombstone(world, vm, rowId, tombs)
            val fresh = coldStart(world, vm, tombs, marks)
            world.fundsConfirmed()

            marks.commitsFail = true
            world.funds.block(fresh)
            world.funds.paymentsSettled()
            marks.commitsFail = false
            assertTrue("fixture: the resumed stop wrote nothing", marks.failedWrites > 0)
            assertTrue(
                "the row ended although its withdraw was not saved (disk: ${marks.describeDisk(world.peer)})",
                world.funds.isWaiting(rowId),
            )
            assertEquals("a block paid for the tombstoned row", 0, world.submits())

            world.funds.block(fresh)
            world.funds.paymentsSettled()
            assertFalse(
                "the row still waits after a block whose withdraw writes were saved (disk: ${marks.describeDisk(world.peer)})",
                world.funds.isWaiting(rowId),
            )
            assertTrue("the setup withdraw is not on disk", world.peer in marks.diskWithdrawn)
            assertFalse("the quoted ZBOOT is still on disk", world.peer in marks.diskQuoted)
            assertNull("the covered legs are still on disk", marks.diskLegs[world.peer])

            repeat(BLOCKS) {
                world.funds.block(fresh)
                world.funds.paymentsSettled()
            }
            world.openChat(fresh)
            world.funds.paymentsSettled()
            assertEquals("a block or a chat open paid for the deleted row (paid: ${kinds(world)})", 0, world.submits())
        }

    @Test
    fun `b - after a broken delete with legs and a ZBOOT quote, a new chat pays exactly its own message within its price`() =
        runBlocking {
            val world = waitingTunnelFirstMessage()
            val deletedId = world.funds.row()!!.id
            world.store.setQuotedChatSetup(world.peer, QuotedChatSetup(kex = LEG, zboot = LEG).encode())
            world.store.setZbootQuoted(world.peer, true)
            val tombs = Tombstones()
            val vm = world.chatScreen().overTombstones(tombs)
            dieAfterTheTombstone(world, vm, deletedId, tombs)
            val fresh = coldStart(world, vm, tombs, null)

            world.fundsStillConfirming()
            world.navigation.commands.clear()
            val form = world.newChatIn(ConversationMode.TUNNEL, SECOND_WORDS)
            world.tap(form)
            world.pay(form)
            val newRow = rows(world).firstOrNull { it.id != deletedId && it.acceptedPriceZatoshi != null }
            assertNotNull("fixture: the new Pay saved no waiting row", newRow)
            val accepted = newRow!!.acceptedPriceZatoshi!!
            assertEquals("fixture: the new Pay paid while the funds confirm", 0, world.submits())

            world.fundsConfirmed()
            repeat(BLOCKS) {
                world.funds.block(fresh)
                world.funds.paymentsSettled()
            }
            val paid = kinds(world)
            val spent =
                world.wallet.paid
                    .toList()
                    .sumOf { it.second }
            val deleted = rows(world).firstOrNull { it.id == deletedId }
            val sent = rows(world).firstOrNull { it.id == newRow.id }
            val state =
                "paid: $paid, spent $spent of $accepted accepted; deleted row: " +
                    "${deleted?.let { "${it.status}, pending ${it.isPending}, txids ${it.submittedTxIds.size}" }}; new row: " +
                    "${sent?.let { "${it.status}, pending ${it.isPending}, txids ${it.submittedTxIds.size}" }}"
            assertEquals("the new message was not paid exactly once ($state)", 1, paid.count { it == MESSAGE })
            assertTrue("more than one KEX was paid ($state)", paid.count { it == KEX } <= 1)
            assertEquals("a ZBOOT was paid before the contact answered ($state)", 0, paid.count { it == ZBOOT })
            assertTrue("the spend went beyond the new question's accepted total ($state)", spent <= accepted)
            assertTrue(
                "the deleted row was submitted ($state)",
                deleted == null || deleted.submittedTxIds.isEmpty(),
            )
            assertTrue(
                "the deleted row stands as waiting again ($state)",
                deleted == null || !deleted.isPending || deleted.status == MessageStatus.FAILED.name,
            )
        }

    /** New Chat in Tunnel, Pay while the funds confirm: a `pending_` row with its accepted price, nothing paid. */
    private suspend fun waitingTunnelFirstMessage(): OneDecisionWorld {
        val world = OneDecisionWorld()
        world.memory.answers["getQuotedChatSetupPeers"] = setOf(world.peer)
        world.fundsStillConfirming()
        val form = world.newChatIn(ConversationMode.TUNNEL)
        world.tap(form)
        world.pay(form)
        val row = world.funds.row()
        assertNotNull("fixture: Pay saved no waiting row", row)
        assertNotNull("fixture: the waiting row has no accepted price", row!!.acceptedPriceZatoshi)
        assertEquals("fixture: Pay paid while the funds confirm", 0, world.submits())
        return world
    }

    private fun dieAfterTheTombstone(
        world: OneDecisionWorld,
        vm: ChatViewModel,
        rowId: String,
        tombs: Tombstones,
    ) {
        val death = ProcessDeath().apply { dieAfter += STORE_MARK_ROW_DELETED }
        vm.overProcessDeath(death)
        runCatching { vm.hideMessage(rowId) }
        assertTrue("fixture: the delete did not reach its tombstone", death.died)
        assertTrue("fixture: the tombstone was not written", rowId in tombs.ids)
        assertTrue("fixture: the row is not on disk waiting after the death", world.funds.isWaiting(rowId))
    }

    private suspend fun coldStart(
        world: OneDecisionWorld,
        old: ChatViewModel,
        tombs: Tombstones,
        marks: DurableMarks?,
    ): ChatViewModel {
        marks?.restart()
        val after = world.funds.restart(old)
        forgetProcessZbootMemory()
        PaymentHarness.setField(after, "zchatPreferences", world.store)
        PaymentHarness.setField(after, "accountDataSource", world.accounts)
        canHideMessages(after)
        after.overTombstones(tombs)
        return if (marks == null) after else after.overDurableMarks(marks)
    }

    private fun rows(world: OneDecisionWorld): List<ZchatPreferences.PendingMessageData> =
        world.chat.prefs
            .getPendingMessages()
            .filter { it.peerAddress == world.peer && it.isOutgoing }

    /** What each submit paid for, in order: a KEX, a ZBOOT, or a message. */
    private fun kinds(world: OneDecisionWorld): List<String> =
        world.wallet.paid.toList().map { (uri, _) ->
            val memos = memosOf(uri)
            when {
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

    /**
     * The setup-withdrawn mark, the quoted ZBOOT and the covered legs as the conversation-mode file keeps them: the live
     * layer is what this process reads, the disk what the next one will. While [commitsFail], a write changes the live
     * value and answers "not saved"; the disk keeps what it had.
     */
    private class DurableMarks {
        private val liveWithdrawn: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val diskWithdrawn: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val liveQuoted: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val diskQuoted: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val liveLegs = ConcurrentHashMap<String, String>()
        val diskLegs = ConcurrentHashMap<String, String>()

        @Volatile var commitsFail = false

        @Volatile var failedWrites = 0

        fun seed(peer: String) {
            val legs = QuotedChatSetup(kex = LEG, zboot = LEG).encode()
            liveLegs[peer] = legs
            diskLegs[peer] = legs
            liveQuoted += peer
            diskQuoted += peer
        }

        fun restart() {
            liveWithdrawn.clear()
            liveWithdrawn += diskWithdrawn
            liveQuoted.clear()
            liveQuoted += diskQuoted
            liveLegs.clear()
            liveLegs += diskLegs
        }

        fun describeDisk(peer: String): String =
            "withdrawn ${peer in diskWithdrawn}, ZBOOT quoted ${peer in diskQuoted}, legs ${diskLegs[peer]}"

        private fun commit(change: (live: Boolean) -> Unit): Boolean {
            change(true)
            if (commitsFail) {
                failedWrites++
                return false
            }
            change(false)
            return true
        }

        fun setWithdrawn(
            peer: String,
            on: Boolean,
        ) = commit { live ->
            val set = if (live) liveWithdrawn else diskWithdrawn
            if (on) set += peer else set -= peer
        }

        fun setQuoted(
            peer: String,
            on: Boolean,
        ) = commit { live ->
            val set = if (live) liveQuoted else diskQuoted
            if (on) set += peer else set -= peer
        }

        fun setLegs(
            peer: String,
            encoded: String?,
        ) = commit { live ->
            val map = if (live) liveLegs else diskLegs
            if (encoded == null) map.remove(peer) else map[peer] = encoded
        }

        fun isWithdrawn(peer: String) = peer in liveWithdrawn

        fun isQuoted(peer: String) = peer in liveQuoted

        fun legs(peer: String): String? = liveLegs[peer]

        fun legPeers(): Set<String> = liveLegs.keys.toSet()
    }

    private fun ChatViewModel.overDurableMarks(marks: DurableMarks): ChatViewModel {
        val inner = storeOf(this)
        val wrapped =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { _, method, args ->
                fun peer() = args!![0] as String
                when (method.name) {
                    "isAutomaticSetupWithdrawn" -> marks.isWithdrawn(peer())
                    "setAutomaticSetupWithdrawn" -> marks.setWithdrawn(peer(), args!![1] as Boolean)
                    "isZbootQuoted" -> marks.isQuoted(peer())
                    "setZbootQuoted" -> marks.setQuoted(peer(), args!![1] as Boolean)
                    "getQuotedChatSetup" -> marks.legs(peer())
                    "setQuotedChatSetup" -> marks.setLegs(peer(), args!![1] as String?)
                    "getQuotedChatSetupPeers" -> marks.legPeers()
                    else ->
                        try {
                            method.invoke(inner, *(args ?: emptyArray()))
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }
            } as ZchatPreferences
        PaymentHarness.setField(this, "zchatPreferences", wrapped)
        return this
    }
}
