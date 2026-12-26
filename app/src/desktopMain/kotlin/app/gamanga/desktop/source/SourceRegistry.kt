package app.gamanga.desktop.source

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.data.SourceEndpoint
import app.gamanga.desktop.data.hostOf
import app.gamanga.desktop.model.SourceId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** 源描述信息：为已安装源与缺失/未知历史源提供统一只读元数据视图。 */
data class SourceDescriptor(
    val id: SourceId,
    val displayName: String,
    val installed: Boolean,
    val capabilities: SourceCapabilities,
    val isSystemBuiltIn: Boolean,
)

/**
 * 开放式漫画源注册表。
 *
 * 统一管理内置本地源、配置装配源（自建协议与过渡在线源）以及未来动态注册的插件源。
 */
object SourceRegistry {

    @Volatile
    private var cookieProvider: (String) -> String? = { null }

    fun installCookieProvider(provider: (String) -> String?) {
        cookieProvider = provider
    }

    fun cookieForDomain(domain: String): String? =
        if (domain.isBlank()) null else cookieProvider(domain)

    private val lock = Any()

    internal data class AssembledAdapter(
        val delegate: SourceAdapter,
        val scopeKeyProvider: () -> String,
    )

    private data class RegistrySnapshot(
        val generation: Long,
        val adapters: List<SourceAdapter>,
    )

    private val dynamicAdapters = linkedMapOf<SourceId, AssembledAdapter>()
    private val strictGuardOverrides = ConcurrentHashMap<SourceId, Boolean>()

    private val generationSeq = AtomicLong(1L)
    private val _generation = MutableStateFlow(1L)

    /** 每次 [rebuild] 或动态源变更原子递增，供阅读器与媒体缓存绑定当前源配置代际。 */
    val generation: StateFlow<Long> get() = _generation

    fun currentGeneration(): Long = snapshot?.generation ?: _generation.value

    @Volatile
    private var configRevision: Int = SourceConfig.revision.value

    @Volatile
    private var configFingerprint: String = computeCurrentConfigFingerprint()

    /** 跨重启稳定的源配置摘要（不含明文凭据），用于隔离磁盘缓存键。 */
    fun currentConfigFingerprint(): String {
        val rev = SourceConfig.revision.value
        if (rev != configRevision) {
            synchronized(lock) {
                val curRev = SourceConfig.revision.value
                if (curRev != configRevision) {
                    configFingerprint = computeCurrentConfigFingerprint()
                    configRevision = curRev
                }
            }
        }
        return configFingerprint
    }

    private fun computeCurrentConfigFingerprint(): String {
        val knownIds = (SourceId.ALL_KNOWN_BUILTINS + dynamicAdapters.keys).distinct()
        val parts = knownIds.flatMap { id ->
            val ep = SourceConfig.effective(id)
            listOf(
                id.raw,
                ep.baseUrl,
                ep.backupBaseUrls.joinToString(","),
                ep.apiBaseUrls.joinToString(","),
                ep.userAgent,
                ep.paths.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" },
                computeScopeFingerprint(ep.username, ep.apiKey, ep.password),
            )
        }
        return computeScopeFingerprint(*parts.toTypedArray())
    }

    @Volatile
    private var snapshot: RegistrySnapshot? = null

    /** 返回全部已挂载的远端/动态源适配器（不含 [SourceId.LOCAL]）。 */
    fun allRemoteAdapters(): List<SourceAdapter> = (snapshot ?: synchronized(lock) {
        snapshot ?: RegistrySnapshot(generationSeq.get(), build(generationSeq.get())).also { snapshot = it }
    }).adapters

    fun adapterOf(id: SourceId): SourceAdapter? = when {
        id.isLocal -> LocalMangaSource
        else -> allRemoteAdapters().firstOrNull { it.id == id }
    }

    /** 当前是否存在显式声明需要内嵌浏览器（JCEF）能力的已挂载源。 */
    fun hasBrowserRequiredSource(): Boolean =
        allRemoteAdapters().any { capabilitiesOf(it.id).browser.requiresBrowser }

