package app.gamanga.desktop.ui.theme

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 设计令牌（颜色、圆角、字号、间距、材质与动效）。
 *
 * CONSTRAINT: 壳层（书架/浏览/历史/下载/设置）与阅读器悬浮控件读取 [LocalGamangaColors] 动态语义令牌，
 * 阅读器画布本身保持独立深色值；统一在令牌中维护样式，避免将字面色值散落到各组件。
 */
object Tokens {

    /** 颜色语义令牌。 */
    object Color {
        // ---- 动态主题语义令牌（随当前主题实时响应） ----

        val IsDark: Boolean
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.isDark

        /** `bg/base` —— 窗口底。 */
        val BgBase: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.bgBase

        /** `bg/elevated` —— 卡片、抽屉半透明底色。 */
        val BgElevated: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.bgElevated

        /** 卡片/弹层需要实心时的底。 */
        val BgElevatedSolid: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.bgElevatedSolid

        /** `bg/sunken` —— 卡片内嵌框、搜索框内底、图片占位。 */
        val BgSunken: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.bgSunken

        /** 浮层/弹窗/次级面板外层画布底（深于内嵌白卡/浅卡，统一外深内浅层级）。 */
        val PanelCanvas: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = when {
                IsDark -> BgElevatedSolid
                BgBase == BgElevatedSolid -> BgSunken
                else -> BgBase
            }

        /** 浮层/弹窗/次级面板内嵌区块卡底（亮色纯白、深色次阶深灰，无边框线条）。 */
        val PanelCard: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = if (IsDark) BgSunken else BgElevatedSolid

        /** 统一标准中性悬停底色。
         * CONSTRAINT: 颜色动画两端须保持同色系或同为实色（`alpha = 1f`）：
         * 1) 从透明渐变到浅灰/浅红时，零透明端须用 `color.copy(alpha = 0f)`，禁用 `Color.Transparent`（RGB 为纯黑）；
         * 2) 浅色实底与悬停态互插值时，禁用 `Color.Black.copy(alpha = ...)` 等低透明纯黑作为目标色（须先 `.compositeOver(surface)` 预合成为实色），否则 Oklab 中途帧会闪现浓重暗灰；
         * 3) 自绘悬停态的 `.clickable` 须显式传 `indication = null`，避免叠加 Material3 默认 ripple 悬停遮罩。 */
        val HoverNeutral: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.hoverNeutral

        /** 可折叠卡片/折叠条页眉通用悬停底色。 */
        val HoverCollapsible: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.hoverCollapsible

        /** `border/hairline` —— 1px 极细分隔。 */
        val BorderHairline: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.borderHairline

        /** `border/highlight` —— 玻璃面板顶部高光。 */
        val BorderHighlight: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.borderHighlight

        /** `text/primary` —— 主文字。 */
        val TextPrimary: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.textPrimary

        /** `text/secondary` —— 次要文字、说明。 */
        val TextSecondary: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.textSecondary

        /** `text/tertiary` —— 禁用/占位/空状态。 */
        val TextTertiary: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.textTertiary

        /** `accent` —— 主按钮、菜单栏/筛选/分段选中态。 */
        val Accent: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.accent

        /** 主按钮悬停色调。 */
        val AccentHover: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.accentHover

        /** `accent/soft` —— 列表行与提示条浅底高亮。 */
        val AccentSoft: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.accentSoft

        /** 文本链接与强调字色（在对应主题底色上保证可读性）。 */
        val AccentText: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.accentText

        /** 强调色底上的前景文字/图标（如亮色薄荷绿的深墨绿字）。 */
        val OnAccent: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.onAccent

        /** 进度条、开关开启态、加载圈、聚焦边框、光标与选中描边指示色。 */
        val Indicator: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.indicator

        /** 开关开启态圆球颜色。 */
        val SwitchThumbOn: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.switchThumbOn

        /** 开关关闭态轨道颜色。 */
        val SwitchTrackOff: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.switchTrackOff

        /** 开关关闭态圆球颜色。 */
        val SwitchThumbOff: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.switchThumbOff

        /** `success` #30B15A —— 全应用统一成功绿。 */
        val Success: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.success

        /** `warning` #E8A33D —— 源降级、置顶标记。 */
        val Warning: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.warning

        /** `danger` #FF453A —— 全应用统一危险红色主色。 */
        val Danger: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.danger

