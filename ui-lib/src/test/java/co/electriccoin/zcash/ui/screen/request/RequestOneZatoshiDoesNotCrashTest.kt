package co.electriccoin.zcash.ui.screen.request

import java.io.File
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2311 (high): on the Request screen, asking for 0.00000001 ZEC (Next, then Request) crashes the app with
 * `NonNegativeAmount$AmountError$TooManyFractionalDigits`, thrown from `Zip321BuildUriUseCase.buildUri`.
 *
 * Root cause, at 1bde12231:
 * - `RequestVM.createZip321Uri` reads the screen text with `String.convertToDouble` (ICU `DecimalFormat.parse`
 *   then `toDouble()`), then calls `Double.toBigDecimal()`, which is `BigDecimal(Double.toString())`.
 *   For 1 to 9 zatoshi the Double prints in exponent form: `1.0E-8`, so the BigDecimal is unscaled 10, scale 9.
 *   Its value is exactly 1 zatoshi, but the scale is 9.
 * - `Zip321BuildUriUseCase` passes that BigDecimal straight to `NonNegativeAmount(BigDecimal)`, whose
 *   `requireFractionalDigits` throws when `scale() > 8` (it checks the scale, not the value), and nothing
 *   catches it on the Request path, so the app crashes.
 *
 * Harness constraint (same as Zip321PrefillNetAmountTest): the org.zecdev.zip321 jar is Java 21 bytecode and the
 * JVM unit tests run on Java 17, and `convertToDouble` needs android.icu, which the JVM stubs do not have. Neither
 * `createZip321Uri` nor the use case can run here, so these tests pin the two sites in their source, and one test
 * pins the arithmetic the request must keep. The URI itself (`amount=0.00000001`) needs ART: an instrumented test
 * under ui-lib/src/androidTest is the behavior proof.
 *
 * Wanted:
 * - RequestVM hands the use case an exact BigDecimal read from the text, never one made from a Double;
 * - the use case gives NonNegativeAmount a value with at most 8 decimals without rounding (for example
 *   `stripTrailingZeros()`, or `setScale(8, RoundingMode.UNNECESSARY)`), so every caller with a valid amount
 *   in any scale is safe; an amount with a real ninth decimal is refused, never rounded.
 */
class RequestOneZatoshiDoesNotCrashTest {
    private fun source(relative: String): String =
        listOf(File(relative), File("ui-lib/$relative"))
            .firstOrNull { it.isFile }
            ?.readText()
            ?: fail("$relative not found from ${File(".").absolutePath}")

    private val requestVm =
        "src/main/java/co/electriccoin/zcash/ui/screen/request/viewmodel/RequestVM.kt"
    private val useCase =
        "src/main/java/co/electriccoin/zcash/ui/common/usecase/Zip321BuildUriUseCase.kt"

    private fun createZip321UriBody(): String {
        val text = source(requestVm)
        val start = text.indexOf("private fun createZip321Uri(")
        if (start < 0) fail("RequestVM.createZip321Uri not found")
        val end = text.indexOf("\n    }\n", start)
        if (end < 0) fail("end of RequestVM.createZip321Uri not found")
        return text.substring(start, end)
    }

    @Test
    fun `the Double path the Request screen takes for 0_00000001 gives scale 9 for an exact 1 zatoshi`() {
        // What RequestVM does today: ICU parses "0.00000001" to the Double 1.0E-8, then Double.toBigDecimal().
        val viaDouble = 0.00000001.toBigDecimal()
        assertEquals(9, viaDouble.scale(), "Double.toBigDecimal() of 1.0E-8 is 1.0E-8 (scale 9)")
        assertEquals(0, viaDouble.compareTo(BigDecimal("0.00000001")), "its value is still exactly 1 zatoshi")
        assertEquals("0.00000001", viaDouble.stripTrailingZeros().toPlainString(), "1 zatoshi, never rounded")
        assertEquals(1L, viaDouble.movePointRight(8).longValueExact(), "1 zatoshi in, 1 zatoshi out")
    }

    @Test
    fun `RequestVM builds the ZIP-321 amount from the text exactly, not through a Double`() {
        val body = createZip321UriBody()
        val viaDouble =
            body.contains("convertToDouble(") ||
                Regex("""\.toDouble\(\)[^\n]*\.toBigDecimal\(\)""").containsMatchIn(body)
        assertFalse(
            viaDouble,
            "ZC-2311: RequestVM.createZip321Uri turns the amount into a Double and then a BigDecimal; " +
                "0.00000001 becomes 1.0E-8 (scale 9) and NonNegativeAmount throws TooManyFractionalDigits",
        )
    }

    @Test
    fun `Zip321BuildUriUseCase hands NonNegativeAmount at most 8 decimals without rounding`() {
        val text = source(useCase)
        val normalizes =
            text.contains(".stripTrailingZeros()") ||
                Regex("""setScale\(\s*8\s*,\s*(java\.math\.)?RoundingMode\.UNNECESSARY\s*\)""").containsMatchIn(text)
        assertTrue(
            normalizes,
            "ZC-2311: Zip321BuildUriUseCase passes the BigDecimal to NonNegativeAmount as it came; a valid amount " +
                "with scale 9 (1.0E-8 = 1 zatoshi) throws TooManyFractionalDigits and crashes the Request screen",
        )
        val rounds = Regex("""RoundingMode\.(?!UNNECESSARY)\w+|ROUND_(?!UNNECESSARY)\w+""").containsMatchIn(text)
        assertFalse(rounds, "ZC-2311: the requested amount must be kept to the zatoshi, never rounded")
    }
}
