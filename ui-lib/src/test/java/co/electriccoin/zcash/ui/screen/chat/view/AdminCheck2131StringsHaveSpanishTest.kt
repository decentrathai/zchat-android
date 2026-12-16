package co.electriccoin.zcash.ui.screen.chat.view

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-691 (spec draft 4 section 3, "Spanish drafts by the lane, listed for review"; skill app-texts; section 7 pair 4
 * test 23) — the six new admin-card texts of 2.13.1 exist in Spanish (drafts for the native-speaker pass), are
 * translated, keep the English placeholders, and keep the names the code depends on: the mode name "Shielded" (kept in
 * Spanish, as the other Spanish texts do) and the version "2.13".
 *
 * At `1bde12231` none of the keys exists in either language.
 */
class AdminCheck2131StringsHaveSpanishTest {
    private val en by lazy { ChatResourceText.strings("values") }
    private val es by lazy { ChatResourceText.strings("values-es") }

    private val keys =
        listOf(
            "group_admin_settles_after_verify",
            "group_admin_settles_by_answer",
            "group_admin_old_version",
            "group_admin_waiting_key",
            "group_admin_reinvite_waits",
            "group_admin_reinvite_no_route",
        )

    @Test
    fun every_new_key_is_translated_with_the_same_placeholders() {
        for (key in keys) {
            val english = assertNotNull(en[key], "no English $key")
            val spanish = assertNotNull(es[key], "no Spanish $key")
            assertNotEquals(english, spanish, "$key is not translated")
            assertEquals(
                SpanishSendPaymentDialogTest.placeholders(english).sorted(),
                SpanishSendPaymentDialogTest.placeholders(spanish).sorted(),
                "$key: the Spanish placeholders differ",
            )
        }
    }

    @Test
    fun the_spanish_keeps_the_mode_name_and_the_version() {
        val byAnswer = assertNotNull(es["group_admin_settles_by_answer"], "no Spanish group_admin_settles_by_answer")
        assertTrue("Shielded" in byAnswer, "the Spanish answer text does not name the Shielded mode: $byAnswer")
        assertTrue("2.13" in byAnswer, "the Spanish answer text does not name the version it needs: $byAnswer")
        val old = assertNotNull(es["group_admin_old_version"], "no Spanish group_admin_old_version")
        assertTrue("2.13" in old, "the Spanish old-version text does not name 2.13: $old")
    }
}