    /** 按源查询登录页地址（由已挂载适配器声明，未配置或不支持返回 null）。 */
    fun loginUrlFor(id: SourceId): String? =
        adapterOf(id)?.loginWebUrl()?.takeIf { it.isNotBlank() }

    /** 按域名查询已挂载源的登录页地址。 */
    fun loginUrlForDomain(domain: String): String? {
        if (domain.isBlank()) return null
        val target = allRemoteAdapters().firstOrNull {
            !it.id.isLocal && SourceConfig.domain(it.id).equals(domain, ignoreCase = true)
        } ?: return null
        return loginUrlFor(target.id)
    }

    /** 是否为已知且当前可用的源（本地源恒为 true，自建/在线/插件源要求已挂载适配器）。 */
    fun isKnownAndInstalled(id: SourceId): Boolean =
        id.isLocal || allRemoteAdapters().any { it.id == id }

    /** 返回统一描述符；未知或已卸载插件返回 `installed = false` + 只读兜底能力，绝不返回 null。 */
    fun descriptorOf(id: SourceId): SourceDescriptor {
        if (id.isLocal) {
            return SourceDescriptor(
                id = SourceId.LOCAL,
                displayName = displayNameOf(SourceId.LOCAL),
                installed = true,
                capabilities = effectiveCapabilities(SourceId.LOCAL, LocalMangaSource.capabilities),
                isSystemBuiltIn = true,
            )
        }
        val adapter = allRemoteAdapters().firstOrNull { it.id == id }
        if (adapter != null) {
            return SourceDescriptor(
                id = id,
                displayName = adapter.displayName,
                installed = true,
                capabilities = effectiveCapabilities(id, adapter.capabilities),
                isSystemBuiltIn = id.isSystemBuiltIn,
            )
        }
        return SourceDescriptor(
            id = id,
            displayName = fallbackDisplayName(id),
            installed = false,
            capabilities = effectiveCapabilities(id, SourceCapabilities.defaultFor(id)),
            isSystemBuiltIn = id.isSystemBuiltIn,
        )
    }

    fun capabilitiesOf(id: SourceId): SourceCapabilities = descriptorOf(id).capabilities

    /** 动态叠加或解除指定源的「严格风控保护」开关覆盖。 */
    fun setStrictGuardOverride(id: SourceId, enabled: Boolean?) {
        if (enabled == null) {
            strictGuardOverrides.remove(id)
        } else {
            strictGuardOverrides[id] = enabled
        }
    }

    private fun effectiveCapabilities(id: SourceId, base: SourceCapabilities): SourceCapabilities =
        if (strictGuardOverrides[id] == true) base.withStrictGuard() else base

    fun displayNameOf(id: SourceId): String {
        if (id.isLocal) return LocalMangaSource.displayName
        allRemoteAdapters().firstOrNull { it.id == id }?.let { return it.displayName }
        return fallbackDisplayName(id)
    }

    private fun fallbackDisplayName(id: SourceId): String = when (id) {
        SourceId.LOCAL -> "本地漫画"
        SourceId.KOMGA -> "Komga"
        SourceId.KAVITA -> "Kavita"
        SourceId.OPDS -> "OPDS"
        SourceId.UNKNOWN -> "未知来源"
        else -> id.pluginKey ?: id.raw
    }

    @Volatile
    private var rebuildPending = false

    /** 注册动态插件源适配器并按需触发代际刷新。 */
    fun registerDynamic(
        adapter: SourceAdapter,
        scopeKeyProvider: () -> String = { "" },
        rebuildNow: Boolean = true,
    ) {
        require(!adapter.id.isLocal) { "Cannot register dynamic adapter for LOCAL" }
        synchronized(lock) {
            dynamicAdapters[adapter.id] = AssembledAdapter(adapter, scopeKeyProvider)
            if (!rebuildNow) rebuildPending = true
        }
        if (rebuildNow) rebuild()
    }

