package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.source.ComicInfoMeta
import app.gamanga.desktop.source.FolderImportMode
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.LocalArchiveContainer
import app.gamanga.desktop.source.LocalMangaSource
import app.gamanga.desktop.source.isSupportedArchivePath
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.ImageCache
import java.awt.Desktop
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.isDirectory
import kotlin.io.path.isHidden
import kotlin.io.path.name

internal data class LocalTransferResult(
    val localMangaId: String,
    val title: String,
    val exportedChapters: Int,
    val skippedChapters: Int = 0,
    val outputDir: Path,
    val deletedDownloads: Boolean,
    val deletedDownloadCount: Int = 0,
)

internal data class LocalRootScanReport(
    val addedCount: Int,
    val updatedCount: Int,
    val missingCount: Int,
)

internal data class LocalTargetSyncOutcome(
    val addedCount: Int = 0,
    val updatedCount: Int = 0,
    val missingHintCount: Int = 0,
    val needsRetry: Boolean = false,
)

/**
 * 本地书库目录管理、增量扫描、根目录迁移及下载转存服务。
 */
internal object LocalLibraryTransfer {

    private const val MARKER_NAME = ".gamanga-local-library"
    private val scanLock = ReentrantLock()

    fun defaultLocalLibraryDir(): Path = Paths.get(
        System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),
        "Gamanga",
        "local-library",
    )

    fun localLibraryRoot(repository: LibraryRepository): Path {
        val saved = repository.getPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { runCatching { Paths.get(it) }.getOrNull() }
        return (saved ?: defaultLocalLibraryDir()).toAbsolutePath().normalize()
    }

    fun managedScanRoots(
        repository: LibraryRepository,
        rootDir: Path = localLibraryRoot(repository),
    ): List<Path> = buildList {
        add(rootDir.toAbsolutePath().normalize())
        repository.smbWatchRoots().forEach { raw ->
            runCatching { Paths.get(raw).toAbsolutePath().normalize() }.getOrNull()?.let(::add)
        }
    }.distinct()

    fun restoreIgnoredAndImport(
        repository: LibraryRepository,
        rawPaths: Collection<String>,
    ): Int {
        if (rawPaths.isEmpty()) return 0
        repository.removeIgnoredLocalPaths(rawPaths)
        var imported = 0
        rawPaths.forEach { raw ->
            val p = runCatching { Paths.get(raw).toAbsolutePath().normalize() }.getOrNull() ?: return@forEach
            if (!Files.exists(p)) return@forEach
            val targets = if (p.isDirectory()) {
                LocalMangaSource.discoverMangaTargets(p, FolderImportMode.AUTO_SMART)
            } else if (isSupportedArchivePath(p)) {
                listOf(p)
            } else {
                emptyList()
            }
            targets.forEach { target ->
                val inspected = runCatching { LocalMangaSource.inspectPath(target) }.getOrNull() ?: return@forEach
                if (inspected.second.isNotEmpty()) {
                    repository.importToLocalLibrary(inspected.first, inspected.second, addToShelf = false)
                    imported++
                }
            }
        }
        return imported
    }

    internal fun isUncPath(path: Path): Boolean =
        path.toAbsolutePath().normalize().toString().startsWith("\\\\")

    private fun isDirectoryReachableWithin(path: Path, timeoutMs: Long): Boolean {
        if (!isUncPath(path)) return runCatching { Files.isDirectory(path) }.getOrDefault(false)
        val future = CompletableFuture.supplyAsync {
            runCatching { Files.isDirectory(path) }.getOrDefault(false)
        }
        return runCatching { future.get(timeoutMs.coerceAtLeast(200L), TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
    }

    fun scanSingleLocalRootIncrementally(
        repository: LibraryRepository,
        localRoot: Path = localLibraryRoot(repository),
    ): LocalRootScanReport = scanLock.withLock {
        val normRoot = localRoot.toAbsolutePath().normalize()
        if (isUncPath(normRoot) || !Files.isDirectory(normRoot)) {
            return@withLock LocalRootScanReport(0, 0, 0)
        }
        val existingItems = repository.localLibraryItemsSnapshot()
        val knownPaths = HashSet<Path>()
        existingItems.forEach { item ->
            LocalMangaSource.decodePathId(item.shelfItem.entry.sourceMangaId)
                ?.toAbsolutePath()
                ?.normalize()
                ?.let { knownPaths.add(it) }
        }
        val ignoreRules = ScanIgnoreRules.fromRepository(repository)
        var added = 0
        val children = runCatching {
            Files.list(normRoot).use { stream -> stream.toList() }
        }.getOrDefault(emptyList())

        children.forEach { raw ->
            val child = raw.toAbsolutePath().normalize()
            if (child.name == MARKER_NAME || child.name.startsWith('.') || runCatching { child.isHidden() }.getOrDefault(false)) {
                return@forEach
            }
            if (repository.isLocalPathIgnored(child) || ignoreRules.isIgnored(normRoot, child)) return@forEach

            val discovered = if (child.isDirectory()) {
                LocalMangaSource.discoverMangaTargets(
                    path = child,
                    mode = FolderImportMode.AUTO_SMART,
                    ignoreRules = ignoreRules,
                    scanRoot = normRoot,
                )
            } else if (isSupportedArchivePath(child)) {
                listOf(child)
            } else {
                emptyList()
            }

            discovered.forEach { targetRaw ->
                val target = targetRaw.toAbsolutePath().normalize()
                if (target in knownPaths || repository.isLocalPathIgnored(target) || ignoreRules.isIgnored(normRoot, target)) return@forEach
                val inspected = runCatching {
                    LocalMangaSource.inspectPath(target, forceRefresh = true, ignoreRules = ignoreRules, scanRoot = normRoot)
                }.getOrNull() ?: return@forEach
                if (inspected.second.isNotEmpty()) {
                    repository.importToLocalLibrary(
                        manga = inspected.first,
                        chapters = inspected.second,
                        addToShelf = false,
                    )
                    knownPaths.add(target)
                    added++
                }
            }
        }

        var updated = 0
        var missing = 0
        existingItems.forEach { item ->
            val path = LocalMangaSource.decodePathId(item.shelfItem.entry.sourceMangaId)
                ?.toAbsolutePath()
                ?.normalize()
                ?: return@forEach
            if (!path.startsWith(normRoot)) return@forEach
            if (!Files.exists(path)) {
                missing++
                return@forEach
            }
            if (!needsDeepRescan(path, item.chapterCount, ignoreRules, normRoot)) {
                return@forEach
            }
            val inspected = runCatching {
                LocalMangaSource.inspectPath(path, forceRefresh = true, ignoreRules = ignoreRules, scanRoot = normRoot)
            }.getOrNull()
            if (inspected != null && inspected.second.isNotEmpty()) {
                repository.importToLocalLibrary(
                    manga = inspected.first,
                    chapters = inspected.second,
                    addToShelf = item.inShelf,
                    addedAt = item.addedAt,
                )
                updated++
            } else {
                missing++
            }
        }

        LocalRootScanReport(addedCount = added, updatedCount = updated, missingCount = missing)
    }

    fun syncTopLevelTarget(
        repository: LibraryRepository,
        localRoot: Path,
        topTarget: Path,
        ignoreRules: ScanIgnoreRules.CompiledRules = ScanIgnoreRules.fromRepository(repository),
    ): LocalTargetSyncOutcome = scanLock.withLock {
        val normRoot = localRoot.toAbsolutePath().normalize()
        val normTarget = topTarget.toAbsolutePath().normalize()
        if (!normTarget.startsWith(normRoot) || normTarget == normRoot) {
            return@withLock LocalTargetSyncOutcome()
        }
        if (normTarget.name == MARKER_NAME || normTarget.name.startsWith('.') || normTarget.name.startsWith(".gamanga-move-")) {
            return@withLock LocalTargetSyncOutcome()
        }

        val existingItems = repository.localLibraryItemsSnapshot()
        val matchedExisting = existingItems.mapNotNull { item ->
            val p = LocalMangaSource.decodePathId(item.shelfItem.entry.sourceMangaId)
                ?.toAbsolutePath()
                ?.normalize()
                ?: return@mapNotNull null
            if (p == normTarget || p.startsWith(normTarget)) item to p else null
        }

        if (!Files.exists(normTarget)) {
            LocalArchiveContainer.clearSolidCacheUnderDir(normTarget)
            return@withLock LocalTargetSyncOutcome(missingHintCount = matchedExisting.size)
        }
        if (runCatching { normTarget.isHidden() }.getOrDefault(false) ||
            repository.isLocalPathIgnored(normTarget) || ignoreRules.isIgnored(normRoot, normTarget)
        ) {
            return@withLock LocalTargetSyncOutcome(missingHintCount = matchedExisting.size)
        }

        LocalArchiveContainer.clearSolidCacheUnderDir(normTarget)

        var updated = 0
        var missingHint = 0
        var needsRetry = false
        val knownPaths = HashSet<Path>()

        matchedExisting.forEach { (item, existingPath) ->
            knownPaths.add(existingPath)
            if (!Files.exists(existingPath)) {
                missingHint++
                return@forEach
            }
            if (Files.isRegularFile(existingPath) && isSupportedArchivePath(existingPath) &&
                !LocalDirectoryWatcherSession.isArchiveReadyForInspect(existingPath)
            ) {
                needsRetry = true
                return@forEach
            }
            if (Files.isDirectory(existingPath) && hasUnreadyArchiveChild(existingPath, normRoot, ignoreRules)) {
                needsRetry = true
            }
            val inspected = runCatching {
                LocalMangaSource.inspectPath(
                    path = existingPath,
                    forceRefresh = true,
                    ignoreRules = ignoreRules,
                    scanRoot = normRoot,
                )
            }.getOrNull()
            if (inspected != null && inspected.second.isNotEmpty()) {
                repository.importToLocalLibrary(
                    manga = inspected.first,
                    chapters = inspected.second,
                    addToShelf = item.inShelf,
                    addedAt = item.addedAt,
                )
                updated++
            } else if (Files.isRegularFile(existingPath) && isSupportedArchivePath(existingPath)) {
                needsRetry = true
            } else {
                missingHint++
            }
        }

        val discovered = if (normTarget in knownPaths) {
            emptyList()
        } else if (normTarget.isDirectory()) {
            if (hasUnreadyArchiveChild(normTarget, normRoot, ignoreRules)) {
                needsRetry = true
            }
            LocalMangaSource.discoverMangaTargets(
                path = normTarget,
                mode = FolderImportMode.AUTO_SMART,
                ignoreRules = ignoreRules,
                scanRoot = normRoot,
            )
        } else if (isSupportedArchivePath(normTarget)) {
            listOf(normTarget)
        } else {
            emptyList()
        }

        var added = 0
        discovered.forEach { raw ->
            val target = raw.toAbsolutePath().normalize()
            if (target in knownPaths || repository.isLocalPathIgnored(target) || ignoreRules.isIgnored(normRoot, target)) {
                return@forEach
            }
            if (Files.isRegularFile(target) && isSupportedArchivePath(target) &&
                !LocalDirectoryWatcherSession.isArchiveReadyForInspect(target)
            ) {
                needsRetry = true
                return@forEach
            }
            val inspected = runCatching {
                LocalMangaSource.inspectPath(
                    path = target,
                    forceRefresh = true,
                    ignoreRules = ignoreRules,
                    scanRoot = normRoot,
                )
            }.getOrNull()
            if (inspected != null && inspected.second.isNotEmpty()) {
                repository.importToLocalLibrary(
                    manga = inspected.first,
                    chapters = inspected.second,
                    addToShelf = false,
                )
                knownPaths.add(target)
                added++
            } else if (Files.isRegularFile(target) && isSupportedArchivePath(target)) {
                needsRetry = true
            }
        }

        if (added > 0 || updated > 0) {
            ImageCache.clearFailedLocal()
        }

        LocalTargetSyncOutcome(
            addedCount = added,
            updatedCount = updated,
            missingHintCount = missingHint,
            needsRetry = needsRetry,
        )
    }

    private fun hasUnreadyArchiveChild(
        dir: Path,
        normRoot: Path,
        ignoreRules: ScanIgnoreRules.CompiledRules,
    ): Boolean {
        if (!Files.isDirectory(dir)) return false
        return runCatching {
            Files.list(dir).use { stream ->
                stream.anyMatch { sub ->
                    !sub.name.startsWith('.') &&
                        !ignoreRules.isIgnored(normRoot, sub) &&
                        Files.isRegularFile(sub) &&
                        isSupportedArchivePath(sub) &&
                        !LocalDirectoryWatcherSession.isArchiveReadyForInspect(sub)
                }
            }
        }.getOrDefault(false)
    }

    fun scanRootIncrementally(
        repository: LibraryRepository,
        rootDir: Path = localLibraryRoot(repository),
        lightweightAuto: Boolean = false,
        smbProbeTimeoutMs: Long = 1_500L,
        includeLocalRoot: Boolean = true,
    ): LocalRootScanReport = scanLock.withLock {
        val normLocalRoot = rootDir.toAbsolutePath().normalize()
        val existingItems = repository.localLibraryItemsSnapshot()
        val knownPaths = HashSet<Path>()
        existingItems.forEach { item ->
            LocalMangaSource.decodePathId(item.shelfItem.entry.sourceMangaId)
                ?.toAbsolutePath()
                ?.normalize()
                ?.let { knownPaths.add(it) }
        }

        // 先扫托管根目录发现新增漫画，避免被远程/大体积已有条目的逐本校验阻塞
        var added = 0
        val scanRoots = managedScanRoots(repository, rootDir).filter { root ->
            includeLocalRoot || root.toAbsolutePath().normalize() != normLocalRoot
        }
        val ignoreRules = ScanIgnoreRules.fromRepository(repository)

        scanRoots.forEach { scanDir ->
            val reachable = if (lightweightAuto) {
                isDirectoryReachableWithin(scanDir, smbProbeTimeoutMs)
            } else {
                Files.isDirectory(scanDir)
            }
            if (!reachable) return@forEach
            val children = runCatching {
                Files.list(scanDir).use { stream -> stream.toList() }
            }.getOrDefault(emptyList())

            children.forEach { raw ->
                val child = raw.toAbsolutePath().normalize()
                if (child.name == MARKER_NAME || child.name.startsWith('.') || runCatching { child.isHidden() }.getOrDefault(false)) {
                    return@forEach
                }
                if (repository.isLocalPathIgnored(child) || ignoreRules.isIgnored(scanDir, child)) return@forEach

                val discovered = if (child.isDirectory()) {
                    LocalMangaSource.discoverMangaTargets(
                        path = child,
                        mode = FolderImportMode.AUTO_SMART,
                        ignoreRules = ignoreRules,
                        scanRoot = scanDir,
                    )
                } else if (isSupportedArchivePath(child)) {
                    listOf(child)
                } else {
                    emptyList()
                }

                discovered.forEach { targetRaw ->
                    val target = targetRaw.toAbsolutePath().normalize()
                    if (target in knownPaths || repository.isLocalPathIgnored(target) || ignoreRules.isIgnored(scanDir, target)) return@forEach
                    val inspected = runCatching {
                        LocalMangaSource.inspectPath(target, ignoreRules = ignoreRules, scanRoot = scanDir)
                    }.getOrNull() ?: return@forEach
                    if (inspected.second.isNotEmpty()) {
                        repository.importToLocalLibrary(
                            manga = inspected.first,
                            chapters = inspected.second,
                            addToShelf = false,
                        )
                        knownPaths.add(target)
                        added++
                    }
                }
            }
        }

        // 再对已有条目做轻量校验：仅缺失章节数或顶层章节数量变化时才做全量重扫
        var updated = 0
        var missing = 0
        existingItems.forEach { item ->
            val path = LocalMangaSource.decodePathId(item.shelfItem.entry.sourceMangaId)
                ?.toAbsolutePath()
                ?.normalize()
            if (path == null) {
                missing++
                return@forEach
            }
            if (!includeLocalRoot && path.startsWith(normLocalRoot)) return@forEach
            // 自动轻量扫描不逐本探测 SMB 远端条目，避免休眠/离线 NAS 拖慢开窗
            if (lightweightAuto && isUncPath(path)) return@forEach
            if (!Files.exists(path)) {
                missing++
                return@forEach
            }
            val matchedRoot = scanRoots.firstOrNull { root ->
                val nr = root.toAbsolutePath().normalize()
                path.startsWith(nr)
            }
            if (!needsDeepRescan(path, item.chapterCount, ignoreRules, matchedRoot)) {
                return@forEach
            }
            val inspected = runCatching {
                LocalMangaSource.inspectPath(path, ignoreRules = ignoreRules, scanRoot = matchedRoot)
            }.getOrNull()
            if (inspected != null && inspected.second.isNotEmpty()) {
                repository.importToLocalLibrary(
                    manga = inspected.first,
                    chapters = inspected.second,
                    addToShelf = item.inShelf,
                    addedAt = item.addedAt,
                )
                updated++
            } else {
                missing++
            }
        }

        LocalRootScanReport(addedCount = added, updatedCount = updated, missingCount = missing)
    }

    private fun needsDeepRescan(
        path: Path,
        recordedChapters: Int,
        ignoreRules: ScanIgnoreRules.CompiledRules = ScanIgnoreRules.defaultCompiled(),
        scanRoot: Path? = null,
    ): Boolean {
        if (recordedChapters <= 0) return true
        if (!Files.isDirectory(path)) return false
        val effectiveRoot = scanRoot?.toAbsolutePath()?.normalize() ?: path
        val childContainerCount = runCatching {
            Files.list(path).use { stream ->
                stream.filter { sub ->
                    !sub.name.startsWith('.') &&
                        !ignoreRules.isIgnored(effectiveRoot, sub) &&
                        (Files.isDirectory(sub) || isSupportedArchivePath(sub))
                }.count().toInt()
            }
        }.getOrNull() ?: return true
        return childContainerCount > 0 && childContainerCount != recordedChapters
    }

    /**
     * 安全将本机漫画原文件/目录移入系统回收站（拒绝 UNC 网络路径、盘符根目录与系统公共目录）。
     */
    fun canMoveOriginalToTrash(path: Path?): Boolean {
        if (path == null) return false
        val norm = path.toAbsolutePath().normalize()
        val raw = norm.toString()
        if (raw.startsWith("\\\\")) return false
        if (norm.nameCount < 2 || norm.isDangerousLocalLibraryRoot()) return false
        return runCatching {
            Files.exists(norm) &&
                Desktop.isDesktopSupported() &&
                Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH)
        }.getOrDefault(false)
    }

    fun moveLocalOriginalToTrash(path: Path): Result<Boolean> = runCatching {
        val norm = path.toAbsolutePath().normalize()
        require(!norm.toString().startsWith("\\\\")) { "网络共享路径不支持移入本机回收站" }
        require(norm.nameCount >= 2 && !norm.isDangerousLocalLibraryRoot()) {
            "安全保护已拒绝删除高风险路径：$norm"
        }
        require(Files.exists(norm)) { "原文件不存在：$norm" }
        check(Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH)) {
            "当前系统环境不支持移入回收站"
        }
        LocalArchiveContainer.clearSolidCacheForPath(norm)
        LocalLibraryWatcher.suppressPath(norm, ttlMs = 3_000L)
        val moved = Desktop.getDesktop().moveToTrash(norm.toFile())
        check(moved) { "系统拒绝将该文件移入回收站（可能正被占用）" }
        AppLog.i("LocalLibrary", "moved original to trash: ${norm.fileName}")
        true
    }

    @Synchronized
    fun relocateLocalLibraryRoot(
        repository: LibraryRepository,
        newRoot: Path,
    ): Result<Int> = runCatching {
        val oldPath = localLibraryRoot(repository)
        val newPath = newRoot.toAbsolutePath().normalize()
        if (newPath == oldPath) return@runCatching 0
        require(!newPath.startsWith(oldPath) && !oldPath.startsWith(newPath)) {
            "新旧书库浏览器目录不能互相包含"
        }
        require(!newPath.isDangerousLocalLibraryRoot()) {
            "已拒绝：${newPath} 是系统或个人公共根目录，不能作为书库浏览器位置"
        }

        Files.createDirectories(newPath)

        val oldChildren = if (Files.isDirectory(oldPath)) {
            runCatching { Files.list(oldPath).use { s -> s.toList() } }.getOrDefault(emptyList())
                .filter { p ->
                    val name = p.fileName.toString()
                    name != MARKER_NAME && !name.startsWith(".gamanga-move-")
                }
        } else {
            emptyList()
        }

        oldChildren.forEach { child ->
            val target = newPath.resolve(child.fileName.toString())
            require(!Files.exists(target)) {
                "目标目录已存在同名项「${child.fileName}」，请选择其他空目录"
            }
        }

        val movedPairs = mutableListOf<Pair<Path, Path>>()
        val relocatedDbRecords = mutableListOf<Pair<String, Path>>()
        var staging: Path? = null
        val published = mutableListOf<Path>()
        LocalLibraryWatcher.runPausedForRelocate(repository) {
        try {
            // CONSTRAINT: 迁库前主动释放所有打开的归档与 PDF 句柄，避免 Windows 锁文件导致旧目录删除失败。
            LocalArchiveContainer.clearAllHandles()
            if (oldChildren.isNotEmpty()) {
                val stage = Files.createTempDirectory(newPath, ".gamanga-move-")
                staging = stage
                oldChildren.forEach { child ->
                    val stageTarget = stage.resolve(child.fileName.toString())
                    if (child.isDirectory()) {
                        check(child.toFile().copyRecursively(stageTarget.toFile(), overwrite = false)) {
                            "复制失败：${child.fileName}"
                        }
                    } else {
                        Files.copy(child, stageTarget)
                    }
                }
                oldChildren.forEach { child ->
                    val stageTarget = stage.resolve(child.fileName.toString())
                    val finalTarget = newPath.resolve(child.fileName.toString())
                    Files.move(stageTarget, finalTarget)
                    published.add(finalTarget)
                    movedPairs.add(child.toAbsolutePath().normalize() to finalTarget.toAbsolutePath().normalize())
                }
            }

            val marker = newPath.resolve(MARKER_NAME)
            if (!Files.exists(marker)) {
                Files.writeString(marker, "Gamanga local library root\n", StandardCharsets.UTF_8)
            }

            var migratedCount = 0
            val snapshotItems = repository.localLibraryItemsSnapshot()
            snapshotItems.forEach { item ->
                val oldItemPath = LocalMangaSource.decodePathId(item.shelfItem.entry.sourceMangaId)
                    ?.toAbsolutePath()
                    ?.normalize() ?: return@forEach
                if (oldItemPath.startsWith(oldPath)) {
                    val rel = oldPath.relativize(oldItemPath)
                    val newItemPath = newPath.resolve(rel).normalize()
                    if (Files.exists(newItemPath)) {
                        val newLocalId = repository.relocateLocalManga(item.shelfItem.entry.id, newItemPath).getOrThrow()
                        relocatedDbRecords.add(newLocalId to oldItemPath)
                        migratedCount++
                    }
                }
            }

            repository.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, newPath.toString())
            LocalArchiveContainer.clearAllHandles()
            movedPairs.forEach { (oldSrc, _) ->
                val ok = runCatching { oldSrc.toFile().deleteRecursively() }.getOrDefault(false)
                if (!ok && Files.exists(oldSrc)) {
                    AppLog.w("LocalLibrary", "relocate cleanup could not delete old path: $oldSrc")
                }
            }
            runCatching { Files.deleteIfExists(oldPath.resolve(MARKER_NAME)) }
            AppLog.i("LocalLibrary", "relocated root from $oldPath to $newPath ($migratedCount book(s))")
            migratedCount
        } catch (e: Throwable) {
            // CONSTRAINT: 中途失败时必须先将已提交的新路径 DB 记录反向回滚到旧路径，再清理新目录文件，避免产生悬空死链。
            relocatedDbRecords.asReversed().forEach { (newLocalId, oldItemPath) ->
                runCatching { repository.relocateLocalManga(newLocalId, oldItemPath) }
                    .onFailure { rbErr -> AppLog.e("LocalLibrary", "rollback relocate failed for $newLocalId", rbErr) }
            }
            published.forEach { runCatching { it.toFile().deleteRecursively() } }
            throw e
        } finally {
            staging?.let { runCatching { it.toFile().deleteRecursively() } }
        }
        }
    }

    fun transferDownloadedToLocalLibrary(
        repository: LibraryRepository,
        downloadManager: DownloadManager,
        mangaId: String,
        mangaTitle: String,
        author: String?,
        coverUrl: String?,
        removeOriginalDownloads: Boolean,
        targetRoot: Path = localLibraryRoot(repository),
    ): Result<LocalTransferResult> = runCatching {
        val dbChapters = repository.chaptersOf(mangaId)
        val orderBySourceId = dbChapters.associate {
            LibraryRepository.sourceChapterIdOf(it.id) to it.index
        }
        val readSourceIds = dbChapters
            .filter { it.read }
            .map { LibraryRepository.sourceChapterIdOf(it.id) }
            .toSet()

        val completedTasks = downloadManager.tasks.value.values
            .filter { it.mangaId == mangaId && it.status == DownloadStatus.COMPLETED }
            .sortedWith(
                compareBy<DownloadTask> { orderBySourceId[it.chapterId] ?: Int.MAX_VALUE }
                    .thenBy { it.createdAt }
            )

        val chapterInputs = completedTasks.mapNotNull { task ->
            val dir = downloadManager.completedChapterDir(task.id) ?: return@mapNotNull null
            CbzExportChapterInput(
                taskId = task.id,
                sourceChapterId = task.chapterId,
                chapterName = task.chapterName,
                chapterDir = dir,
                expectedPageCount = task.pageCount.coerceAtLeast(0),
                taskUpdatedAt = task.updatedAt,
            )
        }
        val missingDirChapters = (completedTasks.size - chapterInputs.size).coerceAtLeast(0)
        require(chapterInputs.isNotEmpty()) { "《$mangaTitle》暂无已下载完成的章节" }

        val sourceLabel = DownloadManager.sourceTypeOf(mangaId)?.let(::sourceNameOf)
        val batch = CbzExporter.exportMangaChaptersToCbzDirectory(
            mangaTitle = mangaTitle,
            author = author,
            chapters = chapterInputs,
            targetParentDir = targetRoot,
            sourceLabel = sourceLabel,
            originId = mangaId,
        ).getOrThrow()

        LocalLibraryWatcher.suppressPath(batch.outputDir, ttlMs = 4_000L)

        val comicInfoPath = batch.outputDir.resolve("ComicInfo.xml")
        if (!Files.exists(comicInfoPath)) {
            val xml = buildComicInfoXml(
                ComicInfoMeta(series = mangaTitle, writer = author),
                pageCount = 0,
            )
            Files.writeString(comicInfoPath, xml, StandardCharsets.UTF_8)
        }

        copyCoverIfMissing(mangaId, coverUrl, batch.outputDir)

        val inspected = LocalMangaSource.inspectPath(batch.outputDir)
            ?: error("导出后的目录未能识别为有效本地漫画")
        val (localManga, localChapters) = inspected
        val localMangaId = repository.importToLocalLibrary(
            manga = localManga.copy(
                title = mangaTitle.ifBlank { localManga.title },
                author = author ?: localManga.author,
            ),
            chapters = localChapters,
            addToShelf = false,
        )

        // CONSTRAINT: 仅按成功导出清单与精确 CBZ 路径 ID 对齐章节与清理原任务，
        // 禁止按序号兜底错配同名/缺章，也禁止整本删除未成功或新入队的下载任务。
        val localChaptersById = localChapters.associateBy { it.id }
        val srcToTargetChapterId = mutableMapOf<String, String>()
        val verifiedForDeletion = mutableListOf<Pair<String, Long>>()
        batch.items.forEach { outcome ->
            val outFile = outcome.outputFile
            if (!outcome.success || outFile == null) return@forEach
            val encodedId = LocalMangaSource.encodeArchiveChapterId(outFile.toAbsolutePath().normalize())
            val stem = outFile.fileName.toString().substringBeforeLast('.')
            val matched = localChaptersById[encodedId]
                ?: localChapters.firstOrNull { ch -> ch.name == stem }
            if (matched != null) {
                srcToTargetChapterId[outcome.sourceChapterId] = "$localMangaId#${matched.id}"
                if (outcome.sourceChapterId in readSourceIds) {
                    repository.setChapterRead(
                        chapterId = "$localMangaId#${matched.id}",
                        read = true,
                        name = matched.name,
                        chapterIndex = matched.index,
                    )
                }
                val pageCountOk = outcome.expectedPageCount <= 0 || matched.pageCount == outcome.expectedPageCount
                if (pageCountOk) {
                    verifiedForDeletion += outcome.taskId to outcome.taskUpdatedAt
                }
            }
        }

        repository.progressOf(mangaId)?.let { prev ->
            val prevSrcChId = LibraryRepository.sourceChapterIdOf(prev.chapterId)
            val targetChapterId = srcToTargetChapterId[prevSrcChId]
            if (targetChapterId != null) {
                repository.saveProgress(
                    ReadingProgress(
                        mangaId = localMangaId,
                        chapterId = targetChapterId,
                        page = prev.page,
                        totalPages = prev.totalPages,
                    )
                )
            }
        }

        val deletedCount = if (removeOriginalDownloads && verifiedForDeletion.isNotEmpty()) {
            downloadManager.deleteVerifiedCompletedTasks(verifiedForDeletion)
        } else {
            0
        }

        LocalTransferResult(
            localMangaId = localMangaId,
            title = mangaTitle,
            exportedChapters = batch.exportedCount,
            skippedChapters = batch.skippedCount + missingDirChapters,
            outputDir = batch.outputDir,
            deletedDownloads = deletedCount > 0,
            deletedDownloadCount = deletedCount,
        )
    }

    private fun Path.isDangerousLocalLibraryRoot(): Boolean = isDangerousUserOrSystemRoot()

    private fun copyCoverIfMissing(mangaId: String, coverUrl: String?, outDir: Path) {
        val hasExistingCover = runCatching {
            Files.list(outDir).use { stream ->
                stream.anyMatch {
                    Files.isRegularFile(it) &&
                        it.fileName.toString().substringBeforeLast('.').equals("cover", ignoreCase = true)
                }
            }
        }.getOrDefault(false)
        if (hasExistingCover) return

        val customPath = CustomCoverStore.localPath(mangaId)?.let(::File)?.takeIf { it.isFile }
        if (customPath != null) {
            val ext = customPath.extension.lowercase().ifBlank { "jpg" }
            runCatching {
                Files.copy(customPath.toPath(), outDir.resolve("cover.$ext"), StandardCopyOption.REPLACE_EXISTING)
            }
            return
        }

        val cached = CoverCache.localUri(coverUrl)
        if (cached != null && cached.startsWith("file:", ignoreCase = true)) {
            val file = runCatching { File(URI(cached)) }.getOrNull()?.takeIf { it.isFile }
            if (file != null) {
                val ext = detectImageExtension(file)
                runCatching {
                    Files.copy(file.toPath(), outDir.resolve("cover.$ext"), StandardCopyOption.REPLACE_EXISTING)
                }
                return
            }
        }

        if (!coverUrl.isNullOrBlank() && (coverUrl.startsWith("http://") || coverUrl.startsWith("https://"))) {
            val bytes = runCatching { kotlinx.coroutines.runBlocking { Http.getBytes(coverUrl) } }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) {
                val ext = detectImageExtension(bytes)
                runCatching { Files.write(outDir.resolve("cover.$ext"), bytes) }
            }
        }
    }

    internal fun detectImageExtension(file: File): String {
        val rawExt = file.extension.lowercase()
        if (rawExt in setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")) return rawExt
        val header = runCatching {
            Files.newInputStream(file.toPath()).use { s ->
                val buf = ByteArray(16)
                val n = s.read(buf)
                if (n > 0) buf.copyOf(n) else ByteArray(0)
            }
        }.getOrDefault(ByteArray(0))
        return detectImageExtension(header)
    }

    internal fun detectImageExtension(header: ByteArray): String {
        if (header.size >= 3 &&
            header[0] == 0xFF.toByte() &&
            header[1] == 0xD8.toByte() &&
            header[2] == 0xFF.toByte()
        ) {
            return "jpg"
        }
        if (header.size >= 8 &&
            header[0] == 0x89.toByte() &&
            header[1] == 0x50.toByte() &&
            header[2] == 0x4E.toByte() &&
            header[3] == 0x47.toByte()
        ) {
            return "png"
        }
        if (header.size >= 12 &&
            header[0] == 'R'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == 'F'.code.toByte() &&
            header[8] == 'W'.code.toByte() &&
            header[9] == 'E'.code.toByte() &&
            header[10] == 'B'.code.toByte() &&
            header[11] == 'P'.code.toByte()
        ) {
            return "webp"
        }
        if (header.size >= 4 &&
            header[0] == 'G'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == '8'.code.toByte()
        ) {
            return "gif"
        }
        if (header.size >= 2 && header[0] == 'B'.code.toByte() && header[1] == 'M'.code.toByte()) {
            return "bmp"
        }
        return "jpg"
    }
}

