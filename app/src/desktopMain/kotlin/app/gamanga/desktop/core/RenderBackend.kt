package app.gamanga.desktop.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.awt.Component
import java.awt.Container
import org.jetbrains.skiko.SkiaLayer

/**
 * 渲染后端（硬件加速）开关与运行时探测。
 *
 * 默认交由 skiko 自动选择后端（Windows 下按 `ANGLE → DIRECT3D → SOFTWARE_FAST → SOFTWARE_COMPAT` 回退）；
 * 偏好值须在 `SkiaLayer` 初始化前通过 [apply] 写入系统属性，改动后需重启生效。
 */
object RenderBackend {

    /** 渲染后端偏好：`"0"`/`"software"` = 强制 CPU 光栅；`"opengl"` = OpenGL 兼容；缺省/`"1"` = 交给 skiko 自动挑（GPU 优先）。 */
    const val PREF_HW_ACCEL = "render.hwAccel"
    const val MODE_AUTO = "1"
    const val MODE_OPENGL = "opengl"
    const val MODE_SOFTWARE = "0"

    /** 本次进程**请求**的后端（`AUTO` / `OPENGL` / `SOFTWARE_FAST`），只用于日志与展示。 */
    @Volatile
    var requested: String = "AUTO"
        private set

    /** 当前进程是否处于 CPU 软件光栅模式，供高开销 GPU 着色器（如 9 抽头抗摩尔纹）自动旁路。 */
    var softwareRenderActive: Boolean by mutableStateOf(false)
        private set

    /** 窗口还没建好 / 找不到 SkiaLayer 时的展示文案。 */
    internal const val UNKNOWN = "初始化中…"

    internal fun normalizePrefMode(prefValue: String?): String = when (prefValue?.trim()?.lowercase()) {
        "0", "software", "software_fast" -> MODE_SOFTWARE
        "opengl", "gl" -> MODE_OPENGL
        else -> MODE_AUTO
    }

    internal fun renderApiPropertyForPref(prefValue: String?): String? = when (normalizePrefMode(prefValue)) {
        MODE_SOFTWARE -> "SOFTWARE_FAST"
        MODE_OPENGL -> "OPENGL"
        else -> null
    }

    /**
     * 偏好 → `skiko.renderApi` 取值。
     *
     * `null` 表示**不设这个系统属性**，让 skiko 走自己的回退队列
     * （`ANGLE → DIRECT3D → SOFTWARE_FAST → SOFTWARE_COMPAT`）——
     * 这是比硬写 `ANGLE` 更稳的「硬件加速」：真机 GPU 路径起不来时它还能降级，
     * 而不是黑屏。
     */
    internal fun renderApiProperty(hwAccel: Boolean): String? = if (hwAccel) null else "SOFTWARE_FAST"

    /** 按三态偏好字符串写入 `skiko.renderApi` 系统属性（须在任何 Skia 组件创建之前调用）。 */
    fun applyPref(prefValue: String?) {
        val api = renderApiPropertyForPref(prefValue)
        if (api != null) System.setProperty("skiko.renderApi", api) else System.clearProperty("skiko.renderApi")
        requested = api ?: "AUTO"
        softwareRenderActive = api == "SOFTWARE_FAST"
        AppLog.i(
            "Render",
            "请求渲染后端=$requested（偏好=${normalizePrefMode(prefValue)}）" +
                if (api == null) "，未设 skiko.renderApi → 走 skiko 回退队列" else ""
        )
    }

    /** 将偏好写入 `skiko.renderApi` 系统属性（须在任何 Skia 组件创建之前调用）。 */
    fun apply(hwAccel: Boolean) {
        applyPref(if (hwAccel) MODE_AUTO else MODE_SOFTWARE)
    }

    /**
     * 读**实际**在跑的后端。
     *
     * 只能从 `SkiaLayer` 上取：`renderApi` 是它最终选定的枚举，
     * `renderInfo` 带 GPU/驱动描述（形如 `Direct3D 12 · NVIDIA GeForce RTX 3060`）。
     * 这两个值在窗口出第一帧之后才有效，所以调用方要接受「初始化中…」这个中间态。
     */
    fun describe(window: java.awt.Window?): String {
        val layer = window?.let { findSkiaLayer(it) } ?: return UNKNOWN
        val api = runCatching { layer.renderApi.name }.getOrNull()
        updateSoftwareFlag(api)
        val info = runCatching { layer.renderInfo }.getOrNull()
        return formatRenderBackend(api, info)
    }

    /** 当前是否真的走 GPU（给设置页写提示语用；未知一律按"未知"处理，不假装）。 */
    fun isHardware(window: java.awt.Window?): Boolean? {
        val layer = window?.let { findSkiaLayer(it) } ?: return null
        val api = runCatching { layer.renderApi.name }.getOrNull()
        updateSoftwareFlag(api)
        return when (api?.uppercase()) {
            "ANGLE", "DIRECT3D", "OPENGL", "VULKAN", "METAL" -> true
            "SOFTWARE_FAST", "SOFTWARE_COMPAT", "SOFTWARE", "DIRECT_SOFTWARE" -> false
            else -> null
        }
    }

    private fun updateSoftwareFlag(api: String?) {
        when (api?.uppercase()) {
            "SOFTWARE_FAST", "SOFTWARE_COMPAT", "SOFTWARE", "DIRECT_SOFTWARE" -> softwareRenderActive = true
            "ANGLE", "DIRECT3D", "OPENGL", "VULKAN", "METAL" -> softwareRenderActive = false
        }
    }

    /** `GraphicsApi` 枚举名 → 人话。`info` 为空/与 api 重复时不追加。 */
    internal fun formatRenderBackend(api: String?, info: String?): String {
        val label = when (api?.uppercase()) {
            null, "", "UNKNOWN" -> return UNKNOWN
            "ANGLE" -> "Direct3D · ANGLE（GPU 加速）"
            "DIRECT3D" -> "Direct3D（GPU 加速）"
            "OPENGL" -> "OpenGL（GPU 加速）"
            "VULKAN" -> "Vulkan（GPU 加速）"
            "METAL" -> "Metal（GPU 加速）"
            "SOFTWARE_FAST", "SOFTWARE_COMPAT", "SOFTWARE", "DIRECT_SOFTWARE" ->
                "CPU 软件光栅（未使用 GPU）"
            else -> api
        }
        // 剥离 renderInfo 中与枚举名重复的前缀，避免展示冗余文案。
        val bare = info?.trim()?.removePrefix("GraphicsApi:")?.trim()
        val stripped = bare
            ?.replace(Regex(Regex.escape(api), RegexOption.IGNORE_CASE), "")
            ?.trim(' ', '\t', '\n', ':', '·', '-', '|')
        val extra = stripped
            ?.takeIf { it.isNotEmpty() }
            ?.let { if (it.length > 72) it.take(72) + "…" else it }
        return if (extra == null) label else "$label · $extra"
    }

    /**
     * 在 AWT 组件树里找 `SkiaLayer`。
     *
     * 层级是 `ComposeWindow.contentPane → ComposeLayer → SkiaLayer`（Compose 版本间可能多一层
     * 容器），所以递归找而不是写死路径。
     */
    private fun findSkiaLayer(c: Component?): SkiaLayer? {
        if (c == null) return null
        if (c is SkiaLayer) return c
        if (c is Container) {
            for (i in 0 until c.componentCount) {
                findSkiaLayer(c.getComponent(i))?.let { return it }
            }
        }
        return null
    }
}
