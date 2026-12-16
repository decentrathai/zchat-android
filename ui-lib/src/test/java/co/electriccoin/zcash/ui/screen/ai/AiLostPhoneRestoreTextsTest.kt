package co.electriccoin.zcash.ui.screen.ai

import co.electriccoin.zcash.ui.regression.PolSourceFiles
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2557 (medium, lost-phone texts, 2.13.1): a user whose phone is lost or stolen is never told what happens to the
 * AI credit. The facts (Opus trace 22 Nov 2026):
 * - the AI account is opened with a sign-in key derived from the wallet's recovery phrase (AiSignInKey.kt), so
 *   restoring the same phrase on a new phone signs in to the same AI account and its balance comes back — for an
 *   account that is linked to the phrase (an unlinked pre-2.13 account is not, see `destroy_stays_ai`,
 *   `ai_notice_link_lost`);
 * - that sign-in replaces the old phone's access key on the server (backend aiSignInKey.ts), so the old phone is
 *   signed out of the AI account;
 * - until then the lost phone can still spend the AI credit.
 *
 * No text in en or es says any of this (grep "new phone", "signed out": nothing for AI). Wanted, one text in each
 * place a user meets the question:
 * - [AI_TAB_KEY] in `ui/common/values{,-es}/ai_strings.xml`, shown by AiTabView.kt in the account / balance area;
 * - [RESTORE_KEY] in `ui/restore_success/values{,-es}/strings.xml`, shown by RestoreSuccessView.kt (every restore
 *   passes that screen).
 *
 * app-texts rule 2: the text may not promise more than the code does, so the English names the linked-account
 * condition and says the old phone keeps access until the phrase is restored elsewhere.
 *
 * Part (b) of ZC-2557, "the balance screen shows when the account last signed in", is NOT pinned: GET
 * /api/v1/ai/balance answers userId, balance, freeTrialAvailable, freeTrialUsd and onFreeTrial only
 * (AiApiClient.balance / BalanceResult.Success hold no sign-in time), so it needs a server field first.
 */
class AiLostPhoneRestoreTextsTest {
    private val en by lazy { ChatResourceText.strings("values") }
    private val es by lazy { ChatResourceText.strings("values-es") }

    @Test
    fun `the AI tab tells what restoring on a new phone does to the AI balance and the old phone`() {
        assertSaysTheLostPhoneFacts(AI_TAB_KEY)
        assertShownBy(AI_TAB_KEY, "screen/ai/AiTabView.kt")
    }

    @Test
    fun `the restore screen tells what restoring does to the AI balance and the old phone`() {
        assertSaysTheLostPhoneFacts(RESTORE_KEY)
        assertShownBy(RESTORE_KEY, "screen/restoresuccess/RestoreSuccessView.kt")
    }

    private fun assertSaysTheLostPhoneFacts(key: String) {
        val english = assertNotNull(en[key], "ZC-2557: no English text $key (lost-phone AI note)")
        val e = english.lowercase()
        val missing =
            buildList {
                if ("recovery phrase" !in e) add("names the recovery phrase")
                if (listOf("new phone", "another phone", "other phone").none { it in e }) add("names the new phone")
                if (listOf("balance", "credit").none { it in e }) add("says the AI balance/credit comes back")
                if (!Regex("""sign(s|ed)?\b[^.]*\bout\b""").containsMatchIn(e)) add("says the old phone is signed out")
                if ("linked" !in e) add("names the linked-account condition (rule 2)")
                if ("until" !in e) add("says the old phone keeps access until then")
            }
        assertTrue(missing.isEmpty(), "ZC-2557: English $key must say: $missing; got \"$english\"")

        val spanish = assertNotNull(es[key], "ZC-2557: no Spanish text $key")
        assertNotEquals(english, spanish, "$key is not translated")
        val s = spanish.lowercase()
        val missingEs =
            buildList {
                if ("frase de recuperación" !in s) add("«frase de recuperación»")
                if ("ia" !in Regex("""\p{L}+""").findAll(s).map { it.value }.toList()) add("«IA»")
                if ("teléfono" !in s) add("«teléfono»")
                if (listOf("saldo", "crédito").none { it in s }) add("«saldo»/«crédito»")
                if (listOf("sesión", "desconect").none { it in s }) add("cierre de sesión del teléfono anterior")
            }
        assertTrue(missingEs.isEmpty(), "ZC-2557: Spanish $key lacks $missingEs; got \"$spanish\"")
        assertEquals(placeholders(english), placeholders(spanish), "$key: the Spanish placeholders differ")
    }

    private fun assertShownBy(
        key: String,
        path: String
    ) {
        val source = PolSourceFiles.main(path).readText()
        assertTrue(
            Regex("""R\.string\.$key\b""").containsMatchIn(source),
            "ZC-2557: $path does not show R.string.$key, so the user never reads the lost-phone AI note there",
        )
    }

    private fun placeholders(text: String): Set<String> =
        Regex("""%(\d+\$)?[sdf]""").findAll(text).map { it.value }.toSet()

    private companion object {
        const val AI_TAB_KEY = "ai_account_restore_note"
        const val RESTORE_KEY = "restore_success_ai_note"
    }
}
