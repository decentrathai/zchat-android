package co.electriccoin.zcash.ui.screen.scan

import android.Manifest
import android.view.ViewGroup
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraControl
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.constraintlayout.compose.ConstraintLayout
import androidx.constraintlayout.compose.Dimension
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import co.electriccoin.zcash.spackle.Twig
import co.electriccoin.zcash.ui.R
import co.electriccoin.zcash.ui.design.component.SmallTopAppBar
import co.electriccoin.zcash.ui.design.component.TopAppBarBackNavigation
import co.electriccoin.zcash.ui.design.component.ZashiButton
import co.electriccoin.zcash.ui.design.component.ZashiButtonDefaults
import co.electriccoin.zcash.ui.design.newcomponent.PreviewScreens
import co.electriccoin.zcash.ui.design.theme.ZcashTheme
import co.electriccoin.zcash.ui.design.theme.colors.ZashiColors
import co.electriccoin.zcash.ui.design.theme.typography.ZashiTypography
import co.electriccoin.zcash.ui.screen.scan.util.QrCodeAnalyzerImpl
import co.electriccoin.zcash.ui.screen.scankeystone.view.CAMERA_TRANSLUCENT_BORDER
import co.electriccoin.zcash.ui.screen.scankeystone.view.FramePosition
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.PermissionState
import com.google.accompanist.permissions.PermissionStatus
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberPermissionState
import com.google.accompanist.permissions.shouldShowRationale
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch

@OptIn(ExperimentalPermissionsApi::class)
@Composable
@Suppress("LongParameterList", "UnusedMaterial3ScaffoldPaddingParameter", "LongMethod")
fun ScanView(
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onScan: (String) -> Unit,
    onScanError: () -> Unit,
    onOpenSettings: () -> Unit,
    onScanStateChange: (ScanScreenState) -> Unit,
    validationResult: ScanValidationState,
    // QR-7: every code a gallery picture holds, and a picture with none. The defaults keep a caller that passes
    // neither on the single-text path it had before.
    onScanTexts: (List<String>) -> Unit = { it.firstOrNull()?.let(onScan) },
    onPictureHasNoCode: () -> Unit = onScanError,
    // SCAN-GALLERY: "You can also go back and paste it instead." under the camera line, for flows with a paste field.
    showPasteHint: Boolean = false,
    // QA2 Q2-35: a line that says what to point the camera at (the ZChat contact code scanner), or null.
    scanHint: String? = null,
) = ZcashTheme(forceDarkMode = true) {
    // forces dark theme for this screen
    val permissionState =
        if (LocalInspectionMode.current) {
            remember {
                object : PermissionState {
                    override val permission = Manifest.permission.CAMERA
                    override val status = PermissionStatus.Granted

                    override fun launchPermissionRequest() = Unit
                }
            }
        } else {
            rememberPermissionState(
                Manifest.permission.CAMERA
            )
        }

    val (scanState, setScanState) =
        if (LocalInspectionMode.current) {
            remember {
                mutableStateOf(ScanScreenState.Scanning)
            }
        } else {
            rememberSaveable {
                mutableStateOf(
                    if (permissionState.status.isGranted) {
                        ScanScreenState.Scanning
                    } else {
                        ScanScreenState.Permission
                    }
                )
            }
        }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { _ ->
        Box {
            ScanMainContent(
                validationResult = validationResult,
                onScan = onScan,
                onScanTexts = onScanTexts,
                onPictureHasNoCode = onPictureHasNoCode,
                showPasteHint = showPasteHint,
                scanHint = scanHint,
                onOpenSettings = onOpenSettings,
                onBack = onBack,
                onScanStateChange = onScanStateChange,
                permissionState = permissionState,
                scanState = scanState,
                setScanState = setScanState,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(
                            if (scanState != ScanScreenState.Scanning) {
                                ZcashTheme.colors.cameraDisabledBackgroundColor
                            } else {
                                Color.Black
                            }
                        )
                // Intentionally omitting paddingValues to have edge to edge design
            )

            ScanTopAppBar(
                onBack = onBack,
                showBack = scanState != ScanScreenState.Scanning,
            )
        }
    }
}