        /** 危险主按钮悬停深色调。 */
        val DangerHover: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.dangerHover

        /** `danger/soft` —— 危险按钮的 hover 底。 */
        val DangerSoft: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.dangerSoft

        /** 插件/内容更新提示统一粉色（对齐樱花粉规范色）。 */
        val UpdatePink: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = if (IsDark) Color(0xFFFB7299) else Color(0xFFF7477F)

        // ---- 阅读器深色画布静态语义令牌（不随界面主题变白） ----

        /** 阅读器整页底 —— #111111。 */
        val ReaderBg = Color(0xFF111111)

        /** 顶栏底 —— #1B1B1B。 */
        val ReaderBarBg = Color(0xFF1B1B1B)

        /** 底部控件栏底 —— #151515。 */
        val ReaderControlsBg = Color(0xFF151515)

        /** 阅读器主文字 —— #EEEEEE。 */
        val ReaderText = Color(0xFFEEEEEE)

        /** 控件符号/次级主文字 —— #DDDDDD。 */
        val ReaderTextStrong = Color(0xFFDDDDDD)

        /** 次级文字（章节名、页码） —— #9E9E9E。 */
        val ReaderTextSecondary = Color(0xFF9E9E9E)

        /** 未选中档位文字 —— #8A8A8A。 */
        val ReaderTextMuted = Color(0xFF8A8A8A)

        /** 最弱文字（滚轮提示） —— #6E6E6E。 */
        val ReaderTextDim = Color(0xFF6E6E6E)

        /** 空态文字 —— #BDBDBD。 */
        val ReaderTextSoft = Color(0xFFBDBDBD)

        /** 深底上的错误色 —— #FF8A80。 */
        val ReaderError = Color(0xFFFF8A80)

        /** 页码输入框高亮 —— #FFD54F。 */
        val ReaderInputText = Color(0xFFFFD54F)

        /** 页码输入框底 —— #2A2A2A。 */
        val ReaderInputBg = Color(0xFF2A2A2A)

        /** 深底上的浮层底（提示气泡/结束面板）。 */
        val ReaderScrim = Color(0xCC000000)
        val ReaderPanel = Color(0xE6111111)

        /** 深底浮层的边框。 */
        val ReaderPanelBorder = Color(0x1FFFFFFF)

        /** 深底按钮的 hover / 选中底色。 */
        val ReaderHover = Color(0x1AFFFFFF)

        /** 深底上的强调色。 */
        val ReaderAccent = Color(0xFF7FB2FF)

        // ---- 阅读器悬浮控件动态语义令牌（跟随亮/深主题，避免夜间白卡刺眼） ----

        val ReaderSurface: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.readerSurface

        val ReaderSurfaceBorder: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.readerSurfaceBorder

        val ReaderSurfaceHover: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.readerSurfaceHover

        val ReaderInk: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.readerInk

        val ReaderInkSecondary: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.readerInkSecondary

        val ReaderInkTertiary: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.readerInkTertiary

        val ReaderInkAccent: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.readerInkAccent

        /** 图片占位底。 */
        val ImagePlaceholder: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.imagePlaceholder

        /** 无封面时的兜底图标色。 */
        val CoverFallbackTint: androidx.compose.ui.graphics.Color
            @Composable @ReadOnlyComposable
            get() = LocalGamangaColors.current.coverFallbackTint
    }

    /** 圆角令牌（弹窗 24 / 面板区块 16 / 面板控件 14 / 卡片 16 / 抽屉 20 / 按钮·输入框·封面 10 / 胶囊 999）。 */
    object Radius {
        /** 模态弹窗/独立面板外层。 */
        val Dialog = 24.dp

        /** 面板内嵌区块卡。 */
        val PanelCard = 16.dp

        /** 面板内输入框、分段条、小控件。 */
        val PanelControl = 14.dp

        /** 卡片。 */
        val Card = 16.dp

        /** 抽屉、浮空菜单。 */
        val Drawer = 20.dp

        /** 按钮、输入框、封面。 */
        val Control = 10.dp

        /** 胶囊（标签、进度条）。 */
        val Capsule = 999.dp
    }

    /** 间距基数 **4**。 */
    object Space {
        val Xs = 4.dp
        val Sm = 8.dp
        val Md = 12.dp
        val Lg = 16.dp
        val Xl = 20.dp
        val Xxl = 24.dp
        val Xxxl = 32.dp
    }

