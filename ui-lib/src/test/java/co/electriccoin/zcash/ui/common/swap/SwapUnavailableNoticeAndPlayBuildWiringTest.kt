package co.electriccoin.zcash.ui.common.swap

import co.electriccoin.zcash.ui.screen.chat.view.SourceScan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ZC-2282 (owner W-206): the refusal text and how the build decides.
 *
 * Text (app-texts): `swap_unavailable_region` in English and every shipped locale (en, es), shown by the
 * SwapUnavailableArgs notice. It is neutral: no legal or regulatory claim, no blame, no named company, no
 * placeholder. W-206 hides Swap on every Play install, so the text names no region or country either, e.g.
 * "Swaps are not available in this version of the app."
 *
 * Wiring: DI builds the gate from `BuildConfig.IS_PLAY_BUILD` (store true, foss false). No country is looked up and
 * no library is added for it: no Play Billing and no Google Play services in any build (W-206), and nothing guesses
 * a country from IP, SIM or locale.
 */
class SwapUnavailableNoticeAndPlayBuildWiringTest {
    private val root = SwapGateApi.repoRoot()
    private val res = File(root, "ui-lib/src/main/res")

    @Test
    fun `the neutral notice exists in English and Spanish without legal claims`() {
        val en = stringValue("values") ?: throw AssertionError("missing string swap_unavailable_region in ui-lib res values/")
        val es = stringValue("values-es") ?: throw AssertionError("missing string swap_unavailable_region in ui-lib res values-es/")
        for ((lang, text, banned) in listOf(Triple("en", en, BANNED_EN), Triple("es", es, BANNED_ES))) {
            val lower = text.lowercase()
            assertEquals("$lang: claims in \"$text\"", emptyList<String>(), banned.filter { it in lower })
            assertTrue("$lang: no placeholder in \"$text\"", !text.contains('%'))
            assertTrue("$lang: text is blank", text.isNotBlank())
        }
        assertTrue("es must be translated, not the English text", en.trim() != es.trim())
    }

    @Test
    fun `the notice route shows that text and is registered`() {
        val main = File(root, "ui-lib/src/main/java")
        val users =
            main
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { "R.string.swap_unavailable_region" in SourceScan.stripComments(it.readText()) }
                .toList()
        assertTrue("no main source shows R.string.swap_unavailable_region", users.isNotEmpty())
        val graph = SourceScan.stripComments(SwapGateApi.mainSource("ui/WalletNavGraph.kt"))
        val registered = Regex("""[cC]omposable<SwapUnavailableArgs>""").containsMatchIn(graph)
        assertTrue("WalletNavGraph must register SwapUnavailableArgs", registered)
    }

