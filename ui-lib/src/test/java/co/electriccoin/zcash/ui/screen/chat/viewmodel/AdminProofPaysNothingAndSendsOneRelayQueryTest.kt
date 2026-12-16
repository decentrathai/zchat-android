package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGGroupProtocol
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A_NOSTR
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.Collections

/**
 * ZC-691 (spec draft 4 sections 0 "Nothing is paid", 2.3 "The tail" and 5; skill money-path rules 1 and 2; section 7
 * pair 1 test 5) — proving a group's admin pays nothing and sends exactly one thing: one free relay roster query to
 * the admin, never on the chain.
 *
 * The phone is [Src.adminAtAddress] (the chat at the admin's address is finished, unmarked, holds the stored key, no
 * key change pending; the admin can be reached over the relays at [A_NOSTR]). The user marks that chat as verified
 * (`ChatViewModel.markE2EVerified`), and the real history passes run ([Src.startPasses]).
 *
 * - the group's source becomes `p`;
 * - the relays carry exactly one message: the group's roster query (GQ) to the admin's relay key;
 * - no proposal is made (nothing on the chain, nothing paid);
 * - two more passes (a new transaction, and the raised signal) send nothing more.
 *
 * At `1bde12231` the tap proves nothing and no query is sent: the case fails where the one query is expected.
 * All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AdminProofPaysNothingAndSendsOneRelayQueryTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val published: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        AdminCheck.forgetConfirmedPasses()
        NostrChatBridge.unregisterPublisher()
        AdminCheck.relayRecorder(published)
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        AdminCheck.forgetConfirmedPasses()
    }

    @Test
    fun `the proof pays nothing and sends one free relay roster query`() =
        runTest {
            val sp = Src.adminAtAddress()
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                assertEquals("fixture: something was published before the proof", emptyList<Pair<String, String>>(), published.toList())

                vm.markE2EVerified(A)
                runCurrent()
                runCurrent()

                assertEquals("the verified, unmarked chat at the admin's address did not prove the admin", "p", Src.letter(sp))
                val query = ZMSGGroupProtocol.createGroupRosterQueryMessage(GID)
                assertEquals(
                    "the proof did not send exactly one relay roster query to the admin",
                    listOf(query to A_NOSTR),
                    published.toList(),
                )
                assertEquals("the proof proposed a payment", 0, seam.proposalRequests.get())

                sp.p.history.received("synthetic zc691 note", Instant.ofEpochMilli(AdminCheck.T + 300_000L), 40)
                runCurrent()
                runCurrent()
                assertEquals("a later pass sent the roster query again", listOf(query to A_NOSTR), published.toList())
                assertEquals(0, seam.proposalRequests.get())
            } finally {
                passes.cancelAndJoin()
            }
        }
}