    /** 全站页面版心、留白与设置页卡片节律令牌。 */
    object Layout {
        /** 全站标准水平外边距（与封面墙 ContentPaddingH 齐平）。 */
        val PagePaddingH: Dp = 40.dp

        /** 无顶部浮动搜索栏页面的起始留白（统计/历史/下载/设置）。 */
        val PageTopInset: Dp = 36.dp

        /** 居中宽版心页面内芯最大宽度（统计/历史/下载/更新流/发现）。 */
        val WideContentMaxWidth: Dp = 1200.dp

        /** 居中宽版心含左右外边距的总外框最大宽度。 */
        val WideFrameMaxWidth: Dp = WideContentMaxWidth + PagePaddingH * 2

        /** 居中窄版心表单/设置页最大宽度。 */
        val SettingsMaxWidth: Dp = 840.dp

        /** 设置页卡片内左右统一留白与分隔线水平缩进。 */
        val SettingsCardPaddingH: Dp = 20.dp

        /** 设置页标准行与可折叠卡页眉的统一最小行高，保证单/双行分隔线间距一致。 */
        val SettingsRowMinHeight: Dp = 64.dp

        /** 设置页标准行上下内边距。 */
        val SettingsRowPaddingV: Dp = 12.dp

        /** 设置页堆叠行上下内边距。 */
        val SettingsStackRowPaddingV: Dp = 14.dp

        /** 设置页页眉到首张卡片的垂直间距。 */
        val SettingsHeaderGap: Dp = 16.dp

        /** 设置页相邻卡片之间的垂直间距。 */
        val SettingsCardGap: Dp = 12.dp
    }

    /**
     * 字号角色表。
     */
    object Type {
        /** 页面标题、书名。20 / 26 / 600 / -0.2。 */
        val Title = TypeRole(20.sp, 26.sp, FontWeight.SemiBold, (-0.2).sp)

        /** 分区标题、卡片主标题。15 / 20 / 500 / 0。 */
        val Subtitle = TypeRole(15.sp, 20.sp, FontWeight.Medium, 0.sp)

        /** 正文、按钮文字。13 / 20 / 400 / 0。 */
        val Body = TypeRole(13.sp, 20.sp, FontWeight.Normal, 0.sp)

        /** 说明、元信息、页码。12 / 17 / 400 / 0。 */
        val Caption = TypeRole(12.sp, 17.sp, FontWeight.Normal, 0.sp)

        /** 只给角标/单位（不得承载正文）。11 / 15 / 400 / 0。 */
        val Micro = TypeRole(11.sp, 15.sp, FontWeight.Normal, 0.sp)
    }

    /** 阴影，用于浮层与毛玻璃卡片。 */
    object Elevation {
        /** 卡片浮起高度。 */
        val Card = 8.dp

        /** 浮空菜单/抽屉。 */
        val Overlay = 12.dp
    }

    /** 阅读器顶/底栏与悬浮抽屉尺寸、动效令牌。 */
    object ReaderChrome {
        val LoadingHeight = 2.dp
        val SettingsRowHeight = 36.dp
        val ControlSize = 36.dp
        val IconSize = 18.dp
        val BorderWidth = 1.dp
        val ChapterWidth = 340.dp
        val ChapterHeight = 280.dp
        val ChapterRowHeight = 40.dp
        const val PanelMs = Motion.PanelEnterMs
    }

    object Motion {
        /** 抽屉推入/推出。 */
        const val DrawerMs = 280

        /** 侧栏筛选抽屉入/退场时长（非对称柔缓）。 */
        const val DrawerEnterMs = 380
        const val DrawerExitMs = 290

        /** 面板弹出曲线 `cubic-bezier(.22,0,.12,1)`：起手柔和、落点绵密（阅读器设置/弹窗/抽屉/浮层统一）。 */
        val PanelEnterEasing: Easing = CubicBezierEasing(0.22f, 0f, 0.12f, 1f)

        /** 面板退场曲线 `cubic-bezier(.32,0,.20,1)`：收起顺滑不急促。 */
        val PanelExitEasing: Easing = CubicBezierEasing(0.32f, 0f, 0.20f, 1f)

        /** 折叠分区展开/收起曲线 `cubic-bezier(.32,0,.15,1)`：起手缓冲柔和、收尾轻盈。 */
        val SectionEasing: Easing = CubicBezierEasing(0.32f, 0f, 0.15f, 1f)

