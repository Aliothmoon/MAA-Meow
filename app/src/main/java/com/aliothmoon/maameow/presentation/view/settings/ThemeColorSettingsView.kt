package com.aliothmoon.maameow.presentation.view.settings

import android.graphics.Color as AndroidColor
import android.os.Build
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ColorLens
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.AppSettingsManager.ThemeColor
import com.aliothmoon.maameow.data.preferences.AppSettingsManager.ThemeColorSource
import com.aliothmoon.maameow.presentation.components.SettingsGroupCard
import com.aliothmoon.maameow.presentation.components.TopAppBar
import com.aliothmoon.maameow.presentation.viewmodel.SettingsViewModel
import com.aliothmoon.maameow.theme.LocalOpaqueColorScheme
import com.aliothmoon.maameow.theme.MaaAnimatedVisibility
import com.aliothmoon.maameow.theme.MaaDesignTokens
import com.aliothmoon.maameow.theme.hueSpectrum
import com.aliothmoon.maameow.theme.resolveThemeColorScheme
import org.koin.androidx.compose.koinViewModel
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

private val PresetSeeds = listOf(
    0xFF2B6BCA, 0xFF6750A4, 0xFFB4387A, 0xFFD0453A, 0xFFE07A1F,
    0xFFC9A227, 0xFF3B8F4A, 0xFF14897D, 0xFF3F8FC0, 0xFF7A6A5A,
).map { it.toInt() }

private const val MIN_WHEEL_VALUE = 0.18f

private fun seedToHsv(seed: Int): FloatArray =
    FloatArray(3).also { AndroidColor.colorToHSV(seed, it) }

private fun hsvToSeed(h: Float, s: Float, v: Float): Int =
    AndroidColor.HSVToColor(floatArrayOf(h.coerceIn(0f, 360f) % 360f, s.coerceIn(0f, 1f), v.coerceIn(0f, 1f)))

@Composable
fun themeColorSourceLabel(source: ThemeColorSource): String = stringResource(
    when (source) {
        ThemeColorSource.BUILTIN -> R.string.settings_theme_color_source_builtin
        ThemeColorSource.SYSTEM -> R.string.settings_theme_color_source_system
        ThemeColorSource.CUSTOM -> R.string.settings_theme_color_source_custom
    }
)

