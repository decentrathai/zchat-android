package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * ZC-2156 (register, medium; regression in 49c07eaec, Fable review) — the ZC-2150 unsaved-hide fallback keeps a deleted
 * row on disk as a stopped row. For a Tunnel "waiting for secure connection" row (tunnel-wait-) it only drops the queued
 * payload from this process's memory: the row stays on disk, not hidden (its hide was not saved). After a restart the
 * loader (storedPendingRowAsShown, rehydrateTunnelWait) queues it again for the relay, and the next
 * flushTunnelPendingPayloads publishes the message the user deleted.
 *
 * Wanted: a deleted tunnel-wait row whose hide was not saved is removed (disk and queue) as before ZC-2150; after a restart
 * the loader queues nothing for it and a flush publishes nothing. Real ChatViewModel loader, delete and flush over
 * [OneDecisionWorld]'s store, with [StoreFaults] standing for the disk's hidden list. Synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeletedTunnelRowWhoseHideIsNotSavedIsNeverPublishedTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        clearTunnelQueue()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        LiveSenders.resetForTest()
        clearTunnelQueue()
    }

    @Test
    fun `after a restart the loader does not queue a deleted tunnel-wait row whose hide was not saved`() =
        runBlocking {
            val (world, faults) = deletedWhileTheHideIsNotSaved()
            restarted(world, faults)
            PaymentHarness.eventually(SHORT_MS) { tunnelQueue().isNotEmpty() }
            assertTrue(
                "after a restart the deleted Tunnel message was queued for the relay again (its hide was not saved and " +
                    "the row stayed on disk as ${storedRow(world)?.status}; queued for ${tunnelQueue().size} contact(s))",
                tunnelQueue().isEmpty(),
            )
        }

    @Test
    fun `after a restart a flush publishes nothing for a deleted tunnel-wait row whose hide was not saved`() =
        runBlocking {
            val (world, faults) = deletedWhileTheHideIsNotSaved()
            val vm = restarted(world, faults)
            PaymentHarness.eventually(SHORT_MS) { tunnelQueue().isNotEmpty() }
            // The contact's relay key arrives (an inbound ZBOOT, or one piggybacked on a KEX): the queue is flushed.
            // A bare screen cannot finish a relay publish (it throws inside publishNostrAndRenderLocal); reaching it at all
            // is the publish of the deleted message. Any other failure of the flush is rethrown as it is.
            val failure = runCatching { flush(vm, world.peer) }.exceptionOrNull()
            val reachedPublish =
                failure != null &&
                    generateSequence(failure) { it.cause }.any { cause ->
                        cause.stackTrace.any { it.methodName.startsWith("publishNostrAndRenderLocal") }
                    }
            if (failure != null && !reachedPublish) throw failure
            assertFalse(
                "a flush after the restart went on to publish the Tunnel message the user deleted (its hide was not saved; " +
                    "it reached publishNostrAndRenderLocal)",
                reachedPublish,
            )
            assertEquals(
                "a flush after the restart published the Tunnel message the user deleted (its hide was not saved)",
                emptyList<String>(),
                published(world),
            )
            assertEquals(
                "the deleted Tunnel row whose hide was not saved is still on disk (${storedRow(world)?.status}): every " +
                    "restart queues it for the relay again",
                null,
                storedRow(world)?.id,
            )
        }

    /** A Tunnel chat whose first message waits for a secure connection; the user deletes it and the hide is not saved. */
    private suspend fun deletedWhileTheHideIsNotSaved(): Pair<OneDecisionWorld, StoreFaults> {
        val world = OneDecisionWorld()
        world.memory.answers["getQuotedChatSetupPeers"] = setOf(world.peer)
        world.memory.consent = true
        world.chat.fixture.mode = ConversationMode.TUNNEL
        val faults = StoreFaults()
        val vm = world.chatScreen().overStore(faults)
        world.store.addPendingMessage(
            ZchatPreferences.PendingMessageData(
                id = TUNNEL_ROW,
                text = OneDecisionWorld.FIRST_WORDS,
                timestampMillis = System.currentTimeMillis(),
                peerAddress = world.peer,
                status = MessageStatus.SENDING.name,
                submitTracked = true,
            ),
        )
        PaymentHarness.loadPendingMessagesFromPrefs(vm)
        assertTrue(
            "fixture: the loader did not queue the row's payload",
            PaymentHarness.eventually(SETTLE_MS) { tunnelQueue().isNotEmpty() },
        )
        // That one write does not reach the disk: the store's hideMessage reports false and writes nothing.
        faults.dropped += STORE_HIDE_MESSAGE
        vm.hideMessage(TUNNEL_ROW)
        faults.dropped.clear()
        assertFalse("fixture: the unsaved hide reached the disk's hidden list", TUNNEL_ROW in faults.hidden)
        assertTrue("the delete left the deleted row's payload queued for the relay in this process", tunnelQueue().isEmpty())
        return world to faults
    }

    /** The process ends and starts again: only the store is left, and the new screen runs its loader. */
    private suspend fun restarted(
        world: OneDecisionWorld,
        faults: StoreFaults,
    ): ChatViewModel {
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        LiveSenders.resetForTest()
        clearTunnelQueue()
        val vm = world.chatScreen().overStore(faults)
        PaymentHarness.loadPendingMessagesFromPrefs(vm)
        return vm
    }

    private fun storedRow(world: OneDecisionWorld): ZchatPreferences.PendingMessageData? =
        world.store.getPendingMessages().firstOrNull { it.id == TUNNEL_ROW }

    private fun published(world: OneDecisionWorld): List<String> =
        world.store
            .getPendingMessages()
            .filter { it.peerAddress == world.peer && it.id.startsWith("nostr-out-") }
            .map { it.id }

    private fun tunnelQueue(): MutableMap<*, *> = staticField("tunnelPendingPayloads") as MutableMap<*, *>

    private fun clearTunnelQueue() {
        tunnelQueue().clear()
        (staticField("tunnelQueueRehydrated") as MutableCollection<*>).clear()
    }

    private fun staticField(name: String): Any? {
        val field = ChatViewModel::class.java.declaredFields.first { it.name == name && Modifier.isStatic(it.modifiers) }
        field.isAccessible = true
        return field.get(null)
    }

    private fun flush(
        vm: ChatViewModel,
        peer: String,
    ) {
        ChatViewModel::class.java
            .getDeclaredMethod("flushTunnelPendingPayloads", String::class.java, String::class.java)
            .apply { isAccessible = true }
            .invoke(vm, peer, PEER_RELAY_KEY)
    }

    private companion object {
        const val SETTLE_MS = 5_000L
        const val SHORT_MS = 500L
        const val TUNNEL_ROW = "tunnel-wait-synthetic-2156"
        const val PEER_RELAY_KEY = "synthetic-relay-key-2156"
    }
}
