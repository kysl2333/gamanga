package app.gamanga.desktop.ui.shell

import androidx.compose.animation.core.LinearEasing
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.core.RenderBackend
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MotionPacingClock
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softCircleShadow
import kotlinx.coroutines.delay
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * 水位波浪填充。
 *
 * 模型很简单：一个「水位」[level]（0 = 空、1 = 满）加一个「相位」[phase]（弧度，驱动波动）。
 * 三种用法只是参数不同：
 *
 * | 用在哪 | level | amplitude |
 * |---|---|---|
 * | 底部菜单按钮 · 常态 | 0 | 0 |
 * | 底部菜单按钮 · 悬停 | 0.42（图标正中间流动） | 0.05 |
 * | 底部菜单按钮 · 选中/点击 | 1（纯蓝、图标转白） | 0 |
 * | 顶栏搜索键 · 常态 | 0.12（底部留一点蓝，10~15%） | 0 |
 * | 顶栏搜索键 · 悬停 | 0.5 | 0.055 |
 * | 顶栏搜索键 · 点击 | → 1（从柔和色板随机取一色，平滑过渡） | 0.055 |
 *
 * **两层波叠加**（主波 + 反向副波）是需要的「叠加感」，不是装饰：
 * 单层正弦在水位低时看起来像一条抖动的横线，两层才有水面感。
 *
 * 颜色由调用方算好传进来（搜索键的色板过渡在 [WaveIconButton] 里），
 * 这里**不做渐变**——两次纠正过：不要彩虹，要「涨的过程换色、满了定格一个颜色」。
 */
/**
 * GPU SkSL 双正弦水波着色器：零 Path 分配、零 CPU 三角函数循环、1.5px 解析抗锯齿。
 * 软件光栅或编译失败时自动回退至复用 Path 降采样路径。
 */
private object WaveFillShader {
    private const val SKSL = """
        uniform float2 uSize;
        uniform float uLevel;
        uniform float uPhase;
        uniform float uAmplitude;
        uniform half4 uColor;

        half4 main(float2 fragCoord) {
            float t = fragCoord.x / max(uSize.x, 1.0);
            float baseY = uSize.y * (1.0 - uLevel);
            float amp = uSize.y * uAmplitude;
            float waveY = baseY
                + sin(t * 6.2831853 + uPhase) * amp
                + sin(t * 9.4247780 - uPhase * 0.72) * (amp * 0.45);
            float coverage = smoothstep(waveY - 0.75, waveY + 0.75, fragCoord.y);
            half a = uColor.a * half(coverage);
            return half4(uColor.rgb * a, a);
        }
    """

    val effect: RuntimeEffect? by lazy {
        runCatching { RuntimeEffect.makeForShader(SKSL) }.getOrNull()
    }
}

private const val WAVE_FALLBACK_SEGMENTS = 20
// CONSTRAINT: 水波周期 1.6s~2.2s，20ms(~48 FPS) 肉眼与 60 FPS 无差别，同时再削减 ~28% 整窗重绘开销且跨 Win10/Win11 稳定无断层。
private const val WAVE_FRAME_INTERVAL_MS = 20L
private const val WAVE_MAX_DT_MS = 100f
// CONSTRAINT: 主波 1.0x 与副波 0.72x (= 18/25) 的最小公共周期为 25 * 2π = 50π；
// 仅在此公共周期回绕，保证两层叠加波永不跳变断层且避免大浮点数精度衰减。
private const val WAVE_PHASE_WRAP = (50.0 * PI).toFloat()

