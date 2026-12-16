package co.electriccoin.zcash.ui.screen.whatsnew.upgrade

import co.electriccoin.zcash.build.releaseNotesEn
import co.electriccoin.zcash.build.releaseNotesEs
import co.electriccoin.zcash.ui.common.model.Changelog
import co.electriccoin.zcash.ui.screen.whatsnew.model.WhatsNewState
import kotlinx.datetime.LocalDate
import org.junit.Test
import kotlin.test.assertTrue

/**
 * ZC-2024 (update test 2.12.4 -> 2.13.0 on the Fold, 17 Nov 2026): What's New showed "ZCHAT Version 2.13.0" dated
 * 2026-09-22. That date is the heading written in `docs/whatsNew/WHATS_NEW_*.md` when the entry was drafted, two
 * months before 2.13.0 was published (17 Nov 2026, release history `published_utc`), so the screen told every
 * updater the release was older than the network upgrade it explains.
 *
 * Wanted: the date the What's New screen shows is the real date of the shipped version's entry, or no date at all.
 * Every version this app ships from now on is published on or after 2.13.0's publish day, so any shown date before
 * it is a stale constant.
 *
 * The state is built the way WhatsNewViewModel builds it, from what the app decodes (build-info-lib embeds the
 * entry). The date is read as `Any?` so this file still compiles if the fix makes it optional ("or none").
 */
class WhatsNewDateIsNotStaleTest {
    private val publishedDay2130 = LocalDate(2026, 11, 17)

    private fun shownDate(json: String): Any? =
        WhatsNewState
            .new(
                changelog = Changelog.new(json),
                version = "build",
                onVersionLongClick = {},
            ).date

    @Test
    fun the_english_whats_new_date_is_not_older_than_the_2_13_0_release() {
        val date = shownDate(releaseNotesEn) ?: return
        assertTrue(
            (date as LocalDate) >= publishedDay2130,
            "What's New (EN) shows the stale date $date; 2.13.0 was published on $publishedDay2130",
        )
    }

    @Test
    fun the_spanish_whats_new_date_is_not_older_than_the_2_13_0_release() {
        val date = shownDate(releaseNotesEs) ?: return
        assertTrue(
            (date as LocalDate) >= publishedDay2130,
            "What's New (ES) shows the stale date $date; 2.13.0 was published on $publishedDay2130",
        )
    }
}
