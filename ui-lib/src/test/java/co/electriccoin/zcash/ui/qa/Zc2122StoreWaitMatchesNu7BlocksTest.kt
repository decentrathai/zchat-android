package co.electriccoin.zcash.ui.qa

import co.electriccoin.zcash.ui.common.sendattempt.ChainTiming
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2122 (low; feature brief 17 Nov 2026): the store description says ZEC sent to you is spendable after 10
 * confirmations, "about 11 to 15 minutes". That was 10 blocks of 75 s. Since NU7 (mainnet, 6 Nov 2026) a block
 * takes 25 s (ChainTiming.NU7_BLOCK_SECONDS), and the app's own countdowns allow 6/5 of it (30 s): 10 x 25 s to
 * 10 x 30 s is 250 to 300 s, about 4 to 5 minutes.
 *
 * Must hold: the 10 confirmations stay; the English and Spanish store descriptions say "about 4 to 5 minutes" /
 * "unos 4 a 5 minutos" and no longer "11 to 15" / "11 a 15"; the figure follows from ChainTiming.
 */
class Zc2122StoreWaitMatchesNu7BlocksTest {
    private fun read(path: String): String =
        listOf("../$path", path).map(::File).firstOrNull { it.isFile }?.readText()
            ?: fail("$path not found from ${File(".").absolutePath}")

    @Test
    fun `the minutes follow from ten nu7 blocks`() {
        val low = 10 * ChainTiming.NU7_BLOCK_SECONDS
        val high = low * ChainTiming.DISPLAY_DRIFT_NUMERATOR / ChainTiming.DISPLAY_DRIFT_DENOMINATOR
        assertEquals(4L, low / 60, "10 NU7 blocks are about 4 minutes")
        assertEquals(5L, high / 60, "with the app's 6/5 allowance, about 5 minutes")
    }

    @Test
    fun `the english store text says about 4 to 5 minutes`() {
        val text = read("fastlane/metadata/android/en-US/full_description.txt")
        assertFalse("11 to 15" in text, "ZC-2122: the store text still says 11 to 15 minutes")
        assertTrue("after 10 confirmations (about 4 to 5 minutes)" in text, text)
    }

    @Test
    fun `the spanish store text says unos 4 a 5 minutos`() {
        val text = read("fastlane/metadata/android/es-ES/full_description.txt")
        assertFalse("11 a 15" in text, "ZC-2122: el texto de la tienda aún dice 11 a 15 minutos")
        assertTrue("tras 10 confirmaciones (unos 4 a 5 minutos)" in text, text)
    }
}
