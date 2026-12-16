package app.gamanga.desktop.model

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import app.gamanga.desktop.data.LibraryRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 快捷键组合描述，支持字符串编解码与人可读展示。
 */
data class KeyStrokeSpec(
    val keyCode: String,
    val ctrl: Boolean = false,
    val alt: Boolean = false,
    val shift: Boolean = false,
) {
    fun encode(): String = buildString {
        if (ctrl) append("CTRL+")
        if (alt) append("ALT+")
        if (shift) append("SHIFT+")
        append(keyCode)
    }

    fun displayLabel(): String {
        val parts = mutableListOf<String>()
        if (ctrl) parts += "Ctrl"
        if (alt) parts += "Alt"
        if (shift) parts += "Shift"
        parts += KEY_DISPLAY_NAMES[keyCode] ?: keyCode
        return parts.joinToString(" + ")
    }

    companion object {
        fun decode(raw: String?): KeyStrokeSpec? {
            if (raw.isNullOrBlank()) return null
            val tokens = raw.trim().uppercase().split('+').filter { it.isNotBlank() }
            if (tokens.isEmpty()) return null
            var ctrl = false
            var alt = false
            var shift = false
            var key: String? = null
            tokens.forEachIndexed { idx, token ->
                when (token) {
                    "CTRL" -> ctrl = true
                    "ALT" -> alt = true
                    "SHIFT" -> shift = true
                    else -> if (idx == tokens.lastIndex) key = token
                }
            }
            val normalizedKey = key?.takeIf { it in SUPPORTED_KEY_CODES } ?: return null
            return KeyStrokeSpec(keyCode = normalizedKey, ctrl = ctrl, alt = alt, shift = shift)
        }
    }
}

/**
 * 可自定义的全局/阅读器快捷键动作清单。
 */
enum class ShortcutAction(
    val prefKey: String,
    val label: String,
    val description: String,
    val defaultStroke: KeyStrokeSpec,
) {
    NEXT_PAGE("shortcut.nextPage", "下一页 / 下滚", "页模式翻到下一页或条漫向下滚屏", KeyStrokeSpec("RIGHT")),
    PREV_PAGE("shortcut.prevPage", "上一页 / 上滚", "页模式翻到上一页或条漫向上滚屏", KeyStrokeSpec("LEFT")),
    NEXT_CHAPTER("shortcut.nextChapter", "下一话", "切换至下一章节", KeyStrokeSpec("BRACKET_RIGHT")),
    PREV_CHAPTER("shortcut.prevChapter", "上一话", "切换至上一章节", KeyStrokeSpec("BRACKET_LEFT")),
    SPREAD_SHIFT_PREV("shortcut.spreadShiftPrev", "双页向前偏移 1 页", "双页模式下临时调整配对起点（-1 页）", KeyStrokeSpec("COMMA")),
    SPREAD_SHIFT_NEXT("shortcut.spreadShiftNext", "双页向后偏移 1 页", "双页模式下临时调整配对起点（+1 页）", KeyStrokeSpec("PERIOD")),
    TOGGLE_AUTO_SCROLL("shortcut.autoScroll", "自动滚动开关", "条漫模式下开启或暂停自动滚动", KeyStrokeSpec("SPACE")),
    TOGGLE_FULLSCREEN("shortcut.fullscreen", "切换全屏", "阅读器全屏与窗口模式互切", KeyStrokeSpec("F11")),
    TOGGLE_BOOKMARK("shortcut.bookmark", "添加 / 取消书签", "为当前阅读页添加或移除书签", KeyStrokeSpec("B")),
    SCREENSHOT("shortcut.screenshot", "一键截图", "保存当前阅读页原图到本地（可在设置 → 书库与存储更改目录）", KeyStrokeSpec("S")),
    ROTATE_CW("shortcut.rotateCw", "顺时针旋转 90°", "旋转当前漫画画面（单本独立记忆）", KeyStrokeSpec("R")),
    ROTATE_CCW("shortcut.rotateCcw", "逆时针旋转 90°", "逆时针旋转当前漫画画面（单本独立记忆）", KeyStrokeSpec("R", shift = true)),
    AI_TRANSLATE("shortcut.aiTranslate", "AI 漫画翻译", "打开阅读器 AI 工具面板（内置免费翻译，也可在设置 → AI 与插件配置自定义 API）", KeyStrokeSpec("T")),
    BOSS_KEY("shortcut.bossKey", "隐藏到托盘", "一键隐藏主窗口与所有阅读器至系统托盘", KeyStrokeSpec("H", ctrl = true, shift = true)),
}

