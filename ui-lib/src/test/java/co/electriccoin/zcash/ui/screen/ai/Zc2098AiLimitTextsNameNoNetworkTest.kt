package co.electriccoin.zcash.ui.screen.ai

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ZC-2098 (low; noipfix2131 report, 17 Nov 2026): ai_signup_limit and ai_signin_too_many say "from this network" /
 * "desde esta red". From 2.13.1 ZChat's server keeps no IP address and limits new AI accounts and sign-ins for all
 * users together or per account, never per network, so the sentence blames the user's network for a limit it has
 * nothing to do with.
 *
 * Must hold: neither sentence names a network in English or Spanish, each still says to try again later, and the
 * fixed English sentences AiApiClient gives (SIGN_IN_TEXTS) equal the resources word for word
 * (AiSignInErrorsHaveTextsTest pins that pairing).
 */
class Zc2098AiLimitTextsNameNoNetworkTest {
    private val en by lazy { ChatResourceText.strings("values") }
    private val es by lazy { ChatResourceText.strings("values-es") }

    @Test
    fun `the limit texts name no network`() {
        for (key in KEYS) {
            val english = en.getValue(key)
            val spanish = es.getValue(key)
            assertFalse(Regex("(?i)network").containsMatchIn(english), "ZC-2098: $key still names a network: $english")
            assertFalse(Regex("(?i)\\bred\\b").containsMatchIn(spanish), "ZC-2098: $key aún nombra una red: $spanish")
            assertTrue("Try again later." in english, "$key: $english")
            assertTrue("Inténtalo de nuevo más tarde." in spanish, "$key: $spanish")
        }
    }

    @Test
    fun `the client's fixed sentences name no network`() {
        val client = ChatResourceText.source("ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/ai/AiApiClient.kt")
        assertFalse("from this network" in client, "ZC-2098: AiApiClient.SIGN_IN_TEXTS still says from this network")
    }

    private companion object {
        val KEYS = listOf("ai_signin_too_many", "ai_signup_limit")
    }
}
