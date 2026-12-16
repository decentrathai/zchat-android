package co.electriccoin.zcash.ui.screen.chat.usecase

import co.electriccoin.zcash.ui.common.model.SaplingDepositException
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-4069 final review round on 03acae4a3b (Fable F2, F3 and nit N4). A refused automatic step's notice is a toast, so
 * it keeps the money clause first and stays short (about 110 characters with a contact's name): "<name>: setup step not
 * sent, nothing paid." then why. The change case of an automatic step gives no "smaller amount" advice (the user chose
 * no amount): "Try again after your funds confirm." A group step says "group step". The Send screen's sentences stay
 * as they are. English in ChatSendCopy, the same four notices as string resources in English and Spanish, and each
 * Spanish key carries its own note marking it an agent draft for native review.
 *
 * The group form and the parts reader are reached by name (they are new). Every name is synthetic.
 */
class SaplingStepNoticeTextsNu8Test {
    private companion object {
        const val NAME = "Ana Martinez"
        const val LIMIT = 110
        const val SETUP = "$NAME: setup step not sent, nothing paid."
        const val GROUP = "$NAME: group step not sent, nothing paid."
        const val CHANGE_ADVICE = "Try again after your funds confirm."
        val KEYS =
            listOf(
                "chat_send_sapling_step_refused",
                "chat_send_sapling_step_refused_change",
                "chat_send_sapling_group_step_refused",
                "chat_send_sapling_group_step_refused_change",
            )
    }

    private fun setup(text: String): String = ChatSendCopy.saplingStepRefused(NAME, text)

    private fun group(text: String): String =
        ChatSendCopy::class.java
            .getMethod("saplingGroupStepRefused", String::class.java, String::class.java)
            .invoke(ChatSendCopy, NAME, text) as String

    @Test
    fun f2_setup_step_notices_put_the_money_clause_first_and_fit_a_toast() {
        for (deposit in SaplingDepositException.MESSAGES) {
            val text = setup(deposit)
            assertTrue(text.startsWith(SETUP), "the money clause is not first: $text")
            assertTrue(text.length <= LIMIT, "too long for a toast (${text.length}): $text")
            assertFalse("Nothing was paid" in text, "an automatic step must not say the whole operation paid nothing: $text")
        }
    }

    @Test
    fun f3_the_change_case_of_an_automatic_step_says_wait_never_a_smaller_amount() {
        val text = setup(SaplingDepositException.CHANGE_MESSAGE)
        assertTrue(text.endsWith(CHANGE_ADVICE), "the change case's advice: $text")
        assertFalse("smaller amount" in text, "an automatic step has no amount the user chose: $text")
        assertTrue("Sapling" in setup(SaplingDepositException.MESSAGE), "the recipient case says why")
    }

    @Test
    fun n4_group_step_notices_say_group_step_and_fit_a_toast() {
        for (deposit in SaplingDepositException.MESSAGES) {
            val text = group(deposit)
            assertTrue(text.startsWith(GROUP), "the group notice: $text")
            assertTrue(text.length <= LIMIT, "too long for a toast (${text.length}): $text")
            assertTrue(ChatSendCopy.isListScreenNotice(text), "the list and group screens do not show: $text")
        }
        assertTrue(group(SaplingDepositException.CHANGE_MESSAGE).endsWith(CHANGE_ADVICE))
    }

    @Test
    fun the_screen_reads_back_the_name_and_case_of_every_notice() {
        for (deposit in SaplingDepositException.MESSAGES) {
            for (text in listOf(setup(deposit), group(deposit))) {
                val parts = assertNotNull(ChatSendCopy.saplingStepRefusedParts(text), "not read back: $text")
                assertTrue(NAME in parts.toString(), "the name is lost: $parts")
            }
        }
    }

    @Test
    fun the_send_screen_sentences_stay_as_they_are() {
        assertTrue(SaplingDepositException.MESSAGE.startsWith("Not sent. Nothing was paid: "))
        assertTrue(SaplingDepositException.CHANGE_MESSAGE.endsWith("Try a smaller amount or ask for a current address."))
    }

    @Test
    fun english_and_spanish_resources_hold_the_four_notices_and_each_spanish_key_has_its_draft_note() {
        val en = strings("values")
        val es = strings("values-es")
        for (key in KEYS) {
            val english = assertNotNull(en[key]?.second, "values: $key missing")
            assertTrue(english.startsWith("%1\$s: "), "values: $key must start with the name: $english")
            assertTrue(english.length - 4 + NAME.length <= LIMIT, "values: $key too long for a toast: $english")
            val (note, spanish) = assertNotNull(es[key], "values-es: $key missing")
            assertTrue(spanish.startsWith("%1\$s: "), "values-es: $key must start with the name: $spanish")
            assertTrue(note?.contains("Agent draft: native review pending") == true, "values-es: $key has no draft note of its own")
        }
        assertEquals(
            "%1\$s: setup step not sent, nothing paid. Zcash upgrade bars it. Try again after your funds confirm.",
            en["chat_send_sapling_step_refused_change"]?.second?.replace("\\'", "'"),
        )
    }

    /** name -> (the comment right above it, its text) in ui/common/<dir>/chat_send_strings.xml. */
    private fun strings(dir: String): Map<String, Pair<String?, String>> {
        var root: File? = File("").absoluteFile
        while (root != null && !File(root, "ui-lib/src/main/res").isDirectory) root = root.parentFile
        val lines = File(assertNotNull(root), "ui-lib/src/main/res/ui/common/$dir/chat_send_strings.xml").readLines()
        val out = mutableMapOf<String, Pair<String?, String>>()
        val entry = Regex("""^\s*<string name="([^"]+)">(.*)</string>\s*$""")
        for ((i, line) in lines.withIndex()) {
            val m = entry.find(line) ?: continue
            val previous = lines.getOrNull(i - 1)?.trim()
            val note = previous?.takeIf { it.startsWith("<!--") }
            out[m.groupValues[1]] = note to m.groupValues[2]
        }
        return out
    }
}