/** 检测目标快捷键候选是否与其他动作冲突；无冲突返回 null。 */
internal fun findShortcutConflict(
    bindings: Map<ShortcutAction, KeyStrokeSpec>,
    target: ShortcutAction,
    candidate: KeyStrokeSpec,
): ShortcutAction? = ShortcutAction.entries.firstOrNull { other ->
    other != target && (bindings[other] ?: other.defaultStroke) == candidate
}

/** 从 AWT KEY_PRESSED 事件解析标准化按键组合（直接读取 VK 键码，免疫中文输入法与 Shift 字符偏移）。 */
internal fun keyStrokeFromAwtEvent(event: java.awt.event.KeyEvent): KeyStrokeSpec? {
    if (event.id != java.awt.event.KeyEvent.KEY_PRESSED) return null
    val code = AWT_KEY_TO_CODE[event.keyCode] ?: return null
    return KeyStrokeSpec(
        keyCode = code,
        ctrl = event.isControlDown,
        alt = event.isAltDown,
        shift = event.isShiftDown,
    )
}

/** 从 Compose KeyDown 事件解析标准化按键组合，优先取底层 AWT 物理键码，纯 Compose 测试回退按 Key 映射。 */
internal fun keyStrokeFromComposeEvent(event: KeyEvent): KeyStrokeSpec? {
    if (event.type != KeyEventType.KeyDown) return null
    val awtEvent = event.nativeKeyEvent as? java.awt.event.KeyEvent
    if (awtEvent != null) {
        return keyStrokeFromAwtEvent(awtEvent)
    }
    val code = COMPOSE_KEY_TO_CODE[event.key] ?: return null
    return KeyStrokeSpec(
        keyCode = code,
        ctrl = event.isCtrlPressed,
        alt = event.isAltPressed,
        shift = event.isShiftPressed,
    )
}

/**
 * 运行期快捷键映射表，由设置页更新与阅读器/窗口监听器共享订阅。
 */
object ShortcutStore {
    private val defaults: Map<ShortcutAction, KeyStrokeSpec> =
        ShortcutAction.entries.associateWith { it.defaultStroke }

    private val _bindings = MutableStateFlow(defaults)
    val bindings: StateFlow<Map<ShortcutAction, KeyStrokeSpec>> = _bindings.asStateFlow()

    /** 设置页处于快捷键录制态时接管全局 AWT 按键，防止录制期间触发隐藏到托盘或因焦点偏移漏键。 */
    @Volatile
    var captureCallback: ((java.awt.event.KeyEvent) -> Boolean)? = null

    fun loadFrom(repository: LibraryRepository) {
        val loaded = ShortcutAction.entries.associateWith { action ->
            KeyStrokeSpec.decode(repository.getPref(action.prefKey)) ?: action.defaultStroke
        }
        _bindings.value = loaded
    }

    /** 更新快捷键，若存在冲突返回占用动作且不覆盖。 */
    fun update(action: ShortcutAction, spec: KeyStrokeSpec, repository: LibraryRepository): ShortcutAction? {
        val current = _bindings.value
        val conflict = findShortcutConflict(current, action, spec)
        if (conflict != null) return conflict
        _bindings.value = current + (action to spec)
        repository.setPrefAsync(action.prefKey, spec.encode())
        return null
    }

    fun resetDefaults(repository: LibraryRepository) {
        _bindings.value = defaults
        ShortcutAction.entries.forEach { action ->
            repository.setPrefAsync(action.prefKey, action.defaultStroke.encode())
        }
    }

    fun strokeOf(action: ShortcutAction): KeyStrokeSpec =
        _bindings.value[action] ?: action.defaultStroke

    fun matchStroke(stroke: KeyStrokeSpec?): ShortcutAction? {
        if (stroke == null) return null
        val current = _bindings.value
        return ShortcutAction.entries.firstOrNull { (current[it] ?: it.defaultStroke) == stroke }
    }

    fun matchAwt(event: java.awt.event.KeyEvent): ShortcutAction? =
        matchStroke(keyStrokeFromAwtEvent(event))

