package co.electriccoin.zcash.ui.screen.integrations

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cash.z.ecc.sdk.ANDROID_STATE_FLOW_TIMEOUT
import co.electriccoin.zcash.ui.NavigationRouter
import co.electriccoin.zcash.ui.R
import co.electriccoin.zcash.ui.common.model.KeystoneAvailability
import co.electriccoin.zcash.ui.common.model.WalletRestoringState
import co.electriccoin.zcash.ui.common.usecase.GetKeystoneStatusUseCase
import co.electriccoin.zcash.ui.common.usecase.GetWalletRestoringStateUseCase
import co.electriccoin.zcash.ui.common.usecase.Status
import co.electriccoin.zcash.ui.common.usecase.Status.UNAVAILABLE
import co.electriccoin.zcash.ui.design.component.listitem.ListItemState
import co.electriccoin.zcash.ui.design.util.imageRes
import co.electriccoin.zcash.ui.design.util.stringRes
import co.electriccoin.zcash.ui.screen.connectkeystone.ConnectKeystone
import co.electriccoin.zcash.ui.screen.more.MoreArgs
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.WhileSubscribed
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class IntegrationsVM(
    getWalletRestoringState: GetWalletRestoringStateUseCase,
    getKeystoneStatus: GetKeystoneStatusUseCase,
    private val navigationRouter: NavigationRouter,
) : ViewModel() {
    private val isRestoring = getWalletRestoringState.observe().map { it == WalletRestoringState.RESTORING }

    val state =
        combine(
            isRestoring,
            getKeystoneStatus.observe(),
        ) { isRestoring, keystoneStatus ->
            createState(
                isRestoring = isRestoring,
                keystoneStatus = keystoneStatus,
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(ANDROID_STATE_FLOW_TIMEOUT),
            initialValue = null
        )

    private fun createState(
        isRestoring: Boolean,
        keystoneStatus: Status
    ) = IntegrationsState(
        disabledInfo = if (isRestoring) stringRes(R.string.integrations_disabled_info) else null,
        onBack = ::onBack,
        items =
            listOfNotNull(
                ListItemState(
                    title = stringRes(R.string.integrations_keystone),
                    subtitle = stringRes(R.string.integrations_keystone_subtitle),
                    bigIcon = imageRes(R.drawable.ic_integrations_keystone),
                    onClick = ::onConnectKeystoneClick
                    // K0-1 (2.13.0): connecting a new Keystone is closed.
                ).takeIf { keystoneStatus != UNAVAILABLE && KeystoneAvailability.NEW_CONNECTIONS },
                ListItemState(
                    title =
                        stringRes(co.electriccoin.zcash.ui.design.R.string.general_more) +
                            stringRes("..."),
                    bigIcon = imageRes(R.drawable.ic_integrations_more),
                    onClick = ::onMoreClick
                ),
            ).toImmutableList(),
    )

    private fun onBack() = navigationRouter.back()

    private fun onConnectKeystoneClick() = viewModelScope.launch { navigationRouter.replace(ConnectKeystone) }

    private fun onMoreClick() = navigationRouter.forward(MoreArgs)
}