@Composable
internal fun WaveFill(
    level: Float,
    phase: Float,
    amplitude: Float,
    color: Color = Tokens.Color.Accent,
    modifier: Modifier = Modifier,
    colorProvider: (() -> Color)? = null,
    phaseProvider: (() -> Float)? = null,
    levelProvider: (() -> Float)? = null,
    amplitudeProvider: (() -> Float)? = null,
) {
    val shaderEffect = if (!RenderBackend.softwareRenderActive) WaveFillShader.effect else null
    val shaderResources = remember(shaderEffect) {
        if (shaderEffect != null) {
            runCatching {
                val builder = RuntimeShaderBuilder(shaderEffect)
                val paint = Paint().apply { isAntiAlias = false }
                builder to paint
            }.getOrNull()
        } else {
            null
        }
    }
    DisposableEffect(shaderResources) {
        onDispose {
            shaderResources?.let { (builder, paint) ->
                runCatching { paint.shader = null }
                runCatching { paint.close() }
                runCatching { builder.close() }
            }
        }
    }
    Spacer(
        modifier.drawWithCache {
            val reusablePath = Path()
            val drawRect = Rect.makeXYWH(0f, 0f, size.width, size.height)
            onDrawBehind {
                val paintLevel = levelProvider?.invoke() ?: level
                if (paintLevel <= 0.001f) return@onDrawBehind
                val paintColor = colorProvider?.invoke() ?: color
                val paintAmp = amplitudeProvider?.invoke() ?: amplitude
                if (paintLevel >= 0.999f && paintAmp <= 0.001f) {
                    drawRect(color = paintColor)
                    return@onDrawBehind
                }
                val paintPhase = phaseProvider?.invoke() ?: phase
                val w = size.width
                val h = size.height
                if (w <= 0f || h <= 0f) return@onDrawBehind

                if (shaderResources != null) {
                    val (builder, paint) = shaderResources
                    val drawn = runCatching {
                        if (builder.isClosed || paint.isClosed) return@runCatching false
                        builder.uniform("uSize", w, h)
                        builder.uniform("uLevel", paintLevel)
                        builder.uniform("uPhase", paintPhase)
                        builder.uniform("uAmplitude", paintAmp)
                        builder.uniform("uColor", paintColor.red, paintColor.green, paintColor.blue, paintColor.alpha)
                        builder.makeShader().use { shader ->
                            paint.shader = shader
                            try {
                                drawIntoCanvas { canvas ->
                                    canvas.skiaCanvas.drawRect(drawRect, paint)
                                }
                            } finally {
                                paint.shader = null
                            }
                        }
                        true
                    }.getOrDefault(false)
                    if (drawn) return@onDrawBehind
                }

                // 软件光栅或无着色器环境回退：复用 Path.rewind() + 固定 20 段采样，零每帧 Path/SolidColor 分配
                val baseY = h * (1f - paintLevel)
                val amp = h * paintAmp
                val twoPi = (2f * PI).toFloat()
                val threePi = (3f * PI).toFloat()
                reusablePath.rewind()
                var lastY = baseY
                for (i in 0..WAVE_FALLBACK_SEGMENTS) {
                    val t = i.toFloat() / WAVE_FALLBACK_SEGMENTS
                    val y = baseY +
                        sin(t * twoPi + paintPhase) * amp +
                        sin(t * threePi - paintPhase * 0.72f) * amp * 0.45f
                    if (i == 0) {
                        reusablePath.moveTo(-1f, y)
                    }
                    reusablePath.lineTo(t * w, y)
                    lastY = y
                }
                reusablePath.lineTo(w + 1f, lastY)
                reusablePath.lineTo(w + 1f, h + 1f)
                reusablePath.lineTo(-1f, h + 1f)
                reusablePath.close()

                drawPath(reusablePath, color = paintColor)
            }
        },
    )
}

/**
 * 搜索键注满时随机挑一个的**柔和色板**。
 *
 * 上一版让色相在整个色环上旋转（210° → 210+90+random(300)°），用户实测
 * 「色系太多、闪得太快」。问题不在动画时长，在于**色相环本身跨度过大**：
 * 一段 420ms 的过渡里从蓝扫到橙，中间必然经过一堆高饱和的中间色。
 *
 * 现在改成**固定的 5 个柔和色**（低饱和、高亮度，同一明度带）：
 * 按下时随机挑一个，从品牌蓝平滑过渡过去；松开过渡回品牌蓝。
 * 保留「随机」的手感，但任意两次之间最多只跨一个色相区，不再闪。
 */
internal val SoftFillPalette = listOf(
    Color(0xFF7FA8E8), // 雾蓝
    Color(0xFF7FC4BC), // 青瓷
    Color(0xFF9B93D8), // 藕荷
    Color(0xFFE09AAE), // 藕粉
    Color(0xFF9CBE84), // 苔绿
)

/**
 * 在柔和色板之间**循环流动**的颜色（实测）。
 *
 * 上一版是「随机挑一色然后固定」，观感是死的一个色块。这里改成：
 * 每隔一段把目标色切到色板里的下一个，用 [rememberPacedColorState] 平滑过渡过去——
 * 视觉上就是颜色在水面上缓慢流动，而不是硬切。
 *
 * @param active 只有 true 时才流动（不在状态里就别烧动画）
 * @param stepMs 每次换色间隔；默认 1400ms，一整轮 5 色约 7 秒
 */
