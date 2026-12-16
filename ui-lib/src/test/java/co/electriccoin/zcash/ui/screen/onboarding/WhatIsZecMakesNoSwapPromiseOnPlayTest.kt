package co.electriccoin.zcash.ui.screen.onboarding

import co.electriccoin.zcash.ui.R
import co.electriccoin.zcash.ui.common.swap.SwapGateApi
import co.electriccoin.zcash.ui.screen.chat.view.SourceScan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * ZC-2334 (owner W-206, Fable review of ZC-2282): the onboarding "What is ZEC?" dialog (OnboardingHowItWorksView) ends
 * "…buy a small amount on a crypto exchange or swap in-app." The Google Play build hides Swap on every install, so
 * there that clause promises a feature the user cannot reach. The text was also an English-only Kotlin literal
 * (PrivacyCopy.WHAT_IS_ZEC_BODY), so a Spanish phone read it in English (app-texts rule 1).
 *
 * Seam (pinned here):
 * - string resources `onboarding_what_is_zec_body` (the current text, swap clause kept) and
 *   `onboarding_what_is_zec_body_no_swap` (same text without the swap clause) in ui/onboarding/values{,-es}/;
 * - `fun whatIsZecBodyRes(isSwapAvailable: Boolean): Int` (internal or public) in
 *   ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/view/PrivacyCopy.kt, next to the other copy helpers,
 *   answering the first resource when swap is available and the second otherwise; the dialog shows it;
 * - the English literal leaves Kotlin.
 */
class WhatIsZecMakesNoSwapPromiseOnPlayTest {
    private val root = SwapGateApi.repoRoot()

    @Test
    fun `the What is ZEC text is a resource in English and Spanish, with and without the swap clause`() {
        val en = string("values", WITH_SWAP)
        val enNoSwap = string("values", NO_SWAP)
        val es = string("values-es", WITH_SWAP)
        val esNoSwap = string("values-es", NO_SWAP)

        assertEquals("foss keeps the current English text", CURRENT_EN, en)
        assertEquals("Play: the same English text without the swap clause", NO_SWAP_EN, enNoSwap)

        assertTrue("es with swap must keep the swap clause: $es", ES_SWAP_WORDS.any { it in es.lowercase() })
        val esPromises = ES_SWAP_WORDS.filter { it in esNoSwap.lowercase() }
        assertEquals("es without swap must not promise a swap: $esNoSwap", emptyList<String>(), esPromises)
        for ((name, text) in listOf(WITH_SWAP to es, NO_SWAP to esNoSwap)) {
            assertNotEquals("$name: es must be translated, not the English text", string("values", name), text)
            assertTrue("$name: es must still name the Nostr relays: $text", "Nostr" in text && "relay" in text.lowercase())
            assertFalse("$name: es has a placeholder: $text", '%' in text)
        }
    }

    @Test
    fun `the dialog picks the text by swap availability`() {
        assertEquals(WITH_SWAP, resourceName(whatIsZecBodyRes(isSwapAvailable = true)))
        assertEquals(NO_SWAP, resourceName(whatIsZecBodyRes(isSwapAvailable = false)))

        val view =
            SourceScan.stripComments(SwapGateApi.mainSource("ui/screen/onboarding/view/OnboardingHowItWorksView.kt"))
        assertTrue("OnboardingHowItWorksView must show whatIsZecBodyRes(…)", "whatIsZecBodyRes(" in view)
        assertFalse("OnboardingHowItWorksView still shows the English literal WHAT_IS_ZEC_BODY", "WHAT_IS_ZEC_BODY" in view)
    }

    @Test
    fun `the English swap promise is gone from Kotlin`() {
        val hits =
            File(root, "ui-lib/src/main/java")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { "swap in-app" in SourceScan.stripComments(it.readText()) }
                .map { it.name }
                .toList()
        assertEquals("the What is ZEC text must live in string resources only", emptyList<String>(), hits)
    }

    private fun whatIsZecBodyRes(isSwapAvailable: Boolean): Int {
        val owner =
            try {
                Class.forName("co.electriccoin.zcash.ui.screen.chat.view.PrivacyCopyKt")
            } catch (e: ClassNotFoundException) {
                throw AssertionError("PrivacyCopy.kt not compiled", e)
            }
        val method =
            owner.declaredMethods.firstOrNull {
                it.name.startsWith("whatIsZecBodyRes") &&
                    it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType))
            } ?: throw AssertionError("missing seam: fun whatIsZecBodyRes(isSwapAvailable: Boolean): Int in PrivacyCopy.kt (ZC-2334)")
        method.isAccessible = true
        return try {
            method.invoke(null, isSwapAvailable) as Int
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun resourceName(id: Int): String =
        R.string::class.java
            .fields
            .firstOrNull { it.getInt(null) == id }
            ?.name
            ?: throw AssertionError("$id is not an R.string id")

    /** The decoded value of string [name] in ui/onboarding/[dir]/strings.xml. */
    private fun string(
        dir: String,
        name: String,
    ): String {
        val file = File(root, "ui-lib/src/main/res/ui/onboarding/$dir/strings.xml")
        val raw =
            Regex("""<string name="$name"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
                .find(file.readText())
                ?.groupValues
                ?.get(1)
                ?: throw AssertionError("missing string $name in ui/onboarding/$dir/strings.xml")
        return raw
            .replace("\\n", "\n")
            .replace("\\'", "'")
            .replace("\\\"", "\"")
            .replace("&amp;", "&")
    }

    private companion object {
        const val WITH_SWAP = "onboarding_what_is_zec_body"
        const val NO_SWAP = "onboarding_what_is_zec_body_no_swap"

        const val FIRST_PARAGRAPHS =
            "ZEC is the currency of the Zcash blockchain — the technology that powers ZCHAT.\n\n" +
                "You can chat for FREE through Nostr relays, which can't read your messages — no ZEC required. " +
                "ZEC is only needed for Shielded messages, which travel inside Zcash transactions (the most " +
                "private mode) and cost at least 0.00017 ZEC each.\n\n"

        const val CURRENT_EN =
            FIRST_PARAGRAPHS +
                "To add ZEC, a friend can send you some, or you can buy a small amount on a crypto exchange or swap in-app."

        const val NO_SWAP_EN =
            FIRST_PARAGRAPHS + "To add ZEC, a friend can send you some, or you can buy a small amount on a crypto exchange."

        /**
         * Spanish words for an in-app swap (lower case substrings). "intercambio" alone is left out: "casa de
         * intercambio" can name the crypto exchange the text keeps.
         */
        val ES_SWAP_WORDS =
            listOf("swap", "intercambiar", "permut", "canje", "en la app", "en la aplicación", "dentro de la app")
    }
}
