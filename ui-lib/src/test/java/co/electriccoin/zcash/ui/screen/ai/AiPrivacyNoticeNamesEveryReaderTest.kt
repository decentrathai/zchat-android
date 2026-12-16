package co.electriccoin.zcash.ui.screen.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.xml.parsers.DocumentBuilderFactory

/**
 * ZC-2381 (high, owner W-220): the AI tab's privacy notice names everyone who reads a prompt.
 *
 * WHY THIS FAILS TODAY: ai_privacy_notice says only "Prompts go to Venice.ai (not E2E)". It leaves out that the prompt
 * passes through ZChat's server in plaintext, and that for anonymized models (GPT, Claude, Gemini and other non-Venice
 * models) Venice forwards it to the model's maker, which may keep it.
 *
 * THE CONTRACT: in English and Spanish the notice says the prompt passes through ZChat's server, says the makers of
 * non-Venice models receive it and may keep it, and keeps the warning against pasting recovery phrases or private keys.
 * It never claims an anonymity it does not have.
 */
class AiPrivacyNoticeNamesEveryReaderTest {
    @Test
    fun `the English notice names ZChat's server, the model's maker and the recovery-phrase warning`() {
        val text = notice(EN)
        listOf(
            "pass through ZChat's server",
            "Venice.ai",
            "not end-to-end encrypted",
            "GPT, Claude, Gemini",
            "non-Venice models",
            "the model's maker also receives your prompt",
            "may keep it",
            "recovery phrases or private keys",
        ).forEach { assertTrue("EN notice lacks \"$it\": $text", it in text) }
    }

    @Test
    fun `the Spanish notice names ZChat's server, the model's maker and the recovery-phrase warning`() {
        val text = notice(ES)
        listOf(
            "servidor de ZChat",
            "Venice.ai",
            "sin cifrado de extremo a extremo",
            "GPT, Claude, Gemini",
            "modelos que no son de Venice",
            "la empresa que crea el modelo también recibe tu mensaje",
            "puede guardarlo",
            "frases de recuperación ni claves privadas",
        ).forEach { assertTrue("ES notice lacks \"$it\": $text", it in text) }
    }

    @Test
    fun `neither notice keeps the old wording or claims anonymity`() {
        listOf(EN, ES).forEach { folder ->
            val text = notice(folder).lowercase()
            listOf("(not e2e)", "seeds", "double filter", "single account", "anonymous", "cannot be linked", "anónim")
                .forEach { assertFalse("$folder notice says \"$it\"", it in text) }
        }
    }

    private fun notice(folder: String): String {
        val file = AiSignInApi.uiLib.resolve("src/main/res/ui/common/$folder/ai_strings.xml")
        val strings =
            DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(file)
                .getElementsByTagName("string")
        return (0 until strings.length)
            .map { strings.item(it) as org.w3c.dom.Element }
            .first { it.getAttribute("name") == KEY }
            .textContent
            .replace("\\'", "'")
    }

    private companion object {
        const val KEY = "ai_privacy_notice"
        const val EN = "values"
        const val ES = "values-es"
    }
}
