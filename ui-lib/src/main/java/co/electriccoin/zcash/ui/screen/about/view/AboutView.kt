package co.electriccoin.zcash.ui.screen.about.view

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PersonOff
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import co.electriccoin.zcash.ui.BuildConfig
import co.electriccoin.zcash.ui.R
import co.electriccoin.zcash.ui.common.model.VersionInfo
import co.electriccoin.zcash.ui.design.component.ZashiHorizontalDivider
import co.electriccoin.zcash.ui.design.component.ZashiSmallTopAppBar
import co.electriccoin.zcash.ui.design.component.ZashiTopAppBarBackNavigation
import co.electriccoin.zcash.ui.design.component.ZashiVersion
import co.electriccoin.zcash.ui.design.component.listitem.ListItemState
import co.electriccoin.zcash.ui.design.component.listitem.ZashiListItem
import co.electriccoin.zcash.ui.design.newcomponent.PreviewScreens
import co.electriccoin.zcash.ui.design.theme.ZcashTheme
import co.electriccoin.zcash.ui.design.theme.colors.ZashiColors
import co.electriccoin.zcash.ui.design.theme.dimensions.ZashiDimensions
import co.electriccoin.zcash.ui.design.theme.typography.ZashiTypography
import co.electriccoin.zcash.ui.design.util.imageRes
import co.electriccoin.zcash.ui.design.util.scaffoldScrollPadding
import co.electriccoin.zcash.ui.design.util.stringRes
import co.electriccoin.zcash.ui.fixture.ConfigInfoFixture
import co.electriccoin.zcash.ui.fixture.VersionInfoFixture
import co.electriccoin.zcash.ui.screen.support.model.ConfigInfo
import co.electriccoin.zcash.ui.util.CURRENCY_TICKER

@Composable
fun About(
    onBack: () -> Unit,
    configInfo: ConfigInfo,
    onPrivacyPolicy: () -> Unit,
    onTermsOfUse: () -> Unit,
    onCheckForUpdates: () -> Unit,
    versionInfo: VersionInfo,
    selfUpdateAllowed: Boolean = true,
) {
    Scaffold(
        topBar = {
            AboutTopAppBar(
                onBack = onBack,
                versionInfo = versionInfo,
                configInfo = configInfo,
            )
        },
    ) { paddingValues ->
        AboutMainContent(
            versionInfo = versionInfo,
            onPrivacyPolicy = onPrivacyPolicy,
            onTermsOfUse = onTermsOfUse,
            onCheckForUpdates = onCheckForUpdates,
            selfUpdateAllowed = selfUpdateAllowed,
            modifier =
                Modifier
                    .fillMaxHeight()
                    .verticalScroll(
                        rememberScrollState()
                    ).scaffoldScrollPadding(paddingValues)
        )
    }
}

@Composable
private fun AboutTopAppBar(
    onBack: () -> Unit,
    versionInfo: VersionInfo,
    configInfo: ConfigInfo
) {
    ZashiSmallTopAppBar(
        title = stringResource(id = R.string.about_title),
        navigationAction = {
            ZashiTopAppBarBackNavigation(onBack = onBack)
        },
        regularActions = {
            if (versionInfo.isDebuggable && !versionInfo.isRunningUnderTestService) {
                DebugMenu(versionInfo, configInfo)
            }
        },
    )
}

@Composable
private fun DebugMenu(
    versionInfo: VersionInfo,
    configInfo: ConfigInfo
) {
    Column(
        modifier = Modifier.testTag(AboutTag.DEBUG_MENU_TAG)
    ) {
        var expanded by rememberSaveable { mutableStateOf(false) }
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Default.MoreVert, contentDescription = null)
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            DropdownMenuItem(
                text = {
                    Column {
                        Text(
                            stringResource(
                                id = R.string.about_debug_menu_app_name,
                                stringResource(id = R.string.app_name)
                            )
                        )
                        Text(stringResource(R.string.about_debug_menu_build, versionInfo.gitSha))
                        Text(configInfo.toSupportString())
                    }
                },
                onClick = {
                    expanded = false
                }
            )
        }
    }
}