@Composable
@Suppress("LongParameterList")
fun ScanBottomItems(
    validationResult: ScanValidationState,
    scanState: ScanScreenState,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit,
    onGalleryClick: () -> Unit,
    modifier: Modifier = Modifier,
    showPasteHint: Boolean = false,
    scanHint: String? = null,
) {
    Column(modifier) {
        // QA2 Q2-35: while the camera runs, say what to point it at.
        if (scanHint != null && scanState == ScanScreenState.Scanning) {
            Text(
                text = scanHint,
                style = ZashiTypography.textSm,
                color = ZashiColors.Text.textPrimary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(16.dp))
        }
        // SCAN-GALLERY: the answer to the last picture or scan on top, the camera line (refused / failed) under it.
        val lines = ScanScreenFeedback.lines(scanState, validationResult)
        lines.forEachIndexed { index, line ->
            if (index > 0) {
                Spacer(modifier = Modifier.height(8.dp))
            }
            ScanFeedbackRow(
                text = feedbackText(line),
                // Tags must stay unique for onNodeWithTag: only the first row carries it.
                tagged = index == 0
            )
        }

        if (showPasteHint && scanState != ScanScreenState.Scanning) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(id = R.string.scan_paste_hint),
                style = ZashiTypography.textXs,
                color = ZashiColors.Text.textTertiary,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        if (ScanScreenFeedback.showGalleryButton(scanState)) {
            ZashiButton(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .testTag(ScanTag.GALLERY_BUTTON),
                onClick = onGalleryClick,
                text = stringResource(id = R.string.scan_gallery_button),
                colors = ZashiButtonDefaults.secondaryColors()
            )
            Spacer(modifier = Modifier.height(12.dp))
        }

        when (scanState) {
            ScanScreenState.Scanning, ScanScreenState.Failed -> {
                ZashiButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onBack,
                    text = stringResource(id = R.string.scan_cancel_button)
                )
            }

            ScanScreenState.Permission -> {
                ZashiButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenSettings,
                    text = stringResource(id = R.string.scan_settings_button)
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))
        Spacer(modifier = Modifier.windowInsetsBottomHeight(WindowInsets.systemBars))
    }
}

@Composable
private fun feedbackText(line: ScanScreenFeedback.Feedback): String =
    when (line) {
        ScanScreenFeedback.Feedback.PERMISSION ->
            stringResource(
                id = R.string.scan_state_permission,
                stringResource(id = R.string.app_name)
            )

        ScanScreenFeedback.Feedback.CAMERA_FAILED -> stringResource(id = R.string.scan_state_failed)
        ScanScreenFeedback.Feedback.INVALID -> stringResource(id = R.string.scan_address_validation_failed)
        ScanScreenFeedback.Feedback.NO_CODE_IN_PICTURE -> stringResource(id = R.string.scan_picture_no_code)
        ScanScreenFeedback.Feedback.MANY_CODES_IN_PICTURE -> stringResource(id = R.string.scan_picture_many_codes)
    }

@Composable
private fun ScanFeedbackRow(
    text: String,
    tagged: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(painter = painterResource(R.drawable.ic_scan_info), contentDescription = text)
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = text,
            style = ZashiTypography.textXs,
            color = ZashiColors.Text.textPrimary,
            fontWeight = FontWeight.Medium,
            modifier =
                Modifier
                    .weight(1f)
                    .then(if (tagged) Modifier.testTag(ScanTag.FAILED_TEXT_STATE) else Modifier)
        )
    }
}

@Composable
private fun ScanTopAppBar(
    onBack: () -> Unit,
    showBack: Boolean
) {
    SmallTopAppBar(
        navigationAction = {
            if (showBack) {
                TopAppBarBackNavigation(
                    backText = stringResource(id = R.string.back_navigation).uppercase(),
                    backContentDescriptionText = stringResource(R.string.back_navigation_content_description),
                    onBack = onBack
                )
            }
        },
        colors = ZcashTheme.colors.transparentTopAppBarColors,
    )
}

