package app.gamanga.desktop.core

import java.util.prefs.Preferences

/** 推荐页「减少动效」偏好入口（仅作用于推荐页，不跨页影响阅读器及其他页面）。 */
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
