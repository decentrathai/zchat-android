package co.electriccoin.zcash.ui.screen.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.ContinuationInterceptor

/**
 * ZC-2965 (high, Seeker owner test 26 Nov 2026): tapping a full-screen AI image to save it froze the app (ANR).
 * AiTabView.kt saved the picture on the tap itself: saveBitmapToGallery ran contentResolver.insert and
 * bitmap.compress(PNG, 100) on the main thread, and shareAiImage compressed on the main thread as well.
 *
 * The rule, pinned on the seam the fix adds ([AiImageWriter]): a save or share request returns at once and the
 * write runs on the injected IO dispatcher, never on the caller; a second tap while a write is in flight starts no
 * second write; the result callback runs only after the write has finished.
 *
 * Seam the fix must provide (package co.electriccoin.zcash.ui.screen.ai):
 * ```
 * internal class AiImageWriter<I, R>(
 *     scope: CoroutineScope,            // the caller's (Main) scope; onDone runs in its context
 *     io: CoroutineDispatcher,          // Dispatchers.IO in the app
 *     write: suspend (I) -> R,          // the disk / MediaStore work
 * ) {
 *     /** Starts the write unless one is in flight; false (nothing started) when one is. */
 *     fun request(input: I, onDone: (R) -> Unit): Boolean
 * }
 * ```
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AiImageWriterTest {
    private val scheduler = TestCoroutineScheduler()

    // An eager main: a launch on it runs at once up to its first real switch, so a write that is not moved to
    // the IO dispatcher would run inside request() itself.
    private val main = UnconfinedTestDispatcher(scheduler, "main")
    private val io: CoroutineDispatcher = StandardTestDispatcher(scheduler, "io")
    private val scope = CoroutineScope(main)

    @Test
    fun `a save request returns before the write runs and the write runs on the IO dispatcher`() {
        var writes = 0
        var writtenOn: ContinuationInterceptor? = null
        val writer =
            AiImageWriter<String, Boolean>(scope, io) { _ ->
                writes++
                writtenOn = currentCoroutineContext()[ContinuationInterceptor]
                true
            }

        val started = writer.request("bitmap") { }

        assertTrue("the first request was refused", started)
        assertEquals("the write ran inside request(), on the caller's thread", 0, writes)
        scheduler.advanceUntilIdle()
        assertEquals("the write never ran", 1, writes)
        assertSame("the write did not run on the injected IO dispatcher", io, writtenOn)
    }

    @Test
    fun `a share request returns before its compress runs and the compress runs on the IO dispatcher`() {
        val compressedOn = mutableListOf<ContinuationInterceptor?>()
        val writer =
            AiImageWriter<String, String?>(scope, io) { name ->
                compressedOn += currentCoroutineContext()[ContinuationInterceptor]
                "cache/$name.png"
            }

        writer.request("share") { }

        assertTrue("the share's compress ran inside request(), on the caller's thread", compressedOn.isEmpty())
        scheduler.advanceUntilIdle()
        assertEquals("the share's compress did not run once on the IO dispatcher", listOf(io), compressedOn)
    }

    @Test
    fun `a second save while one is in flight writes nothing more`() {
        val gate = CompletableDeferred<Unit>()
        var writes = 0
        val writer =
            AiImageWriter<String, Boolean>(scope, io) { _ ->
                writes++
                gate.await()
                true
            }

        val first = writer.request("bitmap") { }
        scheduler.advanceUntilIdle()
        val second = writer.request("bitmap") { }
        scheduler.advanceUntilIdle()

        assertTrue("the first request was refused", first)
        assertFalse("a second request was accepted while the first write was in flight", second)
        assertEquals("two taps started two writes", 1, writes)

        gate.complete(Unit)
        scheduler.advanceUntilIdle()
        val afterwards = writer.request("bitmap") { }
        scheduler.advanceUntilIdle()
        assertTrue("a request after the write finished was refused: the guard stayed shut", afterwards)
        assertEquals(2, writes)
    }

    @Test
    fun `the result callback fires only after the write has finished`() {
        val gate = CompletableDeferred<Unit>()
        var finished = false
        val results = mutableListOf<Boolean>()
        val writer =
            AiImageWriter<String, Boolean>(scope, io) { _ ->
                gate.await()
                finished = true
                true
            }

        writer.request("bitmap") { ok ->
            assertTrue("the callback ran before the write finished", finished)
            results += ok
        }
        scheduler.advanceUntilIdle()
        assertTrue("the callback fired while the write was still in flight", results.isEmpty())

        gate.complete(Unit)
        scheduler.advanceUntilIdle()
        assertEquals("the callback did not fire once with the write's result", listOf(true), results)
    }
}
