package co.electriccoin.zcash.ui.common.usecase

import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.datasource.ProposalDataSource
import co.electriccoin.zcash.ui.common.model.WalletAccount
import kotlinx.coroutines.CancellationException

/**
 * ZC-2997: the fee the SDK's shielding proposal for [WalletAccount]'s transparent funds actually charges
 * (proposal.totalFeeRequired()), so a Shield screen quotes it instead of the one-UTXO estimate
 * [WalletAccount.shieldingFee]. Only builds a proposal (no keys, nothing is submitted, the shared proposal cell is
 * untouched). Null when no proposal can be built (nothing above the threshold, not synced, refused): the caller falls
 * back to the estimate.
 */
class GetShieldProposalFeeUseCase(
    private val proposalDataSource: ProposalDataSource,
) {
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    suspend operator fun invoke(account: WalletAccount): Zatoshi? =
        try {
            proposalDataSource.createShieldProposal(account).proposal.totalFeeRequired()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
}