    /** 刷新暂存的批量动态注册并仅触发一次代际重建。 */
    fun flushPendingRebuild() {
        val shouldRebuild = synchronized(lock) {
            if (rebuildPending) {
                rebuildPending = false
                true
            } else {
                false
            }
        }
        if (shouldRebuild) rebuild()
    }

    /** 注销动态插件源适配器并触发代际刷新。 */
    fun unregisterDynamic(id: SourceId): Boolean {
        val removed = synchronized(lock) {
            dynamicAdapters.remove(id) != null
        }
        strictGuardOverrides.remove(id)
        BrowserNavPacerRegistry.remove(id)
        if (removed) rebuild()
        return removed
    }

    /** 仅用于测试：清空动态插件注册表与严格风控覆盖。 */
    fun clearDynamicForTest() {
        val hadAny = synchronized(lock) {
            val any = dynamicAdapters.isNotEmpty()
            dynamicAdapters.clear()
            any
        }
        strictGuardOverrides.clear()
        if (hadAny) rebuild()
    }

    private data class InferCandidate(
        val id: SourceId,
        val ticketHeader: String?,
        val lowerDomainHints: List<String>,
        val bases: List<String>,
        val knownLowerHosts: List<String>,
    )

    private data class InferIndex(
        val generation: Long,
        val configRevision: Int,
        val candidates: List<InferCandidate>,
    )

    @Volatile
    private var inferIndexCache: InferIndex? = null

    private fun currentInferCandidates(): List<InferCandidate> {
        val snap = snapshot ?: synchronized(lock) {
            snapshot ?: RegistrySnapshot(generationSeq.get(), build(generationSeq.get())).also { snapshot = it }
        }
        val rev = SourceConfig.revision.value
        val cached = inferIndexCache
        if (cached != null && cached.generation == snap.generation && cached.configRevision == rev) {
            return cached.candidates
        }
        val raw = (snap.adapters.map { it.id to effectiveCapabilities(it.id, it.capabilities) } +
            SourceId.ALL_KNOWN_BUILTINS.filterNot { it.isLocal }.map { it to SourceCapabilities.defaultFor(it) })
            .distinctBy { it.first }
        val built = raw.map { (id, caps) ->
            val bases = (SourceConfig.bases(id) + SourceConfig.apiBaseUrls(id)).filter { it.isNotBlank() }
            val knownHosts = bases.mapNotNull { b -> hostOf(b).lowercase().takeIf { it.isNotBlank() } }.distinct()
            InferCandidate(
                id = id,
                ticketHeader = caps.imageTicketHeader,
                lowerDomainHints = caps.matchDomainHints.map { it.lowercase() },
                bases = bases,
                knownLowerHosts = knownHosts,
            )
        }
        inferIndexCache = InferIndex(snap.generation, rev, built)
        return built
    }

    /**
     * 按请求 URL 与请求头推断归属源。
     * 先检查已注册源声明的票据头，再检查域名提示与 `SourceConfig` 的同源/子域配置。
     */
    fun inferSourceId(url: String?, headers: Map<String, String> = emptyMap()): SourceId? {
        val candidates = currentInferCandidates()

        if (headers.isNotEmpty()) {
            for (c in candidates) {
                val ticketHeader = c.ticketHeader ?: continue
                if (headers.keys.any { it.equals(ticketHeader, ignoreCase = true) }) {
                    return c.id
                }
            }
        }

        val urlHost = url?.takeIf { it.isNotBlank() }?.let { hostOf(it) }?.lowercase()?.takeIf { it.isNotBlank() }
        val refHost = if (headers.isNotEmpty()) {
            headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }
                ?.value?.takeIf { it.isNotBlank() }
                ?.let { hostOf(it) }?.lowercase()?.takeIf { it.isNotBlank() }
        } else {
            null
        }

        if (urlHost != null) {
            for (c in candidates) {
                if (c.lowerDomainHints.any { hint -> urlHost.contains(hint) }) return c.id
            }
        }
        if (refHost != null) {
            for (c in candidates) {
                if (c.lowerDomainHints.any { hint -> refHost.contains(hint) }) return c.id
            }
        }