@Composable
internal fun rememberCyclingColor(
    active: Boolean,
    palette: List<Color> = SoftFillPalette,
    stepMs: Long = 1400L,
): Color {
    var index by remember { mutableIntStateOf(0) }
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        while (true) {
            delay(stepMs)
            index = (index + 1) % palette.size
        }
    }
    val reduced = LocalReduceMotion.current
    val animated by rememberPacedColorState(
        targetValue = palette[index % palette.size],
        durationMs = stepMs.toInt(),
        easing = LinearEasing,
        reduced = reduced,
        frameIntervalMs = WAVE_FRAME_INTERVAL_MS,
    )
    return animated
}

/**
 * 波浪相位（按**帧时间累加**，永不重置）。
 *
 * ## 为什么不用 infiniteTransition / Animatable
 *
 * 用户实测过两版都有「过几秒突然跳一帧」：
 * - `Animatable.animateTo(2π, infiniteRepeatable(...))`：每次 repeat **重置动画时钟**；
 * - `rememberInfiniteTransition.animateFloat(0f, 2π, Restart)`：Restart 在边界那一帧
 *   仍然是从终值瞬间回初值，某些帧率下会丢帧/跳变。
 *
 * 现在改成**自己按帧间隔累加**：`phase += dt / period * 2π`，超过 2π 就减去 2π。
 * 因为 sin 的周期是 2π，减去 2π 后波形完全等价 —— **数学上不可能跳**。
 *
 * 返回值是 State，调用方应传给 [WaveFill] 的 `phaseProvider`（draw 阶段读，只重绘）。
 *
 * 停止时**冻结相位**（不再回卷）：回卷会让波形横向滑一下，而水位同时在降，
 * 视觉上反而更乱。水位到 0 后波浪本来就看不见了。
 */
@Composable
internal fun rememberWavePhaseState(active: Boolean, periodMs: Int = 1600): State<Float> {
    val reduced = LocalReduceMotion.current
    val effectiveActive = active && !reduced
    val phase = remember { mutableFloatStateOf(0f) }
    val uiScope = rememberCoroutineScope()
    // CONSTRAINT: 挂入全局 MotionPacingClock，使波浪相位与水位、波幅、流色在同一帧快照内合拍提交，
    // 消除独立 delay 循环错拍导致的双倍整窗重绘，停滞时自动注销 0% GPU。
    DisposableEffect(effectiveActive, periodMs, uiScope) {
        if (!effectiveActive) {
            return@DisposableEffect onDispose {}
        }
        val safePeriodMs = periodMs.coerceAtLeast(1)
        val twoPi = (2.0 * PI).toFloat()
        val key = Any()
        var lastNanos = System.nanoTime()
        MotionPacingClock.register(key, uiScope) { nowNanos ->
            val dtMs = ((nowNanos - lastNanos) / 1_000_000f).coerceIn(0f, WAVE_MAX_DT_MS)
            lastNanos = nowNanos
            var next = phase.floatValue + (dtMs / safePeriodMs) * twoPi
            if (next >= WAVE_PHASE_WRAP) next %= WAVE_PHASE_WRAP
            phase.floatValue = next
            true
        }
        onDispose {
            MotionPacingClock.unregister(key)
        }
    }
    return phase
}

/**
 * 同 [rememberCyclingColor]，但返回 **State**。
 *
 * 调用方把 `{ state.value }` 传给 [WaveFill] 的 `colorProvider`，颜色变化就只触发**重绘**。
 * 直接在 compose 层读 value 会每次换色都重组整个按钮 —— 那就是「每 1~2 秒卡一下」的来源。
 */
@Composable
internal fun rememberCyclingColorState(
    active: Boolean,
    palette: List<Color> = SoftFillPalette,
    stepMs: Long = 1400L,
): State<Color> {
    val reduced = LocalReduceMotion.current
    val effectiveActive = active && !reduced
    var index by remember { mutableIntStateOf(0) }
    LaunchedEffect(effectiveActive) {
        if (!effectiveActive) return@LaunchedEffect
        while (true) {
            delay(stepMs)
            index = (index + 1) % palette.size
        }
    }
    return rememberPacedColorState(
        targetValue = palette[index % palette.size],
        durationMs = stepMs.toInt(),
        easing = LinearEasing,
        reduced = reduced,
        frameIntervalMs = WAVE_FRAME_INTERVAL_MS,
    )
}

