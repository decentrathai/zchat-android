package co.electriccoin.zcash.ui.service

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2094 (low; calls lane report, 17 Nov 2026): the chat notification channel is named "ZCHAT Messages" and
 * described "Alerts for new incoming chat messages" by English literals in SyncForegroundService, so Android's
 * notification settings show English on a Spanish phone. The lock-screen versions of a chat notification ("New
 * message"), of a contact-request notification ("New activity") and the group summary ("New messages") are English
 * literals too.
 *
 * Must hold: the chat channel takes its name and description from string resources (values and values-es), and the
 * lock-screen and summary texts are resources; the title "ZCHAT" is app_name (non_translatable). The texts that
 * chatAlert and the contact-request notification build (ZC-2055) are not part of this item.
 */
class Zc2094ChatChannelTextsAreResourcesTest {
    private val service by lazy { ChatResourceText.source(SERVICE) }

    @Test
    fun `the chat channel's name and description are resources in english and spanish`() {
        assertFalse("CHAT_CHANNEL_NAME = \"" in service, "ZC-2094: the chat channel's name is a hard-coded literal")
        assertFalse(
            "description = \"Alerts for new incoming chat messages\"" in service,
            "ZC-2094: the chat channel's description is a hard-coded literal",
        )
        val creation =
            service
                .substringAfter("val chatChannel = NotificationChannel(", missingDelimiterValue = "")
                .substringBefore("notificationManager.createNotificationChannel(syncChannel)")
        if (creation.isEmpty()) fail("ZC-2094: the chat channel's creation was not found")
        val names = Regex("""getString\(\s*R\.string\.(\w+)""").findAll(creation).map { it.groupValues[1] }.toList()
        assertTrue(names.size >= 2, "ZC-2094: the chat channel takes no name and description from resources: $names")
        names.forEach { assertInBothLanguages(it) }
    }

    @Test
    fun `the lock screen and summary texts are resources`() {
        for (literal in listOf("\"New message\"", "\"New messages\"", "\"New activity\"")) {
            assertFalse(literal in service, "ZC-2094: $literal is still a hard-coded English literal")
        }
        assertFalse("setContentTitle(\"ZCHAT\")" in service, "ZC-2094: the title ZCHAT is a literal, not app_name")
        Regex("""R\.string\.(\w+)""")
            .findAll(service)
            .map { it.groupValues[1] }
            .toSet()
            .forEach(::assertInBothLanguages)
    }

    private fun assertInBothLanguages(name: String) {
        val en = ChatResourceText.strings("values")[name]
        assertTrue(!en.isNullOrBlank(), "ZC-2094: R.string.$name has no English text in values")
        if ("name=\"$name\"" in ChatResourceText.source(NON_TRANSLATABLE)) return
        val es = ChatResourceText.strings("values-es")[name]
        assertTrue(!es.isNullOrBlank(), "ZC-2094: R.string.$name has no Spanish text in values-es")
    }

    private companion object {
        const val NON_TRANSLATABLE = "ui-lib/src/main/res/ui/non_translatable/values/strings.xml"
        const val SERVICE = "ui-lib/src/main/java/co/electriccoin/zcash/ui/service/SyncForegroundService.kt"
    }
}
