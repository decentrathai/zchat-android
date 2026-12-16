package co.electriccoin.zcash.ui.screen.chat.view

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-691 (spec draft 4 section 3; Fable audit 3 finding 2; skill app-texts; section 7 pair 4 test 22) — the six new
 * texts of the admin card, in the spec's English word for word, each saying no more than the code does, and the card
 * shows each of them.
 *
 * - The English of `group_admin_settles_after_verify`, `group_admin_settles_by_answer`, `group_admin_old_version`,
 *   `group_admin_waiting_key`, `group_admin_reinvite_waits` and `group_admin_reinvite_no_route` is the spec's.
 * - What they promise: settling after the verified mark "pays nothing" and sends "one free relay query"; the answer
 *   that settles is the admin's Shielded message, "A reply over the relays does not count", and each side pays what a
 *   Shielded message costs; a waiting key change means new messages here can't be read; a waiting re-invite offers Join
 *   only after the verified mark; and the card never says a group "asks" for anything automatic.
 * - The card (`GroupSettingsView.kt`) shows the six keys, keeps 2.13.0's `group_admin_candidate_verify` for a chat whose
 *   proof cannot settle the group by itself (no "settles" sentence there), and keeps the Confirm button.
 *
 * At `1bde12231` the keys do not exist and the card shows none of them.
 */
class UnprovenAdminTextsTest {
    private val en by lazy { ChatResourceText.strings("values") }

    private val expectedEnglish =
        mapOf(
            "group_admin_settles_after_verify" to
                "When you mark it as verified, this group settles by itself: ZChat applies the admin’s waiting changes " +
                "as far as this phone has them, and asks the admin for the member list with one free relay query. This " +
                "pays nothing.",
            "group_admin_settles_by_answer" to
                "It also settles when %1\$s, on ZChat 2.13 or newer, answers a short Shielded message from you with a " +
                "Shielded message. A reply over the relays does not count. A quoted reply does not count either. Each of " +
                "you pays what a Shielded message costs; ZChat shows your price first.",
            "group_admin_old_version" to
                "%1\$s’s ZChat is older than 2.13 and cannot answer that way. Ask them to update to 2.13 or newer, or " +
                "compare the safety number outside this chat.",
            "group_admin_waiting_key" to
                "If the admin changes the group key meanwhile, this phone can’t read new messages here until the admin " +
                "is confirmed.",
            "group_admin_reinvite_waits" to
                "An invitation back to this group is waiting, but this phone can’t confirm it is from the group’s admin. " +
                "Compare your safety number with %1\$s outside this chat and mark it as verified; Join is then offered.",
            "group_admin_reinvite_no_route" to
                "An invitation back to this group is waiting, but this phone can’t confirm this group’s admin. Ask the " +
                "admin to create a new group.",
        )

    /** The spec's English drafts use the typographic apostrophe of the existing card texts. */
    private fun typographic(text: String): String = text.replace("'", "’")

    @Test
    fun the_six_texts_are_the_spec_s_english() {
        expectedEnglish.forEach { (key, english) -> assertEquals(typographic(english), en[key], "English $key") }
    }

    @Test
    fun the_texts_promise_what_the_code_does() {
        val afterVerify = assertNotNull(en["group_admin_settles_after_verify"], "no group_admin_settles_after_verify")
        assertTrue("pays nothing" in afterVerify, "settling after the verified mark does not say it pays nothing")
        assertTrue("one free relay query" in afterVerify, "settling after the verified mark does not name its one free relay query")
        val byAnswer = assertNotNull(en["group_admin_settles_by_answer"], "no group_admin_settles_by_answer")
        assertTrue("answers a short Shielded message from you" in byAnswer, "the text does not say the user's own message is short")
        assertTrue("A reply over the relays does not count" in byAnswer, "the text lets a relay reply count")
        assertTrue("ZChat shows your price first" in byAnswer, "the text does not say the price is shown first")
        val waiting = assertNotNull(en["group_admin_waiting_key"], "no group_admin_waiting_key")
        assertTrue("can’t read new messages" in waiting, "the waiting key text does not say what is lost")
        val reinvite = assertNotNull(en["group_admin_reinvite_waits"], "no group_admin_reinvite_waits")
        assertTrue("mark it as verified; Join is then offered" in reinvite, "the waiting re-invite does not say what offers Join")
        for ((key, text) in expectedEnglish.keys.associateWith { en[it].orEmpty() }) {
            assertFalse("automatic" in text.lowercase(), "$key says \"automatic\"")
        }
    }

    @Test
    fun the_card_shows_the_six_texts_and_keeps_the_confirm_route() {
        val card = ChatResourceText.source("ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/view/GroupSettingsView.kt")
        for (key in expectedEnglish.keys) assertTrue("R.string.$key" in card, "the card never shows $key")
        assertTrue("R.string.group_admin_candidate_verify" in card, "the card no longer shows the verify step for another chat")
        assertTrue("R.string.group_admin_check_button" in card, "the card lost its Confirm button")
        assertTrue("R.string.group_admin_check_body_address" in card, "the card lost the body for the admin's address")
    }
}