@Composable
fun AboutMainContent(
    onPrivacyPolicy: () -> Unit,
    onTermsOfUse: () -> Unit,
    onCheckForUpdates: () -> Unit,
    versionInfo: VersionInfo,
    modifier: Modifier = Modifier,
    selfUpdateAllowed: Boolean = true,
) {
    Column(modifier) {
        Text(
            modifier = Modifier.padding(horizontal = ZashiDimensions.Spacing.spacing3xl),
            text = stringResource(id = R.string.about_subtitle),
            color = ZashiColors.Text.textPrimary,
            style = ZashiTypography.header6,
            fontWeight = FontWeight.SemiBold
        )

        Spacer(Modifier.height(12.dp))

        Text(
            modifier = Modifier.padding(horizontal = ZashiDimensions.Spacing.spacing3xl),
            text = stringResource(id = R.string.about_description),
            color = ZashiColors.Text.textPrimary,
            style = ZashiTypography.textSm
        )

        Spacer(Modifier.height(24.dp))

        // Privacy Features Section
        Text(
            modifier = Modifier.padding(horizontal = ZashiDimensions.Spacing.spacing3xl),
            text = stringResource(id = R.string.about_privacy_title),
            color = ZashiColors.Text.textPrimary,
            style = ZashiTypography.textMd,
            fontWeight = FontWeight.SemiBold
        )

        Spacer(Modifier.height(16.dp))

        PrivacyFeatureItem(
            title = stringResource(R.string.about_privacy_no_servers),
            description = stringResource(R.string.about_privacy_no_servers_desc),
            icon = Icons.Outlined.Route
        )

        PrivacyFeatureItem(
            title = stringResource(R.string.about_privacy_no_signup),
            description = stringResource(R.string.about_privacy_no_signup_desc),
            icon = Icons.Outlined.PersonOff
        )

        PrivacyFeatureItem(
            title = stringResource(R.string.about_privacy_encryption),
            description = stringResource(R.string.about_privacy_encryption_desc),
            icon = Icons.Outlined.Lock
        )

        PrivacyFeatureItem(
            title = stringResource(R.string.about_privacy_no_ai),
            description = stringResource(R.string.about_privacy_no_ai_desc),
            icon = Icons.Outlined.SmartToy
        )

        PrivacyFeatureItem(
            title = stringResource(R.string.about_privacy_open_source),
            description = stringResource(R.string.about_privacy_open_source_desc),
            icon = Icons.Outlined.Visibility
        )

        Spacer(Modifier.height(16.dp))

        Text(
            modifier = Modifier
                .padding(horizontal = ZashiDimensions.Spacing.spacing3xl)
                .fillMaxWidth(),
            text = stringResource(id = R.string.about_privacy_footer),
            // ZC-1707 (QA2 Q2-100): the footer line was too dim to read.
            color = ZashiColors.Text.textPrimary,
            style = ZashiTypography.textXs,
            fontWeight = FontWeight.Medium
        )

        Spacer(Modifier.height(24.dp))

        ZashiHorizontalDivider()

        // Quantum-Ready Privacy Section
        QuantumReadySection()

        ZashiHorizontalDivider()

        ZashiListItem(
            modifier = Modifier.padding(horizontal = 4.dp),
            state =
                ListItemState(
                    // QA2 Q2-14 (ZC-1617): the row opens the source code, so it shows code brackets, not the (i).
                    bigIcon = imageRes(R.drawable.ic_about_source_code),
                    title = stringRes(R.string.about_button_privacy_policy),
                    onClick = onPrivacyPolicy
                )
        )

        ZashiHorizontalDivider()

        ZashiListItem(
            modifier = Modifier.padding(horizontal = 4.dp),
            state =
                ListItemState(
                    bigIcon = imageRes(R.drawable.ic_terms_of_use),
                    title = stringRes(stringResource(R.string.terms_of_use)),
                    onClick = onTermsOfUse
                )
        )

        ZashiHorizontalDivider()

        // Absent in store builds: those update through the app store, and Google Play's Device &
        // Network Abuse policy forbids an app updating itself by any other route.
        if (BuildConfig.IS_SELF_UPDATE_ENABLED) {
            // ZC-2104: a store install updates in its store; the built-in updater is off there (W-167.2).
            if (selfUpdateAllowed) {
                ZashiListItem(
                    modifier = Modifier.padding(horizontal = 4.dp),
                    state =
                        ListItemState(
                            bigIcon = imageRes(R.drawable.ic_update),
                            title = stringRes(R.string.about_check_for_updates),
                            onClick = onCheckForUpdates
                        )
                )
            } else {
                Text(
                    modifier =
                        Modifier.padding(
                            horizontal = ZashiDimensions.Spacing.spacing3xl,
                            vertical = ZashiDimensions.Spacing.spacingLg
                        ),
                    text = stringResource(R.string.update_from_store_line),
                    color = ZashiColors.Text.textPrimary,
                    style = ZashiTypography.textSm
                )
            }
        }

        Spacer(Modifier.weight(1f))

        // ZC-2120 (W-174): the AI tab shows Venice's badge and Swap the NEAR Intents logo; About says whose marks
        // they are.
        Text(
            modifier =
                Modifier
                    .padding(horizontal = ZashiDimensions.Spacing.spacing3xl, vertical = 16.dp)
                    .fillMaxWidth(),
            text = stringResource(id = R.string.about_trademark_notice),
            color = ZashiColors.Text.textSecondary,
            style = ZashiTypography.textXs
        )

        ZashiVersion(
            modifier = Modifier.fillMaxWidth(),
            version = stringRes(R.string.settings_version, versionInfo.versionName)
        )
    }
}

