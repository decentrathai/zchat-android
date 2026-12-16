package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-1274 (ZC-2302 item 8, high; SPEC draft 3.2 section 2.6 "States": "Wallet change, Destroy all: gone"; the contract of
 * `ZchatPreferences.walletScopeGeneration`: in-memory state kept outside the stores that belongs to the wallet whose
 * stores were live is dropped when it changes): the sender's process-wide bundle maps belong to one wallet. After a wallet
 * change (another account selected, another seed restored: the generation moves) nothing in them from wallet A is
 * consulted for wallet B:
 * - our own MINED key exchanges a pass of wallet A read (`minedOwnKexKeys`) never make a set of wallet B MINED and never
 *   clear wallet B's `bundle` mark (answer 3), even for the same contact and key;
 * - by wallet B's first complete history pass at the latest, the accepted one-transaction first contacts
 *   (`acceptedBundles`), the confirmed bundle Retries (`confirmedBundleRetries`), our mined own KEX keys and the last mined
 *   ZBOOT identities (`lastZbootMined`) hold nothing of wallet A.
 *
 * Seeded on [LedgerWorld] by [BundleScene]; the wallet change is the store's generation moving, with wallet B's own ledger
 * entries and rows in place of wallet A's. RED at cb0aef535: the maps are companion fields no wallet change touches, so a
 * mined KEX read under wallet A settles wallet B's set as MINED and wallet A's entries stay in them. Synthetic only.
 */
class BundleProcessMapsFollowTheWalletTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LedgerTests.setUp(sendScopes)
        clearMaps()
    }

    @After
    fun tearDown() {
        clearMaps()
        LedgerTests.tearDown(sendScopes)
    }

    private fun field(name: String) =
        ChatViewModel::class.java.declaredFields
            .firstOrNull { it.name == name }
            ?.apply { isAccessible = true }
            ?: throw AssertionError("fixture: ChatViewModel has no process-wide $name (ZC-1274 sender)")

    @Suppress("UNCHECKED_CAST")
    private fun map(name: String): MutableMap<String, Any?> = field(name).get(null) as MutableMap<String, Any?>

    private fun clearMaps() {
        for (name in listOf("acceptedBundles", "confirmedBundleRetries", "minedOwnKexKeys")) {
            ChatViewModel::class.java.declaredFields
                .firstOrNull { it.name == name }
                ?.apply { isAccessible = true }
                ?.let { (it.get(null) as? MutableMap<*, *>)?.clear() }
        }
        ChatViewModel::class.java.declaredFields
            .firstOrNull { it.name == "lastZbootMined" }
            ?.apply { isAccessible = true }
            ?.set(null, emptyMap<String, Set<String>>())
    }

    /** Wallet B's stores become the live ones: the generation moves, wallet A's entries and rows are not B's. */
    private fun changeWallet(world: LedgerWorld) {
        world.prefs.generation++
        world.ledger.all().forEach(world.ledger::remove)
        world.prefs.rows.clear()
        world.prefs.kexOwed.clear()
        world.prefs.kexOwedReason.clear()
    }

    @Test
    fun `a mined own KEX read under wallet A neither makes wallet B's set MINED nor clears wallet B's mark`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER)
            val vm = world.openVm()
            // Wallet A: its no-txid set's KEX is mined, and its passes read it.
            val a =
                BundleScene(world, shape = "K")
                    .bind(vm)
                    .set(SendAttemptState.LIVE, txIds = emptyList(), accountHash = world.accountHash())
                    .markers()
                    .mark()
                    .row(notSent = false, txIds = emptyList())
            world.wallet.txs = listOf(a.minedOwnKex(BundleScene.N + 5))
            world.pass(vm, BundleScene.N + 6)
            world.pass(vm, BundleScene.N + 7)
            assertEquals("fixture: wallet A's passes did not read its mined own KEX", "MINED", a.kexEntry()?.state)

            // Wallet B: its own no-txid set to the same contact and key, nothing of it mined; its wallet lists one payment.
            changeWallet(world)
            val b =
                BundleScene(world, shape = "K")
                    .bind(vm)
                    .set(SendAttemptState.LIVE, txIds = emptyList(), accountHash = world.accountHash())
                    .markers()
                    .mark()
                    .row(notSent = false, txIds = emptyList())
            world.wallet.txs = listOf(b.minedUnrelated(BundleScene.N + 8))
            world.pass(vm, BundleScene.N + 9)
            world.pass(vm, BundleScene.N + 10)

            assertEquals("wallet A's mined key exchange made wallet B's set MINED", "LIVE", b.kexEntry()?.state)
            world.chatOpen(vm)
            assertTrue("wallet A's mined key exchange cleared wallet B's bundle mark", PEER in world.prefs.kexOwed)
            assertEquals("wallet B paid a key exchange", 0, world.seam.stored.size)
        }

    @Test
    fun `wallet B's first complete pass leaves nothing of wallet A in the process-wide bundle maps`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER)
            val vm = world.openVm()
            world.pass(vm, BundleScene.N + 1)
            // What wallet A left in memory: a Pay taken, a confirmed Retry, a mined own KEX, a mined ZBOOT identity.
            val accepted =
                Class
                    .forName("co.electriccoin.zcash.ui.screen.chat.viewmodel.ChatViewModel\$AcceptedBundle")
                    .declaredConstructors
                    .single { it.parameterCount == 4 }
                    .apply { isAccessible = true }
                    .newInstance("KZ", 29_000L, 15_000L, 4)
            map("acceptedBundles")[PEER] = accepted
            map("confirmedBundleRetries")[WALLET_A_ROW] = accepted
            map("minedOwnKexKeys")[PEER] = ConcurrentHashMap(mapOf(world.ourKeys.publicKey to BundleScene.N))
            field("lastZbootMined").set(null, mapOf(PEER to setOf(WALLET_A_RELAY)))

            changeWallet(world)
            world.wallet.txs = emptyList()
            world.pass(vm, BundleScene.N + 2)

            assertTrue("wallet A's accepted first contact is still in acceptedBundles", PEER !in map("acceptedBundles"))
            assertTrue("wallet A's confirmed Retry is still in confirmedBundleRetries", WALLET_A_ROW !in map("confirmedBundleRetries"))
            assertTrue("wallet A's mined own KEX keys are still in minedOwnKexKeys", PEER !in map("minedOwnKexKeys"))
            @Suppress("UNCHECKED_CAST")
            val zboots = field("lastZbootMined").get(null) as Map<String, Set<String>>
            assertTrue("wallet A's mined ZBOOT identity is still in lastZbootMined", WALLET_A_RELAY !in zboots[PEER].orEmpty())
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127439)
        const val WALLET_A_ROW = "pending_zc1274_wallet_a_row"
        const val WALLET_A_RELAY = "synthetic-wallet-a-relay-identity"
    }
}
