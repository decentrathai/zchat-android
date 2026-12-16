package co.electriccoin.zcash.ui.screen.chat.share

import co.electriccoin.zcash.ui.call.CallSourceBlocks
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2799 (owner test 24 Nov, O1): Share QR on the swap screen opens a chooser that offers ZChat itself. ZChat then
 * (correctly) refuses its own FileProvider URI, but says the hard-coded English "Couldn't read the shared image — the
 * app that shared it may have revoked access.", which is wrong: nothing was revoked, ZChat refused its own file.
 *
 * 1. The image share chooser (ShareImageUseCase -> FileShareUtil.newShareContentIntent) carries
 *    EXTRA_EXCLUDE_COMPONENTS built by ZchatShareExclusions.excluded, as "Ask them to update" does (AskThemToUpdate.kt).
 * 2. PendingShareStore.fromSendIntent reports its own-provider refusal with its own string resource,
 *    [OWN_REFUSAL_KEY], in English and Spanish, never the "may have revoked access" text.
 *
 * Intent and the chooser are android.jar stubs on the JVM, so (1) and the wiring of (2) are checked in the source.
 * Owner question logged by the plan: whether ZChat should instead be a working share target for its own pictures.
 */
class OwnShareIsExcludedAndExplainedTest {
    @Test
    fun the_image_share_chooser_excludes_zchats_own_share_targets() {
        val util = ChatResourceText.source(FILE_SHARE_UTIL)
        val chooser = CallSourceBlocks.body(util, "fun newShareContentIntent(")
        val useCase = ChatResourceText.source(SHARE_IMAGE_USE_CASE)
        val path = chooser + "\n" + useCase
        assertTrue(
            "EXTRA_EXCLUDE_COMPONENTS" in path,
            "ZC-2799: the image share chooser does not exclude ZChat's own share target (no EXTRA_EXCLUDE_COMPONENTS)",
        )
        assertTrue(
            "ZchatShareExclusions.excluded" in path,
            "ZC-2799: the image share chooser's exclusions are not ZchatShareExclusions.excluded (own and other ZChat builds)",
        )
    }

    @Test
    fun the_own_provider_refusal_has_its_own_english_and_spanish_text() {
        val en = ChatResourceText.strings("values")[OWN_REFUSAL_KEY] ?: fail("ZC-2799: no English string $OWN_REFUSAL_KEY")
        val es = ChatResourceText.strings("values-es")[OWN_REFUSAL_KEY] ?: fail("ZC-2799: no Spanish string $OWN_REFUSAL_KEY")
        assertTrue(en.isNotBlank() && es.isNotBlank(), "ZC-2799: $OWN_REFUSAL_KEY is blank")
        assertNotEquals(en.trim(), es.trim(), "ZC-2799: the Spanish $OWN_REFUSAL_KEY is the English text")
        for (text in listOf(en, es)) {
            assertFalse(text.contains("revoked", ignoreCase = true), "ZC-2799: the own-file refusal still blames revoked access: $text")
            assertFalse(text.contains("revoc", ignoreCase = true), "ZC-2799: the own-file refusal still blames revoked access: $text")
        }
        ChatResourceText.stringId(OWN_REFUSAL_KEY) ?: fail("ZC-2799: no R.string.$OWN_REFUSAL_KEY in this build")
    }

    @Test
    fun from_send_intent_reports_the_own_provider_refusal_with_that_text() {
        val store = ChatResourceText.source(PENDING_SHARE_STORE)
        val fromSendIntent = CallSourceBlocks.body(store, "fun fromSendIntent(")
        assertTrue("ownAuthority" in fromSendIntent, "the own-provider refusal is gone from fromSendIntent")
        assertTrue(
            "R.string.$OWN_REFUSAL_KEY" in fromSendIntent,
            "ZC-2799: fromSendIntent never reports R.string.$OWN_REFUSAL_KEY; a refused own file says \"may have revoked access\"",
        )
    }

    private companion object {
        const val OWN_REFUSAL_KEY = "chat_share_refused_own_app"
        const val FILE_SHARE_UTIL = "ui-lib/src/main/java/co/electriccoin/zcash/ui/util/FileShareUtil.kt"
        const val SHARE_IMAGE_USE_CASE = "ui-lib/src/main/java/co/electriccoin/zcash/ui/common/usecase/ShareImageUseCase.kt"
        const val PENDING_SHARE_STORE = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/share/PendingShareStore.kt"
    }
}
