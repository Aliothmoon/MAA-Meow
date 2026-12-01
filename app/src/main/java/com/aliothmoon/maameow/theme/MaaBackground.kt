package com.aliothmoon.maameow.theme

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 模糊滑块 100% 对应的最大模糊半径。 */
val MaxBackgroundBlur: Dp = 24.dp

/** 视差单侧最大横移，占屏宽比例 */
private const val PARALLAX_SHIFT = 0.04f

/** 视差恒定放大：两侧各溢出 5%，大于 [PARALLAX_SHIFT] 才不会横移到露边 */
private const val PARALLAX_ZOOM = 1.1f

@Composable
private fun BoxScope.BackgroundImageLayer(
    image: ImageBitmap,
    imageAlpha: Float,
    scrimColor: Color,
    scrimAlpha: Float,
    blurRadius: Dp,
    parallax: (() -> Float)?,
) {
    // 先恒定放大留出溢出量，再随 Tab 位置连续横移，静止时每个 Tab 停在不同位置
    val parallaxLayer = parallax?.let { readPosition ->
        Modifier.graphicsLayer {
            scaleX = PARALLAX_ZOOM
            scaleY = PARALLAX_ZOOM
            translationX = readPosition().coerceIn(-1f, 1f) * size.width * PARALLAX_SHIFT
        }
    } ?: Modifier
    Image(
        bitmap = image,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        alpha = imageAlpha.coerceIn(0f, 1f),
        modifier = Modifier
            .matchParentSize()
            .then(parallaxLayer)
            .then(if (blurRadius > 0.dp) Modifier.blur(blurRadius) else Modifier),
    )
    if (scrimAlpha > 0f) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(scrimColor.copy(alpha = scrimAlpha.coerceIn(0f, 1f))),
        )
    }
}

/**
 * 应用级背景包装：有背景图时套用玻璃配色并在内容之下绘制背景，无图时透传内容。
 *
 * 挂到导航根层（[com.aliothmoon.maameow.presentation.navigation.AppNavigation]），
 * 让主界面与所有子页面共用同一背景与玻璃配色；[monetFromWallpaper] 为真时用背景图做原生莫奈取色。
 *
 * @param parallax 主界面分页位置（-1~1），由 MainScreen 上报；减弱动效时不启用视差。
 */
@Composable
fun AppBackgroundHost(
    image: ImageBitmap?,
    imageAlpha: Float,
    scrimAlpha: Float,
    blurRadius: Dp,
    monetFromWallpaper: Boolean,
    parallax: FloatState,
    content: @Composable () -> Unit,
) {
    val baseScheme = MaterialTheme.colorScheme
    val isDark = baseScheme.background.luminance() < 0.5f
    // 取色（含缩放与大图取样）较重，放后台线程算；算完前先用原配色，避免组合期阻塞主线程。
    var monetScheme by remember(image, isDark, monetFromWallpaper) {
        mutableStateOf<ColorScheme?>(null)
    }
    LaunchedEffect(image, isDark, monetFromWallpaper) {
        monetScheme = if (image != null && monetFromWallpaper) {
            withContext(Dispatchers.Default) { monetColorScheme(image, isDark) }
        } else {
            null
        }
    }
    val hasImage = image != null
    val effectiveBase = if (hasImage) monetScheme ?: baseScheme else baseScheme
    val activeScheme = remember(hasImage, effectiveBase) {
        if (hasImage) effectiveBase.toGlass() else effectiveBase
    }
    // 取值函数保持同一实例，免得每次重组都重建 modifier 链
    val readParallax = remember(parallax) { { parallax.floatValue } }
    val reduceMotion = LocalReduceMotion.current
    // 单一组合槽位，切壁纸不重建导航子树
    CompositionLocalProvider(LocalOpaqueColorScheme provides effectiveBase) {
        ProvideColorScheme(activeScheme) {
            Box(modifier = Modifier.fillMaxSize()) {
                if (image != null) {
                    BackgroundImageLayer(
                        image = image,
                        imageAlpha = imageAlpha,
                        scrimColor = effectiveBase.background,
                        scrimAlpha = scrimAlpha,
                        blurRadius = blurRadius,
                        parallax = if (reduceMotion) null else readParallax,
                    )
                }
                content()
            }
        }
    }
}