@OptIn(ExperimentalPermissionsApi::class)
@Suppress(
    "LongMethod",
    "LongParameterList",
    "CyclomaticComplexMethod",
    "MagicNumber",
    "DestructuringDeclarationWithTooManyEntries"
)
@Composable
private fun ScanMainContent(
    validationResult: ScanValidationState,
    onScan: (String) -> Unit,
    onScanTexts: (List<String>) -> Unit,
    onPictureHasNoCode: () -> Unit,
    showPasteHint: Boolean,
    scanHint: String?,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit,
    onScanStateChange: (ScanScreenState) -> Unit,
    permissionState: PermissionState,
    scanState: ScanScreenState,
    setScanState: (ScanScreenState) -> Unit,
    modifier: Modifier = Modifier,
) {
    when {
        (!permissionState.status.isGranted) -> {
            setScanState(ScanScreenState.Permission)
            if (permissionState.status.shouldShowRationale) {
                // Keep dark screen with a link to the app settings - user denied the permission previously
            } else {
                LaunchedEffect(key1 = true) {
                    permissionState.launchPermissionRequest()
                }
            }
        }

        (scanState == ScanScreenState.Failed) -> {
            // Keep current state
        }

        (permissionState.status.isGranted) -> {
            if (scanState != ScanScreenState.Scanning) {
                setScanState(ScanScreenState.Scanning)
            }
        }
    }

    val density = LocalDensity.current

    val decreaseCutoutSizeByPx = with(density) { 3.dp.toPx() }

    // Calculate the best frame size for the current device screen
    var scanFrameLayoutSize by remember { mutableStateOf<IntSize?>(null) }
    var scanFrameLayoutSizeWindow by remember { mutableStateOf<IntSize?>(null) }

    val (isTorchOn, setIsTorchOn) = rememberSaveable { mutableStateOf(false) }

    val convertImageUriToQrCode by remember { mutableStateOf(ImageUriToQrCodeConverter()) }

    val scope = rememberCoroutineScope()

    val context = LocalContext.current

    val galleryLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.GetContent(),
            onResult = { uri ->
                uri?.let {
                    scope.launch {
                        // QR-7: every code in the picture; the scanner chooses, and says when there is none.
                        val texts = convertImageUriToQrCode(context = context, uri = uri)
                        if (texts.isEmpty()) {
                            onPictureHasNoCode()
                        } else {
                            onScanTexts(texts)
                        }
                    }
                }
            }
        )

    ConstraintLayout(modifier = modifier) {
        val cutoutWidth by remember {
            derivedStateOf {
                (scanFrameLayoutSize?.width ?: 0) - decreaseCutoutSizeByPx
            }
        }
        val cutoutHeight by remember {
            derivedStateOf {
                (scanFrameLayoutSize?.height ?: 0) - decreaseCutoutSizeByPx
            }
        }

        val layoutX by remember {
            derivedStateOf {
                val windowWidth = scanFrameLayoutSizeWindow?.width ?: 0

                windowWidth / 2 - cutoutWidth / 2
            }
        }
        val layoutY by remember {
            derivedStateOf {
                val windowHeight = scanFrameLayoutSizeWindow?.height ?: 0

                windowHeight / 2 - cutoutHeight / 2
            }
        }

        val framePosition =
            FramePosition(
                left = layoutX,
                top = layoutY,
                right = layoutX + cutoutWidth,
                bottom = layoutY + cutoutHeight,
            )

        val (frame, frameWindow, bottomItems, topAnchor) = createRefs()

        when (scanState) {
            ScanScreenState.Permission -> {
                // Keep initial ui state
                onScanStateChange(ScanScreenState.Permission)
            }

            ScanScreenState.Scanning -> {
                onScanStateChange(ScanScreenState.Scanning)

                if (!LocalInspectionMode.current) {
                    ScanCameraView(
                        framePosition = framePosition,
                        isTorchOn = isTorchOn,
                        onScan = onScan,
                        permissionState = permissionState,
                        setScanState = setScanState,
                        validationResult = validationResult,
                    )
                }

                Canvas(modifier = Modifier.fillMaxSize()) {
                    clipPath(
                        clipOp = ClipOp.Difference,
                        path =
                            Path().apply {
                                addRoundRect(
                                    roundRect =
                                        RoundRect(
                                            left = framePosition.left,
                                            top = framePosition.top,
                                            right = framePosition.right,
                                            bottom = framePosition.bottom,
                                            topLeftCornerRadius = CornerRadius(24.dp.toPx()),
                                            topRightCornerRadius = CornerRadius(24.dp.toPx()),
                                            bottomRightCornerRadius = CornerRadius(24.dp.toPx()),
                                            bottomLeftCornerRadius = CornerRadius(24.dp.toPx()),
                                        )
                                )
                            }
                    ) {
                        drawRect(Color.Black.copy(alpha = CAMERA_TRANSLUCENT_BORDER))
                    }
                }

                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .offset(
                                x = 0.dp,
                                y = with(density) { framePosition.bottom.toDp() }
                            ).padding(top = 36.dp),
                    horizontalArrangement = Arrangement.Center
                ) {
                    ImageButton(
                        painter = painterResource(R.drawable.ic_scan_gallery),
                        contentDescription = stringResource(id = R.string.gallery_content_description),
                        onClick = {
                            galleryLauncher.launch("image/*")
                        }
                    )

                    Spacer(modifier = Modifier.width(16.dp))

                    ImageButton(
                        painter =
                            if (isTorchOn) {
                                painterResource(R.drawable.ic_scan_torch_off)
                            } else {
                                painterResource(R.drawable.ic_scan_torch)
                            },
                        contentDescription = stringResource(id = R.string.scan_torch_content_description),
                        onClick = {
                            setIsTorchOn(!isTorchOn)
                        }
                    )
                }
            }

            ScanScreenState.Failed -> {
                onScanStateChange(ScanScreenState.Failed)
            }
        }

        Box(
            modifier =
                Modifier
                    .constrainAs(frameWindow) {
                        top.linkTo(parent.top)
                        start.linkTo(parent.start)
                        end.linkTo(parent.end)
                        bottom.linkTo(bottomItems.top)
                        width = Dimension.matchParent
                        height = Dimension.fillToConstraints
                    }.onSizeChanged {
                        scanFrameLayoutSizeWindow = it
                    }
        )

        Box(
            modifier =
                Modifier
                    .constrainAs(frame) {
                        top.linkTo(parent.top)
                        start.linkTo(parent.start, 78.dp)
                        end.linkTo(parent.end, 78.dp)
                        bottom.linkTo(bottomItems.top)
                        this.height = Dimension.ratio("1:1.08") // height is 8% larger than width
                        width = Dimension.fillToConstraints
                    }.onSizeChanged {
                        scanFrameLayoutSize = it
                    },
            contentAlignment = Alignment.Center
        ) {
            ScanFrame(modifier = Modifier.fillMaxSize())
        }

        Spacer(
            modifier =
                Modifier
                    .fillMaxHeight(.285f)
                    .constrainAs(topAnchor) {
                        top.linkTo(parent.top)
                    },
        )

        Box(
            modifier =
                Modifier
                    .constrainAs(bottomItems) { bottom.linkTo(parent.bottom) }
        ) {
            ScanBottomItems(
                validationResult = validationResult,
                onBack = onBack,
                onOpenSettings = onOpenSettings,
                // SCAN-GALLERY: the same launcher and result handler as the gallery icon; no second launcher.
                onGalleryClick = { galleryLauncher.launch("image/*") },
                showPasteHint = showPasteHint,
                scanHint = scanHint,
                scanState = scanState,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = 24.dp
                        )
            )
        }
    }
}