    fun match(event: KeyEvent): ShortcutAction? =
        matchStroke(keyStrokeFromComposeEvent(event))
}

private val AWT_KEY_TO_CODE: Map<Int, String> = mapOf(
    java.awt.event.KeyEvent.VK_A to "A", java.awt.event.KeyEvent.VK_B to "B",
    java.awt.event.KeyEvent.VK_C to "C", java.awt.event.KeyEvent.VK_D to "D",
    java.awt.event.KeyEvent.VK_E to "E", java.awt.event.KeyEvent.VK_F to "F",
    java.awt.event.KeyEvent.VK_G to "G", java.awt.event.KeyEvent.VK_H to "H",
    java.awt.event.KeyEvent.VK_I to "I", java.awt.event.KeyEvent.VK_J to "J",
    java.awt.event.KeyEvent.VK_K to "K", java.awt.event.KeyEvent.VK_L to "L",
    java.awt.event.KeyEvent.VK_M to "M", java.awt.event.KeyEvent.VK_N to "N",
    java.awt.event.KeyEvent.VK_O to "O", java.awt.event.KeyEvent.VK_P to "P",
    java.awt.event.KeyEvent.VK_Q to "Q", java.awt.event.KeyEvent.VK_R to "R",
    java.awt.event.KeyEvent.VK_S to "S", java.awt.event.KeyEvent.VK_T to "T",
    java.awt.event.KeyEvent.VK_U to "U", java.awt.event.KeyEvent.VK_V to "V",
    java.awt.event.KeyEvent.VK_W to "W", java.awt.event.KeyEvent.VK_X to "X",
    java.awt.event.KeyEvent.VK_Y to "Y", java.awt.event.KeyEvent.VK_Z to "Z",
    java.awt.event.KeyEvent.VK_0 to "0", java.awt.event.KeyEvent.VK_1 to "1",
    java.awt.event.KeyEvent.VK_2 to "2", java.awt.event.KeyEvent.VK_3 to "3",
    java.awt.event.KeyEvent.VK_4 to "4", java.awt.event.KeyEvent.VK_5 to "5",
    java.awt.event.KeyEvent.VK_6 to "6", java.awt.event.KeyEvent.VK_7 to "7",
    java.awt.event.KeyEvent.VK_8 to "8", java.awt.event.KeyEvent.VK_9 to "9",
    java.awt.event.KeyEvent.VK_NUMPAD0 to "0", java.awt.event.KeyEvent.VK_NUMPAD1 to "1",
    java.awt.event.KeyEvent.VK_NUMPAD2 to "2", java.awt.event.KeyEvent.VK_NUMPAD3 to "3",
    java.awt.event.KeyEvent.VK_NUMPAD4 to "4", java.awt.event.KeyEvent.VK_NUMPAD5 to "5",
    java.awt.event.KeyEvent.VK_NUMPAD6 to "6", java.awt.event.KeyEvent.VK_NUMPAD7 to "7",
    java.awt.event.KeyEvent.VK_NUMPAD8 to "8", java.awt.event.KeyEvent.VK_NUMPAD9 to "9",
    java.awt.event.KeyEvent.VK_SPACE to "SPACE",
    java.awt.event.KeyEvent.VK_ENTER to "ENTER",
    java.awt.event.KeyEvent.VK_TAB to "TAB",
    java.awt.event.KeyEvent.VK_BACK_SPACE to "BACKSPACE",
    java.awt.event.KeyEvent.VK_LEFT to "LEFT",
    java.awt.event.KeyEvent.VK_KP_LEFT to "LEFT",
    java.awt.event.KeyEvent.VK_RIGHT to "RIGHT",
    java.awt.event.KeyEvent.VK_KP_RIGHT to "RIGHT",
    java.awt.event.KeyEvent.VK_UP to "UP",
    java.awt.event.KeyEvent.VK_KP_UP to "UP",
    java.awt.event.KeyEvent.VK_DOWN to "DOWN",
    java.awt.event.KeyEvent.VK_KP_DOWN to "DOWN",
    java.awt.event.KeyEvent.VK_PAGE_UP to "PAGE_UP",
    java.awt.event.KeyEvent.VK_PAGE_DOWN to "PAGE_DOWN",
    java.awt.event.KeyEvent.VK_HOME to "HOME",
    java.awt.event.KeyEvent.VK_END to "END",
    java.awt.event.KeyEvent.VK_OPEN_BRACKET to "BRACKET_LEFT",
    java.awt.event.KeyEvent.VK_CLOSE_BRACKET to "BRACKET_RIGHT",
    java.awt.event.KeyEvent.VK_COMMA to "COMMA",
    java.awt.event.KeyEvent.VK_PERIOD to "PERIOD",
    java.awt.event.KeyEvent.VK_SLASH to "SLASH",
    java.awt.event.KeyEvent.VK_SEMICOLON to "SEMICOLON",
    java.awt.event.KeyEvent.VK_F1 to "F1", java.awt.event.KeyEvent.VK_F2 to "F2",
    java.awt.event.KeyEvent.VK_F3 to "F3", java.awt.event.KeyEvent.VK_F4 to "F4",
    java.awt.event.KeyEvent.VK_F5 to "F5", java.awt.event.KeyEvent.VK_F6 to "F6",
    java.awt.event.KeyEvent.VK_F7 to "F7", java.awt.event.KeyEvent.VK_F8 to "F8",
    java.awt.event.KeyEvent.VK_F9 to "F9", java.awt.event.KeyEvent.VK_F10 to "F10",
    java.awt.event.KeyEvent.VK_F11 to "F11", java.awt.event.KeyEvent.VK_F12 to "F12",
)

