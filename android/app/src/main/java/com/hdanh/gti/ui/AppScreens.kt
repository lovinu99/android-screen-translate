package com.hdanh.gti.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.hdanh.gti.R
import com.hdanh.gti.capture.AccessibilityScreenshot
import com.hdanh.gti.settings.AppSettings
import kotlin.math.roundToInt

private data class NavDestination(
    val navLabel: String,
    val title: String,
    val filledIcon: ImageVector,
    val outlinedIcon: ImageVector,
)

/**
 * Top-level Compose scaffold with three bottom navigation destinations.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppScreens(
    activity: ComponentActivity,
    webView: WebView,
    runAction: (String) -> Unit,
    onToggleService: () -> Unit,
    onModeSelected: (String) -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onLanguageChanged: (String, String) -> Unit,
    logText: String,
    refreshTick: Int,
) {
    var selectedIndex by rememberSaveable { mutableIntStateOf(0) }

    val destinations = listOf(
        NavDestination("Translate", "Dịch Nhanh", Icons.Filled.Translate, Icons.Outlined.Translate),
        NavDestination("Bubble", "Bubble", Icons.Filled.Tune, Icons.Outlined.Tune),
        NavDestination("Logs", "Logs", Icons.Filled.BugReport, Icons.Outlined.BugReport),
    )

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        text = destinations.getOrNull(selectedIndex)?.title.orEmpty(),
                        style = MaterialTheme.typography.titleLarge,
                    )
                },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
        bottomBar = {
            NavigationBar {
                destinations.forEachIndexed { index, dest ->
                    val selected = selectedIndex == index
                    NavigationBarItem(
                        icon = {
                            Icon(
                                imageVector = if (selected) dest.filledIcon else dest.outlinedIcon,
                                contentDescription = dest.navLabel,
                            )
                        },
                        label = { Text(dest.navLabel) },
                        selected = selected,
                        onClick = { selectedIndex = index },
                    )
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when (selectedIndex) {
                0 -> TranslateScreen(
                    activity = activity,
                    onToggleService = onToggleService,
                    onModeSelected = onModeSelected,
                    onRequestNotificationPermission = onRequestNotificationPermission,
                    onLanguageChanged = onLanguageChanged,
                    refreshTick = refreshTick,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
                1 -> BubbleScreen(
                    activity = activity,
                    refreshTick = refreshTick,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
                2 -> LogsScreen(
                    runAction = runAction,
                    logText = logText,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Single WebView instance stays attached across tabs so the translation engine stays warm.
            AndroidView(
                factory = {
                    (webView.parent as? ViewGroup)?.removeView(webView)
                    webView
                },
                modifier = if (selectedIndex == 2) {
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                } else {
                    Modifier
                        .size(1.dp)
                        .alpha(0f)
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TranslateScreen(
    activity: ComponentActivity,
    onToggleService: () -> Unit,
    onModeSelected: (String) -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onLanguageChanged: (String, String) -> Unit,
    refreshTick: Int,
    modifier: Modifier = Modifier,
) {
    var currentMode by remember { mutableStateOf(AppSettings.mode(activity)) }
    var sourceLang by remember { mutableStateOf(AppSettings.sourceLanguage(activity)) }
    var targetLang by remember { mutableStateOf(AppSettings.targetLanguage(activity)) }
    var pickingSource by remember { mutableStateOf(false) }
    var pickingTarget by remember { mutableStateOf(false) }
    val active by BubbleState.active.collectAsState()

    var overlayEnabled by remember { mutableStateOf(Settings.canDrawOverlays(activity)) }
    var a11yEnabled by remember { mutableStateOf(AccessibilityScreenshot.isEnabled(activity)) }
    var notificationGranted by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        )
    }
    var captureScope by remember { mutableStateOf(AppSettings.captureScope(activity)) }

    LaunchedEffect(refreshTick) {
        currentMode = AppSettings.mode(activity)
        sourceLang = AppSettings.sourceLanguage(activity)
        targetLang = AppSettings.targetLanguage(activity)
        overlayEnabled = Settings.canDrawOverlays(activity)
        a11yEnabled = AccessibilityScreenshot.isEnabled(activity)
        captureScope = AppSettings.captureScope(activity)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationGranted =
                activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
        }
    }

    val modes = listOf(
        AppSettings.MODE_BUBBLE to "Bubble",
        AppSettings.MODE_NOTIFICATION to "Notification",
    )

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Compact language pill bar
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LanguageButton(
                    label = AppSettings.languageLabel(sourceLang),
                    onClick = { pickingSource = true },
                    modifier = Modifier.weight(1f),
                )

                IconButton(
                    onClick = {
                        if (sourceLang != "auto") {
                            val newSource = targetLang
                            val newTarget = sourceLang
                            sourceLang = newSource
                            targetLang = newTarget
                            onLanguageChanged(newSource, newTarget)
                        }
                    },
                    enabled = sourceLang != "auto",
                ) {
                    Icon(
                        imageVector = Icons.Filled.SwapHoriz,
                        contentDescription = "Swap languages",
                        tint = if (sourceLang != "auto") {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                        },
                    )
                }

                LanguageButton(
                    label = AppSettings.languageLabel(targetLang),
                    onClick = { pickingTarget = true },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Compact mode segmented control
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            modes.forEachIndexed { index, (modeValue, label) ->
                SegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = modes.size,
                    ),
                    onClick = {
                        if (currentMode != modeValue) {
                            currentMode = modeValue
                            onModeSelected(modeValue)
                        }
                    },
                    selected = currentMode == modeValue,
                    label = { Text(label) },
                )
            }
        }

        // Capture scope segmented control
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            listOf(
                AppSettings.SCOPE_FULL to "Full screen",
                AppSettings.SCOPE_REGION to "Region",
            ).forEachIndexed { index, (scopeValue, label) ->
                SegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = 2,
                    ),
                    onClick = {
                        if (captureScope != scopeValue) {
                            captureScope = scopeValue
                            AppSettings.setCaptureScope(activity, scopeValue)
                        }
                    },
                    selected = captureScope == scopeValue,
                    label = { Text(label) },
                )
            }
        }

        // Hero power toggle
        BubbleToggle(
            enabled = active,
            onToggle = onToggleService,
            currentMode = currentMode,
            modifier = Modifier.padding(vertical = 24.dp),
        )

        // Show only missing permissions
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (AccessibilityScreenshot.isSupported() && !a11yEnabled) {
                MissingPermissionRow(
                    label = "Screenshot access",
                    actionLabel = "Enable",
                    onAction = { openAccessibilitySettings(activity) },
                )
            }
            if (!overlayEnabled) {
                MissingPermissionRow(
                    label = "Overlay permission",
                    actionLabel = "Enable",
                    onAction = { openOverlaySettings(activity) },
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationGranted) {
                MissingPermissionRow(
                    label = "Notifications",
                    actionLabel = "Allow",
                    onAction = onRequestNotificationPermission,
                )
            }
        }
    }

    if (pickingSource) {
        LanguagePickerSheet(
            title = "From",
            languages = AppSettings.SOURCE_LANGUAGES,
            selectedCode = sourceLang,
            onSelect = { code ->
                pickingSource = false
                if (code != sourceLang) {
                    val nextTarget = if (code == targetLang) sourceLang.takeIf { it != "auto" } ?: targetLang else targetLang
                    sourceLang = code
                    targetLang = nextTarget
                    onLanguageChanged(code, nextTarget)
                }
            },
            onDismiss = { pickingSource = false },
        )
    }

    if (pickingTarget) {
        LanguagePickerSheet(
            title = "To",
            languages = AppSettings.TARGET_LANGUAGES,
            selectedCode = targetLang,
            onSelect = { code ->
                pickingTarget = false
                if (code != targetLang) {
                    val nextSource = if (code == sourceLang) targetLang else sourceLang
                    sourceLang = nextSource
                    targetLang = code
                    onLanguageChanged(nextSource, code)
                }
            },
            onDismiss = { pickingTarget = false },
        )
    }
}

@Composable
private fun LanguageButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = Color.Transparent,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.width(4.dp))
            Icon(
                imageVector = Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LanguagePickerSheet(
    title: String,
    languages: List<AppSettings.LanguageOption>,
    selectedCode: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            LazyColumn {
                items(languages, key = { it.code }) { lang ->
                    val selected = lang.code == selectedCode
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(lang.code) }
                            .padding(horizontal = 24.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = lang.label,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                        if (selected) {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MissingPermissionRow(
    label: String,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BubbleScreen(
    activity: ComponentActivity,
    refreshTick: Int,
    modifier: Modifier = Modifier,
) {
    var bubbleSize by remember { mutableIntStateOf(AppSettings.bubbleSizeDp(activity)) }
    var bubbleAlpha by remember { mutableFloatStateOf(AppSettings.bubbleAlpha(activity)) }
    var maxImageDim by remember { mutableIntStateOf(AppSettings.maxImageDimension(activity)) }

    LaunchedEffect(refreshTick) {
        bubbleSize = AppSettings.bubbleSizeDp(activity)
        bubbleAlpha = AppSettings.bubbleAlpha(activity)
        maxImageDim = AppSettings.maxImageDimension(activity)
    }

    val sizeSteps = ((AppSettings.BUBBLE_SIZE_MAX_DP - AppSettings.BUBBLE_SIZE_MIN_DP) / 2 - 1)
        .coerceAtLeast(0)

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Transparent icon preview over a split light/dark backdrop
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(148.dp)
                .clip(RoundedCornerShape(24.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Row(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(Color(0xFFF3F4F6)),
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(Color(0xFF1F2937)),
                )
            }
            Image(
                painter = painterResource(id = R.drawable.ic_bubble_translate),
                contentDescription = "Bubble preview",
                modifier = Modifier
                    .size(bubbleSize.dp)
                    .graphicsLayer { alpha = bubbleAlpha },
            )
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 10.dp),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
            ) {
                Text(
                    text = "${bubbleSize} dp · ${(bubbleAlpha * 100).roundToInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }

        // Size control
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "Size", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "$bubbleSize dp",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Slider(
                value = bubbleSize.toFloat(),
                onValueChange = { raw ->
                    val snapped = (raw / 2f).roundToInt() * 2
                    val clamped = snapped.coerceIn(
                        AppSettings.BUBBLE_SIZE_MIN_DP,
                        AppSettings.BUBBLE_SIZE_MAX_DP,
                    )
                    bubbleSize = clamped
                    AppSettings.setBubbleSizeDp(activity, clamped)
                },
                valueRange = AppSettings.BUBBLE_SIZE_MIN_DP.toFloat()..AppSettings.BUBBLE_SIZE_MAX_DP.toFloat(),
                steps = sizeSteps,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Opacity control
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "Opacity", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "${(bubbleAlpha * 100).roundToInt()}%",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Slider(
                value = bubbleAlpha,
                onValueChange = { value ->
                    bubbleAlpha = value
                    AppSettings.setBubbleAlpha(activity, value)
                },
                valueRange = AppSettings.BUBBLE_ALPHA_MIN..AppSettings.BUBBLE_ALPHA_MAX,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Image size control (applies to both full screen and region crop)
        Column(modifier = Modifier.fillMaxWidth()) {
            val dimOptions = AppSettings.IMAGE_DIM_OPTIONS
            val currentIdx = dimOptions.indexOfFirst { it.first == maxImageDim }
                .takeIf { it >= 0 } ?: dimOptions.indexOfFirst { it.first == AppSettings.MAX_IMAGE_DIM_DEFAULT }.coerceAtLeast(0)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "Image size", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = dimOptions[currentIdx].second,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Slider(
                value = currentIdx.toFloat(),
                onValueChange = { raw ->
                    val idx = raw.roundToInt().coerceIn(0, dimOptions.lastIndex)
                    val dimValue = dimOptions[idx].first
                    if (maxImageDim != dimValue) {
                        maxImageDim = dimValue
                        AppSettings.setMaxImageDimension(activity, dimValue)
                    }
                },
                valueRange = 0f..dimOptions.lastIndex.toFloat(),
                steps = (dimOptions.size - 2).coerceAtLeast(0),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                dimOptions.forEach { (dimValue, label) ->
                    val selected = dimValue == maxImageDim
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable {
                                if (maxImageDim != dimValue) {
                                    maxImageDim = dimValue
                                    AppSettings.setMaxImageDimension(activity, dimValue)
                                }
                            }
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
            }
        }

        TextButton(
            onClick = {
                bubbleSize = AppSettings.BUBBLE_SIZE_DEFAULT_DP
                bubbleAlpha = AppSettings.BUBBLE_ALPHA_DEFAULT
                maxImageDim = AppSettings.MAX_IMAGE_DIM_DEFAULT
                AppSettings.setBubbleSizeDp(activity, AppSettings.BUBBLE_SIZE_DEFAULT_DP)
                AppSettings.setBubbleAlpha(activity, AppSettings.BUBBLE_ALPHA_DEFAULT)
                AppSettings.setMaxImageDimension(activity, AppSettings.MAX_IMAGE_DIM_DEFAULT)
            },
        ) {
            Text("Reset")
        }
    }
}

@Composable
private fun LogsScreen(
    runAction: (String) -> Unit,
    logText: String,
    modifier: Modifier = Modifier,
) {
    val debugActions = listOf(
        "cap" to "cap",
        "a11y" to "a11y",
        "a11yburst" to "burst",
        "webp" to "webp",
        "jpg" to "jpg",
        "png" to "png",
        "dump" to "dump",
        "grab" to "grab",
        "rust" to "rust",
        "engine" to "engine",
        "engpng" to "engpng",
        "big" to "big",
        "reload" to "reload",
        "clear" to "clear",
    )

    Column(
        modifier = modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            debugActions.forEach { (action, label) ->
                AssistChip(
                    onClick = { runAction(action) },
                    label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                )
            }
        }

        OutlinedCard(
            modifier = Modifier
                .fillMaxWidth()
                .height(120.dp),
            shape = RoundedCornerShape(12.dp),
        ) {
            SelectionContainer {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(8.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = logText.ifEmpty { "No logs yet." },
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            lineHeight = 14.sp,
                        ),
                        overflow = TextOverflow.Clip,
                    )
                }
            }
        }
    }
}

private fun openAccessibilitySettings(activity: ComponentActivity) {
    activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
}

private fun openOverlaySettings(activity: ComponentActivity) {
    activity.startActivity(
        Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${activity.packageName}"),
        )
    )
}
