package co.electriccoin.zcash.ui.screen.swap

import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2359 (owner W-221, 20 Nov 2026): the official, unaltered NEAR Intents logo goes wherever it fits in the swap
 * flows, not only on the Swap screen (ZC-2120 / W-174). The Swap info and Pay info sheets still show the old upstream
 * monochrome wordmark `ic_near_logo`, with no spoken label.
 *
 * After the fix both sheets draw the logo through [NearIntentsMark.logoForBackgroundLuminance] for the sheet's own
 * background (so light and dark themes get the right Brand Hub colourway), label it "NEAR Intents logo", apply no tint,
 * colour filter or stretching, and `ic_near_logo` is gone.
 */
class Zc2359InfoSheetsShowTheNearIntentsLogoTest {
    private val repo: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "ui-lib/src/main/res/ui").isDirectory) dir = dir.parentFile
        assertNotNull(dir, "repo root not found")
    }
    private val res get() = File(repo, "ui-lib/src/main/res/ui")
    private val src get() = File(repo, "ui-lib/src/main/java/co/electriccoin/zcash/ui")

    private val sheets = listOf("screen/swap/info/SwapInfoView.kt", "screen/pay/info/PayInfoView.kt")

    @Test
    fun both_info_sheets_show_the_official_logo_for_the_sheet_background() {
        for (path in sheets) {
            val view = File(src, path).readText()
            assertFalse("ic_near_logo" in view, "$path still shows the old upstream wordmark")
            val image = logoImage(path, view)
            val pick = image.substringAfter("NearIntentsMark.logoForBackgroundLuminance(", "").substringBefore("\n")
            assertTrue(pick.isNotEmpty(), "$path does not pick the logo through NearIntentsMark")
            // The sheet is drawn on ZashiModalBottomSheetDefaults.ContainerColor, which is Surfaces.bgPrimary.
            assertTrue(
                "ZashiColors.Surfaces.bgPrimary.luminance()" in pick ||
                    "ZashiModalBottomSheetDefaults.ContainerColor.luminance()" in pick,
                "$path picks the colourway from a colour that is not the sheet background: $pick"
            )
        }
    }

    @Test
    fun the_logo_has_a_spoken_label_naming_near_intents() {
        for (path in sheets) {
            val image = logoImage(path, File(src, path).readText())
            assertTrue(
                "contentDescription = stringResource(R.string.swap_provider_logo_cd)" in image,
                "$path: the logo has no spoken label"
            )
        }
        for (dir in listOf("values", "values-es")) {
            val cd = strings(dir)["swap_provider_logo_cd"] ?: fail("$dir has no swap_provider_logo_cd")
            assertTrue("NEAR Intents" in cd, "$dir: the label must name NEAR Intents: $cd")
        }
    }

    @Test
    fun the_logo_is_never_tinted_recoloured_or_stretched() {
        for (path in sheets) {
            val image = logoImage(path, File(src, path).readText())
            for (bad in listOf("colorFilter", "ColorFilter", "tint", "alpha", "ContentScale.FillBounds")) {
                assertFalse(bad in image, "$path alters the official logo ($bad)")
            }
            assertTrue("Modifier.height(" in image, "$path: the logo is not sized to the title line")
        }
    }

    @Test
    fun the_old_wordmark_is_gone() {
        for (dir in listOf("drawable", "drawable-night")) {
            assertFalse(File(res, "swap/$dir/ic_near_logo.xml").exists(), "swap/$dir/ic_near_logo.xml still exists")
        }
        val users =
            src
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" && "ic_near_logo" in it.readText() }
                .map { it.relativeTo(src).path }
                .toList()
        assertEquals(emptyList(), users, "ic_near_logo is still used")
    }

    /** The `Image(...)` call in the sheet's title row that shows the NEAR Intents logo. */
    private fun logoImage(
        path: String,
        view: String
    ): String {
        var from = 0
        while (true) {
            val start = view.indexOf("Image(", from)
            if (start < 0) fail("$path has no Image showing the NEAR Intents logo")
            val call = balanced(view, start + "Image".length)
            if ("near" in call.lowercase()) return call
            from = start + 1
        }
    }

    private fun balanced(
        text: String,
        open: Int
    ): String {
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> if (--depth == 0) return text.substring(open, i + 1)
            }
        }
        fail("unbalanced parentheses")
    }

    private fun strings(dir: String): Map<String, String> {
        val f = File(res, "swap/$dir/strings.xml")
        if (!f.isFile) return emptyMap()
        val nodes =
            DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(f)
                .getElementsByTagName("string")
        return (0 until nodes.length).associate {
            val e = nodes.item(it) as Element
            e.getAttribute("name") to e.textContent
        }
    }
}
