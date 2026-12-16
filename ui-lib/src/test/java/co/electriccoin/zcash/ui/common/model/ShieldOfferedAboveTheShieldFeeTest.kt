package co.electriccoin.zcash.ui.common.model

import co.electriccoin.zcash.ui.common.model.ShieldTransparentFixture.zashi
import co.electriccoin.zcash.ui.common.model.ShieldTransparentFixture.zip317ShieldFee
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ZC-2984 (high) and ZC-2985 (high), owner decision W-276: Shield is offered whenever the transparent amount is above the
 * shield fee, and below the fee the wallet says it is too small to shield.
 *
 * At HEAD `WalletAccount.isShieldingAvailable` is `totalTransparentBalance > 100,000` and `isAllShielded` counts any
 * transparent amount at or below 100,000 as dust, so a wallet holding only 100,000 transparent zat in one UTXO is offered no
 * Shield, is "all shielded", and cannot send a message either (ZC-2984). ZIP 317 shielding of one UTXO costs 15,000.
 *
 * Wanted: [WalletAccount.isShieldingAvailable] true when the transparent balance is above the shield fee of its UTXOs
 * (5,000 x (UTXOs + 2)); with nothing shielded, [WalletAccount.isAllShielded] false while any transparent value is left,
 * whether or not it can be shielded. A dust remainder beside shielded funds is not pinned here. All addresses are synthetic.
 */
class ShieldOfferedAboveTheShieldFeeTest {
    @Test
    fun `100,000 transparent zat in one UTXO with nothing shielded is offered Shield and is not all shielded`() {
        val wallet = zashi(transparent = 100_000)

        assertTrue(
            wallet.isShieldingAvailable,
            "100,000 transparent zat is above the 15,000 ZIP 317 fee of one UTXO, yet Shield is not offered",
        )
        assertFalse(wallet.isAllShielded, "a wallet whose only 100,000 zat is transparent is reported as all shielded")
    }

    @Test
    fun `50,000 transparent zat in one UTXO is above its 15,000 fee and is offered Shield`() {
        assertEquals(15_000L, zip317ShieldFee(1), "fixture: ZIP 317 fee of shielding one UTXO")
        val wallet = zashi(transparent = 50_000)

        assertTrue(wallet.isShieldingAvailable, "50,000 transparent zat (fee 15,000) is not offered Shield")
        assertFalse(wallet.isAllShielded, "a wallet whose only 50,000 zat is transparent is reported as all shielded")
    }

    @Test
    fun `10,000 transparent zat is below the fee, so no Shield, but the wallet is not all shielded either`() {
        val wallet = zashi(transparent = 10_000)

        assertFalse(wallet.isShieldingAvailable, "10,000 zat cannot pay the 15,000 shield fee, yet Shield is offered")
        assertFalse(
            wallet.isAllShielded,
            "10,000 transparent zat is too small to shield, not shielded: the wallet must not say all funds are shielded",
        )
    }

    /** Control: nothing transparent, everything spendable Ironwood. */
    @Test
    fun `control - an Ironwood-only wallet is all shielded and offered no Shield`() {
        val wallet = zashi(transparent = 0, ironwood = 200_000)

        assertFalse(wallet.isShieldingAvailable)
        assertTrue(wallet.isAllShielded)
    }
}
