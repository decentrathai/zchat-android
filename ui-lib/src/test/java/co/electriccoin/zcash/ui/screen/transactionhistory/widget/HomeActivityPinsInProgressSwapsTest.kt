package co.electriccoin.zcash.ui.screen.transactionhistory.widget

import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.TransactionId
import cash.z.ecc.android.sdk.model.TransactionOverview
import cash.z.ecc.android.sdk.model.TransactionState
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.model.Zip318Kind
import co.electriccoin.zcash.ui.common.model.DynamicSimpleSwapAsset
import co.electriccoin.zcash.ui.common.model.SwapBlockchain
import co.electriccoin.zcash.ui.common.model.SwapMode
import co.electriccoin.zcash.ui.common.model.SwapStatus
import co.electriccoin.zcash.ui.common.model.ZecSimpleSwapAsset
import co.electriccoin.zcash.ui.common.repository.ReceiveTransaction
import co.electriccoin.zcash.ui.common.repository.SendTransaction
import co.electriccoin.zcash.ui.common.repository.TransactionMetadata
import co.electriccoin.zcash.ui.common.repository.TransactionSwapMetadata
import co.electriccoin.zcash.ui.common.usecase.ActivityData
import co.electriccoin.zcash.ui.design.util.imageRes
import co.electriccoin.zcash.ui.design.util.stringRes
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.math.BigDecimal
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2800 (owner test 24 Nov, O13; Fable plan critique change 15): wallet home's Activity shows the newest 5 items
 * (ActivityWidgetVM, MAX_TRANSACTION_COUNT), so a run of chat handshakes pushes an in-progress swap off home, and a swap's
 * status refreshes only while its row is displayed (ActivityWidgetVM.onActivityDisplayed).
 *
 * Rule: in-progress swaps are pinned first, newest first, at most 2; then the newest other items fill the list to 5.
 * Terminal swap states (SwapStatus.isTerminal: SUCCESS, REFUNDED, FAILED, EXPIRED) are never pinned; in-progress ones
 * (PENDING, PROCESSING, INCOMPLETE_DEPOSIT) are. A swap is either an into-ZEC swap (ActivityData.BySwap) or a ZEC send
 * with swap metadata (ActivityData.ByTransaction), the two kinds UpdateSwapActivityMetadataUseCase refreshes.
 *
 * The selection is a pure function reached BY NAME so this test compiles at the RED commit:
 * `HomeActivitySelection.select(activities: List<ActivityData>): List<ActivityData>` in this package, given the list
 * newest first as GetActivitiesUseCase emits it. ActivityWidgetVM must show what it returns.
 */
class HomeActivityPinsInProgressSwapsTest {
    @Test
    fun an_in_progress_swap_older_than_six_items_is_still_on_home() {
        val receives = (1..6).map { receive(it) }
        val swap = intoZecSwap("swap-a", SwapStatus.PENDING, ageMinutes = 100)
        val shown = select(receives + swap)
        assertEquals(listOf("swap-a", "r1", "r2", "r3", "r4"), labels(shown), "the in-progress swap was pushed off home")
    }

    @Test
    fun at_most_two_in_progress_swaps_are_pinned() {
        val receives = (1..6).map { receive(it) }
        val swaps =
            listOf(
                intoZecSwap("swap-a", SwapStatus.PENDING, ageMinutes = 100),
                intoZecSwap("swap-b", SwapStatus.PROCESSING, ageMinutes = 110),
                intoZecSwap("swap-c", SwapStatus.INCOMPLETE_DEPOSIT, ageMinutes = 120),
            )
        val shown = select(receives + swaps)
        assertEquals(listOf("swap-a", "swap-b", "r1", "r2", "r3"), labels(shown), "more than two swaps pinned, or the wrong two")
    }

    @Test
    fun no_terminal_swap_is_pinned() {
        for (status in listOf(SwapStatus.SUCCESS, SwapStatus.REFUNDED, SwapStatus.FAILED, SwapStatus.EXPIRED)) {
            assertTrue(status.isTerminal, "$status is expected to be terminal")
            val receives = (1..6).map { receive(it) }
            val shown = select(receives + intoZecSwap("swap-done", status, ageMinutes = 100))
            assertEquals(listOf("r1", "r2", "r3", "r4", "r5"), labels(shown), "a $status swap was pinned on home")
        }
    }

    @Test
    fun every_in_progress_state_is_pinned() {
        for (status in listOf(SwapStatus.PENDING, SwapStatus.PROCESSING, SwapStatus.INCOMPLETE_DEPOSIT)) {
            assertFalse(status.isTerminal, "$status is expected to be in progress")
            val receives = (1..6).map { receive(it) }
            val shown = select(receives + intoZecSwap("swap-a", status, ageMinutes = 100))
            assertEquals("swap-a", labels(shown).firstOrNull(), "a $status swap was not pinned on home")
            assertEquals(MAX_SHOWN, shown.size)
        }
    }

    @Test
    fun an_in_progress_swap_from_zec_is_pinned_too() {
        val receives = (1..6).map { receive(it) }
        val shown = select(receives + swapFromZec(7, SwapStatus.PROCESSING))
        assertEquals(listOf("s7", "r1", "r2", "r3", "r4"), labels(shown), "a ZEC-to-other swap in progress was pushed off home")
    }

    @Test
    fun a_pinned_swap_is_shown_once() {
        val items = listOf(receive(1), intoZecSwap("swap-a", SwapStatus.PENDING, ageMinutes = 2)) + (3..7).map { receive(it) }
        val shown = select(items)
        assertEquals(listOf("swap-a", "r1", "r3", "r4", "r5"), labels(shown), "a pinned swap appears twice or the fill is wrong")
    }

