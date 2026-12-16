package co.electriccoin.zcash.ui.screen.ai

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-2965: runs an AI image save or share write off the caller's (main) thread, one at a time.
 *
 * [request] returns at once; [write] runs on [io]; the result callback runs in [scope]'s context after the write.
 * A request while a write is in flight starts nothing and returns false. The guard reopens when the write ends,
 * whether it returned or threw; a write that maps its own failures to [R] (as the save and share writes do)
 * keeps the caller's failure toast.
 */
internal class AiImageWriter<I, R>(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val write: suspend (I) -> R,
) {
    private val inFlight = AtomicBoolean(false)

    /** Starts the write unless one is in flight; returns false (nothing started) when one is. */
    fun request(
        input: I,
        onDone: (R) -> Unit,
    ): Boolean {
        if (!inFlight.compareAndSet(false, true)) return false
        scope.launch {
            val result =
                try {
                    withContext(io) { write(input) }
                } finally {
                    inFlight.set(false)
                }
            onDone(result)
        }
        return true
    }
}
