package app.gamanga.desktop.core

import app.gamanga.desktop.data.LibraryRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.prefs.Preferences

/** 全局动效偏好模式。 */
enum class MotionMode(val key: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    ON("on", "开启"),
    OFF("off", "关闭");

    companion object {
        fun fromKey(raw: String?): MotionMode =
            entries.firstOrNull { it.key == raw?.trim()?.lowercase() } ?: SYSTEM
    }
}

/** 推荐页「减少动效」历史偏好节点（仅用于旧版配置一次性迁移与同步）。 */
internal object MotionPrefs {
    private const val NODE = "Gamanga/recommend"
    private const val KEY_REDUCE_MOTION = "reduceMotion"

    fun defaultNode(): Preferences = Preferences.userRoot().node(NODE)

    fun isReduced(prefs: Preferences = defaultNode()): Boolean =
        runCatching { prefs.getBoolean(KEY_REDUCE_MOTION, false) }.getOrDefault(false)

    fun setReduced(value: Boolean, prefs: Preferences = defaultNode()) {
        runCatching { prefs.putBoolean(KEY_REDUCE_MOTION, value) }
    }
}

/**
 * 全局减弱动效状态管理（支持「跟随系统 / 开启 / 关闭」，并兼容迁移旧推荐页设置）。
 */
object AppMotionStore {
    const val PREF_MOTION_MODE = "ui.reduceMotionMode"

    private val _mode = MutableStateFlow(MotionMode.SYSTEM)
    val mode: StateFlow<MotionMode> = _mode.asStateFlow()

    private val _reduced = MutableStateFlow(false)
    val reduced: StateFlow<Boolean> = _reduced.asStateFlow()

    fun resolveReduced(
        mode: MotionMode,
        systemAnimationEnabled: Boolean = Win32FfmInterop.isWindowsClientAreaAnimationEnabled(),
    ): Boolean = when (mode) {
        MotionMode.ON -> true
        MotionMode.OFF -> false
        MotionMode.SYSTEM -> !systemAnimationEnabled
    }

    fun loadFrom(
        repository: LibraryRepository,
        legacyPrefs: Preferences = MotionPrefs.defaultNode(),
        systemAnimationEnabled: Boolean = Win32FfmInterop.isWindowsClientAreaAnimationEnabled(),
    ) {
        val raw = repository.getPref(PREF_MOTION_MODE)
        val resolvedMode = if (raw.isNullOrBlank()) {
            if (MotionPrefs.isReduced(legacyPrefs)) MotionMode.ON else MotionMode.SYSTEM
        } else {
            MotionMode.fromKey(raw)
        }
        _mode.value = resolvedMode
        _reduced.value = resolveReduced(resolvedMode, systemAnimationEnabled)
    }

    fun setMode(
        mode: MotionMode,
        repository: LibraryRepository,
        legacyPrefs: Preferences = MotionPrefs.defaultNode(),
        systemAnimationEnabled: Boolean = Win32FfmInterop.isWindowsClientAreaAnimationEnabled(),
    ) {
        _mode.value = mode
        val isReduced = resolveReduced(mode, systemAnimationEnabled)
        _reduced.value = isReduced
        repository.setPrefAsync(PREF_MOTION_MODE, mode.key)
        MotionPrefs.setReduced(isReduced, legacyPrefs)
    }
}
