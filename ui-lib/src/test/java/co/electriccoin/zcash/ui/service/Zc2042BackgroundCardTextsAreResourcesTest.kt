package co.electriccoin.zcash.ui.service

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2042 (low; Play lane audit of 479a084d3, 17 Nov 2026; owner asked to fix in 2.13.1): the background listener's
 * notification says "Starting sync…" and "Listening for NOSTR messages…" in English on every phone: both are string
 * literals in SyncForegroundService, not string resources, so a Spanish phone shows English in a permanent
 * notification.
 *
 * Wanted (app-texts rule 1):
 *  - neither literal is left in the service; the start promotion and the "listening" update take
 *    `getString(R.string.<name>)`, and each name is in values and values-es with a non-empty text;
 *  - the rest of that same card is no longer hard-coded English either: the texts passed to promoteToForeground and
 *    updateNotification, the sync status texts, the card's title and its Stop action, and the sync channel's name and
 *    description come from resources.
 *
 * At RED the service uses no string resource at all.
 */
class Zc2042BackgroundCardTextsAreResourcesTest {
    private val service by lazy { ChatResourceText.source(SERVICE) }

    /** The R.string name in the first argument of the first `[call](` after [anchor] in the service. */
    private fun firstArgResource(
        anchor: String,
        call: String,
    ): String? {
        val after = service.substringAfter(anchor, missingDelimiterValue = "")
        if (after.isEmpty()) fail("ZC-2042: anchor not found in the service: $anchor")
        val arg = after.substringAfter("$call(", missingDelimiterValue = "").substringBefore("\n")
        return Regex("""getString\(\s*R\.string\.(\w+)""").find(arg)?.groupValues?.get(1)
    }

    private fun assertInBothLanguages(
        name: String,
        what: String,
    ) {
        val en = ChatResourceText.strings("values")[name]
        assertTrue(!en.isNullOrBlank(), "ZC-2042: $what: R.string.$name has no English text in values")
        // A brand name kept in non_translatable (app_name "ZCHAT") is the same in every language.
        if ("name=\"$name\"" in ChatResourceText.source(NON_TRANSLATABLE)) return
        val es = ChatResourceText.strings("values-es")[name]
        assertTrue(!es.isNullOrBlank(), "ZC-2042: $what: R.string.$name has no Spanish text in values-es")
    }

    @Test
    fun `the two named texts are string resources in English and Spanish`() {
        assertTrue("\"Starting sync" !in service, "ZC-2042: \"Starting sync…\" is still a hard-coded English literal")
        assertTrue(
            "\"Listening for NOSTR messages" !in service,
            "ZC-2042: \"Listening for NOSTR messages…\" is still a hard-coded English literal",
        )
        val starting =
            firstArgResource("ACTION_START, null ->", "promoteToForeground")
                ?: fail("ZC-2042: the start promotion does not take getString(R.string.…)")
        assertInBothLanguages(starting, "the start text")
        val listening =
            firstArgResource("if (hasAnyNostrConversation())", "updateNotification")
                ?: fail("ZC-2042: the listening update does not take getString(R.string.…)")
        assertInBothLanguages(listening, "the listening text")
    }

    @Test
    fun `the rest of the background card has no hard-coded English`() {
        val literalArg = Regex("""(?:promoteToForeground|updateNotification)\(\s*"""")
        assertTrue(
            literalArg.find(service) == null,
            "ZC-2042: a text literal is passed to the card: ${literalArg.find(service)?.value}",
        )
        val status =
            service
                .substringAfter("val statusText = when (status) {", missingDelimiterValue = "")
                .substringBefore("\n                        }")
        assertTrue("\"" !in status, "ZC-2042: the sync status texts are hard-coded: $status")
        val card =
            service
                .substringAfter("private fun createNotification(", missingDelimiterValue = "")
                .substringBefore("private fun ")
        assertTrue("setContentTitle(\"" !in card, "ZC-2042: the card's title is a hard-coded literal")
        assertTrue(
            Regex("""addAction\([^)]*"""").find(card) == null,
            "ZC-2042: the card's Stop action is a hard-coded literal",
        )
        assertTrue("SYNC_CHANNEL_NAME = \"" !in service, "ZC-2042: the sync channel's name is a hard-coded literal")
        assertTrue(
            "description = \"Shows wallet sync progress\"" !in service,
            "ZC-2042: the sync channel's description is a hard-coded literal",
        )
        assertTrue("lastNotifText: String = \"" !in service, "ZC-2042: the card's first text is a hard-coded literal")
        Regex("""R\.string\.(\w+)""").findAll(service).map { it.groupValues[1] }.toSet().forEach {
            assertInBothLanguages(it, "a service text")
        }
    }

    private companion object {
        const val NON_TRANSLATABLE = "ui-lib/src/main/res/ui/non_translatable/values/strings.xml"
        const val SERVICE = "ui-lib/src/main/java/co/electriccoin/zcash/ui/service/SyncForegroundService.kt"
    }
}
