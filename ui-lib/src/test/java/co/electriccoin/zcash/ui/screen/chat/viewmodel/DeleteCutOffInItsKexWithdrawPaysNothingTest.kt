package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import kotlinx.coroutines.CancellationException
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2112 (Fable money review of fix/2131-money, 17 Nov 2026; money-path rule 2) — a first message to a new contact waits
 * for its funds; it was resumed once, which wrote the KEX owed for it (nothing paid). The user deletes it. hideMessage runs
 * cancelKexOwedOnlyFor first and hides the row only after it returns; since ZC-2001 that withdraws the owed KEX (the mark's
 * clear is its first write) before the row's removal. When the process dies right after that first withdraw write, the
 * mark is gone, the row is still on disk and nothing hid it. After the restart the block's resumeFundsWaitRows finds a
 * waiting row that is not hidden and sends it: the user's deleted message is paid (and, with the mark gone, without its KEX).
 *
 * Wanted: after the restart and two blocks (the funds now spendable) no submit of any kind for that row. Control: with no
 * delete the same restart and blocks pay the waiting message (the blocks of this fixture do pay). The store's hidden list
 * survives the restart ([StoreFaults.hidden] stands for the disk). Real ChatViewModel send, delete and block tick over
 * [FundsConfirmingChat]; every address, key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeleteCutOffInItsKexWithdrawPaysNothingTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc2112withdrawdeath01"
        const val TYPED = "synthetic waiting first words, deleted as the process dies"
    }

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        LiveSenders.resetForTest()
    }

    @Test
    fun `control - with no delete a block after the restart pays the waiting first message`() =
        runBlocking {
            val faults = StoreFaults()
            val (world, vm, _) = waitingFirstMessageOwingKex(PEER, TYPED, faults)
            val fresh = world.restart(vm).also(::canHideMessages).overStore(faults)
            world.plan = "Fundable"
            world.block(fresh)
            assertTrue(
                "fixture: a block did not pay the waiting first message (${world.seam.submits.get()} submits)",
                PaymentHarness.eventually(FundsConfirmingChat.SETTLE_MS) { world.seam.submits.get() >= 1 },
            )
        }

    @Test
    fun `a process death right after the delete's first owed-KEX withdraw write pays nothing for the deleted row`() =
        runBlocking {
            val faults = StoreFaults()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, TYPED, faults)
            val death = ProcessDeath().apply { dieAfter += STORE_SET_KEX_OWED }
            vm.overProcessDeath(death)
            // The kill: the call never returns in the dying process, so what it throws there goes nowhere.
            runCatching { vm.hideMessage(rowId) }
            assertTrue("fixture: the delete did not reach the owed-KEX withdraw", death.died)
            assertFalse("fixture: the death came before the withdraw cleared the mark", PEER in world.chat.kexOwed)
            assertNotNull("fixture: the row's removal ran before the withdraw", world.row())
            val fresh = world.restart(vm).also(::canHideMessages).overStore(faults)
            world.plan = "Fundable"
            repeat(BLOCKS_AFTER_DELETE) {
                world.block(fresh)
                world.paymentsSettled()
            }
            assertEquals(
                "a block paid for a first message the user deleted: the delete died after its owed-KEX withdraw and before " +
                    "the row was hidden or removed (hidden on disk: ${rowId in faults.hidden}; " +
                    "paid: ${world.funds.paid.map { it.second }})",
                0,
                world.seam.submits.get(),
            )
        }
}

internal const val STORE_SET_KEX_OWED = "setKexOwed"
internal const val BLOCKS_AFTER_DELETE = 2

/**
 * ZC-2112, ZC-2113: a store write that commits and then the process dies: every later store call of that process is lost
 * (and ends its coroutine as cancelled, as ZC-2084 contains it, so nothing leaks into the next test of the JVM).
 */
internal class ProcessDeath {
    val dieAfter: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile var died: Boolean = false
}

internal fun ChatViewModel.overProcessDeath(death: ProcessDeath): ChatViewModel {
    val inner = storeOf(this)
    val wrapped =
        Proxy.newProxyInstance(
            ZchatPreferences::class.java.classLoader,
            arrayOf(ZchatPreferences::class.java),
        ) { _, method, args ->
            if (death.died) throw CancellationException("synthetic process death: ${method.name} never ran")
            val result =
                try {
                    method.invoke(inner, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            if (method.name in death.dieAfter) {
                death.died = true
                throw IllegalStateException("synthetic process death right after ${method.name}")
            }
            result
        } as ZchatPreferences
    PaymentHarness.setField(this, "zchatPreferences", wrapped)
    return this
}

/**
 * ZC-2001's state, with [faults] over every screen (its hidden list is the disk's, kept across restarts): a first message
 * accepted while its funds confirm is resumed at a block, its send writes the owed mark and the process is killed right
 * after that write (nothing paid). The returned screen is the new process's, the row is waiting and the mark is on disk.
 */
internal suspend fun waitingFirstMessageOwingKex(
    peer: String,
    typed: String,
    faults: StoreFaults,
): Triple<FundsConfirmingChat, ChatViewModel, String> {
    val world = FundsConfirmingChat(peer)
    val vm = world.screen().also(::canHideMessages).overStore(faults)
    val row = world.acceptWhileConfirming(vm, typed)
    assertEquals("fixture: the waiting Pay paid something", 0, world.seam.submits.get())
    val killed = ProcessDeath().apply { dieAfter += STORE_SET_KEX_OWED }
    vm.overProcessDeath(killed)
    world.plan = "Fundable"
    world.block(vm)
    assertTrue(
        "fixture: the resumed send did not write the owed mark",
        PaymentHarness.eventually(FundsConfirmingChat.SETTLE_MS) { killed.died },
    )
    assertTrue("fixture: the owed mark is not on disk", peer in world.chat.kexOwed)
    world.plan = "WaitForFunds"
    val fresh = world.restart(vm).also(::canHideMessages).overStore(faults)
    assertTrue("fixture: after the restart the row is not waiting (${world.row()?.status})", world.isWaiting(row.id))
    assertTrue("fixture: after the restart the owed mark is gone", peer in world.chat.kexOwed)
    assertEquals("fixture: something was paid before the delete", 0, world.seam.submits.get())
    return Triple(world, fresh, row.id)
}
