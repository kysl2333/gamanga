package app.gamanga.desktop.ui.reader

import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import app.gamanga.desktop.ui.theme.Tokens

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
        val targetTop = if (visible) header.height else 0
        val targetHeight = (height - targetTop - line.height).coerceAtLeast(1)
        val body = measurables[2].measure(Constraints.fixed(width, targetHeight))
        layout(width, height) {
            body.placeWithLayer(0, targetTop + line.height) {
                val top = header.height * fraction.value
                translationY = top - targetTop
                val scale = (height - top - line.height).coerceAtLeast(1f) / targetHeight
                scaleX = scale
                scaleY = scale
                transformOrigin = TransformOrigin(.5f, 0f)
            }
            line.placeWithLayer(0, targetTop) { translationY = header.height * fraction.value - targetTop }
            if (showHeader) header.placeWithLayer(0, 0) {
                translationY = -header.height * (1f - fraction.value)
                alpha = fraction.value
            }
        }
    }
}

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
    AnimatedVisibility(
        visible = settingsOpen || chaptersOpen,
        enter = if (reducedMotion) {
            EnterTransition.None
        } else {
            slideInVertically(
                animationSpec = tween(Tokens.Motion.PanelEnterMs, easing = Tokens.Motion.EmphasizedDecelerate),
                initialOffsetY = { it / 8 },
            ) + fadeIn(
                animationSpec = tween(220, easing = Tokens.Motion.EmphasizedDecelerate),
            ) + scaleIn(
                initialScale = 0.96f,
                transformOrigin = anchor,
                animationSpec = tween(Tokens.Motion.PanelEnterMs, easing = Tokens.Motion.EmphasizedDecelerate),
            )
        },
        exit = if (reducedMotion) {
            ExitTransition.None
        } else {
            slideOutVertically(
                animationSpec = tween(Tokens.Motion.PanelExitMs, easing = Tokens.Motion.EmphasizedAccelerate),
                targetOffsetY = { it / 10 },
            ) + fadeOut(
                animationSpec = tween(150, easing = Tokens.Motion.EmphasizedAccelerate),
            ) + scaleOut(
                targetScale = 0.97f,
                transformOrigin = anchor,
                animationSpec = tween(Tokens.Motion.PanelExitMs, easing = Tokens.Motion.EmphasizedAccelerate),
            )
        },
    ) {
        Box(Modifier.padding(bottom = ReaderSettingsGap)) {
            if (displayChapters) chapters() else settings()
        }
    }
}
