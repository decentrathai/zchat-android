package co.electriccoin.zcash.ui.screen.onboarding

import androidx.compose.runtime.Composable
import co.electriccoin.zcash.ui.screen.onboarding.view.OnboardingGetZecView
import co.electriccoin.zcash.ui.screen.onboarding.viewmodel.OnboardingGuideVM
import org.koin.androidx.compose.koinViewModel

@Composable
fun AndroidOnboardingGetZec() {
    val viewModel = koinViewModel<OnboardingGuideVM>()

    OnboardingGetZecView(
        onContinue = { viewModel.completeOnboarding() },
        onSkip = { viewModel.completeOnboarding() },
        onRequestFromFriend = { viewModel.completeOnboardingAndShowReceive() },
        onCentralizedExchange = { viewModel.completeOnboardingAndShowReceive() },
        // ZC-2282 (W-206): no In-App Swap option in the Google Play build.
        onInAppSwap = if (viewModel.isSwapAvailable) ({ viewModel.completeOnboardingAndShowSwap() }) else null,
    )
}