/**
 * 圆形波浪图标按钮 —— 顶栏搜索键用的就是它。
 *
 * | 状态 | 水位 | 波浪 | 颜色 | 图标 |
 * |---|---|---|---|---|
 * | 常态 | **0.12**（底部留一点蓝，10~15%） | 静止 | 纯蓝 | 强调色（白底上要清晰） |
 * | 悬停 | 0.50（涨到圆心） | 两层叠加流动 | 纯蓝 | 强调色 |
 * | 按下 | → 1.00（注满） | 流动 | **随机一个柔和色**（[SoftFillPalette]） | 转白 |
 * | 松开 | 落回 0.12 | 平滑归位 | 过渡回品牌蓝 | 转回强调色 |
 */
@Composable
internal fun WaveIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 42.dp,
    iconSize: Dp = 19.dp,
    idleLevel: Float = 0.12f,
    hoverLevel: Float = 0.5f,
    amplitudeActive: Float = 0.055f,
    accent: Color = Tokens.Color.Accent,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()

    val reduced = LocalReduceMotion.current
    val levelState = rememberPacedFloatState(
        targetValue = when {
            pressed -> 1f
            hovered -> hoverLevel
            else -> idleLevel
        },
        durationMs = if (pressed) 420 else 520,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )

    // 颜色：从柔和色板里随机挑一个，一次平滑过渡过去。
    // **目标色存在 state 里、由 LaunchedEffect(pressed) 决定**，而不是在组合里现算——
    // 组合里现算 `Random` 会让每次重组都换色（视觉上就是闪）。
    var targetFill by remember(accent) { mutableStateOf(accent) }
    val usingThemeAccent = accent == Tokens.Color.Accent
    val idleTint = if (usingThemeAccent) Tokens.Color.Indicator else accent
    val filledTint = if (usingThemeAccent) Tokens.Color.OnAccent else Color.White
    var usedSoftRandom by remember(accent) { mutableStateOf(false) }
    LaunchedEffect(pressed, accent) {
        if (pressed) {
            if (usingThemeAccent) {
                targetFill = SoftFillPalette[Random.nextInt(SoftFillPalette.size)]
                usedSoftRandom = true
            } else {
                targetFill = accent
                usedSoftRandom = false
            }
        } else {
            targetFill = accent
            usedSoftRandom = false
        }
    }
    val fillState = rememberPacedColorState(
        targetValue = targetFill,
        durationMs = if (pressed) 650 else 775,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )

    val phaseState = rememberWavePhaseState(active = hovered || pressed)
    val amplitude = if (!reduced && (hovered || pressed)) amplitudeActive else 0f
    val submerged by remember { derivedStateOf { levelState.value > 0.55f } }
    // 被水淹没时走随机柔色保持白字，主题主色按 OnAccent，常态用高可见指示色
    val tintState = rememberPacedColorState(
        targetValue = if (submerged) (if (usedSoftRandom) Color.White else filledTint) else idleTint,
        durationMs = 200,
        reduced = reduced,
    )

    val circleBorderColor = Tokens.Color.BorderHairline
    Box(
        modifier
            .size(size)
            .softCircleShadow(elevation = 3.dp)
            .drawWithCache {
                val strokePx = 1.5.dp.toPx()
                val stroke = Stroke(width = strokePx)
                val radius = (this.size.minDimension - strokePx) / 2f
                onDrawWithContent {
                    drawContent()
                    if (radius > 0f) {
                        drawCircle(
                            color = circleBorderColor,
                            radius = radius,
                            style = stroke,
                        )
                    }
                }
            }
            .clip(CircleShape)
            .background(
                when {
                    reduced && pressed -> accent
                    reduced && hovered -> Tokens.Color.HoverNeutral
                    else -> Tokens.Color.BgElevatedSolid
                },
            )
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (!reduced) {
            WaveFill(
                level = 0f,
                phase = 0f,
                levelProvider = { levelState.value },
                phaseProvider = { phaseState.value },
                amplitude = amplitude,
                colorProvider = { fillState.value },
                modifier = Modifier.fillMaxSize(),
            )
        }
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (reduced) (if (pressed) filledTint else idleTint) else tintState.value,
            modifier = Modifier.size(iconSize),
        )
    }
}
