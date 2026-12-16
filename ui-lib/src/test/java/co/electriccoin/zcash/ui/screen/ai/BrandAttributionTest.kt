package co.electriccoin.zcash.ui.screen.ai

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2120 (owner W-174, 17 Nov 2026): 2.13.1 names the services it is built on, within their brand rules.
 *
 * - Venice (venice.ai/brand): apps powered by Venice may show the official "Built in Venice" badge; the dark badge on a
 *   light background, the light badge on a dark one; approved files only, never redrawn, recoloured or stretched. The
 *   AI tab shows it, and a tap opens https://venice.ai in the browser (the app's ExternalUrl route, nothing sent).
 * - NEAR Intents (1ClickSwap API Terms 3.5, 4.7(a)): names and marks only to identify Intents Technology as the
 *   technology provider; no partnership or endorsement wording, no hint that ZChat runs the service. The Swap screen
 *   says "Swaps via NEAR Intents (1Click API)" beside the official NEAR Intents logo (Brand Hub file, exact copy, the
 *   colourway that fits the background; W-174 addendum). No separate official 1Click mark exists, so 1Click is text.
 * - About carries the trademark and no-affiliation notice.
 *
 * Before the fix none of this exists: no badge drawables, no VeniceBadge, no texts.
 */
class BrandAttributionTest {
    private val repo: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "ui-lib/src/main/res/ui").isDirectory) dir = dir.parentFile
        assertNotNull(dir, "repo root not found")
    }
    private val res get() = File(repo, "ui-lib/src/main/res/ui")
    private val src get() = File(repo, "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen")

    @Test
    fun both_official_badges_are_exact_vector_copies_with_the_same_geometry() {
        val dark = vectorPaths("built_in_venice_dark")
        val light = vectorPaths("built_in_venice_light")
        assertEquals(9, dark.size, "the official badge has 9 paths")
        assertEquals(dark.map { it.first }, light.map { it.first }, "dark and light badges must share their geometry")
        assertEquals(setOf("#FF0E2942"), dark.map { it.second }.toSet(), "dark badge colour (official #0E2942)")
        assertEquals(setOf("#FFF7F5ED"), light.map { it.second }.toSet(), "light badge colour (official #F7F5ED)")
        for (name in listOf("built_in_venice_dark", "built_in_venice_light")) {
            val v = vectorRoot(name)
            assertEquals("95", v.getAttribute("android:viewportWidth"), name)
            assertEquals("44", v.getAttribute("android:viewportHeight"), name)
            assertEquals("95dp", v.getAttribute("android:width"), name)
            assertEquals("44dp", v.getAttribute("android:height"), name)
        }
    }

    @Test
    fun the_badge_links_to_venice_and_follows_the_background() {
        val badge = Class.forName("co.electriccoin.zcash.ui.screen.ai.VeniceBadge")
        assertEquals("https://venice.ai", badge.getField("URL").get(null))
        val instance = badge.getField("INSTANCE").get(null)
        val pick = badge.getMethod("badgeForBackgroundLuminance", java.lang.Float.TYPE)
        val drawables = Class.forName("co.electriccoin.zcash.ui.R\$drawable")
        val darkBadge = drawables.getField("built_in_venice_dark").getInt(null)
        val lightBadge = drawables.getField("built_in_venice_light").getInt(null)
        // Nightwire dark and daylight backgrounds (ChatThemeColors), plus plain black and white.
        for (bg in listOf(Color(0xFF080B12), Color(0xFF121212), Color.Black)) {
            assertEquals(lightBadge, pick.invoke(instance, bg.luminance()), "light badge on dark $bg")
        }
        for (bg in listOf(Color(0xFFF4F0E6), Color(0xFFF5F5F5), Color.White)) {
            assertEquals(darkBadge, pick.invoke(instance, bg.luminance()), "dark badge on light $bg")
        }
    }

    @Test
    fun the_ai_tab_shows_the_badge_and_opens_venice_through_the_external_url_route() {
        val view = File(src, "ai/AiTabView.kt").readText()
        assertTrue("VeniceBadge.badgeForBackgroundLuminance(" in view, "AiTabView does not draw the badge")
        assertTrue("R.string.ai_venice_badge_cd" in view, "the badge has no spoken label")
        assertFalse("ContentScale.FillBounds" in view, "the badge must never be stretched")
        val tab = File(src, "ai/AndroidAiTab.kt").readText()
        assertTrue("ExternalUrl(VeniceBadge.URL)" in tab, "a badge tap must open venice.ai through ExternalUrl")
        val badgeSrc = File(src, "ai/VeniceBadge.kt").readText()
        for (net in listOf("okhttp", "HttpURLConnection", "ktor", "URL(")) {
            assertFalse(net in badgeSrc, "VeniceBadge must make no network call ($net)")
        }
    }

    @Test
    fun the_swap_screen_identifies_near_intents_as_the_provider() {
        assertEquals("Swaps via NEAR Intents (1Click API)", strings("swap", "values")["swap_provider_note"])
        val es = strings("swap", "values-es")["swap_provider_note"] ?: fail("values-es has no swap_provider_note")
        assertTrue("NEAR Intents" in es && "1Click" in es, "Spanish keeps the provider names: $es")
        assertNotEquals("Swaps via NEAR Intents (1Click API)", es)
        // 1ClickSwap API Terms 3.5 / 4.7(a): identification only, never partnership, endorsement or operation.
        for (dir in listOf("values", "values-es")) {
            for (key in listOf("swap_provider_note", "swap_provider_logo_cd")) {
                val text = (strings("swap", dir)[key] ?: fail("$dir has no $key")).lowercase()
                for (word in listOf("partner", "powered", "endorse", "official", "socio", "respald", "operad")) {
                    assertFalse(word in text, "$dir/$key implies more than identification: $text")
                }
            }
        }
        val view = File(src, "swap/SwapView.kt").readText()
        assertTrue("R.string.swap_provider_note" in view, "SwapView does not show the provider line")
        val note = view.substringAfter("fun SwapProviderNote", "").substringBefore("\n}\n")
        assertTrue(note.isNotEmpty(), "SwapView has no SwapProviderNote")
        assertTrue("NearIntentsMark.logoForBackgroundLuminance(" in note, "the line shows the NEAR Intents logo")
        assertTrue("R.string.swap_provider_logo_cd" in note, "the logo has no spoken label")
        assertFalse("clickable" in note, "the provider line is identification, not a link")
        assertFalse("ContentScale.FillBounds" in note, "the logo must never be stretched")
    }

    @Test
    fun the_near_intents_logos_are_exact_copies_in_both_colourways() {
        val onLight = swapVectorPaths("near_intents_logo_on_light")
        val onDark = swapVectorPaths("near_intents_logo_on_dark")
        assertEquals(11, onLight.size, "the official primary logo has 11 paths")
        assertEquals(onLight.map { it.first }, onDark.map { it.first }, "both colourways share their geometry")
        assertEquals(listOf("#FF000000", "#FFFB4D01"), onLight.map { it.second }.distinct(), "Primary_Black colours")
        assertEquals(listOf("#FFECECE9", "#FFFB4D01"), onDark.map { it.second }.distinct(), "Primary_White colours")
        val mark = Class.forName("co.electriccoin.zcash.ui.screen.swap.NearIntentsMark")
        val pick = mark.getMethod("logoForBackgroundLuminance", java.lang.Float.TYPE)
        val instance = mark.getField("INSTANCE").get(null)
        val drawables = Class.forName("co.electriccoin.zcash.ui.R\$drawable")
        assertEquals(
            drawables.getField("near_intents_logo_on_dark").getInt(null),
            pick.invoke(instance, Color(0xFF080B12).luminance())
        )
        assertEquals(
            drawables.getField("near_intents_logo_on_light").getInt(null),
            pick.invoke(instance, Color(0xFFF4F0E6).luminance())
        )
    }

    @Test
    fun about_carries_the_trademark_and_no_affiliation_notice() {
        assertEquals(
            "Venice and NEAR Intents are trademarks of their respective owners. ZChat is independent and not " +
                "affiliated with or endorsed by them.",
            strings("about", "values")["about_trademark_notice"]
        )
        val es = strings("about", "values-es")["about_trademark_notice"] ?: fail("values-es has no notice")
        assertTrue("Venice" in es && "NEAR Intents" in es, es)
        assertNotEquals(strings("about", "values")["about_trademark_notice"], es)
        assertTrue("R.string.about_trademark_notice" in File(src, "about/view/AboutView.kt").readText())
    }

    @Test
    fun the_badge_label_exists_in_every_language() {
        for (dir in listOf("values", "values-es")) {
            val cd = strings("common", dir, "ai_strings.xml")["ai_venice_badge_cd"] ?: fail("$dir: ai_venice_badge_cd")
            assertTrue("Built in Venice" in cd && "venice.ai" in cd, "$dir: $cd")
        }
    }

    private fun vectorRoot(name: String): Element {
        val f = File(res, "common/drawable/$name.xml")
        assertTrue(f.isFile, "missing drawable ${f.path}")
        return parse(f).documentElement
    }

    private fun parse(f: File) =
        DocumentBuilderFactory
            .newInstance()
            .newDocumentBuilder()
            .parse(f)

    private fun swapVectorPaths(name: String): List<Pair<String, String>> {
        val f = File(res, "swap/drawable/$name.xml")
        assertTrue(f.isFile, "missing drawable ${f.path}")
        val nodes = parse(f).getElementsByTagName("path")
        return (0 until nodes.length).map {
            val p = nodes.item(it) as Element
            p.getAttribute("android:pathData") to p.getAttribute("android:fillColor")
        }
    }

    private fun vectorPaths(name: String): List<Pair<String, String>> {
        val nodes = vectorRoot(name).getElementsByTagName("path")
        return (0 until nodes.length).map {
            val p = nodes.item(it) as Element
            p.getAttribute("android:pathData") to p.getAttribute("android:fillColor")
        }
    }

    private fun strings(
        screen: String,
        dir: String,
        file: String = "strings.xml"
    ): Map<String, String> {
        val f = File(res, "$screen/$dir/$file")
        if (!f.isFile) return emptyMap()
        val nodes = parse(f).getElementsByTagName("string")
        return (0 until nodes.length).associate {
            val e = nodes.item(it) as Element
            e.getAttribute("name") to e.textContent.replace("\\'", "'")
        }
    }
}
