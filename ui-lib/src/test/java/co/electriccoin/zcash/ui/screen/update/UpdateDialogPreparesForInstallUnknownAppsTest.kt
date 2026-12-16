package co.electriccoin.zcash.ui.screen.update

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.view.SourceScan
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ZC-2026 (update test 2.12.4 -> 2.13.0 on the Fold, 17 Nov 2026): after "Update Now" and the download, Android
 * stopped the update with "For your security, your phone currently isn't allowed to install unknown apps from this
 * source" and sent the user to Settings > "Install unknown apps" > ZCHAT > "Allow permission". Nothing in the update
 * dialog said this would happen, so a user may stop at that switch.
 *
 * Wanted: the update dialog (the Prompt state, before Update Now starts the download) shows one short line that
 * prepares the user for Android's "Install unknown apps" step, as a string resource of the update screen in English
 * and Spanish (app-texts rules 1 and 9).
 *
 * The key is not named here: the line is found by the Android setting's name in the English text, and its Spanish
 * twin must exist under the same key and name the setting too ("desconocidas", as in Android's Spanish
 * "Instalar aplicaciones desconocidas").
 */
class UpdateDialogPreparesForInstallUnknownAppsTest {
    private val en = stringsOf("values")
    private val es = stringsOf("values-es")

    private fun stringsOf(dir: String): Map<String, String> =
        File(ChatResourceText.repoRoot, "$RES/$dir")
            .listFiles { f -> f.extension == "xml" }
            .orEmpty()
            .fold(emptyMap()) { acc, f ->
                acc +
                    Regex("""<string name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
                        .findAll(f.readText())
                        .associate { it.groupValues[1] to it.groupValues[2].replace("\\'", "'") }
            }

    private fun hintKeys(): List<String> =
        en.filterValues { it.contains("Install unknown apps", ignoreCase = true) }.keys.sorted()

    @Test
    fun the_update_texts_have_one_line_naming_androids_install_unknown_apps_step() {
        val keys = hintKeys()
        assertEquals(
            1,
            keys.size,
            "no (or more than one) update text names Android's \"Install unknown apps\" step: $keys",
        )
        val text = en.getValue(keys.single())
        assertTrue('\n' !in text.trim() && text.length <= MAX_LINE, "the hint is not one short line: $text")
    }

    @Test
    fun the_hint_has_a_spanish_line_that_names_the_same_setting() {
        val key = hintKeys().singleOrNull() ?: throw AssertionError("no English hint for \"Install unknown apps\"")
        val spanish = es[key] ?: throw AssertionError("no Spanish text for $key")
        assertTrue(spanish != en[key], "$key: the Spanish text is the English one")
        assertTrue(spanish.contains("desconocidas", ignoreCase = true), "$key (ES) does not name the setting: $spanish")
    }

    @Test
    fun the_update_prompt_shows_the_hint_before_the_download() {
        val key = hintKeys().singleOrNull() ?: throw AssertionError("no English hint for \"Install unknown apps\"")
        val source = SourceScan.stripComments(File(ChatResourceText.repoRoot, CHECKER).readText())
        val prompt = SourceScan.braceBlock(source, "is UpdateState.Prompt ->")
        assertTrue("R.string.$key" in prompt, "the update prompt does not show R.string.$key")
    }

    private companion object {
        const val RES = "ui-lib/src/main/res/ui/update"
        const val CHECKER = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/update/UpdateChecker.kt"
        const val MAX_LINE = 160
    }
}
