package co.electriccoin.zcash.ui.screen.whatsnew.upgrade

import co.electriccoin.zcash.ui.common.model.Changelog
import co.electriccoin.zcash.ui.common.model.ChangelogSection
import kotlinx.datetime.LocalDate
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationTargetException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 2.13.1 plan, section 5.5 (d) "What's New for direct updaters": a user who goes straight from 2.12.4 (or older) to
 * 2.13.1 never saw 2.13.0's What's New, which is the only place that says why the update was required and that the
 * balance may look incomplete while ZChat catches up. At b3dc89166 What's New shows one entry only (the build's own,
 * WhatsNewViewModel -> VersionInfo.changelog), and PostUpgradeNotice overwrites the stored version stamp at launch,
 * so by the time What's New opens nothing remembers which version the user came from.
 *
 * Wanted, decided from the stamp stored BEFORE this launch (PostUpgradeNotice.onLaunch):
 *  - no stamp (2.12.4 and older never stored one) or a stamp below 21300: the 2.13.1 entry, then the 2.13.0 bridge
 *    text;
 *  - a stamp of exactly 21300 (the user saw 2.13.0's What's New): the 2.13.1 entry only.
 *
 * Reached by name so this file compiles before it exists:
 * `PostUpgradeNotice.whatsNewEntries(shipped: Changelog, bridge: Changelog): List<Changelog>`.
 * The 2.13.1 entry is a fixture; the bridge is the real 2.13.0 text from docs/whatsNew/WHATS_NEW_EN.md.
 */
class WhatsNewDirectUpdaterBridgeTest {
    private val entry2131 =
        Changelog(
            version = "2.13.1",
            date = LocalDate(2026, 11, 24),
            added = null,
            changed = ChangelogSection("Changed", "- Fixture: what changed in 2.13.1."),
            fixed = null,
            removed = null,
        )

    private val bridge2130: Changelog by lazy {
        val lines = File(repoRoot, "docs/whatsNew/WHATS_NEW_EN.md").readLines()
        val start = lines.indexOfFirst { it.startsWith("## [2.13.0 (21300)]") }
        assertTrue(start >= 0, "WHATS_NEW_EN.md has no 2.13.0 (21300) entry")
        val end = lines.drop(start + 1).indexOfFirst { it.startsWith("## [") }.let { if (it < 0) lines.size else start + 1 + it }
        val body = lines.subList(start + 1, end).filter { it.startsWith("- ") }.joinToString("\n")
        Changelog(
            version = "2.13.0",
            date = LocalDate(2026, 11, 17),
            added = null,
            changed = ChangelogSection("Changed", body),
            fixed = null,
            removed = null,
        )
    }

    private fun shownAfterLaunch(storedStamp: Long?): List<Changelog> {
        val store = InMemoryPostUpgradeStore(PostUpgradeState(lastSeenVersionCode = storedStamp))
        val notice = store.coldStart(walletExists = true, versionCode = V2131)
        val method =
            runCatching {
                PostUpgradeNotice::class.java.getMethod("whatsNewEntries", Changelog::class.java, Changelog::class.java)
            }.getOrElse { throw AssertionError("PostUpgradeNotice has no whatsNewEntries(Changelog, Changelog)") }
        val shown =
            try {
                method.invoke(notice, entry2131, bridge2130) as List<*>
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        return shown.map { it as Changelog }
    }

    @Test
    fun the_bridge_text_is_the_2_13_0_why_and_catch_up_text() {
        val text = bridge2130.changed!!.content
        assertTrue("Why you had to update." in text, text)
        assertTrue("may look incomplete" in text, text)
    }

    @Test
    fun a_2_12_4_updater_with_no_stamp_sees_2_13_1_then_the_2_13_0_bridge() {
        assertEquals(listOf("2.13.1", "2.13.0"), shownAfterLaunch(storedStamp = null).map { it.version })
    }

    @Test
    fun a_stamp_below_21300_sees_2_13_1_then_the_2_13_0_bridge() {
        val shown = shownAfterLaunch(storedStamp = 21204L)
        assertEquals(listOf("2.13.1", "2.13.0"), shown.map { it.version })
        assertEquals(bridge2130, shown[1])
    }

    @Test
    fun a_stamp_of_exactly_21300_sees_the_2_13_1_entry_only() {
        assertEquals(listOf("2.13.1"), shownAfterLaunch(storedStamp = V2130).map { it.version })
    }

    private companion object {
        const val V2131 = 21301L
    }
}
