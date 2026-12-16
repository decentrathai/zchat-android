package co.electriccoin.zcash.ui.screen.update

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.view.SourceScan
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * ZC-2104 (Fable review of fix/2131-update at 56e362d9a, finding F2, 17 Nov 2026). W-167.2 turns the built-in updater
 * off for a store install (UpdateInstallSource.isSelfUpdateAllowed false), but the three update entries still offer
 * it: UpdateRequiredBar's "Update" button, AboutView's "Check for update" item and ChatListView's "Check for updates"
 * menu item are gated only on BuildConfig.IS_SELF_UPDATE_ENABLED (the flavor). On an F-Droid or IzzyOnDroid install
 * each one calls UpdateCheckTrigger.trigger(), whose overlay then refuses to check: a dead button.
 *
 * Wanted (names the implementer must use; the seam is reached by reflection so this file compiles first):
 *  - `enum class UpdateEntry { SELF_UPDATE, FROM_STORE, NONE }` in co.electriccoin.zcash.ui.screen.update;
 *  - `UpdateInstallSource.updateEntry(selfUpdateEnabled: Boolean, selfUpdateAllowed: Boolean): UpdateEntry` —
 *    SELF_UPDATE for a FOSS build installed from GitHub/website/Obtainium/adb, FROM_STORE for a FOSS build a store
 *    installed, never SELF_UPDATE when the flavor has no self-update;
 *  - each of the three entries offers the self-update only behind that install-source answer, and on a store install
 *    shows the line `R.string.update_from_store_line` ("update in the store you installed ZChat from") instead;
 *  - `update_from_store_*` texts in ui-lib/src/main/res/ui/update/values and values-es, same keys, Spanish translated.
 */
class StoreInstallUpdateEntriesPointToTheStoreTest {
    private fun entry(
        selfUpdateEnabled: Boolean,
        selfUpdateAllowed: Boolean,
    ): String {
        val cls = Class.forName("co.electriccoin.zcash.ui.screen.update.UpdateInstallSource")
        val method =
            runCatching {
                cls.getMethod("updateEntry", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            }.getOrElse { throw AssertionError("UpdateInstallSource has no updateEntry(Boolean, Boolean): UpdateEntry") }
        assertEquals("$PKG.UpdateEntry", method.returnType.name, "updateEntry does not answer an UpdateEntry")
        return (method.invoke(cls.getField("INSTANCE").get(null), selfUpdateEnabled, selfUpdateAllowed) as Enum<*>).name
    }

    @Test
    fun a_github_install_keeps_the_self_update_entry() {
        assertEquals("SELF_UPDATE", entry(selfUpdateEnabled = true, selfUpdateAllowed = true))
    }

    @Test
    fun a_store_install_points_to_the_store_instead_of_a_dead_self_update() {
        assertEquals("FROM_STORE", entry(selfUpdateEnabled = true, selfUpdateAllowed = false))
        assertNotEquals("SELF_UPDATE", entry(selfUpdateEnabled = false, selfUpdateAllowed = true), "store flavor")
        assertNotEquals("SELF_UPDATE", entry(selfUpdateEnabled = false, selfUpdateAllowed = false), "store flavor")
    }

    @Test
    fun the_required_update_bar_button_asks_the_install_source() = assertSurface(BAR, "UpdateCheckTrigger.trigger()")

    @Test
    fun the_about_check_for_update_item_asks_the_install_source() = assertSurface(ABOUT, "R.string.about_check_for_updates")

    @Test
    fun the_chat_list_menu_item_asks_the_install_source() = assertSurface(CHAT_LIST, "UpdateCheckTrigger.trigger()")

    @Test
    fun the_store_line_is_an_update_text_in_english_and_spanish() {
        val en = updateStrings("values").filterKeys { it.startsWith("update_from_store_") }
        val es = updateStrings("values-es").filterKeys { it.startsWith("update_from_store_") }
        assertTrue("update_from_store_line" in en, "no update_from_store_line in ui/update/values")
        assertEquals(en.keys, es.keys, "update_from_store_* keys differ between English and Spanish")
        for (key in en.keys) {
            assertTrue(en[key]!!.isNotBlank() && es[key]!!.isNotBlank(), "$key is empty")
            assertNotEquals(en[key], es[key], "$key is not translated")
        }
    }

    /**
     * [file] still offers the self-update ([anchor] present: GitHub installs keep it), behind a guard that names the
     * install source, and shows the store line otherwise.
     */
    private fun assertSurface(
        file: String,
        anchor: String,
    ) {
        val src = SourceScan.stripComments(ChatResourceText.source(file))
        val at = src.indexOf(anchor)
        assertTrue(at >= 0, "$file lost its self-update entry ($anchor): a GitHub install must keep it")
        val guard = src.substring(maxOf(0, at - GUARD_WINDOW), at)
        assertTrue(
            INSTALL_SOURCE_GUARDS.any { it in guard },
            "$file offers $anchor behind no install-source guard (one of $INSTALL_SOURCE_GUARDS): a store install " +
                "gets a dead self-update. Guard window:\n$guard",
        )
        assertTrue("R.string.update_from_store_line" in src, "$file does not show update_from_store_line")
    }

    private fun updateStrings(dir: String): Map<String, String> =
        File(ChatResourceText.repoRoot, "$UPDATE_RES/$dir")
            .listFiles { f -> f.extension == "xml" }
            .orEmpty()
            .fold(emptyMap()) { acc, f ->
                acc +
                    Regex("""<string name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
                        .findAll(f.readText())
                        .associate { it.groupValues[1] to it.groupValues[2] }
            }

    private companion object {
        const val PKG = "co.electriccoin.zcash.ui.screen.update"
        const val MAIN_JAVA = "ui-lib/src/main/java/co/electriccoin/zcash/ui"
        const val BAR = "$MAIN_JAVA/screen/update/UpdateRequiredBar.kt"
        const val ABOUT = "$MAIN_JAVA/screen/about/view/AboutView.kt"
        const val CHAT_LIST = "$MAIN_JAVA/screen/chat/view/ChatListView.kt"
        const val UPDATE_RES = "ui-lib/src/main/res/ui/update"
        const val GUARD_WINDOW = 600
        val INSTALL_SOURCE_GUARDS = listOf("UpdateEntry.SELF_UPDATE", "isSelfUpdateAllowed", "selfUpdateAllowed")
    }
}
