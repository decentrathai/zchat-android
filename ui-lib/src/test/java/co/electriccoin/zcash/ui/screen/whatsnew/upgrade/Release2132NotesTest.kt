package co.electriccoin.zcash.ui.screen.whatsnew.upgrade

import co.electriccoin.zcash.build.releaseNotesEn
import co.electriccoin.zcash.build.releaseNotesEs
import co.electriccoin.zcash.ui.common.model.Changelog
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ZC-4091 (NU8 hotfix 2.13.2, owner W-409): the build is 2.13.2 (21302), and What's New, CHANGELOG.md and the store
 * changelog (fastlane 21302.txt and the files of every APK code) describe it in English and Spanish.
 *
 * Must hold:
 *  - gradle.properties says ZCASH_VERSION_CODE=21302 and ZCASH_VERSION_NAME=2.13.2 (21301 / 2.13.1 before; never down);
 *  - the first entry after "## [Unreleased]" in docs/whatsNew/WHATS_NEW_{EN,ES}.md is "## [2.13.2 (21302)] - <date>",
 *    the 2.13.1 entry follows it, and the app decodes the first one as 2.13.2 with the same date in both languages;
 *  - the entry says why the update is required (the December 2026 Zcash upgrade NU8, block 3,685,000; 2.13.1 and
 *    older can't send after it) and that a payment into the old Sapling pool from other funds is refused with nothing
 *    paid, without saying the upgrade already happened;
 *  - the entry has no character that breaks the build-time embedding (ASCII double quote, dollar sign) and no
 *    Markdown bold (What's New shows plain text);
 *  - CHANGELOG.md has a 2.13.2 entry; the store changelog 21302.txt exists in en-US and es-ES within F-Droid's
 *    500-character limit, starts with the version, and 213020 / 213021 / 213022 carry the same text (ZC-2153).
 */
class Release2132NotesTest {
    private val en by lazy { Changelog.new(releaseNotesEn) }
    private val es by lazy { Changelog.new(releaseNotesEs) }

    private fun Changelog.text() = listOfNotNull(added, changed, fixed, removed).joinToString("\n") { it.content }

    private fun entry(lang: String): String {
        val lines = File(repoRoot, "docs/whatsNew/WHATS_NEW_$lang.md").readLines()
        val start = lines.indexOfFirst { it.startsWith("## [2.13.2 (21302)]") }
        assertTrue(start >= 0, "$lang: no 2.13.2 (21302) entry")
        val end =
            lines.drop(start + 1).indexOfFirst { it.startsWith("## [") }.let { if (it < 0) lines.size else start + 1 + it }
        return lines.subList(start, end).joinToString("\n")
    }

    @Test
    fun the_build_is_2_13_2_with_code_21302() {
        val props = File(repoRoot, "gradle.properties").readLines()
        assertTrue("ZCASH_VERSION_CODE=21302" in props, "gradle.properties: ZCASH_VERSION_CODE is not 21302")
        assertTrue("ZCASH_VERSION_NAME=2.13.2" in props, "gradle.properties: ZCASH_VERSION_NAME is not 2.13.2")
    }

    @Test
    fun the_2_13_2_entry_is_first_after_unreleased_and_the_2_13_1_entry_follows() {
        for (lang in listOf("EN", "ES")) {
            val lines = File(repoRoot, "docs/whatsNew/WHATS_NEW_$lang.md").readLines()
            val unreleased = lines.indexOf("## [Unreleased]")
            val headings = lines.drop(unreleased + 1).filter { it.startsWith("## [") }
            assertTrue(headings[0].startsWith("## [2.13.2 (21302)] - "), "$lang: ${headings[0]}")
            assertTrue(headings[1].startsWith("## [2.13.1 (21301)] - "), "$lang: ${headings[1]}")
        }
    }

    @Test
    fun the_app_shows_the_2_13_2_entry_in_both_languages() {
        assertEquals("2.13.2", en.version)
        assertEquals("2.13.2", es.version)
        assertEquals(en.date, es.date)
    }

    @Test
    fun the_entry_says_why_the_update_is_required_and_what_is_refused() {
        val english = en.text()
        val englishParts = listOf("NU8", "3,685,000", "2.13.1 and older can't send", "old Sapling pool", "nothing was paid", "zs1")
        for (part in englishParts) {
            assertTrue(part in english, "EN 2.13.2 entry lacks \"$part\"\n---\n$english")
        }
        val spanish = es.text()
        val spanishParts =
            listOf("NU8", "3.685.000", "2.13.1 y anteriores no pueden enviar", "antiguo pool Sapling", "no se pagó nada", "zs1")
        for (part in spanishParts) {
            assertTrue(part in spanish, "ES 2.13.2 entry lacks \"$part\"\n---\n$spanish")
        }
        // GPT 6.3 review round 2, item 5: no sentence may say the upgrade already happened.
        val pastEn = Regex("(?i)Zcash (has )?upgraded its network in December|since the December")
        val pastEs = Regex("(?i)Zcash actualizó su red en diciembre|desde diciembre")
        assertFalse(pastEn.containsMatchIn(english), english)
        assertFalse(pastEs.containsMatchIn(spanish), spanish)
    }

    @Test
    fun the_entry_has_no_character_that_breaks_the_build_time_embedding() {
        for (lang in listOf("EN", "ES")) {
            val entry = entry(lang)
            assertFalse('"' in entry, "$lang: ASCII double quote in the 2.13.2 entry")
            assertFalse('$' in entry, "$lang: dollar sign in the 2.13.2 entry")
            assertFalse("**" in entry, "$lang: What's New shows plain text, so no Markdown bold")
        }
    }

    @Test
    fun changelog_md_and_the_store_changelog_describe_2_13_2() {
        val changelog = File(repoRoot, "CHANGELOG.md").readText()
        assertTrue("## [ZCHAT 2.13.2]" in changelog, "CHANGELOG.md has no 2.13.2 entry")
        for (locale in listOf("en-US", "es-ES")) {
            val dir = File(repoRoot, "fastlane/metadata/android/$locale/changelogs")
            val file = File(dir, "21302.txt")
            assertTrue(file.isFile, "$locale: no fastlane changelog 21302.txt")
            val text = file.readText()
            assertTrue(text.length <= 500, "$locale: 21302.txt has ${text.length} characters, F-Droid shows at most 500")
            assertTrue(text.startsWith("2.13.2"), "$locale: 21302.txt does not start with the version")
            for (code in listOf(213020, 213021, 213022)) {
                val apk = File(dir, "$code.txt")
                assertTrue(apk.isFile, "$locale: no changelogs/$code.txt")
                assertEquals(text, apk.readText(), "$locale: $code.txt differs from 21302.txt")
            }
        }
    }
}
