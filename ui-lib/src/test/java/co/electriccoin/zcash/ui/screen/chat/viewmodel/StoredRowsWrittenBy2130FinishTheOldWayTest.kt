package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.usecase.GetDefaultUnifiedAddressUseCase
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 8, the stored half (SPEC draft 3 section 3 "Stored (additive; absent means today's behaviour)"; compat-2124
 * rule 3): a pending row a 2.13.0 build wrote has no `firstContactBundle` field. It reads as no bundle (null) and is written
 * back without the key; a 2.13.0 first message that waits for its funds, with its classic owed mark (no reason), finishes
 * the old way once the funds can pay: our KEX, then the message, never one bundle.
 *
 * Seam 4. RED at 33e8269a7: `PendingMessageData.firstContactBundle` does not exist. GUARD: the resume half is green at
 * 33e8269a7 by design (today's path) and must stay green. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StoredRowsWrittenBy2130FinishTheOldWayTest {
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

    /** A first-message row as 2.13.0 stored it while its funds confirmed (ZC-1271): accepted price and account, no submit. */
    private fun row2130(accountKey: String): String =
        JSONObject()
            .put("id", "pending_2130_${System.nanoTime()}")
            .put("text", TEXT)
            .put("timestampMillis", System.currentTimeMillis() - 60_000L)
            .put("peerAddress", PEER)
            .put("isOutgoing", true)
            .put("isPending", true)
            .put("status", JSONObject.NULL)
            .put("replyToId", JSONObject.NULL)
            .put("fileZfileContent", JSONObject.NULL)
            .put("sendAmountZatoshi", 1_000L)
            .put("submitTracked", true)
            .put("acceptedPriceZatoshi", 51_000L)
            .put("acceptedAccountKey", accountKey)
            .toString()

    @Test
    fun `a 2_13_0 row reads as no bundle and is written back without the field`() =
        runBlocking {
            val row = ZchatPreferences.PendingMessageData.fromJson(row2130("00"))
            assertNull("a 2.13.0 row read as a bundle row", BundleSeams.shapeOf(row))
            assertFalse(
                "a row with no plan was written with a firstContactBundle key",
                JSONObject(ZchatPreferences.PendingMessageData.toJson(row)).has("firstContactBundle"),
            )
            val bundle = BundleSeams.asBundleRow(row, "KZ")
            assertEquals("the field does not survive its own round trip", "KZ", BundleSeams.shapeOf(bundle))
        }

    @Test
    fun `GUARD - a 2_13_0 waiting first message with its classic mark finishes the old way, KEX then message`() =
        runBlocking {
            val world = BundleChat(PEER)
            world.plan = "WaitForFunds"
            val accountKey = GetDefaultUnifiedAddressUseCase.accountKeyOf(syntheticZashiAccount())
            val row = ZchatPreferences.PendingMessageData.fromJson(row2130(accountKey))
            world.chat.prefs.commitPendingMessage(row)
            world.chat.kexOwed += PEER
            val vm = world.restart()
            world.plan = "Fundable"
            repeat(3) { world.block(vm) }
            HandshakeHarness.awaitIdle(vm)
            world.settled()

            val kinds = world.submittedUris().map(Zip321Request::kinds)
            assertTrue(
                "the 2.13.0 row was sent as one bundle: $kinds",
                world.submittedUris().none { Zip321Request.isBundle(it, true) || Zip321Request.isBundle(it, false) },
            )
            assertEquals("the 2.13.0 row did not finish as our KEX, then the message: $kinds", 2, kinds.size)
            assertTrue("the first was not our KEX alone: $kinds", Zip321Request.isLoneKex(world.submittedUris()[0]))
            assertTrue(
                "the second was not the message alone: $kinds",
                kinds[1].none { it == "KEX" } && kinds[1].any { it == "INIT" || it == "REPLY" },
            )
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127408)
        const val TEXT = "synthetic words a 2.13.0 build saved"
    }
}
