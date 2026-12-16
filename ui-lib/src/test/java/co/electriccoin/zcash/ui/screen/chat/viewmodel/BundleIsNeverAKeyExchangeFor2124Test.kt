package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ZC-1274, ZC-1331 (SPEC draft 3 section 3, 2.12.4 row; test 5; W-196; compat-2124 rule 1): 2.12.4 joins a transaction's
 * memos into one text and treats it as a KEX only when that text starts as one. GUARD (pin), green by design: a
 * one-transaction first contact never offers 2.12.4 a key in any output order (the joined payload carries the other memos
 * after the address, so the signature never verifies), and 2.12.4 folds its txid only in the orders whose first memo is the
 * KEX (ZC-1331's order dependence). 2.12.4 cannot scan Ironwood at all (SPEC 2.7), so this is the floor, not a path.
 * [Frozen2124Bundle] is copied from v2.12.4 (lines in its KDoc). Everything is synthetic.
 */
class BundleIsNeverAKeyExchangeFor2124Test {
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127405)

    @Test
    fun `control - 2_12_4 takes the key of a key exchange alone`() {
        val keys = E2EEncryption.generateKeyPair()
        assertEquals(keys.publicKey, Frozen2124Bundle.offeredKey(listOf(BundleMemos.kex("ZFC05C01", peer, keys))))
    }

    @Test
    fun `2_12_4 takes no key from a bundle in any order, and folds it only when the KEX comes first`() {
        val keys = E2EEncryption.generateKeyPair()
        for (order in BundleMemos.orders(BundleMemos.of("ZFC05C01", peer, keys, relayKey(50)))) {
            assertNull("2.12.4 took a key from the bundle $order", Frozen2124Bundle.offeredKey(order))
            assertEquals("2.12.4's fold of $order", ZMSGProtocol.isKEXMessage(order.first()), Frozen2124Bundle.folds(order))
        }
    }
}
