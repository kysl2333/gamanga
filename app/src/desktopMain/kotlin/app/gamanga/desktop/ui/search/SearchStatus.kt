package app.gamanga.desktop.ui.search

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * 全局搜索的活动状态，用于驱动壳层 Dock 浏览按钮的搜索与完成动效。
 */
object SearchStatus {

    enum class Phase {
        Idle,
        Searching,
        Done,
    }

    private val _phase = MutableStateFlow(Phase.Idle)
    val phase: StateFlow<Phase> = _phase.asStateFlow()
    private val generation = AtomicLong(0L)

    /** 开启一轮搜索并返回世代令牌，防止被取消的旧搜索 finally 将新一轮搜索状态覆写回 Idle。 */
    fun beginSearch(): Long {
        val tok = generation.incrementAndGet()
        _phase.value = Phase.Searching
        return tok
    }

    fun searching() {
        beginSearch()
    }

    fun done(token: Long? = null) {
        if (token == null || token == generation.get()) {
            _phase.value = Phase.Done
        }
    }

    fun idle(token: Long? = null) {
        if (token == null || token == generation.get()) {
            _phase.value = Phase.Idle
        }
    }
}
