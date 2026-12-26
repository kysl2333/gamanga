package app.gamanga.desktop.model

import app.gamanga.desktop.data.LibraryRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 阅读器底部控制栏可定制图标（除固定左端「上一话/下一话」与右端「阅读设置」外的工具区图标）。
 *
 * [removable] 为 `false` 的图标（如目录）不可隐藏，但仍可拖动排序。
 */
enum class ReaderToolbarButton(
    val id: String,
    val label: String,
    val removable: Boolean,
) {
    TOC("toc", "目录", removable = false),
    BOOKMARK("bookmark", "书签", removable = true),
    SCREENSHOT("screenshot", "截图", removable = true),
    AI("ai", "AI", removable = true),
    AUTO_SCROLL("auto_scroll", "滚动", removable = true);

    companion object {
        fun fromId(raw: String): ReaderToolbarButton? =
            entries.firstOrNull { it.id == raw.trim() }
    }
}

/**
 * 阅读器 HUD 与底部工具栏定制配置（全局持久化）。
 */
data class ReaderHudSettings(
    val showSeekBar: Boolean = true,
    val showSeekThumbnail: Boolean = true,
    val buttonOrder: List<ReaderToolbarButton> = ReaderToolbarButton.entries,
    val hiddenButtons: Set<ReaderToolbarButton> = emptySet(),
) {
    fun normalized(): ReaderHudSettings {
        val deduped = buttonOrder.distinct()
        val missing = ReaderToolbarButton.entries.filter { it !in deduped }
        val cleanHidden = hiddenButtons.filter { it.removable }.toSet()
        return copy(
            buttonOrder = deduped + missing,
            hiddenButtons = cleanHidden,
        )
    }

    fun isVisible(button: ReaderToolbarButton): Boolean =
        !button.removable || button !in hiddenButtons

    fun toggleButton(button: ReaderToolbarButton): ReaderHudSettings {
        if (!button.removable) return normalized()
        val nextHidden = if (button in hiddenButtons) hiddenButtons - button else hiddenButtons + button
        return copy(hiddenButtons = nextHidden).normalized()
    }

    fun moveButton(fromIndex: Int, toIndex: Int): ReaderHudSettings {
        val current = normalized().buttonOrder
        if (fromIndex !in current.indices || toIndex !in current.indices || fromIndex == toIndex) {
            return normalized()
        }
        val mutable = current.toMutableList()
        val moved = mutable.removeAt(fromIndex)
        mutable.add(toIndex, moved)
        return copy(buttonOrder = mutable).normalized()
    }

    fun isDefaultToolbar(): Boolean {
        val norm = normalized()
        return norm.buttonOrder == ReaderToolbarButton.entries && norm.hiddenButtons.isEmpty()
    }

    fun visibleCount(): Int {
        val norm = normalized()
        return norm.buttonOrder.count { it !in norm.hiddenButtons }
    }

    fun encodeOrder(): String = normalized().buttonOrder.joinToString(",") { it.id }

    fun encodeHidden(): String = normalized().hiddenButtons
        .sortedBy { it.ordinal }
        .joinToString(",") { it.id }

    companion object {
        const val KEY_SEEK_BAR = "reader.hud.seekBar"
        const val KEY_SEEK_THUMBNAIL = "reader.hud.seekThumbnail"
        const val KEY_TOOLBAR_ORDER = "reader.hud.toolbarOrder"
        const val KEY_TOOLBAR_HIDDEN = "reader.hud.toolbarHidden"

        fun decodeOrder(raw: String?): List<ReaderToolbarButton> {
            if (raw.isNullOrBlank()) return ReaderToolbarButton.entries
            val parsed = raw.split(',').mapNotNull { ReaderToolbarButton.fromId(it) }.distinct()
            val missing = ReaderToolbarButton.entries.filter { it !in parsed }
            return parsed + missing
        }

        fun decodeHidden(raw: String?): Set<ReaderToolbarButton> {
            if (raw.isNullOrBlank()) return emptySet()
            return raw.split(',')
                .mapNotNull { ReaderToolbarButton.fromId(it) }
                .filter { it.removable }
                .toSet()
        }

        fun fromRepository(repository: LibraryRepository): ReaderHudSettings {
            val showBar = repository.getPref(KEY_SEEK_BAR) != "0"
            val showThumb = repository.getPref(KEY_SEEK_THUMBNAIL) != "0"
            val order = decodeOrder(repository.getPref(KEY_TOOLBAR_ORDER))
            val hidden = decodeHidden(repository.getPref(KEY_TOOLBAR_HIDDEN))
            return ReaderHudSettings(
                showSeekBar = showBar,
                showSeekThumbnail = showThumb,
                buttonOrder = order,
                hiddenButtons = hidden,
            ).normalized()
        }
    }
}

/** 阅读器 HUD 配置运行时共享状态，支持多阅读器窗口即时同步。 */
object ReaderHudStore {
    private val _settings = MutableStateFlow(ReaderHudSettings())
    val settings: StateFlow<ReaderHudSettings> = _settings.asStateFlow()

    fun current(): ReaderHudSettings = _settings.value

    fun loadFrom(repository: LibraryRepository) {
        _settings.value = ReaderHudSettings.fromRepository(repository)
    }

    fun update(repository: LibraryRepository, transform: (ReaderHudSettings) -> ReaderHudSettings) {
        synchronized(this) {
            var nextValue = _settings.value
            _settings.update { prev ->
                nextValue = transform(prev).normalized()
                nextValue
            }
            persist(repository, nextValue)
        }
    }

    fun resetToolbar(repository: LibraryRepository) {
        update(repository) {
            it.copy(
                buttonOrder = ReaderToolbarButton.entries,
                hiddenButtons = emptySet(),
            )
        }
    }

    private fun persist(repository: LibraryRepository, value: ReaderHudSettings) {
        repository.setPrefAsync(ReaderHudSettings.KEY_SEEK_BAR, if (value.showSeekBar) "1" else "0")
        repository.setPrefAsync(ReaderHudSettings.KEY_SEEK_THUMBNAIL, if (value.showSeekThumbnail) "1" else "0")
        repository.setPrefAsync(ReaderHudSettings.KEY_TOOLBAR_ORDER, value.encodeOrder())
        repository.setPrefAsync(ReaderHudSettings.KEY_TOOLBAR_HIDDEN, value.encodeHidden())
    }
}