    @Test
    fun without_swaps_home_shows_the_newest_five() {
        val shown = select((1..7).map { receive(it) })
        assertEquals(listOf("r1", "r2", "r3", "r4", "r5"), labels(shown))
        assertEquals(listOf("r1", "r2"), labels(select((1..2).map { receive(it) })))
    }

    @Test
    fun the_widget_shows_the_selection() {
        val vm = ChatResourceText.source(ACTIVITY_WIDGET_VM)
        assertTrue(
            "HomeActivitySelection.select(" in vm,
            "ZC-2800: ActivityWidgetVM still shows the newest $MAX_SHOWN only (take(MAX_TRANSACTION_COUNT)), no swap is pinned",
        )
    }

    // ---- fixtures (made-up ids and deposit addresses) ----

    private val labelOf = HashMap<ActivityData, String>()

    private fun labels(items: List<ActivityData>): List<String> = items.map { labelOf[it] ?: "?" }

    private fun receive(n: Int): ActivityData {
        val at = BASE.minusSeconds(n * 60L)
        val tx =
            ReceiveTransaction.Success(
                id = txId(n),
                amount = Zatoshi(AMOUNT),
                timestamp = at,
                memoCount = 0,
                transactionOutputs = emptyList(),
                overview = overview(n, at),
                recipient = null,
            )
        return ActivityData.ByTransaction(tx, metadata(null)).also { labelOf[it] = "r$n" }
    }

    private fun swapFromZec(
        n: Int,
        status: SwapStatus,
    ): ActivityData {
        val at = BASE.minusSeconds(n * 60L)
        val tx =
            SendTransaction.Success(
                id = txId(n),
                amount = Zatoshi(AMOUNT),
                timestamp = at,
                memoCount = 0,
                fee = Zatoshi(FEE),
                transactionOutputs = emptyList(),
                overview = overview(n, at),
                recipient = null,
            )
        val swap = swapMetadata("swap-from-zec-$n", status, at, fromZec = true)
        return ActivityData.ByTransaction(tx, metadata(swap)).also { labelOf[it] = "s$n" }
    }

    private fun intoZecSwap(
        label: String,
        status: SwapStatus,
        ageMinutes: Long,
    ): ActivityData =
        ActivityData
            .BySwap(swapMetadata("deposit-$label", status, BASE.minusSeconds(ageMinutes * 60L), fromZec = false))
            .also { labelOf[it] = label }

    private fun metadata(swap: TransactionSwapMetadata?) =
        TransactionMetadata(isBookmarked = false, isRead = true, note = null, swapMetadata = swap)

    private fun swapMetadata(
        depositAddress: String,
        status: SwapStatus,
        at: Instant,
        fromZec: Boolean,
    ): TransactionSwapMetadata {
        val zec = ZecSimpleSwapAsset("ZEC", stringRes("Zcash"), imageRes("zec"), SwapBlockchain("zec", stringRes("Zcash"), imageRes("zec")))
        val eth = SwapBlockchain("eth", stringRes("Ethereum"), imageRes("eth"))
        val other = DynamicSimpleSwapAsset("USDC", stringRes("USDC"), imageRes("usdc"), eth)
        return TransactionSwapMetadata(
            depositAddress = depositAddress,
            provider = "near",
            totalFees = Zatoshi(FEE),
            totalFeesUsd = BigDecimal.ZERO,
            lastUpdated = at,
            origin = if (fromZec) zec else other,
            destination = if (fromZec) other else zec,
            mode = SwapMode.EXACT_INPUT,
            status = status,
            amountOutFormatted = BigDecimal.ONE,
        )
    }

    private fun txId(n: Int) = TransactionId.new("%064x".format(0x2800_0000L + n))

    private fun overview(
        n: Int,
        at: Instant,
    ): TransactionOverview =
        TransactionOverview(
            txId(n),
            BlockHeight.new(MINED + n),
            BlockHeight.new(MINED + n + 40),
            null,
            null,
            false,
            Zatoshi(AMOUNT),
            Zatoshi(AMOUNT),
            Zatoshi(0),
            Zatoshi(0),
            false,
            0,
            1,
            0,
            at.epochSecond,
            TransactionState.Confirmed,
            false,
            1,
            Zatoshi(0),
            true,
            Zip318Kind.NOT_CLASSIFIED,
        )

    @Suppress("UNCHECKED_CAST")
    private fun select(activities: List<ActivityData>): List<ActivityData> {
        val owner =
            try {
                Class.forName("co.electriccoin.zcash.ui.screen.transactionhistory.widget.HomeActivitySelection")
            } catch (e: ClassNotFoundException) {
                fail("ZC-2800: no HomeActivitySelection, home shows a fixed newest 5 and pins no in-progress swap ($e)")
            }
        val method =
            owner.methods.firstOrNull { it.name == "select" && it.parameterCount == 1 }
                ?: fail("ZC-2800: HomeActivitySelection has no select(activities)")
        val instance = runCatching { owner.getField("INSTANCE").get(null) }.getOrNull()
        return try {
            method.invoke(instance, activities) as List<ActivityData>
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private companion object {
        const val MAX_SHOWN = 5
        const val AMOUNT = 10_000L
        const val FEE = 10_000L
        const val MINED = 3_500_000L
        val BASE: Instant = Instant.parse("2026-11-24T12:00:00Z")
        const val ACTIVITY_WIDGET_VM =
            "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/transactionhistory/widget/ActivityWidgetVM.kt"
    }
}