@Composable
fun ThemeColorSettingsView(
    navController: NavController,
    viewModel: SettingsViewModel = koinViewModel(),
) {
    val context = LocalContext.current
    val themeColor by viewModel.themeColor.collectAsStateWithLifecycle()
    val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
    val backgroundImage by viewModel.backgroundImage.collectAsStateWithLifecycle()
    val backgroundMonet by viewModel.customBackgroundMonet.collectAsStateWithLifecycle()
    val wallpaperOverride = backgroundImage != null && backgroundMonet

    // 拖动圆盘/明度条时仅改草稿，松手再落盘，避免整棵界面每帧重组
    var draftSeed by remember(themeColor.seed) { mutableIntStateOf(themeColor.seed) }
    val commit = { color: ThemeColor -> viewModel.setThemeColor(color) }

    val isDark = (LocalOpaqueColorScheme.current ?: MaterialTheme.colorScheme)
        .surface.luminance() < 0.5f
    val isPureDark = themeMode == AppSettingsManager.ThemeMode.PURE_DARK
    var previewDark by remember(isDark) { mutableStateOf(isDark) }

    val previewThemeColor = remember(themeColor, draftSeed) {
        if (themeColor.source == ThemeColorSource.CUSTOM) {
            themeColor.copy(seed = draftSeed)
        } else {
            themeColor
        }
    }
    val previewScheme = remember(context, previewThemeColor, previewDark, isPureDark) {
        resolveThemeColorScheme(
            context = context,
            themeColor = previewThemeColor,
            isDark = previewDark,
            isPureDark = isPureDark && previewDark,
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = stringResource(R.string.settings_theme_color_title),
                navigationIcon = Icons.AutoMirrored.Filled.ArrowBack,
                onNavigationClick = { navController.navigateUp() },
            )
        },
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = paddingValues.calculateTopPadding()),
            contentPadding = PaddingValues(
                start = MaaDesignTokens.Spacing.listHorizontal,
                end = MaaDesignTokens.Spacing.listHorizontal,
                top = MaaDesignTokens.Spacing.sm,
                bottom = paddingValues.calculateBottomPadding() + MaaDesignTokens.Spacing.xl,
            ),
            verticalArrangement = Arrangement.spacedBy(MaaDesignTokens.Spacing.md),
        ) {
            if (wallpaperOverride) {
                item(key = "wallpaper_override") {
                    WallpaperOverrideBanner()
                }
            }

            item(key = "preview") {
                val subtitle = if (themeColor.source == ThemeColorSource.CUSTOM) {
                    ThemeColor.formatSeedColor(draftSeed)
                } else {
                    themeColorSourceLabel(themeColor.source)
                }
                ThemePreviewCard(
                    scheme = previewScheme,
                    previewDark = previewDark,
                    subtitle = subtitle,
                    isMonospaceSubtitle = themeColor.source == ThemeColorSource.CUSTOM,
                    onToggleDark = { previewDark = !previewDark },
                )
            }

            item(key = "source") {
                Column(verticalArrangement = Arrangement.spacedBy(MaaDesignTokens.Spacing.xs)) {
                    SettingsGroupCard {
                        SourcePicker(
                            selected = themeColor.source,
                            customSeed = draftSeed,
                            isDark = isDark,
                            onSelected = { commit(themeColor.copy(source = it)) },
                        )
                    }
                    if (themeColor.source == ThemeColorSource.SYSTEM && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        Text(
                            text = stringResource(R.string.settings_theme_color_system_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(
                                horizontal = MaaDesignTokens.Spacing.xs,
                                vertical = MaaDesignTokens.Spacing.xs,
                            ),
                        )
                    }
                }
            }

            item(key = "custom_palette") {
                MaaAnimatedVisibility(
                    visible = themeColor.source == ThemeColorSource.CUSTOM,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    SettingsGroupCard {
                        CustomPaletteEditor(
                            committedSeed = themeColor.seed,
                            draftSeed = draftSeed,
                            onDraft = { draftSeed = it },
                            onCommit = {
                                draftSeed = it
                                commit(themeColor.copy(seed = it))
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WallpaperOverrideBanner() {
    val shape = RoundedCornerShape(MaaDesignTokens.CornerRadius.card)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .padding(horizontal = MaaDesignTokens.Spacing.md, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(MaaDesignTokens.Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.Info,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = stringResource(R.string.settings_theme_color_background_override),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

@Composable
private fun ThemePreviewCard(
    scheme: ColorScheme,
    previewDark: Boolean,
    subtitle: String,
    isMonospaceSubtitle: Boolean,
    onToggleDark: () -> Unit,
) {
    val outerShape = RoundedCornerShape(MaaDesignTokens.CornerRadius.card)
    val innerShape = RoundedCornerShape(MaaDesignTokens.CornerRadius.button)
    val needsCardBorder = scheme.surface == scheme.background

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(outerShape)
            .background(scheme.background)
            .border(1.dp, scheme.outlineVariant.copy(alpha = 0.7f), outerShape)
            .padding(MaaDesignTokens.Spacing.md),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(scheme.primary),
            )
            Spacer(Modifier.width(MaaDesignTokens.Spacing.sm))
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onBackground,
            )
            Spacer(Modifier.width(MaaDesignTokens.Spacing.sm))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = if (isMonospaceSubtitle) FontFamily.Monospace else FontFamily.Default,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(scheme.surfaceContainerHigh)
                    .clickable(onClick = onToggleDark),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (previewDark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(innerShape)
                .background(scheme.surface)
                .then(
                    if (needsCardBorder) {
                        Modifier.border(1.dp, scheme.outlineVariant.copy(alpha = 0.5f), innerShape)
                    } else {
                        Modifier
                    }
                )
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(MaaDesignTokens.CornerRadius.inner))
                    .background(scheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.ColorLens,
                    contentDescription = null,
                    tint = scheme.onPrimaryContainer,
                    modifier = Modifier.size(16.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.55f)
                        .height(6.dp)
                        .clip(CircleShape)
                        .background(scheme.onSurface.copy(alpha = 0.85f)),
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.82f)
                        .height(4.5.dp)
                        .clip(CircleShape)
                        .background(scheme.onSurfaceVariant.copy(alpha = 0.5f)),
                )
            }
            Box(
                modifier = Modifier
                    .width(34.dp)
                    .height(20.dp)
                    .clip(CircleShape)
                    .background(scheme.primary)
                    .padding(3.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(scheme.onPrimary),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MaaDesignTokens.Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .height(26.dp)
                    .clip(RoundedCornerShape(MaaDesignTokens.CornerRadius.button))
                    .background(scheme.primary)
                    .padding(horizontal = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = scheme.onPrimary,
                    modifier = Modifier.size(13.dp),
                )
                Box(
                    modifier = Modifier
                        .width(24.dp)
                        .height(4.5.dp)
                        .clip(CircleShape)
                        .background(scheme.onPrimary),
                )
            }
            Box(
                modifier = Modifier
                    .height(26.dp)
                    .clip(CircleShape)
                    .background(scheme.secondaryContainer)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(26.dp)
                        .height(4.5.dp)
                        .clip(CircleShape)
                        .background(scheme.onSecondaryContainer.copy(alpha = 0.85f)),
                )
            }
            Row(
                modifier = Modifier
                    .height(26.dp)
                    .clip(CircleShape)
                    .background(scheme.tertiaryContainer)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(scheme.tertiary),
                )
                Box(
                    modifier = Modifier
                        .width(16.dp)
                        .height(4.5.dp)
                        .clip(CircleShape)
                        .background(scheme.onTertiaryContainer.copy(alpha = 0.85f)),
                )
            }
        }
    }
}

@Composable
private fun SourcePicker(
    selected: ThemeColorSource,
    customSeed: Int,
    isDark: Boolean,
    onSelected: (ThemeColorSource) -> Unit,
) {
    val context = LocalContext.current
    val builtinPrimary = remember(context, isDark) {
        resolveThemeColorScheme(context, ThemeColor.BUILTIN, isDark).primary
    }
    val systemPrimary = remember(context, isDark) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (if (isDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)).primary
        } else null
    }
    val sources = buildList {
        add(ThemeColorSource.BUILTIN to builtinPrimary)
        if (systemPrimary != null) add(ThemeColorSource.SYSTEM to systemPrimary)
        add(ThemeColorSource.CUSTOM to Color(customSeed))
    }
    // 12 以下的系统取色实际回退内置，选中态跟着走
    val effectiveSelected =
        if (selected == ThemeColorSource.SYSTEM && systemPrimary == null) ThemeColorSource.BUILTIN else selected
    val wheelSpectrum = remember { hueSpectrum(12) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = MaaDesignTokens.Spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(MaaDesignTokens.Spacing.sm),
    ) {
        sources.forEach { (source, swatch) ->
            val isSelected = source == effectiveSelected
            val tileShape = RoundedCornerShape(MaaDesignTokens.CornerRadius.button)
            val containerColor = if (isSelected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
            } else {
                MaterialTheme.colorScheme.surfaceContainer
            }
            val borderColor = if (isSelected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(tileShape)
                    .background(containerColor)
                    .border(if (isSelected) 1.5.dp else 1.dp, borderColor, tileShape)
                    .selectable(selected = isSelected, onClick = { onSelected(source) })
                    .padding(vertical = 10.dp, horizontal = MaaDesignTokens.Spacing.sm),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SourceSwatchDot(
                    swatch = swatch,
                    isCustom = source == ThemeColorSource.CUSTOM,
                    selected = isSelected,
                    wheelSpectrum = wheelSpectrum,
                )
                Text(
                    text = themeColorSourceLabel(source),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SourceSwatchDot(
    swatch: Color,
    isCustom: Boolean,
    selected: Boolean,
    wheelSpectrum: List<Color>,
) {
    val checkTint = if (swatch.luminance() > 0.5f) Color.Black else Color.White
    if (isCustom) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(Brush.sweepGradient(wheelSpectrum))
                .padding(2.5.dp)
                .clip(CircleShape)
                .background(swatch),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = checkTint,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
    } else {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(swatch)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = checkTint,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

@Composable
private fun CustomPaletteEditor(
    committedSeed: Int,
    draftSeed: Int,
    onDraft: (Int) -> Unit,
    onCommit: (Int) -> Unit,
) {
    val initHsv = remember { seedToHsv(committedSeed) }
    var hue by remember { mutableFloatStateOf(initHsv[0]) }
    var sat by remember { mutableFloatStateOf(initHsv[1]) }
    var value by remember { mutableFloatStateOf(initHsv[2].coerceAtLeast(MIN_WHEEL_VALUE)) }
    var lastSelfCommit by remember { mutableIntStateOf(committedSeed) }

    LaunchedEffect(committedSeed) {
        if (committedSeed != lastSelfCommit) {
            val hsv = seedToHsv(committedSeed)
            hue = hsv[0]
            sat = hsv[1]
            value = hsv[2].coerceAtLeast(MIN_WHEEL_VALUE)
            lastSelfCommit = committedSeed
        }
    }

    fun applySeed(seed: Int) {
        val hsv = seedToHsv(seed)
        hue = hsv[0]
        sat = hsv[1]
        value = hsv[2].coerceAtLeast(MIN_WHEEL_VALUE)
        lastSelfCommit = seed
        onCommit(seed)
    }

    val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = MaaDesignTokens.Spacing.md),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ColorWheel(
            hue = hue,
            sat = sat,
            value = value,
            selectedColor = Color(draftSeed),
            onChange = { h, s ->
                hue = h
                sat = s
                onDraft(hsvToSeed(h, s, value))
            },
            onFinished = { h, s ->
                hue = h
                sat = s
                val seed = hsvToSeed(h, s, value)
                lastSelfCommit = seed
                onCommit(seed)
            },
        )

        BrightnessBar(
            hue = hue,
            sat = sat,
            value = value,
            thumbColor = Color(draftSeed),
            onChange = { v ->
                value = v
                onDraft(hsvToSeed(hue, sat, v))
            },
            onFinished = { v ->
                value = v
                val seed = hsvToSeed(hue, sat, v)
                lastSelfCommit = seed
                onCommit(seed)
            },
        )

        HorizontalDivider(
            thickness = MaaDesignTokens.Separator.thickness,
            color = dividerColor,
        )

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PresetSeeds.chunked(5).forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    row.forEach { seed ->
                        PresetSwatchDot(
                            seed = seed,
                            selected = seed == draftSeed,
                            onClick = { applySeed(seed) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ColorWheel(
    hue: Float,
    sat: Float,
    value: Float,
    selectedColor: Color,
    onChange: (hue: Float, sat: Float) -> Unit,
    onFinished: (hue: Float, sat: Float) -> Unit,
) {
    val thumbRadius = 12.dp
    val density = LocalDensity.current
    val thumbRadiusPx = with(density) { thumbRadius.toPx() }
    val ringBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
    val hueStops = remember(value) {
        (0..24).map { Color.hsv((it * 15f) % 360f, 1f, value) }
    }
    val centerNeutral = remember(value) { Color.hsv(0f, 0f, value) }
    val latestOnChange by rememberUpdatedState(onChange)
    val latestOnFinished by rememberUpdatedState(onFinished)

    fun posToHueSat(pos: Offset, width: Float, height: Float): Pair<Float, Float> {
        val cx = width / 2f
        val cy = height / 2f
        val radius = (minOf(width, height) / 2f - thumbRadiusPx).coerceAtLeast(1f)
        val dx = pos.x - cx
        val dy = pos.y - cy
        val angle = ((Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat() + 360f) % 360f)
        val s = (hypot(dx, dy) / radius).coerceIn(0f, 1f)
        return angle to s
    }

    Box(
        modifier = Modifier
            .size(224.dp)
            .pointerInput(thumbRadiusPx) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val radius = (minOf(size.width, size.height) / 2f - thumbRadiusPx).coerceAtLeast(1f)
                    // 仅当落点在圆盘范围内时接管手势，圆盘外四角仍允许列表滚动
                    if (hypot(down.position.x - cx, down.position.y - cy) > radius + thumbRadiusPx) {
                        return@awaitEachGesture
                    }
                    down.consume()
                    var (lastH, lastS) = posToHueSat(down.position, size.width.toFloat(), size.height.toFloat())
                    latestOnChange(lastH, lastS)
                    drag(down.id) { change ->
                        change.consume()
                        val (h, s) = posToHueSat(change.position, size.width.toFloat(), size.height.toFloat())
                        lastH = h
                        lastS = s
                        latestOnChange(h, s)
                    }
                    latestOnFinished(lastH, lastS)
                }
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val radius = (size.minDimension / 2f - thumbRadiusPx).coerceAtLeast(1f)

            drawCircle(
                brush = Brush.sweepGradient(hueStops, center),
                radius = radius,
                center = center,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(centerNeutral, centerNeutral.copy(alpha = 0f)),
                    center = center,
                    radius = radius,
                ),
                radius = radius,
                center = center,
            )
            drawCircle(
                color = ringBorderColor,
                radius = radius,
                center = center,
                style = Stroke(width = 1.dp.toPx()),
            )

            val rad = Math.toRadians(hue.toDouble())
            val thumbCenter = Offset(
                x = center.x + (radius * sat * cos(rad)).toFloat(),
                y = center.y + (radius * sat * sin(rad)).toFloat(),
            )
            drawCircle(
                color = Color.Black.copy(alpha = 0.22f),
                radius = thumbRadiusPx + 1.5.dp.toPx(),
                center = thumbCenter.copy(y = thumbCenter.y + 1.dp.toPx()),
            )
            drawCircle(
                color = Color.White,
                radius = thumbRadiusPx,
                center = thumbCenter,
            )
            drawCircle(
                color = Color.Black.copy(alpha = 0.18f),
                radius = thumbRadiusPx,
                center = thumbCenter,
                style = Stroke(width = 0.5.dp.toPx()),
            )
            drawCircle(
                color = selectedColor,
                radius = thumbRadiusPx - 3.dp.toPx(),
                center = thumbCenter,
            )
        }
    }
}

@Composable
private fun BrightnessBar(
    hue: Float,
    sat: Float,
    value: Float,
    thumbColor: Color,
    onChange: (Float) -> Unit,
    onFinished: (Float) -> Unit,
) {
    val thumbSize = 22.dp
    val thumbPx = with(LocalDensity.current) { thumbSize.toPx() }
    val trackBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    val darkEnd = remember(hue, sat) { Color.hsv(hue.coerceIn(0f, 360f) % 360f, sat.coerceIn(0f, 1f), MIN_WHEEL_VALUE) }
    val brightEnd = remember(hue, sat) { Color.hsv(hue.coerceIn(0f, 360f) % 360f, sat.coerceIn(0f, 1f), 1f) }
    val latestOnChange by rememberUpdatedState(onChange)
    val latestOnFinished by rememberUpdatedState(onFinished)

    val fraction = ((value - MIN_WHEEL_VALUE) / (1f - MIN_WHEEL_VALUE)).coerceIn(0f, 1f)

    fun xToValue(x: Float, widthPx: Float): Float {
        val half = thumbPx / 2f
        val span = (widthPx - thumbPx).coerceAtLeast(1f)
        val f = ((x - half) / span).coerceIn(0f, 1f)
        return MIN_WHEEL_VALUE + f * (1f - MIN_WHEEL_VALUE)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.LightMode,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .height(32.dp)
                .pointerInput(thumbPx) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val downVal = xToValue(down.position.x, size.width.toFloat())
                        var latestVal = downVal
                        val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ ->
                            change.consume()
                            latestVal = xToValue(change.position.x, size.width.toFloat())
                            latestOnChange(latestVal)
                        }
                        if (drag != null) {
                            horizontalDrag(drag.id) { change ->
                                change.consume()
                                latestVal = xToValue(change.position.x, size.width.toFloat())
                                latestOnChange(latestVal)
                            }
                            latestOnFinished(latestVal)
                        } else {
                            val up = currentEvent.changes.firstOrNull { it.id == down.id }
                            if (up != null && !up.pressed && !up.isConsumed) {
                                latestOnChange(downVal)
                                latestOnFinished(downVal)
                            }
                        }
                    }
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            val travel = (maxWidth - thumbSize).coerceAtLeast(0.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(12.dp)
                    .clip(CircleShape)
                    .background(Brush.horizontalGradient(listOf(darkEnd, brightEnd)))
                    .border(0.5.dp, trackBorder, CircleShape),
            )
            Box(
                modifier = Modifier
                    .offset(x = travel * fraction)
                    .size(thumbSize)
                    .shadow(2.dp, CircleShape, clip = false)
                    .clip(CircleShape)
                    .background(Color.White)
                    .border(0.5.dp, Color.Black.copy(alpha = 0.16f), CircleShape)
                    .padding(2.5.dp)
                    .clip(CircleShape)
                    .background(thumbColor),
            )
        }
        Text(
            text = "${(value * 100).roundToInt()}%",
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.End,
            modifier = Modifier.width(34.dp),
        )
    }
}

@Composable
private fun PresetSwatchDot(
    seed: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val swatch = Color(seed)
    val checkTint = if (swatch.luminance() > 0.5f) Color.Black else Color.White
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .selectable(selected = selected, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .border(2.dp, swatch, CircleShape)
                    .padding(4.dp)
                    .clip(CircleShape)
                    .background(swatch),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = checkTint,
                    modifier = Modifier.size(16.dp),
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(swatch)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f), CircleShape),
            )
        }
    }
}
