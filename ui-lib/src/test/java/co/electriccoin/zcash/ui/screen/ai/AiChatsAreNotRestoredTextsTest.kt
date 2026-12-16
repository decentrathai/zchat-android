package co.electriccoin.zcash.ui.screen.ai

import co.electriccoin.zcash.ui.regression.PolSourceFiles
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-2558 (low, lost-phone texts, 2.13.1): AI chats and AI pictures are kept only on the phone (AiHistory.kt), and
 * restoring the recovery phrase on another phone does not bring them back. The backup, Reset and Destroy All screens
 * never say so plainly: the backup screens speak of funds only, Reset says "do not count on it to bring this data back"
 * without naming the AI chats, and Destroy All lists AI chats among what it erases without saying the phrase does not
 * restore them.
 *
 * Wanted, one plain sentence per screen, en and es (app-texts; agent Spanish is a draft for the native-speaker pass):
 * - [BACKUP_KEY] in `ui/seed_recovery/values{,-es}/strings.xml`, shown by WalletBackupDetailView.kt or
 *   WalletBackupView.kt;
 * - [RESET_KEY] in `ui/delete_wallet/values{,-es}/strings.xml`, shown by ResetZashiView.kt / ResetZashiVM.kt;
 * - [DESTROY_KEY] in `ui/common/values{,-es}/destroy_identity_strings.xml`, shown by DestroyOptionsView.kt or
 *   EnhancedDestroyView.kt.
 *
 * Honest wording (rule 2): Reset with "Keep encrypted app data" checked keeps the AI chats on this phone and restoring
 * the same phrase here brings them back, so the Reset sentence speaks of another phone / a new phone, not "lost".
 */
class AiChatsAreNotRestoredTextsTest {
    private val en by lazy { ChatResourceText.strings("values") }
    private val es by lazy { ChatResourceText.strings("values-es") }

    @Test
    fun `the backup screen says AI chats and pictures are not restored with the wallet`() {
        assertSaysNotRestored(BACKUP_KEY)
        assertShownByOneOf(
            BACKUP_KEY,
            "screen/home/backup/WalletBackupDetailView.kt",
            "screen/walletbackup/WalletBackupView.kt",
        )
    }

    @Test
    fun `the reset screen says AI chats and pictures are not restored with the wallet`() {
        assertSaysNotRestored(RESET_KEY)
        assertShownByOneOf(RESET_KEY, "screen/deletewallet/ResetZashiView.kt", "screen/deletewallet/ResetZashiVM.kt")
    }

    @Test
    fun `the Destroy All screen says AI chats and pictures are not restored with the wallet`() {
        assertSaysNotRestored(DESTROY_KEY)
        assertShownByOneOf(
            DESTROY_KEY,
            "screen/enhanceddestroy/view/DestroyOptionsView.kt",
            "screen/enhanceddestroy/view/EnhancedDestroyView.kt",
        )
    }

    private fun assertSaysNotRestored(key: String) {
        val english = assertNotNull(en[key], "ZC-2558: no English text $key (AI chats are not restored)")
        assertTrue(
            sentences(english).any { s ->
                "ai chats" in s && "pictures" in s && NOT_RESTORED_EN.any { it in s }
            },
            "ZC-2558: English $key must say in one sentence that AI chats and pictures are not restored with the " +
                "wallet (one of $NOT_RESTORED_EN); got \"$english\"",
        )
        val spanish = assertNotNull(es[key], "ZC-2558: no Spanish text $key")
        assertNotEquals(english, spanish, "$key is not translated")
        assertTrue(
            sentences(spanish).any { s ->
                "chats de ia" in s && ("imágenes" in s || "fotos" in s) && NOT_RESTORED_ES.containsMatchIn(s)
            },
            "ZC-2558: Spanish $key must say in one sentence that «chats de IA» and «imágenes» are not restored; " +
                "got \"$spanish\"",
        )
        assertEquals(placeholders(english), placeholders(spanish), "$key: the Spanish placeholders differ")
    }

    private fun assertShownByOneOf(
        key: String,
        vararg paths: String
    ) {
        val shown = paths.any { Regex("""R\.string\.$key\b""").containsMatchIn(PolSourceFiles.main(it).readText()) }
        assertTrue(shown, "ZC-2558: none of ${paths.toList()} shows R.string.$key")
    }

    private fun sentences(text: String): List<String> = text.lowercase().split(Regex("""[.;:!?](\s|$)"""))

    private fun placeholders(text: String): Set<String> =
        Regex("""%(\d+\$)?[sdf]""").findAll(text).map { it.value }.toSet()

    private companion object {
        const val BACKUP_KEY = "wallet_backup_ai_not_restored"
        const val RESET_KEY = "delete_wallet_ai_not_restored"
        const val DESTROY_KEY = "destroy_ai_not_restored"

        val NOT_RESTORED_EN =
            listOf(
                "not restored",
                "not restore",
                "n't restore",
                "not bring them back",
                "not come back",
                "not brought back",
            )
        val NOT_RESTORED_ES = Regex("""\bno\b[^.]*\b(restaura|recupera|devuelve|vuelve|trae)""")
    }
}
