package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakePassFixture.Companion.NEW
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakePassFixture.Companion.SELF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ZC-1274 (SPEC draft 3 section 0 OD-6 and 8 "Register lines", test 12 part 1; W-196; compat-2124 rule 1): the gap a 2.13.0
 * phone keeps. GUARD (pin of the gap), green by design: [Frozen2130Bundle.kexSetsOfPass] (v2.13.0's hidden-row skip and fold, lines
 * in its KDoc) reads nothing of a hidden one-transaction first contact mined after the upgrade, whether the user deleted it,
 * deleted the chat or its disappearing-messages timer hid it (all three are the id in `hiddenMsgIds`):
 * - hidden before Accept: no KEX unit is read, so no request is ever made and its relay identity is never adopted;
 * - hidden after Accept, then a second key exchange (a Reset of the starter): the 2.13.0 phone's KEX set lacks the bundle
 *   while the starter's holds it, so the roots differ (the chat stops decrypting both ways).
 * If this pin turns red, 2.13.0's behaviour was modelled wrong and OD-6 must be re-read. Everything is synthetic.
 */
class A2130ContactWhoHidesTheBundleDriftsTest {
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127412)
    private val own = "ZFC12OWN"
    private val starter = E2EEncryption.generateKeyPair()
    private val bundleAt2130 get() = BundleMemos.of(own, peer, starter, relayKey(120))

    @Test
    fun `control - visible, 2_13_0 folds the bundle`() {
        val (kex, _) = Frozen2130Bundle.kexSetsOfPass(listOf(FrozenTx("bundle", false, NEW + 5, bundleAt2130)), hidden = emptySet())
        assertEquals(setOf("bundle"), kex[own])
    }

    @Test
    fun `hidden before Accept, 2_13_0 reads no unit of it`() {
        for (order in BundleMemos.orders(bundleAt2130)) {
            val (kex, ack) = Frozen2130Bundle.kexSetsOfPass(listOf(FrozenTx("bundle", false, NEW + 5, order)), hidden = setOf("bundle"))
            assertTrue("2.13.0 read a hidden bundle ($order): the gap is not as SPEC section 0 says", kex.isEmpty() && ack.isEmpty())
        }
    }

    @Test
    fun `hidden after Accept, a Reset leaves the 2_13_0 phone's KEX set without the bundle`() {
        val reset = BundleMemos.kex(own, peer, E2EEncryption.generateKeyPair())
        val history =
            listOf(
                FrozenTx("bundle", false, NEW + 5, bundleAt2130),
                FrozenTx("answer", true, NEW + 10, listOf(BundleMemos.answer(own, SELF, E2EEncryption.generateKeyPair()))),
                FrozenTx("reset", false, NEW + 30, listOf(reset)),
            )
        val (starterSide, _) = Frozen2130Bundle.kexSetsOfPass(history, hidden = emptySet())
        val (hiddenSide, _) = Frozen2130Bundle.kexSetsOfPass(history, hidden = setOf("bundle"))
        assertEquals(setOf("bundle", "reset"), starterSide[own])
        assertEquals("the drift pin moved", setOf("reset"), hiddenSide[own])
    }
}
