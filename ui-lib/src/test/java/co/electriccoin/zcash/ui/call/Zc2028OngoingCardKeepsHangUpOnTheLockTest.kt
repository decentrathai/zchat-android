package co.electriccoin.zcash.ui.call

import co.electriccoin.zcash.ui.call.CallSourceBlocks.NOTIFICATIONS
import co.electriccoin.zcash.ui.call.CallSourceBlocks.block
import co.electriccoin.zcash.ui.call.CallSourceBlocks.source
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ZC-2028 (medium; device round 3b of 2.13.0, 17 Nov 2026, 3/3 calls on the HONOR): a call answered on the locked
 * HONOR shows the ongoing "On call" card over the lock screen without its Hang up (the action is there once unlocked),
 * so the microphone stays live until the other side hangs up or the phone is unlocked.
 *
 * Cause in our code: showOngoing never sets the card's visibility, so it posts with the default VISIBILITY_PRIVATE. On
 * a secure lock screen a private notification is shown redacted (its public version, or a stub without actions when
 * there is none), and the ongoing channel's lockscreenVisibility = PUBLIC does not lift it: Android does not let an app
 * raise a channel's lock-screen visibility, only the user can.
 *
 * Wanted: the ongoing card is CallStyle.forOngoingCall with the CallActionReceiver hang-up broadcast, category CALL,
 * ongoing, and visible in full on the lock screen: `.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)`, or a
 * `.setPublicVersion(` that itself carries the forOngoingCall style with the same hang-up.
 *
 * At RED the category, ongoing flag and CallStyle hang-up are there; the visibility is missing.
 */
class Zc2028OngoingCardKeepsHangUpOnTheLockTest {
    private val show by lazy { block(source(NOTIFICATIONS), "showOngoing", "    ") }

    @Test
    fun `the ongoing card is a call card with its hang-up broadcast`() {
        assertTrue("CallStyle.forOngoingCall(caller, hangUp)" in show, "ZC-2028: CallStyle.forOngoingCall with hangUp")
        assertTrue(
            "receiverPendingIntent(CallActionReceiver.ACTION_HANG_UP" in show,
            "ZC-2028: the hang-up is the receiver broadcast, sent without an unlock",
        )
        assertTrue(".setCategory(NotificationCompat.CATEGORY_CALL)" in show, "ZC-2028: category CALL")
        assertTrue(".setOngoing(true)" in show, "ZC-2028: the card is ongoing")
    }

    @Test
    fun `the ongoing card keeps its Hang up on the lock screen`() {
        val public = ".setVisibility(NotificationCompat.VISIBILITY_PUBLIC)" in show
        val publicVersion = show.substringAfter(".setPublicVersion(", missingDelimiterValue = "")
        val publicVersionKeepsHangUp = "CallStyle.forOngoingCall(" in publicVersion && "hangUp" in publicVersion
        assertTrue(
            public || publicVersionKeepsHangUp,
            "ZC-2028: the ongoing card posts as VISIBILITY_PRIVATE (the default): the lock screen shows it redacted " +
                "without Hang up; set VISIBILITY_PUBLIC or a public version that keeps the hang-up action",
        )
        assertTrue(
            ".setVisibility(NotificationCompat.VISIBILITY_SECRET)" !in show,
            "ZC-2028: the ongoing card is never hidden on the lock screen",
        )
    }
}
