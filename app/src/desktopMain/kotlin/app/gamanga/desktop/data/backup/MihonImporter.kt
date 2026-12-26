package app.gamanga.desktop.data.backup

import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.core.suspendRunCatchingAllowTimeout
import app.gamanga.desktop.core.webview.CefRuntime
import app.gamanga.desktop.data.CustomCoverStore
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.SearchAll
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.Sources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Mihon / Tachiyomi（含 SY / Komikku）备份预览、流式换源搜索与选集导入执行器。
 *
 * CONSTRAINT: 预览阶段缓存解析产物，避免导入期间二次解压及长时间常驻原始 32MB 压缩包。
 */
internal class MihonImporter(
    private val db: GamangaDatabase,
    private val repository: LibraryRepository,
    private val adapterResolver: (SourceId) -> SourceAdapter?,
) {
    private val queries get() = db.mangaQueries

    suspend fun preview(bytes: ByteArray): MihonImportPreview = withContext(Dispatchers.IO) {
        val parsed = parseMihonBackup(bytes)
        val allManga = queries.selectAllMangaRows().executeAsList()
        val existingIds = allManga.mapTo(HashSet(allManga.size)) { it.id }
        val existingTitleToId = linkedMapOf<String, Pair<SourceId, String>>()
        allManga.forEach { row ->
            val sid = SourceId.parse(row.source) ?: return@forEach
            val key = normalizeTitle(row.title)
            if (key.isNotEmpty() && key !in existingTitleToId) {
                existingTitleToId[key] = sid to row.sourceMangaId
            }
        }
        val availableOnline = searchableSourceIds().map { id ->
            val name = SourceRegistry.descriptorOf(id).displayName
            id to name
        }
        buildMihonPreview(
            parsed = parsed,
            existingIds = existingIds,
            availableSources = availableOnline,
            existingTitleToId = existingTitleToId,
        )
    }

    suspend fun searchCandidates(
        alias: String,
        originalTitle: String = alias,
        types: List<SourceId> = searchableSourceIds(),
        limit: Int = 12,
        perSourceTimeoutMs: Long = 15_000L,
    ): List<MihonCandidate> = withContext(Dispatchers.IO) {
        val kw = alias.trim()
        if (kw.isEmpty()) return@withContext emptyList()
        val targets = filterSearchableTargets(types)
        if (targets.isEmpty()) return@withContext emptyList()
        val semaphore = Semaphore(MAX_CONCURRENT_SEARCHES)
        val lists = coroutineScope {
            targets.map { (type, adapter) ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val hits = suspendRunCatchingAllowTimeout {
                            withTimeoutOrNull(perSourceTimeoutMs) {
                                SearchAll.searchWithFallback(adapter, kw)
                            }
                        }.getOrNull() ?: emptyList()
                        hits.map { h ->
                            MihonCandidate(
                                source = type,
                                sourceId = h.sourceId,
                                title = h.title,
                                coverUrl = h.coverUrl,
                                author = h.author,
                                score = titleMatchScore(originalTitle, h.title),
                            )
                        }
                    }
                }
            }.awaitAll()
        }
        lists.flatten().sortedWith(
            compareByDescending<MihonCandidate> { titleMatchRank(kw, it.title) }
                .thenByDescending { it.score }
                .thenBy { it.title.length },
        ).take(limit)
    }

    fun searchCandidatesStreaming(
        alias: String,
        originalTitle: String = alias,
        types: List<SourceId> = searchableSourceIds(),
        perSourceTimeoutMs: Long = 15_000L,
    ): Flow<MihonCandidate> = channelFlow {
        val kw = alias.trim()
        if (kw.isEmpty()) return@channelFlow
        val targets = filterSearchableTargets(types)
        val semaphore = Semaphore(MAX_CONCURRENT_SEARCHES)
        coroutineScope {
            targets.forEach { (type, adapter) ->
                launch(Dispatchers.IO) {
                    semaphore.withPermit {
                        val hits = suspendRunCatchingAllowTimeout {
                            withTimeoutOrNull(perSourceTimeoutMs) {
                                SearchAll.searchWithFallback(adapter, kw)
                            }
                        }.getOrNull() ?: emptyList()
                        for (h in hits) {
                            send(
                                MihonCandidate(
                                    source = type,
                                    sourceId = h.sourceId,
                                    title = h.title,
                                    coverUrl = h.coverUrl,
                                    author = h.author,
                                    score = titleMatchScore(originalTitle, h.title),
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    suspend fun importSelection(
        parsed: MihonBackupResult,
        choices: List<MihonImportChoice>,
        mode: MihonImportMode = MihonImportMode.SHELF_ONLY,
        progressPolicy: MihonProgressConflictPolicy = MihonProgressConflictPolicy.KEEP_EXISTING_OR_NEWER,
        onProgress: (MihonImportProgress) -> Unit = {},
    ): MihonImportReport = withContext(Dispatchers.IO) {
        val byEntryKey = parsed.manga.associateBy { it.entryKey }
        val byUrl = parsed.manga.groupBy { it.url }
        val existingIds = queries.selectAllMangaIds().executeAsList().toMutableSet()
        var mangaImported = 0
        var chaptersImported = 0
        var historyRestored = 0
        var coversRestored = 0
        var done = 0
        val skipped = ArrayList<SkippedManga>()

        for (choice in choices) {
            currentCoroutineContext().ensureActive()
            val m = byEntryKey[choice.entryKey] ?: byUrl[choice.url]?.firstOrNull()
            done++
            if (m != null) {
                runCatching {
                    onProgress(MihonImportProgress(done = done, total = choices.size, title = m.customTitle ?: m.title))
                }
            }
            if (m == null) {
                skipped += SkippedManga(choice.alias, "备份里找不到这一部（可能已被移除）")
                continue
            }

            var type = choice.source
            var sourceId = choice.sourceId
            if (type == null || sourceId == null) {
                mihonUrlToSource(m.url)?.let { mapping ->
                    type = mapping.first
                    sourceId = mapping.second
                }
            }
            var effective = choice
            if (type == null || sourceId == null) {
                val searchTypes = if (choice.source != null && adapterResolver(choice.source) != null) {
                    listOf(choice.source)
                } else {
                    searchableSourceIds()
                }
                val best = suspendRunCatching { searchCandidates(choice.alias, m.customTitle ?: m.title, types = searchTypes) }
                    .getOrDefault(emptyList())
                    .firstOrNull()
                if (best == null) {
                    skipped += SkippedManga(m.customTitle ?: m.title, "按别称「${choice.alias}」没搜到可用的源")
                    continue
                }
                // CONSTRAINT: 拒绝低相似度盲选，避免自动换源将完全无关的作品写入书架与覆盖进度。
                val rank = titleMatchRank(choice.alias, best.title)
                if (rank < MIN_AUTO_MATCH_RANK && best.score < 2) {
                    skipped += SkippedManga(
                        m.customTitle ?: m.title,
                        "自动搜索结果相似度过低（最高：「${best.title}」），请手动搜索挑选",
                    )
                    continue
                }
                type = best.source
                sourceId = best.sourceId
                effective = choice.copy(
                    source = type,
                    sourceId = sourceId,
                    pickedTitle = choice.pickedTitle ?: best.title,
                    pickedCover = choice.pickedCover ?: best.coverUrl,
                )
            }

            val shouldAddToShelf = if (mode == MihonImportMode.SHELF_ONLY) true else m.inLibrary
            val result = importOne(
                m = m,
                type = type,
                sourceId = sourceId,
                existingIds = existingIds,
                choice = effective,
                shouldAddToShelf = shouldAddToShelf,
                progressPolicy = progressPolicy,
            )
            when (result) {
                is OneResult.Ok -> {
                    if (result.newManga > 0) {
                        existingIds += mangaIdOf(type, sourceId)
                    }
                    mangaImported += result.newManga
                    chaptersImported += result.newChapters
                    historyRestored += result.history
                    if (result.coverRestored) coversRestored++
                }
                is OneResult.Skip -> skipped += SkippedManga(m.customTitle ?: m.title, result.reason)
            }
        }
        if (mangaImported > 0 || historyRestored > 0) {
            repository.markSyncDataDirty()
            repository.reloadAfterRestore(changedPrefKeys = emptySet())
        }
        MihonImportReport(
            mangaImported = mangaImported,
            chaptersImported = chaptersImported,
            historyRestored = historyRestored,
            skipped = skipped,
            coversRestored = coversRestored,
            mode = mode,
        )
    }

    private sealed interface OneResult {
        data class Ok(
            val newManga: Int,
            val newChapters: Int,
            val history: Int,
            val coverRestored: Boolean = false,
        ) : OneResult

        data class Skip(val reason: String) : OneResult
    }

    private suspend fun importOne(
        m: MihonManga,
        type: SourceId,
        sourceId: String,
        existingIds: Set<String>,
        choice: MihonImportChoice,
        shouldAddToShelf: Boolean,
        progressPolicy: MihonProgressConflictPolicy,
    ): OneResult {
        val adapter = adapterResolver(type) ?: return OneResult.Skip("本地未接入该源")
        val mangaId = mangaIdOf(type, sourceId)
        return try {
            var newManga = 0
            var newChapters = 0
            var coverRestored = false
            val localChapters = if (existingIds.contains(mangaId)) repository.chaptersOf(mangaId) else emptyList()
            if (localChapters.isEmpty()) {
                val fetched = adapter.chapters(sourceId).filterNot { it.navigationOnly }
                if (fetched.isEmpty()) return OneResult.Skip("源站返回空章节列表")
                repository.importFromSource(
                    type = type,
                    manga = SourceManga(
                        sourceId = sourceId,
                        title = choice.pickedTitle ?: m.customTitle ?: m.title,
                        coverUrl = choice.pickedCover ?: m.customThumbnailUrl ?: m.thumbnailUrl,
                        author = m.customAuthor ?: m.author,
                    ),
                    chapters = fetched,
                    addedAt = if (m.dateAdded > 0L) m.dateAdded else System.currentTimeMillis(),
                    inLibrary = shouldAddToShelf,
                )
                newManga = 1
                newChapters = fetched.size
            }

            // 仅在本机尚无自定义封面时回填备份自带图片，避免覆盖用户手工设置的封面。
            m.coverBytes?.let { bytes ->
                if (!CustomCoverStore.has(mangaId) && CustomCoverStore.setFromBytes(mangaId, bytes)) {
                    coverRestored = true
                }
            }

            val now = System.currentTimeMillis()
            if (shouldAddToShelf && m.categoryNames.isNotEmpty()) {
                val categoryIds = m.categoryNames.mapNotNull { catName ->
                    val clean = catName.trim()
                    if (clean.isEmpty()) return@mapNotNull null
                    val existingCat = queries.selectCategoryByName(clean).executeAsOneOrNull()
                    if (existingCat != null) {
                        existingCat.id
                    } else {
                        repository.createCategory(clean).getOrNull()?.id
                    }
                }
                if (categoryIds.isNotEmpty()) {
                    val existingLinks = queries.selectAllMangaCategories().executeAsList()
                        .filter { it.mangaId == mangaId }
                        .map { it.categoryId }
                    repository.setMangaCategories(mangaId, (existingLinks + categoryIds).distinct())
                }
            }

            if (m.customTitle != null || m.customAuthor != null || m.customDescription != null) {
                val existingOverride = queries.selectMangaMetaOverrideByManga(mangaId).executeAsOneOrNull()
                if (existingOverride == null) {
                    repository.saveMangaMetaOverride(
                        mangaId = mangaId,
                        customTitle = m.customTitle,
                        customAuthor = m.customAuthor,
                        customDescription = m.customDescription,
                        customYear = null,
                    )
                }
            }

            val genres = (m.customGenres + m.genres).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (shouldAddToShelf && genres.isNotEmpty()) {
                runCatching {
                    repository.addMangaTagsByNames(mangaId, genres)
                }
            }

            val chapters = repository.chaptersOf(mangaId)
            val names = chapters.map { it.name }
            var history = 0
            var bestChapterId: String? = null
            var bestChapterIndex = Int.MIN_VALUE
            var bestChapterPageCount = 0
            var bestLastPageRead = 0L
            var bestLastReadAt = 0L
            var bestIsUnread = false
            var bestAlreadyCounted = false
            val chaptersToMarkRead = ArrayList<Pair<String, Long>>()
            val chaptersToMarkOpened = ArrayList<Pair<String, Long>>()
            val bookmarksToInsert = ArrayList<Triple<String, String, Long>>()

            for (mc in m.chapters) {
                val idx = matchMihonChapterIndex(mc.chapterNumber, mc.name, names)
                if (idx < 0) continue
                val ch = chapters[idx]
                var markedReadNow = false
                val effectiveReadAt = if (mc.lastReadAt > 0L) mc.lastReadAt else now
                if (mc.read && !ch.read) {
                    chaptersToMarkRead += ch.id to effectiveReadAt
                    history++
                    markedReadNow = true
                }
                if (mc.lastReadAt > 0L && mc.lastReadAt > ch.lastOpenedAt) {
                    chaptersToMarkOpened += ch.id to mc.lastReadAt
                }
                if (mc.bookmark) {
                    bookmarksToInsert += Triple(ch.id, ch.name, mc.lastPageRead.coerceAtLeast(0L))
                }
                if (mc.lastPageRead > 0L) {
                    val candidateUnread = !mc.read
                    val isBetter = bestChapterId == null ||
                        (candidateUnread && !bestIsUnread) ||
                        (
                            candidateUnread == bestIsUnread && (
                                mc.lastReadAt > bestLastReadAt ||
                                    (mc.lastReadAt == bestLastReadAt && ch.index > bestChapterIndex)
                                )
                            )
                    if (isBetter) {
                        bestChapterId = ch.id
                        bestChapterIndex = ch.index
                        bestChapterPageCount = ch.pageCount
                        bestLastPageRead = mc.lastPageRead
                        bestLastReadAt = mc.lastReadAt
                        bestIsUnread = candidateUnread
                        bestAlreadyCounted = markedReadNow
                    }
                }
            }

            var wroteProgress = false
            if (chaptersToMarkRead.isNotEmpty() || chaptersToMarkOpened.isNotEmpty() || bookmarksToInsert.isNotEmpty() || bestChapterId != null) {
                db.transaction {
                    chaptersToMarkRead.forEach { (chId, ts) ->
                        queries.markChapterReadAt(ts, chId)
                        queries.upsertSyncTombstone(LibraryRepository.SYNC_ENTITY_CHAPTER_READ, chId, 1L, ts)
                    }
                    chaptersToMarkOpened.forEach { (chId, ts) ->
                        queries.markChapterOpened(ts, chId)
                    }
                    bookmarksToInsert.forEach { (chId, chName, page) ->
                        val bmId = LibraryRepository.bookmarkTombstoneKey(mangaId, chId, page)
                        val existingBm = queries.selectBookmarkAt(mangaId, chId, page).executeAsOneOrNull()
                        if (existingBm == null) {
                            queries.upsertBookmark(
                                id = bmId,
                                mangaId = mangaId,
                                chapterId = chId,
                                chapterName = chName,
                                page = page,
                                note = "",
                                createdAt = now,
                            )
                            queries.upsertSyncTombstone(LibraryRepository.SYNC_ENTITY_BOOKMARK, bmId, 1L, now)
                        }
                    }
                    if (bestChapterId != null) {
                        val existingProgress = queries.selectProgressByManga(mangaId).executeAsOneOrNull()
                        val shouldWrite = when {
                            existingProgress == null -> true
                            progressPolicy == MihonProgressConflictPolicy.OVERWRITE_EXISTING -> true
                            else -> bestLastReadAt > 0L && bestLastReadAt > existingProgress.updatedAt
                        }
                        if (shouldWrite) {
                            val totalPages = if (bestChapterPageCount > 0) bestChapterPageCount.toLong() else 0L
                            val clampedPage = if (totalPages > 0L) {
                                bestLastPageRead.coerceIn(0L, totalPages - 1L)
                            } else {
                                bestLastPageRead.coerceAtLeast(0L)
                            }
                            val targetUpdatedAt = if (bestLastReadAt > 0L) bestLastReadAt else now
                            queries.upsertProgress(mangaId, bestChapterId, clampedPage, totalPages, targetUpdatedAt)
                            queries.upsertSyncTombstone(LibraryRepository.SYNC_ENTITY_PROGRESS, mangaId, 1L, targetUpdatedAt)
                            wroteProgress = true
                        }
                    }
                }
                if (wroteProgress && !bestAlreadyCounted) history++
            }
            OneResult.Ok(newManga, newChapters, history, coverRestored)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            OneResult.Skip("章节获取失败：${e.message?.take(60) ?: e::class.simpleName}")
        }
    }

    private fun searchableSourceIds(): List<SourceId> {
        var jcefChecked = false
        var jcefReady = false
        return Sources.all()
            .map { it.id }
            .filter { id ->
                val caps = SourceRegistry.capabilitiesOf(id)
                if (!caps.supportsOnlineSearch) return@filter false
                if (!caps.browser.requiresBrowser) return@filter true
                if (!jcefChecked) {
                    jcefReady = runCatching { CefRuntime.isRuntimeInstalled() }.getOrDefault(false)
                    jcefChecked = true
                }
                jcefReady
            }
    }

    private fun filterSearchableTargets(types: List<SourceId>): List<Pair<SourceId, SourceAdapter>> {
        var jcefChecked = false
        var jcefReady = false
        return types.mapNotNull { id ->
            val adapter = adapterResolver(id) ?: return@mapNotNull null
            val caps = SourceRegistry.capabilitiesOf(id)
            if (caps.browser.requiresBrowser) {
                if (!jcefChecked) {
                    jcefReady = runCatching { CefRuntime.isRuntimeInstalled() }.getOrDefault(false)
                    jcefChecked = true
                }
                if (!jcefReady) return@mapNotNull null
            }
            id to adapter
        }
    }

    companion object {
        const val MAX_CONCURRENT_SEARCHES = 4
        const val MIN_AUTO_MATCH_RANK = 500
    }
}
