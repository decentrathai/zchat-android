package co.electriccoin.zcash.ui.screen.chat.viewmodel

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2802, ZC-2803 — a process-wide claim set (as the plain concurrent key set it replaces) whose every change is also
 * published as [state]: an add that takes the claim, and every release (a remove, a clear, an iterator remove). A screen
 * draws its controls from [state], so a claim released by any path (not sent, an exception, a cancelled scope, the other
 * view model) enables them again. The claim itself is still the set's atomic [add]; [state] only reports it.
 */
internal class InFlightClaimSet : AbstractMutableSet<String>() {
    private val claims: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val published = MutableStateFlow<Set<String>>(emptySet())

    /** The claims as they stand, emitted after each change. */
    val state: StateFlow<Set<String>> = published.asStateFlow()

    /** ZC-2823 — told after each change; held weakly, so a screen that registers one is never kept alive by it. */
    fun interface Listener {
        fun changed()
    }

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<java.lang.ref.WeakReference<Listener>>()

    /** ZC-2823 — [listener] is told after every claim and release (the caller keeps it referenced as long as it needs it). */
    fun addListener(listener: Listener) {
        listeners += java.lang.ref.WeakReference(listener)
    }

    override val size: Int
        get() = claims.size

    override fun contains(element: String): Boolean = element in claims

    override fun add(element: String): Boolean = claims.add(element).also { if (it) publish() }

    override fun remove(element: String): Boolean = claims.remove(element).also { if (it) publish() }

    override fun clear() {
        claims.clear()
        publish()
    }

    override fun iterator(): MutableIterator<String> {
        val inner = claims.iterator()
        return object : MutableIterator<String> {
            override fun hasNext(): Boolean = inner.hasNext()

            override fun next(): String = inner.next()

            override fun remove() {
                inner.remove()
                publish()
            }
        }
    }

    // The snapshot is taken under the lock, so the last value written always holds every change made before it.
    private fun publish() {
        synchronized(published) { published.value = claims.toSet() }
        // ZC-2823: outside the lock; each listener reads [state] again, so a late call still sees the last change.
        for (ref in listeners) {
            val listener = ref.get()
            if (listener == null) listeners.remove(ref) else listener.changed()
        }
    }
}