@Composable
private fun ImageButton(
    painter: Painter,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Image(
        painter = painter,
        contentDescription = contentDescription,
        modifier =
            modifier
                .clip(RoundedCornerShape(12.dp))
                .clickable { onClick() }
    )
}

@Composable
fun ScanFrame(modifier: Modifier = Modifier) {
    @Suppress("MagicNumber")
    Box(
        modifier = modifier.testTag(ScanTag.QR_FRAME)
    ) {
        Icon(
            imageVector = ImageVector.vectorResource(R.drawable.ic_scan_corner),
            tint = Color.White,
            contentDescription = null,
            modifier =
                Modifier
                    .rotate(270f)
                    .align(Alignment.TopStart),
        )
        Icon(
            imageVector = ImageVector.vectorResource(R.drawable.ic_scan_corner),
            tint = Color.White,
            contentDescription = null,
            modifier =
                Modifier
                    .rotate(0f)
                    .align(Alignment.TopEnd),
        )
        Icon(
            imageVector = ImageVector.vectorResource(R.drawable.ic_scan_corner),
            tint = Color.White,
            contentDescription = null,
            modifier =
                Modifier
                    .rotate(180f)
                    .align(Alignment.BottomStart),
        )
        Icon(
            imageVector = ImageVector.vectorResource(R.drawable.ic_scan_corner),
            tint = Color.White,
            contentDescription = null,
            modifier =
                Modifier
                    .rotate(90f)
                    .align(Alignment.BottomEnd),
        )
    }
}

