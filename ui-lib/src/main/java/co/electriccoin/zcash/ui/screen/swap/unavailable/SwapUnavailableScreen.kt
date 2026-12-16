package co.electriccoin.zcash.ui.screen.swap.unavailable

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import co.electriccoin.zcash.ui.NavigationRouter
import co.electriccoin.zcash.ui.R
import co.electriccoin.zcash.ui.design.component.ButtonState
import co.electriccoin.zcash.ui.design.component.ModalBottomSheetState
import co.electriccoin.zcash.ui.design.component.Spacer
import co.electriccoin.zcash.ui.design.component.ZashiButton
import co.electriccoin.zcash.ui.design.component.ZashiScreenModalBottomSheet
import co.electriccoin.zcash.ui.design.newcomponent.PreviewScreens
import co.electriccoin.zcash.ui.design.theme.ZcashTheme
import co.electriccoin.zcash.ui.design.theme.colors.ZashiColors
import co.electriccoin.zcash.ui.design.theme.typography.ZashiTypography
import co.electriccoin.zcash.ui.design.util.stringRes
import kotlinx.serialization.Serializable
import org.koin.compose.koinInject

/**
 * ZC-2282 (owner W-206): shown instead of Swap or NEAR Pay in the Google Play build, where no new swap starts. One
 * neutral sentence and OK; nothing is loaded, quoted or paid.
 */
@Composable
fun SwapUnavailableScreen() {
    val navigationRouter = koinInject<NavigationRouter>()
    SwapUnavailableView(SwapUnavailableState(onBack = { navigationRouter.back() }))
}

@Serializable
data object SwapUnavailableArgs

@Immutable
data class SwapUnavailableState(
    override val onBack: () -> Unit
) : ModalBottomSheetState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SwapUnavailableView(state: SwapUnavailableState) {
    ZashiScreenModalBottomSheet(state) {
        Column(
            modifier = Modifier.padding(horizontal = 24.dp)
        ) {
            Text(
                text = stringResource(R.string.swap_unavailable_region),
                style = ZashiTypography.textMd,
                color = ZashiColors.Text.textPrimary
            )
            Spacer(32.dp)
            ZashiButton(
                modifier = Modifier.fillMaxWidth(),
                state =
                    ButtonState(
                        text = stringRes(co.electriccoin.zcash.ui.design.R.string.general_ok),
                        onClick = state.onBack
                    )
            )
        }
    }
}

@PreviewScreens
@Composable
private fun Preview() = ZcashTheme { SwapUnavailableView(state = SwapUnavailableState(onBack = {})) }
