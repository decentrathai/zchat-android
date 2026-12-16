package co.electriccoin.zcash.ui.screen.chat.viewmodel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 19 (SPEC draft 3 2.1, 2.5 "Two shapes", 2.8, section 4 rule 1; W-196): the first message typed in a Shielded
 * chat to a contact we hold no key for goes out as ONE transaction carrying the message, our key exchange and, when our
 * relay identity must go on-chain, our ZBOOT ("KZ"), all under one conversation id; with the contact's relay key known and
 * the relays ready it is "K". The question is `PaidAction.FIRST_CONTACT_ONE_TRANSACTION`; what is paid is exactly what it
 * showed; nothing is covered on disk (no QuotedChatSetup, no ZBOOT allowance). K writes one BUNDLE ledger entry, one paid
 * record and no identity marker; KZ writes the pair, both paid records and the identity marker.
 *
 * RED at 33e8269a7: the in-chat first message is the classic three-payment path (FIRST_MESSAGE; our KEX alone first).
 * Real ChatViewModel, use case and repository over [BundleChat]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FirstContactIsOneTransactionAtItsQuoteTest {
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

    @Test
    fun `a first message in a Shielded chat is one transaction at the total its question showed`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            world.type(vm)

            assertEquals("the question is not the one-transaction first contact", BundleSeams.PAID_ACTION, world.questionAction(vm))
            val asked = world.questionTotal(vm)!!
            world.pay(vm)

            val sent = world.submittedUris()
            assertEquals("a first contact paid ${sent.size} transactions (${sent.map(Zip321Request::kinds)})", 1, sent.size)
            assertTrue(
                "the one transaction is not message + KEX + ZBOOT under one id: ${Zip321Request.kinds(sent.single())}",
                Zip321Request.isBundle(sent.single(), withZboot = true),
            )
            assertEquals("what was paid is not what the question showed", asked, world.paidBySubmit(0))
            assertTrue("a covered setup was written (${world.store.quotedSetup.size})", world.store.quotedSetup.isEmpty())
            assertTrue(
                "a ZBOOT allowance was written",
                world.store.called("setZbootQuoted").none { it.getOrNull(1) == true },
            )
            world.block(vm)
            world.block(vm)
            world.chatOpen(vm)
            world.settled()
            assertEquals("a block or chat open paid a second transaction", 1, world.funds.submits.get())
        }

    @Test
    fun `KZ writes the pair of entries, both paid records and the identity marker`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            world.sendFirstContact(vm)

            val kinds = world.bundleEntries().map { it.kind }.sorted()
            assertEquals("a KZ bundle is two BUNDLE entries, KEX and ZBOOT (ledger ${world.ledger.all()})", listOf("KEX", "ZBOOT"), kinds)
            assertTrue("no KEX paid record", world.store.paidRecords.containsKey(world.kexSlot()))
            assertTrue("no ZBOOT paid record", world.store.paidRecords.containsKey(world.zbootSlot()))
            assertTrue("no identity marker", world.store.sentBoot.containsKey(PEER))
            assertEquals("isOwnBootSent", true, world.store.ownBootSent[PEER])
            val stamp = world.bundleEntries().map(BundleEntries::stampedAt).toSet()
            assertEquals("the two entries carry one stamp time", 1, stamp.size)
        }

    @Test
    fun `with the contact's relay key known it is K - one entry, one paid record, no identity marker`() =
        runBlocking {
            val world = BundleChat(PEER, relayKeyKnown = true)
            val vm = world.screen()
            world.type(vm)
            assertEquals(BundleSeams.PAID_ACTION, world.questionAction(vm))
            world.pay(vm)

            val sent = world.submittedUris()
            assertEquals("a K first contact is one transaction", 1, sent.size)
            assertTrue(
                "K is the message and our KEX only: ${Zip321Request.kinds(sent.single())}",
                Zip321Request.isBundle(sent.single(), withZboot = false),
            )
            assertEquals("K is one BUNDLE entry", listOf("KEX"), world.bundleEntries().map { it.kind })
            assertTrue("K wrote no KEX paid record", world.store.paidRecords.containsKey(world.kexSlot()))
            assertNull("K wrote a ZBOOT paid record", world.store.paidRecords[world.zbootSlot()])
            assertNull("K wrote an identity marker", world.store.sentBoot[PEER])
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127419)
    }
}