@OptIn(ExperimentalPermissionsApi::class)
@Suppress("LongMethod")
@Composable
fun ScanCameraView(
    framePosition: FramePosition,
    isTorchOn: Boolean,
    onScan: (result: String) -> Unit,
    permissionState: PermissionState,
    setScanState: (ScanScreenState) -> Unit,
    validationResult: ScanValidationState = ScanValidationState.NONE,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val view = LocalView.current
    val configuration = LocalConfiguration.current
    val displayRotation = view.display?.rotation ?: android.view.Surface.ROTATION_0

    // We check the permission first, as the ProcessCameraProvider's emit won't be called again after
    // recomposition with the permission granted
    val cameraProviderFlow =
        if (permissionState.status.isGranted) {
            remember {
                flow<ProcessCameraProvider> { emit(ProcessCameraProvider.getInstance(context).await()) }
            }
        } else {
            null
        }

    val collectedCameraProvider = cameraProviderFlow?.collectAsState(initial = null)?.value

    val cameraController = remember { mutableStateOf<CameraControl?>(null) }
    cameraController.value?.enableTorch(isTorchOn)

    if (null == collectedCameraProvider) {
        // Show loading indicator
    } else {
        val contentDescription = stringResource(id = R.string.scan_preview_content_description)

        val imageAnalysis = remember(displayRotation, configuration.screenWidthDp, configuration.screenHeightDp) {
            Twig.debug { "Creating ImageAnalysis instance rot=$displayRotation screen=${configuration.screenWidthDp}x${configuration.screenHeightDp}" }
            ImageAnalysis
                .Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setTargetRotation(displayRotation)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(
                            // 1080p (was 720p): scanning a long-address QR off another phone's SCREEN
                            // needs more pixels-per-module than 720p gave — at 720p weaker cameras
                            // (e.g. Honor) couldn't resolve a dense QR another phone displayed. 1080p
                            // is ~2.25× the pixels; STRATEGY_KEEP_ONLY_LATEST drops frames if a device
                            // can't keep up, so there's no lag risk.
                            ResolutionStrategy(
                                android.util.Size(1920, 1080),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                        .build()
                )
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()
        }

        // Set up analyzer BEFORE binding camera
        val scanResultState = remember { mutableStateOf<String?>(null) }

        // Use a dedicated background executor for image analysis to avoid blocking main thread
        // Keyed on imageAnalysis so it recreates on fold/unfold
        val analysisExecutor = remember(imageAnalysis) { java.util.concurrent.Executors.newSingleThreadExecutor() }

        // Cleanup executor when composable is disposed or imageAnalysis changes
        androidx.compose.runtime.DisposableEffect(imageAnalysis, analysisExecutor) {
            onDispose {
                Twig.debug { "Shutting down analysis executor" }
                imageAnalysis.clearAnalyzer()
                analysisExecutor.shutdown()
                try {
                    // Wait briefly for any pending frame processing to complete
                    if (!analysisExecutor.awaitTermination(200, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        analysisExecutor.shutdownNow()
                    }
                } catch (e: InterruptedException) {
                    analysisExecutor.shutdownNow()
                }
            }
        }

        // Set analyzer synchronously (not in LaunchedEffect) so it's ready before camera binds.
        // CRITICAL: Only key on imageAnalysis, NOT framePosition!
        // framePosition changes during layout, which would recreate the analyzer
        // and reset hasScanned=false, preventing QR detection.
        val mainHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
        val analyzerRef = remember { mutableStateOf<QrCodeAnalyzer?>(null) }
        LaunchedEffect(imageAnalysis) {
            Twig.debug { "Setting analyzer on ImageAnalysis: ${System.identityHashCode(imageAnalysis)}" }
            val analyzer = QrCodeAnalyzerImpl(
                framePosition = framePosition,
                onQrCodeScanned = { result ->
                    Twig.debug { "QR scanned: ${result.take(50)}..." }
                    // Marshal state update to main thread - callback runs on background executor
                    mainHandler.post {
                        scanResultState.value = result
                    }
                }
            )
            analyzerRef.value = analyzer
            imageAnalysis.setAnalyzer(analysisExecutor, analyzer)
        }

        // Reset analyzer latch when validation fails, so user can retry scanning
        LaunchedEffect(validationResult) {
            if (validationResult == ScanValidationState.INVALID) {
                Twig.debug { "Validation INVALID - resetting scan latch for retry" }
                analyzerRef.value?.resetScanLatch()
                scanResultState.value = null
            }
        }

        // Hold a reference to PreviewView for camera rebinding on fold/unfold
        val previewViewRef = remember { mutableStateOf<PreviewView?>(null) }

        AndroidView(
            factory = { factoryContext ->
                PreviewView(factoryContext).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    layoutParams =
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    this.contentDescription = contentDescription
                }.also { previewViewRef.value = it }
            },
            modifier =
                Modifier
                    .fillMaxSize()
                    .testTag(ScanTag.CAMERA_VIEW)
        )

        // Rebind camera when imageAnalysis is recreated (fold/unfold) or provider changes
        LaunchedEffect(imageAnalysis, collectedCameraProvider) {
            val previewView = previewViewRef.value ?: return@LaunchedEffect
            runCatching {
                collectedCameraProvider.unbindAll()
                val selector =
                    CameraSelector
                        .Builder()
                        .requireLensFacing(CameraSelector.LENS_FACING_BACK)
                        .build()
                val preview =
                    androidx.camera.core.Preview.Builder().build().apply {
                        surfaceProvider = previewView.surfaceProvider
                    }
                cameraController.value =
                    collectedCameraProvider
                        .bindToLifecycle(
                            lifecycleOwner,
                            selector,
                            preview,
                            imageAnalysis
                        ).cameraControl
                Twig.debug { "Camera bound with ImageAnalysis" }
            }.onFailure {
                Twig.error { "Scan QR failed in bind phase with: ${it.message}" }
                setScanState(ScanScreenState.Failed)
            }
        }

        // ZC-2266: a sheet over the scanner (a dialog destination) pauses this screen and the scanner stays
        // composed. Re-arm the latches only when the screen resumes, after the sheet is dismissed: re-arming while
        // the sheet shows would let the code still in frame open the sheet again at once.
        androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
            val observer =
                androidx.lifecycle.LifecycleEventObserver { _, event ->
                    if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME && scanResultState.value != null) {
                        Twig.debug { "Scanner resumed after a scan - resetting scan latch" }
                        analyzerRef.value?.resetScanLatch()
                        scanResultState.value = null
                    }
                }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        // Handle scan result
        scanResultState.value?.let { result ->
            LaunchedEffect(result) {
                onScan(result)
            }
        }
    }
}

@PreviewScreens
@Composable
private fun ScanPreview() =
    ZcashTheme {
        Surface(
            color = Color.Blue,
            shape = RectangleShape,
        ) {
            ScanView(
                snackbarHostState = SnackbarHostState(),
                onBack = {},
                onScan = {},
                onScanError = {},
                onOpenSettings = {},
                onScanStateChange = {},
                validationResult = ScanValidationState.INVALID,
            )
        }
    }