/**
 * 判断路径是否为系统盘根目录、Windows/Program Files、用户主目录、常见个人 Shell 目录或 Gamanga 数据根目录，
 * 防止下载缓存或本地书库根目录与系统/个人文件混住导致误清理。
 */
internal fun Path.isDangerousUserOrSystemRoot(): Boolean {
    val p = toAbsolutePath().normalize()
    if (p.parent == null || p.nameCount == 0) return true
    val home = runCatching { Paths.get(System.getProperty("user.home")).toAbsolutePath().normalize() }
        .getOrNull()
    val shell = listOf("Desktop", "Documents", "Downloads", "Pictures", "Videos", "Music", "OneDrive")
    // 系统目录自身及其任意子目录均视为高危路径（读取环境变量避免硬编码 C 盘）
    val systemTrees = buildList {
        val sysRoot = System.getenv("SystemRoot")?.takeIf { it.isNotBlank() } ?: "C:\\Windows"
        val progFiles = System.getenv("ProgramFiles")?.takeIf { it.isNotBlank() } ?: "C:\\Program Files"
        val progFiles86 = System.getenv("ProgramFiles(x86)")?.takeIf { it.isNotBlank() } ?: "C:\\Program Files (x86)"
        val progData = System.getenv("ProgramData")?.takeIf { it.isNotBlank() } ?: "C:\\ProgramData"
        add(Paths.get(sysRoot))
        add(Paths.get(progFiles))
        add(Paths.get(progFiles86))
        add(Paths.get(progData))
        add(Paths.get("C:\\Windows"))
        add(Paths.get("C:\\Program Files"))
        add(Paths.get("C:\\Program Files (x86)"))
    }.map { it.toAbsolutePath().normalize() }
    if (systemTrees.any { p.startsWith(it) }) return true

    val exactBad = buildList {
        if (home != null) {
            add(home)
            shell.forEach { add(home.resolve(it)) }
        }
        System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }?.let { add(Paths.get(it, "Gamanga")) }
        System.getenv("APPDATA")?.takeIf { it.isNotBlank() }?.let { add(Paths.get(it, "Gamanga")) }
    }.map { it.toAbsolutePath().normalize() }
    return exactBad.any { p == it }
}
