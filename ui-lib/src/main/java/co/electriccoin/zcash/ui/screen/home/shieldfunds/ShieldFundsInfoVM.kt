package co.electriccoin.zcash.ui.screen.home.shieldfunds

import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.sdk.ANDROID_STATE_FLOW_TIMEOUT
import co.electriccoin.zcash.ui.NavigationRouter
import co.electriccoin.zcash.ui.R
import co.electriccoin.zcash.ui.common.model.zip317ShieldingFee
import co.electriccoin.zcash.ui.common.provider.ShieldFundsInfoProvider
import co.electriccoin.zcash.ui.common.usecase.GetSelectedWalletAccountUseCase
import co.electriccoin.zcash.ui.common.usecase.GetShieldProposalFeeUseCase
import co.electriccoin.zcash.ui.common.usecase.ShieldFundsUseCase
import co.electriccoin.zcash.ui.design.component.ButtonState
import co.electriccoin.zcash.ui.design.component.CheckboxState
import co.electriccoin.zcash.ui.design.util.stringRes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.WhileSubscribed
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class ShieldFundsInfoVM(
    getSelectedWalletAccount: GetSelectedWalletAccountUseCase,
    private val shieldFundsInfoProvider: ShieldFundsInfoProvider,
    private val navigationRouter: NavigationRouter,
    private val shieldFunds: ShieldFundsUseCase,
    getShieldProposalFee: GetShieldProposalFeeUseCase,
) : ViewModel() {
    /**
     * ZC-2997: the fee of the SDK's shielding proposal for these funds; null until one is built (or none can be),
     * when the sheet shows the estimate [co.electriccoin.zcash.ui.common.model.WalletAccount.shieldingFee].
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val proposalFee: Flow<Zatoshi?> =
        getSelectedWalletAccount
            .observe()
            .distinctUntilChangedBy { account -> account?.let { it.sdkAccount to it.totalTransparentBalance } }
            .mapLatest { account -> account?.let { getShieldProposalFee(it) } }
            .onStart { emit(null) }

    val state: StateFlow<ShieldFundsInfoState?> =
        combine(
            getSelectedWalletAccount.observe(),
            shieldFundsInfoProvider.observe(),
            proposalFee,
        ) { account, infoEnabled, proposalFee ->
            ShieldFundsInfoState(
                onBack = ::onBack,
                primaryButton =
                    ButtonState(
                        onClick = ::onShieldClick,
                        text = stringRes(R.string.home_info_transparent_balance_shield),
                        hapticFeedbackType = HapticFeedbackType.Confirm
                    ),
                secondaryButton =
                    ButtonState(
                        onClick = ::onNotNowClick,
                        text = stringRes(R.string.home_info_transparent_not_now),
                    ),
                transparentAmount = account?.transparent?.balance ?: Zatoshi(0),
                shieldingFee = proposalFee ?: account?.shieldingFee ?: zip317ShieldingFee(1),
                checkbox =
                    CheckboxState(
                        title = stringRes(R.string.home_info_transparent_checkbox),
                        onClick = ::onCheckboxClick,
                        isChecked = !infoEnabled
                    )
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(ANDROID_STATE_FLOW_TIMEOUT),
            initialValue = null
        )

    private fun onCheckboxClick() = viewModelScope.launch { shieldFundsInfoProvider.flip() }

    private fun onNotNowClick() = navigationRouter.back()

    private fun onBack() = navigationRouter.back()

    // ZC-2997: the use case refuses a proposal charging more than the fee this sheet showed.
    private fun onShieldClick() = shieldFunds(closeCurrentScreen = true, shownFee = state.value?.shieldingFee)
}
