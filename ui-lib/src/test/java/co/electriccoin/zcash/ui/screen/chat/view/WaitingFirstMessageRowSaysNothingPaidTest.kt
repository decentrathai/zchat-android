package co.electriccoin.zcash.ui.screen.chat.view

import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2959: a first message waiting to be sent (a Tunnel New Chat whose one transaction waits for the wallet to read its
 * own history, or any waiting row with no confirmation count to show) said "Sending on the Zcash network", though nothing
 * of it was sent or paid. Its row now says it waits and that nothing has been paid, in English and Spanish, with no
 * placeholders. Read from the sources, as FundsWaitRowShowsConfirmationsTest reads them: a JVM test cannot render the row.
 */
class WaitingFirstMessageRowSaysNothingPaidTest {
    private val repoRoot: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "ui-lib/src/main/res").isDirectory) dir = dir.parentFile
        assertNotNull(dir, "repo root not found")
    }

    private fun read(locale: String): Map<String, String> {
        val found = mutableMapOf<String, String>()
        File(repoRoot, "ui-lib/src/main/res/ui")
            .walkTopDown()
            .filter { it.isFile && it.extension == "xml" && it.parentFile?.name == locale }
            .forEach { file ->
                val nodes =
                    DocumentBuilderFactory
                        .newInstance()
                        .newDocumentBuilder()
                        .parse(file)
                        .getElementsByTagName("string")
                for (i in 0 until nodes.length) {
                    val node = nodes.item(i) as Element
                    found[node.getAttribute("name")] = node.textContent
                }
            }
        return found
    }

    @Test
    fun `the waiting row says nothing has been paid, in both languages, with no placeholders`() {
        val english = assertNotNull(read("values")["chat_pending_waits_to_send"], "values has no chat_pending_waits_to_send")
        val spanish = assertNotNull(read("values-es")["chat_pending_waits_to_send"], "values-es has no chat_pending_waits_to_send")
        assertTrue("Nothing has been paid" in english, "the English row does not say nothing was paid: $english")
        assertTrue("no se pagó nada" in spanish, "the Spanish row does not say nothing was paid: $spanish")
        for ((locale, line) in listOf("values" to english, "values-es" to spanish)) {
            assertFalse('%' in line, "$locale waiting row has a placeholder: $line")
            assertFalse("Sending on the Zcash network" in line || "Enviando por la red Zcash" in line, "$locale says sending")
        }
    }

    @Test
    fun `a waiting row with no confirmation count shows the waiting line, not the sending line`() {
        val view = File(repoRoot, "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/view/ChatDetailView.kt").readText()
        val funds = view.indexOf("R.string.chat_pending_funds_confirming")
        val waiting = view.indexOf("R.string.chat_pending_waits_to_send")
        assertTrue(funds >= 0 && waiting > funds, "the pending row does not fall back to chat_pending_waits_to_send")
        val between = view.substring(funds, waiting)
        assertTrue("message.waitsForFunds" in between, "the waiting line is not chosen by the row's waitsForFunds")
    }
}
