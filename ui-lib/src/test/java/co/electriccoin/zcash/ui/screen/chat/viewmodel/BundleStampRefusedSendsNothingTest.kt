package co.electriccoin.zcash.ui.screen.chat.viewmodel

import android.content.SharedPreferences
import co.electriccoin.zcash.ui.common.sendattempt.LedgerWriteFailedException
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptKind
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptTag
import co.electriccoin.zcash.ui.screen.chat.datasource.PrefsSendAttemptLedger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 23 (SPEC draft 3.2 section 2.5 "Order of writes" step 4; money-path rule 3): in `onSubmitStarting` the set is
 * begun LIVE in one commit, then the row's submit record, then the markers and paid records. Any of these writes refused:
 * the write throws and NOTHING reaches the SDK; markers are withdrawn first, then the set is discarded. A failed pair commit
 * leaves neither entry (the Prefs ledger writes both keys in one editor commit).
 *
 * Seam 7 (`SendAttemptLedger.beginPair` and the pair methods). RED at 33e8269a7: no bundle is built (the classic KEX is
 * paid alone), and the ledger has no pair methods. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BundleStampRefusedSendsNothingTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        BundleChat.resetProcess()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
    }

    /** Sends a first contact with [refuse] applied after the question; asserts nothing reached the SDK or stayed. */
    private suspend fun refusedAt(
        label: String,
        refuse: (BundleChat) -> Unit,
    ): BundleChat {
        val world = BundleChat(PEER)
        val vm = world.screen()
        world.type(vm)
        assertEquals("$label: not the one-transaction question", BundleSeams.PAID_ACTION, world.questionAction(vm))
        refuse(world)
        world.pay(vm)
        assertEquals("$label: a transaction reached the SDK although a step-4 write was refused", 0, world.funds.submits.get())
        assertEquals("$label: nothing may even be stored for the SDK", 0, world.funds.stored.size)
        assertTrue("$label: a BUNDLE entry was left: ${world.bundleEntries()}", world.bundleEntries().isEmpty())
        assertTrue("$label: a paid record was left", world.store.paidRecords.isEmpty())
        assertTrue("$label: the identity marker was left", world.store.sentBoot.isEmpty())
        assertTrue("$label: isOwnBootSent was left up", world.store.ownBootSent[PEER] != true)
        world.block(vm)
        world.chatOpen(vm)
        world.settled()
        assertEquals("$label: a later block or chat open paid it", 0, world.funds.submits.get())
        return world
    }

    @Test
    fun `the set refused first - nothing is handed to the SDK`() =
        runBlocking {
            refusedAt("set") { w -> w.ledger.beforeMethod("beginPair") { throw LedgerWriteFailedException("test: pair refused") } }
            Unit
        }

    @Test
    fun `the row's submit record refused - markers withdrawn, then the set discarded`() =
        runBlocking {
            val world = refusedAt("row record") { w -> w.store.refuseSubmitRecord = true }
            assertWithdrawnBeforeDiscarded(world)
        }

    @Test
    fun `each marker or paid record refused - markers withdrawn, then the set discarded`() =
        runBlocking {
            for (method in listOf("setOwnBootSent", "setHandshakePaidRecord", "setSentNostrBootPubkey")) {
                BundleChat.resetProcess()
                val world = refusedAt(method) { w -> w.store.refused += method }
                assertWithdrawnBeforeDiscarded(world)
            }
        }

    private fun assertWithdrawnBeforeDiscarded(world: BundleChat) {
        val timeline = world.ledgerWorld.timeline.toList()
        val discard = timeline.indexOfLast { it == "ledger:discardPair" || it == "ledger:discard" }
        assertTrue("the set was never discarded: $timeline", discard >= 0)
        val lastMarkerWrite =
            timeline.indexOfLast {
                it == "prefs:setOwnBootSent" || it == "prefs:setHandshakePaidRecord" || it == "prefs:setSentNostrBootPubkey"
            }
        assertTrue("a marker was written after the set was discarded: $timeline", lastMarkerWrite < discard)
    }

    @Test
    fun `a failed pair commit leaves neither entry`() {
        val file = FailingSecondKeyPrefs()
        val ledger = PrefsSendAttemptLedger { file }
        val method =
            PrefsSendAttemptLedger::class.java.methods.firstOrNull { it.name == "beginPair" && it.parameterCount == 7 }
                ?: BundleSeams.missing("SendAttemptLedger.beginPair(kex, zboot, startedAt, attemptHeight, processId, accountHash, seen)")
        val kex = SendAttemptTag(SendAttemptKind.KEX, PEER, "synthetic-e2e-key", reason = BundleSeams.LEDGER_REASON, payload = "{}")
        val zboot = SendAttemptTag(SendAttemptKind.ZBOOT, PEER, "synthetic-relay-key", reason = BundleSeams.LEDGER_REASON, payload = "{}")
        file.refuseKey = PrefsSendAttemptLedger.PREFIX + zboot.key
        val thrown =
            runCatching {
                BundleSeams.invoke(method, ledger, kex, zboot, 1_000L, SendAttemptHarness.H, "process", BundleChat.ACCOUNT, null)
            }
        assertTrue("a refused pair commit did not throw", thrown.isFailure)
        assertEquals("a refused pair commit left an entry: ${ledger.all()}", emptyList<Any>(), ledger.all())
    }

    /** A preferences file whose commit fails, applying nothing, when it carries [refuseKey]. */
    private class FailingSecondKeyPrefs : SharedPreferences by MemorySharedPreferences() {
        private val backing = MemorySharedPreferences()

        @Volatile var refuseKey: String? = null

        override fun getAll(): MutableMap<String, *> = backing.all

        override fun getString(
            key: String,
            defValue: String?,
        ): String? = backing.getString(key, defValue)

        override fun contains(key: String): Boolean = backing.contains(key)

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor by backing.edit() {
                private val inner = backing.edit()
                private val keys = mutableSetOf<String>()

                override fun putString(
                    key: String,
                    value: String?,
                ): SharedPreferences.Editor =
                    apply {
                        keys += key
                        inner.putString(key, value)
                    }

                override fun remove(key: String): SharedPreferences.Editor =
                    apply {
                        keys += key
                        inner.remove(key)
                    }

                override fun commit(): Boolean = if (refuseKey in keys) false else inner.commit()

                override fun apply() {
                    commit()
                }
            }
    }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127423)
    }
}
