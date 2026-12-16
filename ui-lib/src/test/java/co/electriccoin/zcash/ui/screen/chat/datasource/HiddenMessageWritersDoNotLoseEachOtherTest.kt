package co.electriccoin.zcash.ui.screen.chat.datasource

import android.content.SharedPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * ZC-2164 (register, medium) — [ZchatPreferencesImpl]'s hidden-message list (key `hidden_message_ids`) has three
 * read-modify-write writers, hideMessage, hideMessages and unhideMessage, and none holds a lock: each reads the whole set,
 * changes it and commits it back. The expiry sweep calls one of them on Dispatchers.Default while a user's Delete runs on
 * the main thread, so the later commit overwrites the earlier one and a hide that was reported as saved is lost (a
 * deleted message comes back; with a death in the withdraw window, a deleted first message can be paid).
 *
 * Wanted: the three writers are serialised on one lock, so the read and the commit of one writer are never split by
 * another writer of the same key.
 *
 * Deterministic interleave, no sleeps: writer A runs on its own thread and is paused inside its read of the list (the
 * fake [SharedPreferences.getStringSet] blocks it on a latch after taking the value). Writer B then runs on another
 * thread; the test waits until B has either finished (no lock: B's read and commit slipped between A's) or is parked on
 * a lock (BLOCKED / WAITING: a lock serialises the writers). Only then is A let go. Both threads are joined; the disk
 * must hold both changes. A real [ZchatPreferencesImpl] is driven, built without its constructor over the fake file
 * (the DeleteHideIsCommittedBeforeTheWithdrawTest idiom). Every id is synthetic.
 */
class HiddenMessageWritersDoNotLoseEachOtherTest {
    private companion object {
        const val KEY_HIDDEN = "hidden_message_ids"
        const val ID_A = "synthetic_zc2164_deleted_by_user"
        const val ID_B = "synthetic_zc2164_hidden_by_sweep"
        const val ID_B2 = "synthetic_zc2164_hidden_by_sweep_2"
        const val ID_OLD = "synthetic_zc2164_unhidden"
        const val GUARD_SECONDS = 20L
    }

    @Test
    fun `two concurrent hides of different ids both stay hidden on disk`() {
        val disk = ConcurrentHashMap<String, Set<String>>()
        val after =
            interleave(
                disk,
                first = { it.hideMessage(ID_A) },
                second = { it.hideMessage(ID_B) },
            )
        assertTrue(
            "two hides of different ids ran at once and one was lost: the second writer's read-modify-write slipped " +
                "between the first one's read and commit (hidden on disk: ${after.size} of 2; first kept: " +
                "${ID_A in after}, second kept: ${ID_B in after})",
            ID_A in after && ID_B in after,
        )
    }

    @Test
    fun `a hide and a concurrent multi-hide of different ids all stay hidden on disk`() {
        val disk = ConcurrentHashMap<String, Set<String>>()
        val after =
            interleave(
                disk,
                first = { it.hideMessage(ID_A) },
                second = { it.hideMessages(setOf(ID_B, ID_B2)) },
            )
        assertTrue(
            "a hide and a concurrent multi-hide (hideMessages) of other ids ran at once and one change was lost (hidden " +
                "on disk: ${after.size} of 3; single hide kept: ${ID_A in after}; multi-hide kept: " +
                "${ID_B in after && ID_B2 in after})",
            ID_A in after && ID_B in after && ID_B2 in after,
        )
    }

    @Test
    fun `a concurrent unhide of another id keeps the hide on disk`() {
        val disk = ConcurrentHashMap<String, Set<String>>()
        disk[KEY_HIDDEN] = setOf(ID_OLD)
        // The unhide reads first and is paused; the hide runs in between; the unhide's commit must not drop the hide.
        val after =
            interleave(
                disk,
                first = { it.unhideMessage(ID_OLD) },
                second = { it.hideMessage(ID_A) },
            )
        assertTrue(
            "a hide reported as saved was lost to a concurrent unhide of another id: the unhide committed the list it " +
                "read before the hide (hide kept on disk: ${ID_A in after}; hidden on disk: ${after.size})",
            ID_A in after,
        )
        assertFalse("the unhide of the other id was lost (still hidden on disk: ${ID_OLD in after})", ID_OLD in after)
    }

