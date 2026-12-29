package app.gamanga.desktop.ui.reader

import androidx.compose.animation.*
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.shadowBleedHost

/** 目标尺寸只测一次，三个绘制层读取同一进度，避免逐帧Fit或退场结束才跳变。 */
@Composable
internal fun ReaderViewportMotion(
    visible: Boolean,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier,
    toolbar: @Composable () -> Unit,
    progress: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    // CONSTRAINT: 进度仅在 placeWithLayer 闭包内读取（零重组、零尺寸重测），
    // 保留 Compose MonotonicFrameClock 驱动以保证与加载条/工具栏动画帧同步且可确定性测试。
    val fraction = animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (reducedMotion) 0 else if (visible) ReaderChromeAnimMs else ReaderChromeExitMs,
            easing = Tokens.Motion.FluidEasing,
        ),
    )
    val showHeader by remember { derivedStateOf { fraction.value > 0f } }
    Layout(content = {
        Box { toolbar() }
        Box { progress() }
        Box { content() }
    }, modifier = modifier) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val header = measurables[0].measure(Constraints.fixedWidth(width).copy(maxHeight = height))
        val line = measurables[1].measure(Constraints.fixedWidth(width).copy(maxHeight = height))
        val targetHeight = height.coerceAtLeast(1)
        val body = measurables[2].measure(Constraints.fixed(width, targetHeight))
        layout(width, height) {
            // CONSTRAINT: 顶栏与加载条悬浮覆盖在完整阅读画布之上，切换显隐时画布零平移、零缩放、零尺寸重测，彻底消除点击画面抽动。
            body.place(0, 0)
            line.placeWithLayer(0, 0) {
                translationY = header.height * fraction.value
            }
            if (showHeader) header.placeWithLayer(0, 0) {
                translationY = -header.height * (1f - fraction.value)
                alpha = fraction.value
            }
        }
    }
}

internal val ReaderPanelEnterEasing: Easing = Tokens.Motion.PanelEnterEasing
internal val ReaderPanelExitEasing: Easing = Tokens.Motion.PanelExitEasing

@Composable
internal fun ReaderPanelMotion(
    settingsOpen: Boolean,
    chaptersOpen: Boolean,
    reducedMotion: Boolean,
    settings: @Composable () -> Unit,
    chapters: @Composable () -> Unit,
) {
    var lastChapters by remember { mutableStateOf(chaptersOpen) }
    val displayChapters = if (settingsOpen || chaptersOpen) chaptersOpen else lastChapters
    SideEffect { if (settingsOpen || chaptersOpen) lastChapters = chaptersOpen }
    val anchor = TransformOrigin(0.5f, 1f)
    val shadowBleed = 44.dp
    AnimatedVisibility(
        visible = settingsOpen || chaptersOpen,
        modifier = Modifier.shadowBleedHost(shadowBleed),
        enter = if (reducedMotion) {
            EnterTransition.None
        } else {
            slideInVertically(
                animationSpec = tween(420, easing = ReaderPanelEnterEasing),
                initialOffsetY = { it / 10 },
            ) + fadeIn(
                animationSpec = tween(340, delayMillis = 20, easing = ReaderPanelEnterEasing),
            ) + scaleIn(
                initialScale = 0.94f,
                transformOrigin = anchor,
                animationSpec = tween(420, easing = ReaderPanelEnterEasing),
            )
        },
        exit = if (reducedMotion) {
            ExitTransition.None
        } else {
            slideOutVertically(
                animationSpec = tween(300, easing = ReaderPanelExitEasing),
                targetOffsetY = { it / 12 },
            ) + fadeOut(
                animationSpec = tween(240, easing = ReaderPanelExitEasing),
            ) + scaleOut(
                targetScale = 0.95f,
                transformOrigin = anchor,
                animationSpec = tween(300, easing = ReaderPanelExitEasing),
            )
        },
    ) {
        Box(Modifier.padding(shadowBleed).padding(bottom = ReaderSettingsGap)) {
            if (displayChapters) chapters() else settings()
        }
    }
}
