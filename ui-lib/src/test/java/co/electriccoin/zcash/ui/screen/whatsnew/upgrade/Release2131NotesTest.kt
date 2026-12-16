package co.electriccoin.zcash.ui.screen.whatsnew.upgrade

import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 2.13.1 texts lane (ZC-2119; plan 2.13.1): the build is 2.13.1 (21301), and What's New, CHANGELOG.md and the store
 * changelog (fastlane 21301.txt) describe it in English and Spanish.
 *
 * Must hold:
 *  - gradle.properties says ZCASH_VERSION_CODE=21301 and ZCASH_VERSION_NAME=2.13.1 (2.13.0 / 21300 before; never down);
 *  - the first entry after "## [Unreleased]" in docs/whatsNew/WHATS_NEW_{EN,ES}.md is "## [2.13.1 (21301)] - <date>",
 *    and the app decodes it (build-info-lib) as version 2.13.1 with the same date in both languages;
 *  - the 2.13.0 entry stays below it (ZC-2072/ZC-2103 read it as the bridge for direct updaters);
 *  - ZC-2119: the entry has an "Already in ZChat" line naming swaps through NEAR Intents (1Click) with the 0.5% fee
 *    shown before you confirm, and the AI assistant (Venice models, paid with ZEC), without calling AI text private;
 *  - the entry has no character that breaks the build-time embedding (ASCII double quote, dollar sign) and no
 *    Markdown bold (What's New shows plain text);
 *  - CHANGELOG.md has a 2.13.1 entry; the store changelog 21301.txt exists in en-US and es-ES, within F-Droid's
 *    500-character limit, and starts with the version.
 * ZC-4091 (2.13.2 NU8 hotfix): the build moved on to 2.13.2 and its entry is now first (Release2132NotesTest); the
 * 2.13.1 entry stays right below it and keeps its content, read by its heading.
 */
class Release2131NotesTest {
    private fun entry(lang: String): String {
        val lines = File(repoRoot, "docs/whatsNew/WHATS_NEW_$lang.md").readLines()
        val start = lines.indexOfFirst { it.startsWith("## [2.13.1 (21301)]") }
        assertTrue(start >= 0, "$lang: no 2.13.1 (21301) entry")
        val end =
            lines.drop(start + 1).indexOfFirst { it.startsWith("## [") }.let { if (it < 0) lines.size else start + 1 + it }
        return lines.subList(start, end).joinToString("\n")
    }

    @Test
    fun the_2_13_1_entry_is_followed_by_the_2_13_0_entry() {
        for (lang in listOf("EN", "ES")) {
            val lines = File(repoRoot, "docs/whatsNew/WHATS_NEW_$lang.md").readLines()
            val unreleased = lines.indexOf("## [Unreleased]")
            val headings = lines.drop(unreleased + 1).filter { it.startsWith("## [") }
            val at = headings.indexOfFirst { it.startsWith("## [2.13.1 (21301)] - ") }
            assertTrue(at >= 0, "$lang: no 2.13.1 (21301) entry")
            assertTrue(headings[at + 1].startsWith("## [2.13.0 (21300)] - "), "$lang: ${headings[at + 1]}")
        }
    }

    @Test
    fun the_entry_names_swaps_and_the_ai_assistant_that_are_already_in_zchat() {
        val english = entry("EN")
        for (part in listOf("Already in ZChat", "NEAR Intents", "1Click", "0.5%", "before you confirm", "Venice", "paid with ZEC")) {
            assertTrue(part in english, "EN 2.13.1 entry lacks \"$part\"\n---\n$english")
        }
        val spanish = entry("ES")
        for (part in listOf("Ya en ZChat", "NEAR Intents", "1Click", "0,5 %", "antes de confirmar", "Venice", "se paga con ZEC")) {
            assertTrue(part in spanish, "ES 2.13.1 entry lacks \"$part\"\n---\n$spanish")
        }
        // AI text is not end-to-end encrypted: the entry must say so and never call it private.
        assertTrue("not end-to-end encrypted" in english, english)
        assertTrue("no tienen cifrado de extremo a extremo" in spanish, spanish)
        assertFalse(Regex("(?i)private AI|IA privada").containsMatchIn(english + spanish))
    }

    @Test
    fun the_entry_has_no_character_that_breaks_the_build_time_embedding() {
        for (lang in listOf("EN", "ES")) {
            val entry = entry(lang)
            assertFalse('"' in entry, "$lang: ASCII double quote in the 2.13.1 entry")
            assertFalse('$' in entry, "$lang: dollar sign in the 2.13.1 entry")
            assertFalse("**" in entry, "$lang: What's New shows plain text, so no Markdown bold")
        }
    }

    @Test
    fun the_store_changelog_exists_under_every_apk_version_code() {
        // ZC-2153: F-Droid and IzzyOnDroid pick changelogs/<versionCode>.txt, literally; every 2.13.1 APK carries
        // ZCASH_VERSION_CODE*10+digit (ZC-2078), so each of those codes needs the file, with the 21301.txt text.
        for (locale in listOf("en-US", "es-ES")) {
            val dir = File(repoRoot, "fastlane/metadata/android/$locale/changelogs")
            val text = File(dir, "21301.txt").readText()
            for (code in listOf(213010, 213011, 213012)) {
                val file = File(dir, "$code.txt")
                assertTrue(file.isFile, "$locale: no changelogs/$code.txt")
                assertEquals(text, file.readText(), "$locale: $code.txt differs from 21301.txt")
            }
        }
    }

    @Test
    fun the_entry_says_where_store_installs_get_updates_and_when_the_required_notice_ends() {
        // ZC-2104: store installs see the app's own line; ZC-2143: the required-update notice ends once the network
        // accepts this version again.
        val english = entry("EN")
        assertTrue("Updates come from the app store you installed ZChat from." in english, english)
        assertTrue("goes away once the network accepts your version again" in english, english)
        val spanish = entry("ES")
        assertTrue("Las actualizaciones llegan desde la tienda de apps donde instalaste ZChat." in spanish, spanish)
        assertTrue("desaparece cuando la red vuelve a aceptar tu versión" in spanish, spanish)
    }

    @Test
    fun changelog_md_and_the_store_changelog_describe_2_13_1() {
        val changelog = File(repoRoot, "CHANGELOG.md").readText()
        assertTrue("## [ZCHAT 2.13.1]" in changelog, "CHANGELOG.md has no 2.13.1 entry")
        for (locale in listOf("en-US", "es-ES")) {
            val file = File(repoRoot, "fastlane/metadata/android/$locale/changelogs/21301.txt")
            assertTrue(file.isFile, "$locale: no fastlane changelog 21301.txt")
            val text = file.readText()
            assertTrue(text.length <= 500, "$locale: 21301.txt has ${text.length} characters, F-Droid shows at most 500")
            assertTrue(text.startsWith("2.13.1"), "$locale: 21301.txt does not start with the version")
        }
    }
}