    @Test
    fun `the build flag reaches DI and decides alone`() {
        val gradle = File(root, "ui-lib/build.gradle.kts").readText()
        val store = SourceScan.braceBlock(gradle, "create(DistributionDimension.STORE.value)")
        val foss = SourceScan.braceBlock(gradle, "create(DistributionDimension.FOSS.value)")
        assertTrue("store must set IS_PLAY_BUILD true", Regex(""""IS_PLAY_BUILD",\s*"true"""").containsMatchIn(store))
        assertTrue("foss must set IS_PLAY_BUILD false", Regex(""""IS_PLAY_BUILD",\s*"false"""").containsMatchIn(foss))

        // ZC-2335: the exact expression on comment-stripped source, not two substrings anywhere in di/ (a comment or a
        // second, constant-argument factory used to satisfy them).
        val module = File(root, "ui-lib/src/main/java/co/electriccoin/zcash/di/UseCaseModule.kt")
        val src = SourceScan.stripComments(module.readText())
        assertTrue(
            "UseCaseModule must import the ui-lib BuildConfig",
            Regex("""(?m)^import co\.electriccoin\.zcash\.ui\.BuildConfig$""").containsMatchIn(src),
        )
        val wiring = Regex("""IsSwapAvailableUseCase\(\s*isPlayBuild\s*=\s*BuildConfig\.IS_PLAY_BUILD\s*\)""")
        assertEquals(
            "UseCaseModule must build IsSwapAvailableUseCase(isPlayBuild = BuildConfig.IS_PLAY_BUILD) once",
            1,
            wiring.findAll(src).count(),
        )
        val builds =
            kotlinText(File(root, "ui-lib/src/main/java/co/electriccoin/zcash/di"))
                .let { Regex("""\bIsSwapAvailableUseCase\(""").findAll(it).count() }
        assertEquals("DI must build IsSwapAvailableUseCase in exactly one place", 1, builds)
    }

    @Test
    fun `no Play Billing or Google Play services dependency in any build`() {
        val declares = Regex("""^\s*"?(\w*[iI]mplementation|\w*[aA]pi)"?\(.*""", RegexOption.MULTILINE)
        val deps =
            listOf("ui-lib/build.gradle.kts", "app/build.gradle.kts")
                .flatMap { path -> declares.findAll(File(root, path).readText()).map { "$path: ${it.value.trim()}" }.toList() }
                .filter { line -> GMS_DEPS.any { it in line.lowercase() } }
        assertEquals("W-206: no Play Billing or Google Play services library", emptyList<String>(), deps)

        val catalog = File(root, "settings.gradle.kts").readText().lowercase()
        val aliases = listOf("billingclient", "com.android.billingclient", "play-services-").filter { it in catalog }
        assertEquals("W-206: no Play Billing or Play services alias in the version catalog", emptyList<String>(), aliases)

        val imports =
            listOf("ui-lib/src/main", "ui-lib/src/foss", "ui-lib/src/store", "app/src/main", "app/src/store", "app/src/foss")
                .flatMap { dir -> filesUnder(dir, "kt", "xml") }
                .filter { f -> f.readText().let { "com.android.billingclient" in it || "getBillingConfig" in it } }
                .map { it.relativeTo(root).path }
        assertEquals("W-206: no Play Billing code in any source set", emptyList<String>(), imports)
    }

    @Test
    fun `the swap gate reads no country from Google Play, IP, SIM or locale`() {
        val gateFiles = filesUnder("ui-lib/src/main/java/co/electriccoin/zcash/ui/common/swap", "kt")
        assertTrue("no swap gate sources yet (ui-lib/src/main/java/.../ui/common/swap)", gateFiles.isNotEmpty())
        val guesses =
            (gateFiles + filesUnder("ui-lib/src/store", "kt")).flatMap { f ->
                val src = SourceScan.stripComments(f.readText())
                GUESSES.filter { it in src }.map { "${f.name}: $it" }
            }
        assertEquals("W-206: the Play build hides Swap on every install, no country is read", emptyList<String>(), guesses)
    }

    private fun filesUnder(
        dir: String,
        vararg extensions: String,
    ): List<File> =
        File(root, dir)
            .walkTopDown()
            .filter { it.isFile && it.extension in extensions }
            .toList()

    /** Every .kt file under [dir], comment-stripped. */
    private fun kotlinText(dir: File): String =
        dir
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .joinToString("\n") { SourceScan.stripComments(it.readText()) }

    /** The value of swap_unavailable_region in any ui-lib res `<screen>/<dir>/` XML file. */
    private fun stringValue(dir: String): String? {
        val pattern = Regex("""<string name="swap_unavailable_region"[^>]*>([^<]*)</string>""")
        return res
            .walkTopDown()
            .filter { it.isFile && it.extension == "xml" && it.parentFile?.name == dir }
            .mapNotNull { pattern.find(it.readText())?.groupValues?.get(1) }
            .firstOrNull()
    }

    private companion object {
        // substrings, lower case, one space apart ("play store" is two words, so it is added apart)
        val BANNED_EN =
            (
                "illegal law legal regulat sanction prohibit forbid banned government complian comply license licence " +
                    "google authorit permitted region country"
            ).split(" ") + "play store"
        val BANNED_ES =
            "ilegal ley legal regula sanci prohib gobierno cumplim licencia google autoridad permitid región region país pais"
                .split(" ")
        val GUESSES =
            (
                "PlayCountrySource countryCode BillingClient getBillingConfig TelephonyManager simCountryIso " +
                    "networkCountryIso Locale.getDefault LocaleList ipapi ipinfo geoip geolocat ip-api ifconfig"
            ).split(" ")
        val GMS_DEPS = listOf("billing", "play-services", "com.google.android.gms", "com.google.firebase")
    }
}
