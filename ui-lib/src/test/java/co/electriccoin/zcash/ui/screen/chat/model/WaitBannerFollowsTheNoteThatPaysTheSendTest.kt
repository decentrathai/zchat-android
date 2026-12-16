package co.electriccoin.zcash.ui.screen.chat.model

import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2955 (owner, 26 Nov, Fold): the waiting banner of a first message jumped "2 of 3" -> "0 of 3" -> "1 of 10", and its
 * minutes 1 -> 5 -> 10, while the deposit that pays the send confirmed.
 *
 * Causes at 2458ed222:
 * - the banner shows soonestConfirmationProgress over every pending receipt (ChatViewModel.computePrivacyStatus), so our
 *   own change ("2 of 3") stands in for the deposit that alone pays this send, and once it completes the banner falls
 *   to the deposit's "1 of 10" and the minutes rise;
 * - confirmationProgress clamps tip - mined + 1 at 0, so a server tip one block below a note's mined height reads
 *   "0 of 3" for a note the wallet already holds mined (its own block is confirmation 1).
 *
 * The seam the fix adds, reached by name so this compiles before it exists:
 * - PendingReceipt(minedHeight, isOwnChange, isTrusted, valueZat: Long), the Ironwood value the receipt adds;
 * - sendWaitProgress(networkHeight: Long?, receipts: Collection<PendingReceipt>, spendableZat: Long, needZat: Long):
 *   ConfirmationProgress?, top level in ConfirmationProgress.kt: the progress of the receipt whose confirmation makes
 *   the spendable value cover [needZat] (receipts counted in the order they complete).
 * Until it exists this test reads what the banner shows today (soonestConfirmationProgress), so it fails on the shown
 * figures, not on a missing name.
 */
class WaitBannerFollowsTheNoteThatPaysTheSendTest {
    private companion object {
        const val H = 3_500_000L
        const val CHANGE = 5_000L
        const val DEPOSIT = 600_000L
        const val NEED = 34_000L
    }

    /** {own change mined H-1, needs 3; deposit mined H, needs 10}; nothing spendable, the send needs 34,000. */
    private val receipts =
        listOf(
            receipt(minedHeight = H - 1, ownChange = true, valueZat = CHANGE),
            receipt(minedHeight = H, ownChange = false, valueZat = DEPOSIT),
        )

    @Test
    fun `the banner shows the deposit that pays the send, never our own change's 2 of 3`() {
        val shown = assertNotNull(banner(H), "no progress shown while the deposit confirms")
        assertTrue(
            shown.required == UNTRUSTED_CONFIRMATIONS && shown.confirmations == 1,
            "ZC-2955: the banner shows ${shown.confirmations} of ${shown.required}, not the paying deposit's 1 of 10",
        )
    }

    @Test
    fun `a server tip below a note's mined height never shows fewer confirmations than its own block`() {
        for (trusted in listOf(true, false)) {
            val atMined = assertNotNull(confirmationProgress(networkHeight = H, minedHeight = H, trusted = trusted))
            val stale = assertNotNull(confirmationProgress(networkHeight = H - 1, minedHeight = H, trusted = trusted))
            assertTrue(
                stale.confirmations >= atMined.confirmations,
                "ZC-2955: a tip below the mined height lowered the count (trusted=$trusted): " +
                    "${stale.confirmations} < ${atMined.confirmations}",
            )
        }
    }

    @Test
    fun `while blocks pass the banner's blocks and minutes never go up`() {
        var lastBlocks = Int.MAX_VALUE
        var lastMinutes = Long.MAX_VALUE
        for (tip in H until H + UNTRUSTED_CONFIRMATIONS) {
            val shown = banner(tip) ?: continue
            assertTrue(
                shown.remainingBlocks <= lastBlocks && shown.etaMinutes <= lastMinutes,
                "ZC-2955: at tip H+${tip - H} the banner rose to ${shown.remainingBlocks} blocks, ~${shown.etaMinutes} min " +
                    "(was $lastBlocks blocks, ~$lastMinutes min)",
            )
            lastBlocks = shown.remainingBlocks
            lastMinutes = shown.etaMinutes
        }
    }

    // --------------------------------------------------------------- harness

    private fun receipt(
        minedHeight: Long,
        ownChange: Boolean,
        valueZat: Long,
    ): PendingReceipt {
        val withValue =
            PendingReceipt::class.java.constructors.firstOrNull {
                !it.isSynthetic &&
                    it.parameterTypes.toList() ==
                    listOf(Long::class.javaObjectType, Boolean::class.java, Boolean::class.java, Long::class.java)
            }
        return withValue?.newInstance(minedHeight, ownChange, false, valueZat) as PendingReceipt?
            ?: PendingReceipt(minedHeight = minedHeight, isOwnChange = ownChange, isTrusted = false)
    }

    /** What the waiting banner shows at [tip]: the fix's sendWaitProgress, or today's soonestConfirmationProgress. */
    private fun banner(tip: Long): ConfirmationProgress? {
        val seam =
            Class
                .forName("co.electriccoin.zcash.ui.screen.chat.model.ConfirmationProgressKt")
                .methods
                .firstOrNull { it.name == "sendWaitProgress" && it.parameterCount == 4 && Modifier.isStatic(it.modifiers) }
                ?: return soonestConfirmationProgress(tip, receipts)
        return try {
            seam.invoke(null, tip, receipts, 0L, NEED) as ConfirmationProgress?
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }
}
