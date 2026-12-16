package co.electriccoin.zcash.ui.screen.chat.usecase

import co.electriccoin.zcash.ui.screen.chat.viewmodel.BundleChat
import co.electriccoin.zcash.ui.screen.chat.viewmodel.BundleSeams
import co.electriccoin.zcash.ui.screen.chat.viewmodel.SendHarnessScopes
import co.electriccoin.zcash.ui.screen.chat.viewmodel.SyntheticUnifiedAddress
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Zip321Request
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 34: [ChatSendNeverPaysOwnAddressTest] extended to the one-transaction first contact (SPEC draft 3 section 4
 * rules 5 and 6: no new pay-to address). The outputs are read from the proposal REQUEST the use case built: every payment
 * but the last pays the contact, the last pays ZChat's fee address, and none pays one of our own addresses. A first
 * contact to one of our own addresses asks nothing and builds nothing (GUARD half: green at 33e8269a7, the own-address
 * refusal comes before the question today).
 *
 * RED at 33e8269a7: the first request of a first contact is our KEX alone, not the bundle. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatSendNeverPaysOwnAddressBundleTest {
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
    fun `the bundle's request pays the contact and ZChat's fee address only`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            world.sendFirstContact(vm)
            assertEquals("a first contact paid ${world.submittedUris().size} transactions", 1, world.submittedUris().size)
            val request = world.submittedUris().single()
            assertTrue(
                "the one request is not the bundle: ${Zip321Request.kinds(request)}",
                Zip321Request.isBundle(request, withZboot = true),
            )
            val addresses = Zip321Request.addresses(request)
            val memos = Zip321Request.memos(request).size
            assertEquals("the request has a payment per memo and the fee payment", memos + 1, addresses.size)
            for (index in 0 until memos) {
                assertEquals("payment $index does not pay the contact", PEER, addresses[index])
            }
            val fee = addresses.getValue(memos)
            assertNotEquals("the fee payment pays the contact", PEER, fee)
            val own = setOfNotNull(world.chat.prefs.getE2EOurPublicKey(PEER)) + OWN
            assertTrue("a payment pays one of our own addresses", addresses.values.none { it in own })
        }

    @Test
    fun `a first contact to one of our own addresses asks nothing and builds nothing`() =
        runBlocking {
            val world = BundleChat(PEER)
            world.store.answers["isSelfAddress"] = { args -> args.firstOrNull() == PEER }
            val vm = world.screen()
            world.type(vm)
            assertTrue(
                "a first contact to our own address was asked a price",
                world
                    .question(vm)
                    ?.confirmation
                    ?.action
                    ?.name != BundleSeams.PAID_ACTION,
            )
            world.settled()
            assertEquals("a first contact to our own address was built", 0, world.funds.proposed.size)
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127434)
        val OWN = setOf("usynthetic-self", "zsynthetic-self", "tsynthetic-self", "usyntheticpaymentself0000001")
    }
}
