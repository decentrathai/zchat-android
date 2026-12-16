package co.electriccoin.zcash.ui.screen.chat.view

import co.electriccoin.zcash.ui.screen.chat.model.AdminCandidateSource
import co.electriccoin.zcash.ui.screen.chat.model.GroupAdminCheck
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-691 review follow-up (Fable review of ae96055a6, finding 4; spec draft 4 section 3; skill app-texts) — what the
 * card says about the admin's answer, and when it says it.
 *
 * - The text: the answer that settles the group is the admin answering with a SHORT Shielded message (the probe's answer
 *   is read only as an ordinary message the ratchet opens under the probe id, `noteLegacyKeyEvidence`), and a quoted
 *   reply does not count. English and Spanish both say so. (UnprovenAdminTextsTest pins 2.13.1's first English draft
 *   word for word; the fix updates that pin to its new sentence.)
 * - The condition: the sentence (`preUpdateMark`, GAC:586) shows only when the pre-update mark stands AND no claim mark
 *   stands; the answer cannot prove the chat while a claim stands (`chatAtAddressProves` requires no claim, GAC:228).
 *
 * At ae96055a6 the English says "answers a Shielded message from you with a Shielded message" (no "short", no quoted
 * reply) and the card sets `preUpdateMark` whenever the pre-update mark stands, whatever the claim mark.
 * All addresses and keys are synthetic.
 */
class SettlesByAnswerSaysAShortShieldedMessageTest {
    private val en by lazy { ChatResourceText.strings("values") }
    private val es by lazy { ChatResourceText.strings("values-es") }

    @Test
    fun the_english_says_a_short_shielded_message_and_that_a_quoted_reply_does_not_count() {
        val text = assertNotNull(en["group_admin_settles_by_answer"], "no group_admin_settles_by_answer").lowercase()
        assertTrue("short shielded message" in text, "the English does not say the admin answers with a short Shielded message: $text")
        assertTrue(
            Regex("""quoted reply[^.]*does not count""").containsMatchIn(text),
            "the English does not say a quoted reply does not count: $text",
        )
    }

    @Test
    fun the_spanish_says_a_short_shielded_message_and_that_a_quoted_reply_does_not_count() {
        val text = assertNotNull(es["group_admin_settles_by_answer"], "no Spanish group_admin_settles_by_answer").lowercase()
        assertTrue(
            Regex("""mensaje shielded (corto|breve)|(corto|breve) mensaje shielded""").containsMatchIn(text),
            "the Spanish does not say the admin answers with a short Shielded message: $text",
        )
        assertTrue(
            Regex("""respuesta (citada|con cita)[^.]*no cuenta""").containsMatchIn(text),
            "the Spanish does not say a quoted reply does not count: $text",
        )
    }

    @Test
    fun the_card_shows_the_answer_sentence_only_with_the_pre_update_mark_and_no_claim_mark() {
        val marked = Src.adminAtAddress().also { it.legacyMarks[A] = "synthetic-legacy-mark" }
        val onlyMark = GroupAdminCheck.candidate(marked.prefs, A, "Admin", AdminCandidateSource.ADDRESS, Src.info(marked))
        assertTrue(onlyMark.settlesByVerify, "fixture: the chat at the admin's address does not settle by the verified mark")
        assertTrue(onlyMark.preUpdateMark, "the pre-update mark alone does not show the answer sentence")

        val claimed =
            Src.adminAtAddress().also {
                it.legacyMarks[A] = "synthetic-legacy-mark"
                it.claims[A] = "synthetic-claim-mark"
            }
        val markAndClaim = GroupAdminCheck.candidate(claimed.prefs, A, "Admin", AdminCandidateSource.ADDRESS, Src.info(claimed))
        assertFalse(
            markAndClaim.preUpdateMark,
            "the card shows the answer sentence while a claim mark stands, where the answer cannot prove the chat",
        )

        val none = Src.adminAtAddress()
        val noMark = GroupAdminCheck.candidate(none.prefs, A, "Admin", AdminCandidateSource.ADDRESS, Src.info(none))
        assertFalse(noMark.preUpdateMark, "the card shows the answer sentence with no pre-update mark")
    }
}