        /** 卡片 hover 抬升。 */
        const val HoverMs = 160

        /** 页面/内容切换。 */
        const val PageSwitchMs = 260

        /** 进度条变化。 */
        const val ProgressMs = 200

        /** 加载骨架呼吸周期。 */
        const val SkeletonMs = 1200

        /** 折叠区块展开/收起与箭头旋转时长（非对称：展开舒展、收起利落）。 */
        const val ExpandEnterMs = 380
        const val ExpandExitMs = 300
        const val ChevronMs = 360

        /** 悬浮面板（阅读器设置/目录等）弹出与退场时长。 */
        const val PanelEnterMs = 420
        const val PanelExitMs = 300

        /** 浮层/下拉/右键菜单入场时长与减弱动效回退时长。 */
        const val PopoverEnterMs = 280
        const val PopoverEnterReducedMs = 70
        const val PopoverInitialScale = 0.94f

        /** 浮层/下拉/右键菜单退场时长。 */
        const val PopoverExitMs = 200

        /** 按压轻缩微反馈时长与比例。 */
        const val PressMs = 100
        const val PressScale = 0.97f

        /** 抽屉曲线 `cubic-bezier(.32,.72,0,1)`。 */
        val DrawerEasing: Easing = CubicBezierEasing(0.32f, 0.72f, 0f, 1f)

        /** 标准流体缓动 `cubic-bezier(.2,0,0,1)`：起手干脆、落点柔顺无回弹（折叠伸缩、箭头与顶底栏）。 */
        val FluidEasing: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

        /** 强调减速曲线 `cubic-bezier(.05,.7,.1,1)`：初速利落、尾段舒缓落位（面板弹出、下拉菜单与浮层入场）。 */
        val EmphasizedDecelerate: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)

        /** 强调加速曲线 `cubic-bezier(.3,0,.8,.15)`：收起干净果断、不拖泥带水（面板与浮层退场）。 */
        val EmphasizedAccelerate: Easing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

        fun <T> tweenOrSnap(
            durationMs: Int,
            reduced: Boolean,
            easing: Easing = FluidEasing,
        ): FiniteAnimationSpec<T> = if (reduced) snap() else tween(durationMs, easing = easing)

        fun <T> springOrSnap(
            reduced: Boolean,
            dampingRatio: Float = Spring.DampingRatioNoBouncy,
            stiffness: Float = Spring.StiffnessMedium,
        ): FiniteAnimationSpec<T> = if (reduced) snap() else spring(dampingRatio = dampingRatio, stiffness = stiffness)

        fun fadeOrExpandEnter(reduced: Boolean, durationMs: Int = ExpandEnterMs): EnterTransition =
            if (reduced) fadeIn(tween(80))
            else expandVertically(tween(durationMs, easing = SectionEasing)) +
                fadeIn(tween((durationMs * 0.85f).toInt().coerceAtLeast(160), delayMillis = 40, easing = SectionEasing))

        fun fadeOrShrinkExit(reduced: Boolean, durationMs: Int = ExpandExitMs): ExitTransition =
            if (reduced) fadeOut(tween(60))
            else shrinkVertically(tween(durationMs, easing = SectionEasing)) +
                fadeOut(tween((durationMs * 0.60f).toInt().coerceAtLeast(120), easing = FluidEasing))

        fun popoverEnter(
            reduced: Boolean,
            transformOrigin: TransformOrigin = TransformOrigin.Center,
        ): EnterTransition =
            if (reduced) fadeIn(tween(PopoverEnterReducedMs))
            else fadeIn(tween((PopoverEnterMs * 0.85f).toInt(), easing = PanelEnterEasing)) + scaleIn(
                initialScale = PopoverInitialScale,
                transformOrigin = transformOrigin,
                animationSpec = tween(PopoverEnterMs, easing = PanelEnterEasing),
            )

