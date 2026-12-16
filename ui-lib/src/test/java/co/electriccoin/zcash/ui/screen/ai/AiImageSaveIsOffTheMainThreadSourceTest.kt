package co.electriccoin.zcash.ui.screen.ai

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ZC-2965 (high, Seeker owner test 26 Nov 2026): saving a full-screen AI image froze the app (ANR). The tap called
 * saveBitmapToGallery, which ran contentResolver.insert and bitmap.compress(PNG, 100) on the main thread; the share
 * buttons called shareAiImage, which compressed on the main thread too.
 *
 * The rule, read from the AI screen's main sources: every function there that compresses a bitmap or inserts into
 * the MediaStore (`.compress(` / `contentResolver.insert(`) is called only from inside a `withContext(` block or
 * from the write lambda of an `AiImageWriter(` (the IO seam pinned by [AiImageWriterTest]); never straight from a
 * click handler or any other code on the caller's thread.
 */
class AiImageSaveIsOffTheMainThreadSourceTest {
    @Test
    fun `every image write in the AI screen is called only from an IO context`() {
        val sources = aiMainFolder().listFiles { f -> f.name.endsWith(".kt") }.orEmpty().sortedBy { it.name }
        val texts = sources.associate { it.name to stripComments(it.readText()) }

        val writers =
            texts.values
                .flatMap { functions(it) }
                .filter { (_, body) -> WRITE_CALLS.any { body.contains(it) } }
                .map { (name, _) -> name }
                .toSet()
        assertTrue("found no image-writing function in the AI screen: the scan lost its target", writers.isNotEmpty())

        val offenders =
            texts.flatMap { (file, text) ->
                writers.flatMap { name ->
                    Regex("""(?<![\w.:])${Regex.escape(name)}\(""")
                        .findAll(text)
                        .filterNot { isDeclaration(text, it.range.first) }
                        .filterNot { isInIoContext(text, it.range.first) }
                        .map { "$file:${lineOf(text, it.range.first)} calls $name( outside withContext(/AiImageWriter(" }
                        .toList()
                }
            }

        assertTrue(
            "image writes run on the caller's (main) thread:\n" + offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    // ------------------------------------------------------------------------------------------ the scan

    /** Named functions with their brace bodies; an expression body counts from its first block (`= runCatching {`). */
    private fun functions(text: String): List<Pair<String, String>> =
        Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?(\w+)\s*\(""")
            .findAll(text)
            .mapNotNull { m ->
                val name = m.groupValues[1]
                val afterParams = closeOf(text, m.range.last, '(', ')') ?: return@mapNotNull null
                val brace = text.indexOf('{', afterParams)
                if (brace < 0 || text.substring(afterParams, brace).contains("fun ")) return@mapNotNull null
                val end = closeOf(text, brace, '{', '}') ?: return@mapNotNull null
                name to text.substring(brace, end)
            }.toList()

    private fun isDeclaration(
        text: String,
        at: Int,
    ): Boolean = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?$""").containsMatchIn(text.substring(maxOf(0, at - 80), at))

    /** True when an enclosing block or argument list belongs to a `withContext(` call or an `AiImageWriter(`. */
    private fun isInIoContext(
        text: String,
        at: Int,
    ): Boolean {
        var braces = 0
        var parens = 0
        var i = at - 1
        while (i >= 0) {
            when (text[i]) {
                '}' -> braces++
                ')' -> parens++
                '{' ->
                    if (braces > 0) {
                        braces--
                    } else if (callNameBefore(text, i) in IO_CALLS) {
                        return true
                    }
                '(' ->
                    if (parens > 0) {
                        parens--
                    } else if (calleeOf(text, i) in IO_CALLS) {
                        return true
                    }
            }
            i--
        }
        return false
    }

    /** The call a `{` opens: `name(args) {` gives name, `name {` gives name. */
    private fun callNameBefore(
        text: String,
        brace: Int,
    ): String {
        var j = brace - 1
        while (j >= 0 && text[j].isWhitespace()) j--
        if (j < 0) return ""
        if (text[j] != ')') return calleeOf(text, j + 1)
        var depth = 0
        while (j >= 0) {
            if (text[j] == ')') depth++
            if (text[j] == '(') {
                depth--
                if (depth == 0) return calleeOf(text, j)
            }
            j--
        }
        return ""
    }

    /** The identifier just before [open] (a `(` or the end of a name), skipping type arguments. */
    private fun calleeOf(
        text: String,
        open: Int,
    ): String {
        var j = open - 1
        while (j >= 0 && text[j].isWhitespace()) j--
        if (j >= 0 && text[j] == '>') {
            var depth = 0
            while (j >= 0) {
                if (text[j] == '>') depth++
                if (text[j] == '<') {
                    depth--
                    if (depth == 0) break
                }
                j--
            }
            j--
        }
        val endName = j + 1
        while (j >= 0 && (text[j].isLetterOrDigit() || text[j] == '_')) j--
        return text.substring(j + 1, endName)
    }

    private fun closeOf(
        text: String,
        open: Int,
        o: Char,
        c: Char,
    ): Int? {
        var depth = 0
        for (i in open until text.length) {
            if (text[i] == o) depth++
            if (text[i] == c) {
                depth--
                if (depth == 0) return i + 1
            }
        }
        return null
    }

    private fun stripComments(text: String): String =
        text
            .replace(Regex("""/\*[\s\S]*?\*/""")) { m -> m.value.replace(Regex("[^\n]"), " ") }
            .replace(Regex("""(?m)(?<!:)//.*$""")) { m -> " ".repeat(m.value.length) }
            .replace("'{'", "' '")
            .replace("'}'", "' '")

    private fun lineOf(
        text: String,
        at: Int,
    ): Int = text.substring(0, at).count { it == '\n' } + 1

    private fun aiMainFolder(): File {
        val start = File(System.getProperty("user.dir") ?: ".").absoluteFile
        return generateSequence(start) { it.parentFile }
            .take(PARENTS_TO_TRY)
            .flatMap { sequenceOf(it, it.resolve("ui-lib")) }
            .map { it.resolve("src/main/$AI_FOLDER") }
            .first { it.resolve("AiTabView.kt").isFile }
    }

    private companion object {
        const val PARENTS_TO_TRY = 8
        const val AI_FOLDER = "java/co/electriccoin/zcash/ui/screen/ai"
        val WRITE_CALLS = listOf(".compress(", "contentResolver.insert(")
        val IO_CALLS = setOf("withContext", "AiImageWriter")
    }
}