@Composable
private fun PrivacyFeatureItem(
    title: String,
    description: String,
    icon: ImageVector
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ZashiDimensions.Spacing.spacing3xl, vertical = 8.dp)
    ) {
        // QA2 Q2-100 (ZC-1600): a vector icon in the text colour; the title beside it says what it is.
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = ZashiColors.Text.textPrimary
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = ZashiColors.Text.textPrimary,
                style = ZashiTypography.textSm,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = description,
                color = ZashiColors.Text.textPrimary,
                style = ZashiTypography.textXs
            )
        }
    }
}

/**
 * Quantum-Ready Privacy section with badge and explanation.
 */
@Composable
private fun QuantumReadySection() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ZashiDimensions.Spacing.spacing3xl, vertical = 16.dp)
    ) {
        // Header with Q badge
        Row(
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Quantum badge icon
            Box(
                modifier = Modifier
                    .padding(end = 12.dp)
                    .height(32.dp)
                    .width(32.dp)
                    .background(
                        color = ZashiColors.Utility.Purple.utilityPurple700,
                        shape = RoundedCornerShape(8.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Q",
                    color = Color.White,
                    style = ZashiTypography.textMd,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                text = stringResource(R.string.about_quantum_title),
                color = ZashiColors.Text.textPrimary,
                style = ZashiTypography.textMd,
                fontWeight = FontWeight.SemiBold
            )
        }

        Spacer(Modifier.height(12.dp))

        Text(
            text = stringResource(R.string.about_quantum_description),
            color = ZashiColors.Text.textPrimary,
            style = ZashiTypography.textSm
        )

        Spacer(Modifier.height(12.dp))

        // Feature bullets
        QuantumFeatureBullet(stringResource(R.string.about_quantum_feature_1))
        QuantumFeatureBullet(stringResource(R.string.about_quantum_feature_2))
        QuantumFeatureBullet(stringResource(R.string.about_quantum_feature_3))
    }
}

@Composable
private fun QuantumFeatureBullet(text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Text(
            text = "•",
            color = ZashiColors.Utility.Purple.utilityPurple700,
            style = ZashiTypography.textSm,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            color = ZashiColors.Text.textTertiary,
            style = ZashiTypography.textXs
        )
    }
}

@PreviewScreens
@Composable
private fun AboutPreview() =
    ZcashTheme {
        About(
            onBack = {},
            configInfo = ConfigInfoFixture.new(),
            onPrivacyPolicy = {},
            onTermsOfUse = {},
            onCheckForUpdates = {},
            versionInfo = VersionInfoFixture.new(),
        )
    }
