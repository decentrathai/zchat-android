package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.usecase.GetDefaultUnifiedAddressUseCase
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2647 (high, money; money-path rule 2; regression from 1d816d39a, Fable review of round 7, finding 1). A first message
 * C in a Shielded chat: its Pay quoted KEX + message + our ZBOOT, its take wrote the ZBOOT allowance owned by row C, its
 * KEX went out and the message parked for its confirming change (parkWithConsent, ChatViewModel ~:23297: row C waits for
 * its funds). The user types D, which fails unsent. Then:
 *
 * 1. Delete C: D still needs a setup (anotherUnsentRowNeedsSetup), so nothing is withdrawn; C's waiting row is removed
 *    from the disk (~:25031) and tombstoned.
 * 2. Delete D: withdrawKexOwed -> withdrawRowsZbootQuote(peer, D) keeps the allowance, whose owner is C (~:2576).
 *
 * The allowance now stands owned by C, a row the user deleted: `owningRowDeleted("C")` answers false for a row not on disk
 * (~:2483), though C is tombstoned. The Accept of the contact's chat request counts our ZBOOT on-chain
 * (`chatRequestAcceptTransactions` 2, not 1) and the contact's KEXACK pays our ZBOOT (about 17,000 zat) for a chat whose
 * every message the user deleted.
 *
 * Wanted: after both deletes no allowance stands and the Accept counts our KEXACK only. The control deletes only D (C still
 * waits for its funds): the allowance stands for C and the Accept counts our ZBOOT.
 *
 * The state after C's take, KEX and park is seeded as those steps leave it (allowance on disk, owner row C, C waiting for
 * its funds with its accepted price; D a FAILED first message); both deletes run through the real `hideMessage`. World:
 * [ReRoutedFirstMessageChat] (Shielded, the contact's relay key unknown) with [ZbootOwnerRowStore]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AnAllowanceOfADeletedRowGoneFromTheDiskDoesNotStandTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ReRoutedFirstMessageChat.resetProcessState()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        ReRoutedFirstMessageChat.resetProcessState()
        LiveSenders.resetForTest()
    }

    @Test
    fun `deleting the allowance's parked owner row and then the other unsent row leaves no allowance standing`() =
        runBlocking {
            val chat = ParkedOwnerAndFailedRow("usynthetic2647deletecthend")
            val vm = chat.start()

            vm.hideMessage(ROW_C)
            assertFalse("fixture: the deleted waiting row C is still on disk", chat.store.rowOnDisk(ROW_C))
            assertTrue("fixture: the deleted row C has no tombstone", ROW_C in chat.deletes.tombstones)
            vm.hideMessage(ROW_D)

            val accept = ZbootOwnerRowStore.acceptTransactions(vm, chat.peer)
            assertEquals("fixture: a delete paid something", 0, chat.world.proposals())
            assertEquals(
                "after the user deleted C (the row the ZBOOT allowance was written for, parked for its confirming change) and " +
                    "then D (the other unsent first message), the allowance still stands owned by the deleted row C: the " +
                    "Accept of the contact's request counts $accept transactions (our ZBOOT on-chain included), so the " +
                    "contact's KEXACK pays about 17,000 zat for a chat whose every message was deleted (allowance on disk: " +
                    "${chat.peer in chat.world.quoted}; owner row ${chat.store.ownerRow()}, on disk " +
                    "${chat.store.rowOnDisk(chat.store.ownerRow())}; owner rows written ${chat.store.ownerRows})",
                1,
                accept,
            )
        }

    @Test
    fun `control - deleting only the other unsent row keeps the allowance of the parked row that still waits`() =
        runBlocking {
            val chat = ParkedOwnerAndFailedRow("usynthetic2647deletedonly")
            val vm = chat.start()

            vm.hideMessage(ROW_D)

            assertTrue("the parked row C is no longer on disk", chat.store.rowOnDisk(ROW_C))
            assertTrue("the allowance of the parked row C, which still waits for its funds, was withdrawn", chat.peer in chat.world.quoted)
            assertEquals("the allowance's owner row changed", ROW_C, chat.store.ownerRow())
            assertEquals(
                "the Accept of a contact whose parked first message's question quoted our ZBOOT does not count it",
                2,
                ZbootOwnerRowStore.acceptTransactions(vm, chat.peer),
            )
            assertEquals("the delete paid something", 0, chat.world.proposals())
        }

    /** The contact's chat after C's take, KEX and park, and D's failure. */
    private class ParkedOwnerAndFailedRow(
        val peer: String,
    ) {
        val world = ReRoutedFirstMessageChat(peer, consent = true)
        val store = ZbootOwnerRowStore(world)
        val deletes = DeletesKept(store.prefs)

        suspend fun start(): ChatViewModel {
            world.relaysUp()
            val vm = store.on(world.viewModel())
            PaymentHarness.setField(vm, "zchatPreferences", deletes.prefs)
            canHideMessages(vm)
            val accountKey = GetDefaultUnifiedAddressUseCase.accountKeyOf(syntheticZashiAccount())
            val at = Instant.now().toEpochMilli()
            // C's take: the allowance on disk, owned by C's row (its stored owner once the row reached the disk).
            store.prefs.setZbootQuoted(peer, true)
            store.prefs.setZbootQuotedRow(peer, ROW_C)
            // C parked for its confirming change: it waits for its funds under the total its user accepted.
            world.chat.prefs.commitPendingMessage(
                ZchatPreferences.PendingMessageData(
                    id = ROW_C,
                    text = C_TEXT,
                    timestampMillis = at,
                    peerAddress = peer,
                    isPending = true,
                    status = MessageStatus.SENDING.name,
                    sendAmountZatoshi = ChatViewModel.DEFAULT_MESSAGE_AMOUNT,
                    submitTracked = true,
                    acceptedPriceZatoshi = C_ACCEPTED,
                    acceptedAccountKey = accountKey,
                ),
            )
            // D: typed later, failed unsent.
            world.chat.prefs.commitPendingMessage(
                ZchatPreferences.PendingMessageData(
                    id = ROW_D,
                    text = D_TEXT,
                    timestampMillis = at + 1,
                    peerAddress = peer,
                    isPending = false,
                    status = MessageStatus.FAILED.name,
                    sendAmountZatoshi = ChatViewModel.DEFAULT_MESSAGE_AMOUNT,
                    submitTracked = true,
                ),
            )
            assertTrue("fixture: row C does not wait for its funds", world.chat.storedRow(ROW_C)?.waitsForFunds() == true)
            assertEquals(
                "fixture: before any delete the Accept does not count our quoted ZBOOT",
                2,
                ZbootOwnerRowStore.acceptTransactions(vm, peer),
            )
            return vm
        }
    }

    /** [inner], which keeps the tombstones and the hidden ids a Delete writes, as the real store does. */
    private class DeletesKept(
        private val inner: ZchatPreferences,
    ) {
        val tombstones: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val hidden: MutableSet<String> = ConcurrentHashMap.newKeySet()

        val prefs: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { p, method, args ->
                when (method.name) {
                    "markPendingRowDeleted" -> tombstones.add(args!![0] as String).let { true }
                    "getDeletedPendingRowIds" -> HashSet(tombstones)
                    "hideMessage" -> hidden.add(args!![0] as String).let { true }
                    "hideMessages" -> {
                        @Suppress("UNCHECKED_CAST")
                        hidden.addAll(args!![0] as Collection<String>)
                        true
                    }
                    "getHiddenMessageIds" -> HashSet(hidden)
                    "toString" -> "DeletesKept"
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.get(0)
                    else ->
                        try {
                            method.invoke(inner, *(args ?: emptyArray()))
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }
            } as ZchatPreferences
    }

    private companion object {
        const val ROW_C = "pending_2647parkedownerrowc"
        const val ROW_D = "pending_2647failedotherrowd"
        const val C_ACCEPTED = 100_000L
        const val C_TEXT = "synthetic first words parked for their change"
        const val D_TEXT = "synthetic second words that failed unsent"
    }
}