    /**
     * Runs [first] on thread A, paused inside its first read of the hidden list, then [second] on thread B until B is
     * finished or parked on a lock, then lets A go; joins both and returns the hidden list on disk.
     */
    private fun interleave(
        disk: ConcurrentHashMap<String, Set<String>>,
        first: (ZchatPreferencesImpl) -> Unit,
        second: (ZchatPreferencesImpl) -> Unit,
    ): Set<String> {
        val prefs = PausingPrefs(disk)
        val store = storeOver(prefs.prefs)
        val failures = ConcurrentHashMap<String, Throwable>()
        val threadA =
            Thread({ runCatching { first(store) }.onFailure { failures["A"] = it } }, "zc2164-writer-A")
        prefs.pauseThread = threadA
        threadA.start()
        assertTrue("fixture: writer A never read the hidden list", prefs.pausedInRead.await(GUARD_SECONDS, TimeUnit.SECONDS))

        val threadB =
            Thread({ runCatching { second(store) }.onFailure { failures["B"] = it } }, "zc2164-writer-B")
        threadB.start()
        val parked = setOf(Thread.State.BLOCKED, Thread.State.WAITING, Thread.State.TIMED_WAITING)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(GUARD_SECONDS)
        while (threadB.isAlive && threadB.state !in parked) {
            check(System.nanoTime() < deadline) { "fixture: writer B neither finished nor parked on a lock" }
            Thread.onSpinWait()
        }
        prefs.release.countDown()
        threadA.join(TimeUnit.SECONDS.toMillis(GUARD_SECONDS))
        threadB.join(TimeUnit.SECONDS.toMillis(GUARD_SECONDS))
        assertFalse("fixture: a writer did not finish (deadlock?)", threadA.isAlive || threadB.isAlive)
        failures.values.firstOrNull()?.let { throw AssertionError("a writer threw", it) }
        return disk[KEY_HIDDEN].orEmpty()
    }

    /**
     * A preferences file for the hidden list: reads and commits go straight to [disk]; each edit() has its own staged
     * changes. The first read on [pauseThread] takes the value and then waits on [release].
     */
    private class PausingPrefs(
        private val disk: ConcurrentHashMap<String, Set<String>>,
    ) {
        @Volatile var pauseThread: Thread? = null
        val pausedInRead = CountDownLatch(1)
        val release = CountDownLatch(1)

        private fun newEditor(): SharedPreferences.Editor {
            val staged = mutableMapOf<String, Set<String>?>()
            lateinit var editor: SharedPreferences.Editor

            fun write(): Boolean {
                staged.forEach { (k, v) -> if (v == null) disk.remove(k) else disk[k] = HashSet(v) }
                staged.clear()
                return true
            }
            @Suppress("UNCHECKED_CAST")
            editor =
                Proxy.newProxyInstance(
                    SharedPreferences.Editor::class.java.classLoader,
                    arrayOf(SharedPreferences.Editor::class.java),
                ) { _, method, args ->
                    when (method.name) {
                        "putStringSet" -> {
                            staged[args!![0] as String] = (args[1] as Set<String>?)?.let { HashSet(it) }
                            editor
                        }
                        "remove" -> {
                            staged[args!![0] as String] = null
                            editor
                        }
                        "apply" -> {
                            write()
                            null
                        }
                        "commit" -> write()
                        else -> editor
                    }
                } as SharedPreferences.Editor
            return editor
        }

        val prefs: SharedPreferences =
            Proxy.newProxyInstance(
                SharedPreferences::class.java.classLoader,
                arrayOf(SharedPreferences::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "edit" -> newEditor()
                    "getStringSet" -> {
                        val value = disk[args!![0] as String]?.let { HashSet(it) } ?: args[1]
                        if (Thread.currentThread() === pauseThread && pausedInRead.count > 0L) {
                            pausedInRead.countDown()
                            release.await()
                        }
                        value
                    }
                    "contains" -> disk.containsKey(args!![0] as String)
                    else -> null
                }
            } as SharedPreferences
    }

    /**
     * A [ZchatPreferencesImpl] without its constructor (no Android context), over [prefs]. Instance fields of plain
     * `Any` type (a monitor lock such as `private val someLock = Any()`) get a fresh object, so a fix may keep its lock
     * on the instance or in the companion.
     */
    private fun storeOver(prefs: SharedPreferences): ZchatPreferencesImpl {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val impl =
            unsafeClass
                .getMethod("allocateInstance", Class::class.java)
                .invoke(unsafe, ZchatPreferencesImpl::class.java) as ZchatPreferencesImpl
        ZchatPreferencesImpl::class.java.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) }
            .forEach { field ->
                field.isAccessible = true
                if (field.get(impl) == null) {
                    when (field.type) {
                        Any::class.java -> field.set(impl, Any())
                        ReentrantLock::class.java -> field.set(impl, ReentrantLock())
                        ReentrantReadWriteLock::class.java -> field.set(impl, ReentrantReadWriteLock())
                    }
                }
            }
        ZchatPreferencesImpl::class.java
            .getDeclaredField("prefs")
            .apply { isAccessible = true }
            .set(impl, prefs)
        return impl
    }
}
