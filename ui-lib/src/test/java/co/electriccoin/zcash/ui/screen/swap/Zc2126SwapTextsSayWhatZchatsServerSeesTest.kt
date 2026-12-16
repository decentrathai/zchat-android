package co.electriccoin.zcash.ui.screen.swap

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ZC-2126 (medium; swap lane report, 17 Nov 2026): from 2.13.1 (ZC-2073, d4bc46d31) the swap quote, the deposit
 * submit and the status check go to ZChat's server (ZCHAT_SWAP_PROXY_URL), which adds ZChat's 1Click key and passes
 * them to NEAR Intents without the user's IP address and without logging them. Only the public token list is still
 * fetched from 1Click directly. No in-app text says that ZChat's server now sees swap requests.
 *
 * Must hold, in English and Spanish:
 *  - the Swap and Pay info texts (swap_info_message, pay_info_subtitle) say that quotes, deposits and status checks
 *    go through ZChat's server, which passes them to NEAR Intents without your IP address and keeps no record of them,
 *    and that NEAR Intents sees each swap;
 *  - What ZCHAT Protects has a "- Swaps" limitation line saying the same, and that the token list comes straight
 *    from NEAR Intents (one Spanish line per English line is SecurityDialogResourcesTest's);
 *  - the store description's swap line says the same in short;
 *  - the Spanish swap info says «billetera», never «wallet» (app-texts es.md).
 */
class Zc2126SwapTextsSayWhatZchatsServerSeesTest {
    private val en by lazy { ChatResourceText.strings("values").mapValues { it.value.replace("\\n", "\n") } }
    private val es by lazy { ChatResourceText.strings("values-es").mapValues { it.value.replace("\\n", "\n") } }

    @Test
    fun `the swap and pay info say what zchat's server passes on and keeps`() {
        for (key in listOf("swap_info_message", "pay_info_subtitle")) {
            assertTrue(EN_SENTENCE in en.getValue(key), "ZC-2126: $key (EN) lacks: $EN_SENTENCE\n---\n${en.getValue(key)}")
            assertTrue("NEAR Intents sees each swap" in en.getValue(key), "ZC-2126: $key (EN)")
            assertTrue(ES_SENTENCE in es.getValue(key), "ZC-2126: $key (ES) lacks: $ES_SENTENCE\n---\n${es.getValue(key)}")
            assertTrue("NEAR Intents ve cada swap" in es.getValue(key), "ZC-2126: $key (ES)")
        }
        assertFalse("wallet de terceros" in es.getValue("swap_info_message"), es.getValue("swap_info_message"))
    }

    @Test
    fun `what zchat protects has a swaps limitation line`() {
        val english = en.getValue("security_dialog_limitations").lines().filter { it.startsWith("- Swaps:") }
        assertEquals(1, english.size, "ZC-2126: no single \"- Swaps:\" line in the English limitations")
        assertTrue("ZChat's server" in english[0] && "without your IP address" in english[0], english[0])
        assertTrue("keeps no record" in english[0] && "token list comes straight from NEAR Intents" in english[0], english[0])
        val spanish = es.getValue("security_dialog_limitations").lines().filter { it.startsWith("- Swaps:") }
        assertEquals(1, spanish.size, "ZC-2126: no single \"- Swaps:\" line in the Spanish limitations")
        assertTrue("servidor de ZChat" in spanish[0] && "sin tu dirección IP" in spanish[0], spanish[0])
        assertTrue("no guarda ningún registro" in spanish[0] && "lista de tokens" in spanish[0], spanish[0])
    }

    @Test
    fun `the store description says it too`() {
        val english = ChatResourceText.source("fastlane/metadata/android/en-US/full_description.txt")
        assertTrue("without your IP address and keeps no record" in english, "ZC-2126: store text (EN)")
        val spanish = ChatResourceText.source("fastlane/metadata/android/es-ES/full_description.txt")
        assertTrue("sin tu dirección IP y no guarda ningún registro" in spanish, "ZC-2126: store text (ES)")
    }

    private companion object {
        const val EN_SENTENCE =
            "Quotes, deposits and status checks go through ZChat's server, which passes them to NEAR Intents without " +
                "your IP address and keeps no record of them."
        const val ES_SENTENCE =
            "Las cotizaciones, los depósitos y las consultas de estado pasan por el servidor de ZChat, que los envía a " +
                "NEAR Intents sin tu dirección IP y no guarda ningún registro de ellos."
    }
}
