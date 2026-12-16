package co.electriccoin.zcash.ui.screen.pay

import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2359 (owner W-221, 20 Nov 2026: the official NEAR Intents logo wherever it fits in the swap flows, with little
 * text). The Swap screen ends with the provider note (official logo + "Swaps via NEAR Intents (1Click API)", ZC-2120);
 * the Pay screen (CrossPay, the same NEAR Intents swap service) ends with nothing.
 *
 * After the fix the Pay screen shows the same note under its primary button, by calling the one shared composable
 * (no copy of the logo, label or text, so both screens keep the Brand Hub and 1ClickSwap rules together), and no new
 * text is added.
 */
class Zc2359PayScreenShowsTheProviderNoteTest {
    private val repo: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "ui-lib/src/main/res/ui").isDirectory) dir = dir.parentFile
        assertNotNull(dir, "repo root not found")
    }
    private val src get() = File(repo, "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen")

    @Test
    fun the_pay_screen_ends_with_the_shared_provider_note_under_its_button() {
        val view = File(src, "pay/PayView.kt").readText()
        val main = view.substringAfter("fun PayView(", "").substringBefore("\n}\n")
        assertTrue(main.isNotEmpty(), "PayView.kt has no PayView composable")
        val note = main.indexOf("SwapProviderNote()")
        assertTrue(note >= 0, "the Pay screen does not show the NEAR Intents provider note")
        val button = main.indexOf("state = state.primaryButton")
        assertTrue(button in 0 until note, "the provider note must sit under the Pay button")
    }

    @Test
    fun the_note_is_shared_not_copied() {
        val declarations =
            src
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" && "fun SwapProviderNote(" in it.readText() }
                .map { it.relativeTo(src).path }
                .toList()
        assertEquals(listOf("swap/SwapView.kt"), declarations, "exactly one SwapProviderNote composable")
        val swap = File(src, "swap/SwapView.kt").readText()
        assertFalse("private fun SwapProviderNote(" in swap, "the Pay screen cannot reach a private note")
        val pay = File(src, "pay/PayView.kt").readText()
        for (copy in listOf("R.string.swap_provider_note", "R.string.swap_provider_logo_cd", "NearIntentsMark")) {
            assertFalse(copy in pay, "PayView copies the note ($copy) instead of calling SwapProviderNote()")
        }
    }
}
