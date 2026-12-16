package co.electriccoin.zcash.ui.screen.chat.datasource

import co.electriccoin.zcash.ui.screen.chat.viewmodel.MemorySharedPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ZC-2171 (register, low, coverage; Fable's review of 2014ea9ec, ZC-2160) — the ZC-2160 tests keep the tombstones on a
 * test-only disk; nothing pins the real store's lifecycle of them. Pinned here on a real [ZchatPreferencesImpl] whose files are
 * in memory ([realPreferences]) and outlive a "process" (a second instance over the same files):
 * - [ZchatPreferencesImpl.markPendingRowDeleted] reports the tombstone saved, and a second instance reads it from
 *   [ZchatPreferencesImpl.getDeletedPendingRowIds];
 * - [ZchatPreferencesImpl.clearAll] (Reset, Destroy) wipes it: a new wallet inherits no deleted-row ids.
 * Every id is synthetic.
 */
class DeletedRowTombstoneStoreLifecycleTest {
    private companion object {
        const val ROW = "pending_synthetic_zc2171_row_a"
        const val OTHER_ROW = "tunnelwait_synthetic_zc2171_row_b"
    }

    /** A second process over [files]: a fresh store whose every file is the one [files] names. */
    private fun reopen(files: Map<String, MemorySharedPreferences>): ZchatPreferencesImpl {
        val (impl, _) = realPreferences()
        files.forEach { (field, file) ->
            ZchatPreferencesImpl::class.java
                .getDeclaredField(field)
                .apply { isAccessible = true }
                .set(impl, file)
        }
        return impl
    }

    @Test
    fun `a tombstone is saved and read back by a second store instance over the same files`() {
        val (store, files) = realPreferences()
        assertTrue("markPendingRowDeleted did not report a saved tombstone", store.markPendingRowDeleted(ROW))
        assertTrue("a second tombstone was not reported saved", store.markPendingRowDeleted(OTHER_ROW))
        val read = reopen(files).getDeletedPendingRowIds()
        assertTrue(
            "a tombstone did not survive into a second store instance (${read.size} read): a restart after a Delete " +
                "forgets that the row was deleted",
            ROW in read && OTHER_ROW in read,
        )
    }

    @Test
    fun `clearAll wipes every tombstone`() {
        val (store, files) = realPreferences()
        assertTrue("fixture: the tombstone was not saved", store.markPendingRowDeleted(ROW))
        store.clearAll()
        assertFalse("clearAll left a tombstone in the store that cleared it", ROW in store.getDeletedPendingRowIds())
        assertFalse(
            "clearAll left a deleted-row tombstone on disk: the next wallet inherits the previous identity's ids",
            ROW in reopen(files).getDeletedPendingRowIds(),
        )
    }
}
