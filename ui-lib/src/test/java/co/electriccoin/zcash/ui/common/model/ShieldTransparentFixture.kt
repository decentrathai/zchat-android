package co.electriccoin.zcash.ui.common.model

import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.model.WalletAddress
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import kotlinx.coroutines.runBlocking
import java.lang.reflect.InvocationTargetException

/**
 * ZC-2984, ZC-2985, ZC-2986: wallets whose only ZEC is transparent, for the shield-offer tests. All addresses are synthetic.
 *
 * The UTXO count is part of the shield fee (ZIP 317: 5,000 x (UTXOs + 2), at least 10,000), so the fix may give
 * [TransparentInfo] a UTXO count: `TransparentInfo(address, balance, utxoCount: Int)`. When that three-argument constructor
 * exists this fixture passes [utxos] to it; at HEAD (two arguments) every wallet here holds one UTXO by construction.
 */
internal object ShieldTransparentFixture {
    /** ZIP 317 fee of shielding [utxos] transparent outputs into one shielded output (2 padded Orchard-protocol actions). */
    fun zip317ShieldFee(utxos: Int): Long = ZIP317_MARGINAL_FEE * maxOf(ZIP317_GRACE_ACTIONS, utxos + SHIELD_OUTPUT_ACTIONS)

    fun transparentInfo(
        balance: Long,
        utxos: Int = 1,
    ): TransparentInfo {
        val address = runBlocking { WalletAddress.Transparent.new("tsynthetic-shield-self") }
        val withCount =
            TransparentInfo::class.java.constructors.firstOrNull {
                !it.isSynthetic &&
                    it.parameterTypes.size == 3 &&
                    it.parameterTypes[1] == Zatoshi::class.java &&
                    (it.parameterTypes[2] == Int::class.javaPrimitiveType || it.parameterTypes[2] == Int::class.javaObjectType)
            }
        return if (withCount != null) {
            try {
                withCount.newInstance(address, Zatoshi(balance), utxos) as TransparentInfo
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } else {
            check(utxos == 1) { "TransparentInfo has no UTXO count yet: only one-UTXO wallets can be built" }
            TransparentInfo(address, Zatoshi(balance))
        }
    }

    fun balance(available: Long) = WalletBalance(Zatoshi(available), Zatoshi(0), Zatoshi(0))

    /** A ZChat account with [transparent] zat in [utxos] UTXOs and [ironwood] spendable Ironwood, nothing else. */
    fun zashi(
        transparent: Long,
        ironwood: Long = 0,
        utxos: Int = 1,
    ): ZashiAccount =
        runBlocking {
            ZashiAccount(
                sdkAccount = AccountFixture.new(),
                unified =
                    UnifiedInfo(
                        WalletAddress.Unified.new("usynthetic-shield-self"),
                        balance(0),
                        balance(ironwood),
                    ),
                sapling = SaplingInfo(WalletAddress.Sapling.new("zsynthetic-shield-self"), balance(0)),
                transparent = transparentInfo(transparent, utxos),
                isSelected = true,
            )
        }

    private const val ZIP317_MARGINAL_FEE = 5_000L
    private const val ZIP317_GRACE_ACTIONS = 2
    private const val SHIELD_OUTPUT_ACTIONS = 2
}
