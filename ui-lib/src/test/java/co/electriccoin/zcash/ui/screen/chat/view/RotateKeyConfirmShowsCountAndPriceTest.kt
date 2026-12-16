package co.electriccoin.zcash.ui.screen.chat.view

import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2861 (high, money-path rule 1; owner W-261.3 "Show count + price") — Rotate key with the relays down sends one
 * on-chain ZBOOT per non-Open contact, and its confirmation ("Rotate your NOSTR key?", [ROTATION_CONFIRM_BODY]) says only
 * "re-synced on-chain when you next reach them": no count, no amount. The confirmation the user taps must state how many
 * contacts may need an on-chain re-sync and the least that costs, in the words of chat_request_banner_count ("at least …
 * ZEC including fees"), from a count the screen reads from ChatViewModel, and the confirm passes that quote on.
 *
 * Named as the fix adds them: the plural `chat_rotation_confirm_cost` (%1$d = the contacts that may need an on-chain
 * re-sync, %2$s = the least they cost in ZEC, handshakeSpendQuote of the count), in English and in Spanish (app-texts rules
 * 1, 3, 4), and `ChatViewModel.rotationConfirmTransactions()` / `rotateNostrIdentity(quotedTransactions)` (the payment
 * half is [co.electriccoin.zcash.ui.screen.chat.viewmodel.RotateKeyPaysOnlyWhatItsQuestionPricedTest]).
 */
class RotateKeyConfirmShowsCountAndPriceTest {
    private val repoRoot: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !(File(dir, "gradle.properties").isFile && File(dir, "README.md").isFile)) dir = dir.parentFile
        assertNotNull(dir, "repo root not found above the test working dir")
    }

    private val resRoot by lazy { File(repoRoot, "ui-lib/src/main/res/ui") }

    /** The `<item>` texts of plural [name] in every `<screen>/[folder]/` file, by quantity; empty when it is nowhere. */
    private fun plural(
        folder: String,
        name: String,
    ): Map<String, String> {
        val files =
            resRoot
                .listFiles()
                .orEmpty()
                .mapNotNull { File(it, folder).takeIf(File::isDirectory) }
                .flatMap { it.listFiles().orEmpty().toList() }
        for (file in files.filter { it.name.endsWith(".xml") }) {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val plurals = doc.getElementsByTagName("plurals")
            for (i in 0 until plurals.length) {
                val p = plurals.item(i) as Element
                if (p.getAttribute("name") != name) continue
                val items = p.getElementsByTagName("item")
                return (0 until items.length).associate { j ->
                    val item = items.item(j) as Element
                    item.getAttribute("quantity") to item.textContent
                }
            }
        }
        return emptyMap()
    }

    /** AndroidChat's Rotate key confirmation: from `if (showRotationConfirm)` to the "Key rotated" note after it. */
    private val rotationDialog by lazy {
        val src = File(repoRoot, "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/AndroidChat.kt").readText()
        val start = src.indexOf("if (showRotationConfirm)")
        assertTrue(start >= 0, "AndroidChat has no `if (showRotationConfirm)` Rotate key confirmation")
        val end = src.indexOf("if (showRotationRestartNote)", start)
        assertTrue(end > start, "AndroidChat's Rotate key confirmation is not followed by the `showRotationRestartNote` note")
        src.substring(start, end)
    }

    @Test
    fun `the Rotate key price sentence exists in English with the count and the least price including fees`() {
        val en = plural("values", COST)
        if (en.isEmpty()) {
            fail(
                "no English plural $COST: the Rotate key confirmation names no count and no price of the on-chain re-syncs it " +
                    "may pay (ZC-2861, W-261.3); today it says only \"$OLD_PHRASE\"",
            )
        }
        for (quantity in listOf("one", "other")) {
            val text = en[quantity] ?: fail("$COST has no English quantity=\"$quantity\" item: $en")
            assertTrue("%1\$d" in text, "$COST/$quantity names no count (%1\$d): $text")
            assertTrue(
                "at least %2\$s ZEC including fees" in text,
                "$COST/$quantity does not say \"at least %2\$s ZEC including fees\" (as chat_request_banner_count): $text",
            )
        }
    }

    @Test
    fun `the Rotate key price sentence exists in Spanish with the same placeholders`() {
        val es = plural("values-es", COST)
        if (es.isEmpty()) fail("no Spanish plural $COST (app-texts rule 1: every shipped locale)")
        for (quantity in listOf("one", "other")) {
            val text = es[quantity] ?: fail("$COST has no Spanish quantity=\"$quantity\" item: $es")
            assertTrue("%1\$d" in text && "%2\$s" in text, "$COST/$quantity (es) lost a placeholder: $text")
            assertTrue(
                "al menos %2\$s ZEC con comisiones" in text,
                "$COST/$quantity (es) does not say \"al menos %2\$s ZEC con comisiones\": $text",
            )
        }
    }

    @Test
    fun `the Rotate key confirmation shows the count the view model gives and its price and confirms that quote`() {
        assertTrue(
            "R.plurals.$COST" in rotationDialog,
            "the Rotate key confirmation does not show R.plurals.$COST: it names no count and no price (ZC-2861). Today:\n$rotationDialog",
        )
        assertTrue(
            "rotationConfirmTransactions(" in rotationDialog,
            "the Rotate key confirmation does not take its count from viewModel.rotationConfirmTransactions()",
        )
        assertTrue(
            "handshakeSpendQuote(" in rotationDialog,
            "the Rotate key confirmation's price is not handshakeSpendQuote(count) (the figure every handshake question uses)",
        )
        assertTrue(
            Regex("""rotateNostrIdentity\(\s*[^)\s]""").containsMatchIn(rotationDialog),
            "the Rotate key confirm calls rotateNostrIdentity() with no quote: the view model cannot cap the on-chain " +
                "re-syncs at the count the user confirmed",
        )
    }

    private companion object {
        const val COST = "chat_rotation_confirm_cost"
        const val OLD_PHRASE = "re-synced on-chain when you next reach them"
    }
}