        if (!url.isNullOrBlank()) {
            for (c in candidates) {
                if (c.bases.any { isSameOriginUrl(url, it) }) return c.id
            }
        }

        if (urlHost != null) {
            for (c in candidates) {
                if (c.knownLowerHosts.any { known -> urlHost == known || urlHost.endsWith(".$known") }) {
                    return c.id
                }
            }
        }
        if (refHost != null) {
            for (c in candidates) {
                if (c.knownLowerHosts.any { known -> refHost == known || refHost.endsWith(".$known") }) {
                    return c.id
                }
            }
        }
        return null
    }

    /** 重建全部适配器并递增代际；缓存清理在锁外执行避免交叉锁序。 */
    fun rebuild() {
        val fresh = synchronized(lock) {
            rebuildPending = false
            val nextGen = generationSeq.incrementAndGet()
            PageCache.clear()
            configFingerprint = computeCurrentConfigFingerprint()
            configRevision = SourceConfig.revision.value
            val built = build(nextGen)
            snapshot = RegistrySnapshot(nextGen, built)
            _generation.value = nextGen
            built
        }
        // CONSTRAINT: 在锁外清理图片与超分缓存，避免与缓存锁形成交叉锁序。
        app.gamanga.desktop.ui.ImageCache.clearOnSourceRebuild()
        app.gamanga.desktop.core.upscale.MangaUpscaleService.clearCache()
        AppLog.i(
            "Sources",
            "已按新配置重建(gen=${currentGeneration()})：" + fresh.joinToString { "${it.id.raw}=${SourceConfig.baseUrl(it.id)}" },
        )
    }

    // CONSTRAINT: 每个源从同一 SourceConfig.effective 快照装配地址与凭据，确保配置代际一致生效。
    internal fun assembleConfiguredAdapters(): List<AssembledAdapter> = buildList {
        val komgaEp = SourceConfig.effective(SourceId.KOMGA)
        val komgaBase = komgaEp.baseUrl
        if (komgaBase.isNotBlank()) {
            val komgaScope = computeScopeFingerprint(komgaBase, komgaEp.username, komgaEp.apiKey, komgaEp.password)
            add(
                AssembledAdapter(
                    delegate = KomgaSource(
                        baseUrl = komgaBase,
                        authHeaders = { SourceConfig.authHeaders(SourceId.KOMGA) },
                    ),
                    scopeKeyProvider = { komgaScope },
                )
            )
        }
        val kavitaEp = SourceConfig.effective(SourceId.KAVITA)
        val kavitaBase = kavitaEp.baseUrl
        if (kavitaBase.isNotBlank()) {
            val kavitaScope = computeScopeFingerprint(kavitaBase, kavitaEp.username, kavitaEp.apiKey, kavitaEp.password)
            add(
                AssembledAdapter(
                    delegate = KavitaSource(
                        baseUrl = kavitaBase,
                        apiKey = kavitaEp.apiKey,
                    ),
                    scopeKeyProvider = { kavitaScope },
                )
            )
        }
        val opdsEp = SourceConfig.effective(SourceId.OPDS)
        val opdsBase = opdsEp.baseUrl
        if (opdsBase.isNotBlank()) {
            val opdsScope = computeScopeFingerprint(opdsBase, opdsEp.username, opdsEp.apiKey, opdsEp.password)
            add(
                AssembledAdapter(
                    delegate = OpdsSource(
                        baseUrl = opdsBase,
                        authHeaders = { SourceConfig.authHeaders(SourceId.OPDS) },
                    ),
                    scopeKeyProvider = { opdsScope },
                )
            )
        }
        synchronized(lock) {
            addAll(dynamicAdapters.values)
        }
    }

    private fun build(generation: Long): List<SourceAdapter> =
        assembleConfiguredAdapters().map { assembled ->
            CachedPages(
                delegate = assembled.delegate,
                generation = generation,
                scopeKeyProvider = assembled.scopeKeyProvider,
            )
        }
}
