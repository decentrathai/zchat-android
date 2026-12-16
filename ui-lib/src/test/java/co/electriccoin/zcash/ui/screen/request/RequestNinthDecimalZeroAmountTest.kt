package co.electriccoin.zcash.ui.screen.request

import java.io.File
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2324 (high): on the Request screen, typing 0.000000001 (eight zeros, then a ninth decimal digit) shows
 * "0.00000000 ZEC", Next stays enabled, and Request crashes with `NonNegativeAmount$AmountError$NegativeAmount`
 * at Zip321BuildUriUseCase.kt:38 (via RequestVM.createZip321Uri from onMemoDone / onAmountAndMemoDone).
 *
 * Root cause, at 411afc40a:
 * - The keypad rule is already stated in RequestVM: `allowedNumberFormatValidationRegex` allows "0-8 digits after
 *   the decimal separator at maximum", so a ninth decimal digit is refused and the text stays as it was. That part
 *   is right and consistent: 0.000000019 shows, passes Next and requests 0.00000001 (1 zatoshi); the 9 is never
 *   taken.
 * - But `validateAmountState` refuses the ninth digit in the branch
 *   `else if (!resultAmount.contains(allowedNumberFormatValidationRegex))`, which keeps the previous text
 *   (`request.value.amountState.amount`) and sets `isValid = true` unconditionally. When the previous text was
 *   all zeros ("0.00000000", which on its own is `isValid = null`, Next disabled), the refused key turns that zero
 *   amount valid. RequestView enables Next on `amountState.isValid == true`.
 * - The zero amount then reaches `Zip321BuildUriUseCase`, which hands 0 to `NonNegativeAmount`; zip321 0.0.6's
 *   `validateDecimal` throws `NegativeAmount` for any value `<= 0` (bytecode: `compareTo(BigDecimal.ZERO)`,
 *   `ifle` -> throw), and nothing on the Request path catches it.
 *
 * Wanted: the amount Next accepts is the amount Request builds. Zero zatoshi is never valid for Next, whatever key
 * was refused before; and RequestVM never hands the ZIP-321 builder an amount it is known to refuse (zero or
 * less), so no text reachable through Next can crash the screen.
 *
 * Harness constraint (as in RequestOneZatoshiDoesNotCrashTest): RequestVM needs an Android Application and
 * android.icu, and the org.zecdev.zip321 jar is Java 21 bytecode while JVM unit tests run on Java 17, so neither
 * the view model nor the use case can run here. These tests read the keypad regexes from RequestVM's source (so
 * the ninth-digit rule checked is the one the app uses) and pin the two sites.
 */
class RequestNinthDecimalZeroAmountTest {
    private fun source(relative: String): String =
        listOf(File(relative), File("ui-lib/$relative"))
            .firstOrNull { it.isFile }
            ?.readText()
            ?: fail("$relative not found from ${File(".").absolutePath}")

    private val requestVm =
        "src/main/java/co/electriccoin/zcash/ui/screen/request/viewmodel/RequestVM.kt"

    private fun functionBody(
        text: String,
        signature: String
    ): String {
        val start = text.indexOf(signature)
        if (start < 0) fail("RequestVM: `$signature` not found")
        val end = text.indexOf("\n    }\n", start)
        if (end < 0) fail("RequestVM: end of `$signature` not found")
        return text.substring(start, end)
    }

    /** The regex literal assigned to [name] in RequestVM, built for the en-US separators ('.' and ','). */
    private fun keypadRegex(name: String): Regex {
        val text = source(requestVm)
        val literal =
            Regex("""val $name\s*=\s*"((?:[^"\\]|\\.)*)"\.toRegex\(\)""")
                .find(text)
                ?.groupValues
                ?.get(1)
                ?: fail("RequestVM: regex `$name` not found")
        val pattern =
            literal
                .replace("\\$", "$")
                .replace("\${defaultAmount}", "0")
                .replace("\$grouping", ",")
                .replace("\$decimal", "\\.")
        return pattern.toRegex()
    }

    private fun zatoshi(text: String): Long = BigDecimal(text).movePointRight(8).toBigIntegerExact().toLong()

    @Test
    fun `the keypad refuses a ninth decimal digit, so 0_000000019 stays 1 zatoshi from display to URI`() {
        val allowed = keypadRegex("allowedNumberFormatValidationRegex")
        val zerosOnly = keypadRegex("defaultAmountValidationRegex")

        assertTrue("0.00000001".contains(allowed), "eight decimals are allowed")
        assertFalse("0.000000019".contains(allowed), "a ninth decimal digit is refused by the keypad")
        assertEquals(1L, zatoshi("0.00000001"), "what stays on screen after the refused 9 is 1 zatoshi")

        assertTrue("0.00000000".contains(zerosOnly), "0.00000000 is the zero default, Next disabled")
        assertFalse("0.000000001".contains(allowed), "0.000000001 is refused, the text stays 0.00000000")
        assertEquals(0L, zatoshi("0.00000000"), "the text left on screen is zero zatoshi")
    }

    @Test
    fun `a refused key never turns the amount it keeps valid for Next`() {
        val body = functionBody(source(requestVm), "private fun validateAmountState(")
        val keptAndMarkedValid =
            Regex("""AmountState\((?:[^()]|\([^()]*\))*\)""")
                .findAll(body)
                .map { it.value }
                .filter { Regex("""amount\s*=\s*request\.value\.amountState\.amount\s*,""").containsMatchIn(it) }
                .filter { Regex("""isValid\s*=\s*true""").containsMatchIn(it) }
                .toList()
        assertTrue(
            keptAndMarkedValid.isEmpty(),
            "ZC-2324: validateAmountState keeps the previous amount after a refused key and sets isValid = true; " +
                "after 0.00000000 a ninth digit enables Next on zero zatoshi and Request crashes with " +
                "NonNegativeAmount\$AmountError\$NegativeAmount. Offending branch: ${keptAndMarkedValid.firstOrNull()}",
        )
    }

    @Test
    fun `RequestVM never hands the ZIP-321 builder a zero amount`() {
        val body = functionBody(source(requestVm), "private fun createZip321Uri(")
        val refusesNonPositive =
            Regex(
                """\.signum\(\)|compareTo\(\s*(java\.math\.)?BigDecimal\.ZERO\s*\)|""" +
                    """[<>]=?\s*(java\.math\.)?BigDecimal\.ZERO"""
            ).containsMatchIn(body)
        assertTrue(
            refusesNonPositive,
            "ZC-2324: RequestVM.createZip321Uri passes any parsed amount, zero included, to Zip321BuildUriUseCase; " +
                "NonNegativeAmount refuses every value <= 0 with NegativeAmount, which crashes the Request screen",
        )
    }
}