        fun popoverExit(
            reduced: Boolean,
            transformOrigin: TransformOrigin = TransformOrigin.Center,
        ): ExitTransition =
            if (reduced) fadeOut(tween(50))
            else fadeOut(tween((PopoverExitMs * 0.85f).toInt(), easing = PanelExitEasing)) + scaleOut(
                targetScale = 0.96f,
                transformOrigin = transformOrigin,
                animationSpec = tween(PopoverExitMs, easing = PanelExitEasing),
            )
    }

    /**
     * 封面墙布局（只按可用宽度算列数）。
     */
    object Grid {
        val CoverTargetWidth: Dp = 176.dp
        val CoverMinWidth: Dp = 154.dp
        const val MinColumns = 4
        const val MaxColumns = 16
        val CoverGapH: Dp = 16.dp
        val CoverGapV: Dp = 22.dp
        val ContentPaddingH: Dp = 40.dp

        fun columnsFor(availableWidth: Dp): Int {
            val gap = CoverGapH
            val usable = availableWidth.value
            if (usable <= 0f) return MinColumns
            val n = ((usable + gap.value) / (CoverTargetWidth.value + gap.value)).toInt()
            return n.coerceIn(MinColumns, MaxColumns)
        }
    }
}

/**
 * 一个排版角色的完整定义。
 */
data class TypeRole(
    val size: TextUnit,
    val lineHeight: TextUnit,
    val weight: FontWeight,
    val tracking: TextUnit,
) {
    fun toTextStyle(family: FontFamily? = AppFont.Ui): TextStyle = TextStyle(
        fontSize = size,
        lineHeight = lineHeight,
        fontWeight = weight,
        letterSpacing = tracking,
        fontFamily = family,
    )
}

/**
 * 按钮/图标通用按压微缩反馈：仅在绘制阶段读取缩放值以零重组，开启减弱动效时直接跳过。
 */
fun Modifier.pressScale(
    interactionSource: InteractionSource,
    reduced: Boolean,
    pressedScale: Float = Tokens.Motion.PressScale,
): Modifier = if (reduced) {
    this
} else {
    composed {
        val pressed by interactionSource.collectIsPressedAsState()
        val scaleState = rememberPacedFloatState(
            targetValue = if (pressed) pressedScale else 1f,
            durationMs = Tokens.Motion.PressMs,
            easing = FastOutSlowInEasing,
            reduced = false,
        )
        graphicsLayer {
            val s = scaleState.value
            scaleX = s
            scaleY = s
        }
    }
}

/**
 * 浮层/下拉菜单通用 GPU 层入场动效：零重组、零布局重测，遵循减弱动效。
 */
fun Modifier.popoverEnterMotion(
    reduced: Boolean,
    transformOrigin: TransformOrigin = TransformOrigin.Center,
    offsetYDp: Float = 0f,
): Modifier = composed {
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val progress = rememberPacedFloatState(
        targetValue = if (entered) 1f else 0f,
        durationMs = if (reduced) Tokens.Motion.PopoverEnterReducedMs else Tokens.Motion.PopoverEnterMs,
        easing = Tokens.Motion.PanelEnterEasing,
        reduced = false,
    )
    graphicsLayer {
        // CONSTRAINT: 淡入浮层带外部 softDropShadow，使用 ModulateAlpha 避免 Auto 离屏缓冲按布局矩形硬裁切阴影。
        compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha
        val p = progress.value
        alpha = p
        if (!reduced) {
            this.transformOrigin = transformOrigin
            val base = Tokens.Motion.PopoverInitialScale
            val s = base + (1f - base) * p
            scaleX = s
            scaleY = s
            if (offsetYDp != 0f) {
                translationY = offsetYDp.dp.toPx() * (1f - p)
            }
        }
    }
}

/**
 * 抗锯齿内缩胶囊背景与描边：单次 drawBehind 绘制填充与 1.5dp 内缩圆角描边，
 * 避免 clip(Capsule) + border(1.dp) 在 Windows 100%/125% DPI 下裁切外缘抗锯齿导致锯齿。
 */
fun Modifier.crispCapsuleSurface(
    bgProvider: () -> Color,
    borderProvider: () -> Color,
    strokeWidth: Dp = 1.5.dp,
): Modifier = drawBehind {
    val radius = size.height / 2f
    drawRoundRect(
        color = bgProvider(),
        cornerRadius = CornerRadius(radius, radius),
    )
    val borderColor = borderProvider()
    if (borderColor.alpha > 0.001f) {
        val strokePx = strokeWidth.toPx()
        val half = strokePx / 2f
        val insetRadius = (radius - half).coerceAtLeast(0f)
        drawRoundRect(
            color = borderColor,
            topLeft = Offset(half, half),
            size = Size((size.width - strokePx).coerceAtLeast(0f), (size.height - strokePx).coerceAtLeast(0f)),
            cornerRadius = CornerRadius(insetRadius, insetRadius),
            style = Stroke(width = strokePx),
        )
    }
}