private val COMPOSE_KEY_TO_CODE: Map<Key, String> = mapOf(
    Key.A to "A", Key.B to "B", Key.C to "C", Key.D to "D", Key.E to "E",
    Key.F to "F", Key.G to "G", Key.H to "H", Key.I to "I", Key.J to "J",
    Key.K to "K", Key.L to "L", Key.M to "M", Key.N to "N", Key.O to "O",
    Key.P to "P", Key.Q to "Q", Key.R to "R", Key.S to "S", Key.T to "T",
    Key.U to "U", Key.V to "V", Key.W to "W", Key.X to "X", Key.Y to "Y",
    Key.Z to "Z",
    Key.Zero to "0", Key.One to "1", Key.Two to "2", Key.Three to "3", Key.Four to "4",
    Key.Five to "5", Key.Six to "6", Key.Seven to "7", Key.Eight to "8", Key.Nine to "9",
    Key.Spacebar to "SPACE",
    Key.Enter to "ENTER",
    Key.Tab to "TAB",
    Key.Backspace to "BACKSPACE",
    Key.DirectionLeft to "LEFT",
    Key.DirectionRight to "RIGHT",
    Key.DirectionUp to "UP",
    Key.DirectionDown to "DOWN",
    Key.PageUp to "PAGE_UP",
    Key.PageDown to "PAGE_DOWN",
    Key.MoveHome to "HOME",
    Key.MoveEnd to "END",
    Key.LeftBracket to "BRACKET_LEFT",
    Key.RightBracket to "BRACKET_RIGHT",
    Key.Comma to "COMMA",
    Key.Period to "PERIOD",
    Key.Slash to "SLASH",
    Key.Semicolon to "SEMICOLON",
    Key.F1 to "F1", Key.F2 to "F2", Key.F3 to "F3", Key.F4 to "F4",
    Key.F5 to "F5", Key.F6 to "F6", Key.F7 to "F7", Key.F8 to "F8",
    Key.F9 to "F9", Key.F10 to "F10", Key.F11 to "F11", Key.F12 to "F12",
)

private val SUPPORTED_KEY_CODES: Set<String> = COMPOSE_KEY_TO_CODE.values.toSet()

private val KEY_DISPLAY_NAMES: Map<String, String> = mapOf(
    "SPACE" to "空格",
    "ENTER" to "回车",
    "TAB" to "Tab",
    "BACKSPACE" to "退格",
    "LEFT" to "←",
    "RIGHT" to "→",
    "UP" to "↑",
    "DOWN" to "↓",
    "PAGE_UP" to "PageUp",
    "PAGE_DOWN" to "PageDown",
    "HOME" to "Home",
    "END" to "End",
    "BRACKET_LEFT" to "[",
    "BRACKET_RIGHT" to "]",
    "COMMA" to ",",
    "PERIOD" to ".",
    "SLASH" to "/",
    "SEMICOLON" to ";",
)
