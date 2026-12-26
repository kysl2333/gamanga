package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.suspendRunCatchingAllowTimeout
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.Sources
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.withTimeout
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * 自检三态（起）。
 *
 * 为什么需要中间的 [SUSPECT]：路径模板/选择器配错时**不会抛异常**，只是搜不到东西——
 * 旧实现把「返回 0 条」也算活着，于是配错路径会亮绿灯，自检等于失效。
 */
enum class SourceStatus {
    /** 探针拿到数据。 */
    OK,

    /** 探针跑通了但返回 0 条：站点改版或路径模板配错。 */
    SUSPECT,

    /** 探针抛异常：连不上 / HTTP 错误 / 解析炸。 */
    FAIL,
}

/** 单个源的一次自检结果。 */
data class SourceHealthReport(
    val type: SourceId,
    val status: SourceStatus,
    val latencyMs: Long,
    /** 成功：一句信息（如「搜索返回 3 条」）；失败：异常摘要。 */
    val detail: String,
    val checkedAt: Long = System.currentTimeMillis(),
) {
    /** 兼容旧调用点：只有 [SourceStatus.OK] 算健康。 */
    val ok: Boolean get() = status == SourceStatus.OK
}

/**
 * 源健康自检。
 *
 * 站点改版要能**自己亮红灯**，而不是等用户搜不到才发现。设计：
 * - 启动后**静默跑一次**（不阻塞界面，默认跳过声明 skipBatchHealthCheck 的源以免无操作发请求），也可在设置页手动「全部检测」；
 * - 并发跑，超时由各源能力声明决定（默认 3s，需浏览器探针的源可放宽）；
 * - 红灯时把异常**写进 AppLog**（tag=`SourceHealth`），便于事后查真实响应。
 */
object SourceHealth {

    private val _reports = MutableStateFlow<Map<SourceId, SourceHealthReport>>(emptyMap())

    /** 最近一次自检结果，设置页订阅它渲染状态灯。 */
    val reports: StateFlow<Map<SourceId, SourceHealthReport>> = _reports

    private val timeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    private fun timeoutFor(type: SourceId): Long =
        SourceRegistry.capabilitiesOf(type).refresh.healthProbeTimeoutMs

    /** 清空已有健康状态，恢复为未检测灰灯。 */
    fun clear() {
        _reports.value = emptyMap()
    }

    /** 全部源并发自检，结果写回 [reports]；被 [skip] 跳过的源保留既有报告不发请求。 */
    suspend fun checkAll(
        skip: Set<SourceId> = emptySet(),
        adapters: List<SourceAdapter> = Sources.all(),
    ): Map<SourceId, SourceHealthReport> = coroutineScope {
        val list = adapters.filter { it.id !in skip }.map { adapter ->
            async {
                val started = System.currentTimeMillis()
                val report = suspendRunCatchingAllowTimeout {
                    withTimeout(timeoutFor(adapter.id)) { adapter.probe() }
                }.fold(
                    onSuccess = { n ->
                        report(adapter.id, n, System.currentTimeMillis() - started, adapter.probeEmptyIsSuspicious)
                    },
                    onFailure = { e ->
                        val msg = e.message?.take(120) ?: e::class.simpleName ?: "未知错误"
                        SourceHealthReport(
                            type = adapter.id,
                            status = SourceStatus.FAIL,
                            latencyMs = System.currentTimeMillis() - started,
                            detail = msg,
                        )
                    },
                )
                if (report.status != SourceStatus.OK) {
                    AppLog.w(
                        "SourceHealth",
                        "${if (report.status == SourceStatus.FAIL) "红灯" else "黄灯"} " +
                            "${adapter.id}（${report.latencyMs}ms）：${report.detail}",
                        null,
                    )
                }
                report
            }
        }.awaitAll()
        val updatedByType = list.associateBy { it.type }
        val map = _reports.updateAndGet { prev ->
            prev.filterKeys { it in skip } + updatedByType
        }
        val skippedSummary = if (skip.isEmpty()) "" else "，跳过 ${skip.joinToString { it.raw }}"
        AppLog.i(
            "SourceHealth",
            "自检完成 " + LocalTime.now().format(timeFmt) + "：" +
                list.joinToString { "${it.type}=${if (it.ok) "ok" else "FAIL"}(${it.latencyMs}ms)" } +
                skippedSummary,
        )
        map
    }

    /**
     * 探针结果 → 报告：**0 条判黄灯**。
     *
     * 这是路径模板/选择器配错的唯一可观测信号：那种错误不抛异常，只是列表空。
     * 文案须明确说明发生了什么与影响什么，不使用模糊表述。
     */
    internal fun report(
        type: SourceId,
        hits: Int,
        latencyMs: Long,
        emptyIsSuspicious: Boolean = true,
    ): SourceHealthReport = when {
        hits > 0 -> SourceHealthReport(type, SourceStatus.OK, latencyMs, "搜索可用（$hits 条）")
        // 站点可达但搜索空：只有「搜索本该有结果」的源才判黄灯
        emptyIsSuspicious -> SourceHealthReport(
            type, SourceStatus.SUSPECT, latencyMs,
            "搜索返回 0 条（站点改版或路径配错）",
        )
        else -> SourceHealthReport(type, SourceStatus.OK, latencyMs, "站点可达（搜索 0 条）")
    }

    /** 单源自检（设置页点某个源时用）。 */
    suspend fun checkOne(
        type: SourceId,
        adapter: SourceAdapter? = Sources.of(type),
    ): SourceHealthReport? {
        val target = adapter ?: return null
        val started = System.currentTimeMillis()
        val report = suspendRunCatchingAllowTimeout {
            withTimeout(timeoutFor(type)) { target.probe() }
        }.fold(
            onSuccess = { n ->
                report(type, n, System.currentTimeMillis() - started, target.probeEmptyIsSuspicious)
            },
            onFailure = { e ->
                SourceHealthReport(
                    type, SourceStatus.FAIL, System.currentTimeMillis() - started,
                    e.message?.take(120) ?: e::class.simpleName ?: "未知错误",
                )
            },
        )
        if (report.status != SourceStatus.OK) {
            AppLog.w(
                "SourceHealth",
                "${if (report.status == SourceStatus.FAIL) "红灯" else "黄灯"} " +
                    "$type（${report.latencyMs}ms）：${report.detail}",
                null,
            )
        }
        _reports.value = _reports.value + (type to report)
        return report
    }
}
