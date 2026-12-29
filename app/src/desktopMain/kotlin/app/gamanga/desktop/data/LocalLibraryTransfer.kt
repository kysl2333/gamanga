package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.SafeFileOps
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.source.ComicInfoMeta
import app.gamanga.desktop.source.FolderImportMode
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.LocalArchiveContainer
import app.gamanga.desktop.source.LocalMangaSource
import app.gamanga.desktop.source.NativeArchiveBridge
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.isSupportedArchivePath
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.ImageCache
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.withPermit
import java.awt.Desktop
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Base64
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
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
    val skippedUnreadyCount: Int = 0,
)

internal data class LocalTargetSyncOutcome(
    val addedCount: Int = 0,
    val updatedCount: Int = 0,
    val missingHintCount: Int = 0,
    val needsRetry: Boolean = false,
)

internal data class StagedLocalImport(
    val targetPath: Path,
    val manga: SourceManga,
    val chapters: List<SourceChapter>,
    val addToShelf: Boolean,
    val addedAt: Long? = null,
    val fingerprint: String? = null,
    val countAsAdded: Boolean = false,
    val countAsUpdated: Boolean = false,
)

internal data class StagedLocalRootReconcile(
    val normRoot: Path,
    val imports: List<StagedLocalImport> = emptyList(),
    val fingerprintUpdates: Map<Path, String> = emptyMap(),
    val missingHintCount: Int = 0,
    val retryTopTargets: Set<Path> = emptySet(),
    val clearSolidCachePaths: Set<Path> = emptySet(),
)

/**
 * 本地书库目录管理、增量扫描、根目录迁移及下载转存服务。
 */
internal object LocalLibraryTransfer {

    private const val MARKER_NAME = ".gamanga-local-library"
    private const val PREF_LOCAL_PATH_FINGERPRINTS = "local.library.pathFingerprints"
    private const val MAX_PERSISTED_FINGERPRINTS = 5_000
    private val scanLock = ReentrantLock()
    private val repoFingerprintLock = Any()
    private val repoFingerprints = WeakHashMap<LibraryRepository, ConcurrentHashMap<Path, String>>()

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
    ): List<Path> = listOf(rootDir.toAbsolutePath().normalize())
    // CONSTRAINT: smbWatchRoots 仅用于文件选择器快捷入口与会话租约保活，严禁纳入自动扫描根列表以免全盘误导非漫画文件。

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

    private fun fingerprintMapFor(repository: LibraryRepository): ConcurrentHashMap<Path, String> {
        synchronized(repoFingerprintLock) {
            repoFingerprints[repository]?.let { return it }
        }
        val loaded = ConcurrentHashMap<Path, String>()
        val raw = runCatching { repository.getPref(PREF_LOCAL_PATH_FINGERPRINTS) }.getOrNull().orEmpty()
        if (raw.isNotBlank()) {
            raw.lineSequence().forEach { line ->
                val sep = line.indexOf('\t')
                if (sep <= 0 || sep >= line.length - 1) return@forEach
                val decodedPath = runCatching {
                    val bytes = Base64.getUrlDecoder().decode(line.substring(0, sep))
                    Paths.get(String(bytes, StandardCharsets.UTF_8)).toAbsolutePath().normalize()
                }.getOrNull() ?: return@forEach
                val fp = line.substring(sep + 1).trim()
                if (fp.isNotEmpty()) {
                    loaded[decodedPath] = fp
                }
            }
        }
        synchronized(repoFingerprintLock) {
            return repoFingerprints.getOrPut(repository) { loaded }
        }
    }

    private fun persistFingerprints(repository: LibraryRepository, map: Map<Path, String>) {
        if (map.isEmpty()) return
        val encoded = map.entries.asSequence()
            .take(MAX_PERSISTED_FINGERPRINTS)
            .map { (path, fp) ->
                val key = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(path.toAbsolutePath().normalize().toString().toByteArray(StandardCharsets.UTF_8))
                "$key\t$fp"
            }
            .joinToString("\n")
        runCatching { repository.setPref(PREF_LOCAL_PATH_FINGERPRINTS, encoded) }
    }

    internal fun topLevelChildUnder(normRoot: Path, path: Path): Path? {
        val norm = path.toAbsolutePath().normalize()
        if (!norm.startsWith(normRoot) || norm == normRoot) return null
        val rel = normRoot.relativize(norm)
        if (rel.nameCount == 0) return null
        return normRoot.resolve(rel.getName(0)).toAbsolutePath().normalize()
    }

    internal fun computePathFingerprint(
        path: Path,
        ignoreRules: ScanIgnoreRules.CompiledRules = ScanIgnoreRules.defaultCompiled(),
        scanRoot: Path? = null,
    ): String? {
        val norm = path.toAbsolutePath().normalize()
        if (NativeArchiveBridge.hasScannerSymbols() && ignoreRules.isNativeFastPathCompatible) {
            val nativeRes = NativeArchiveBridge.scanDirectoryTree(
                rootPath = norm,
                mode = "fingerprint",
                ignoreGlobs = ignoreRules.nativeSegmentGlobs,
            )
            val fp = nativeRes?.fingerprint
            if (!fp.isNullOrBlank()) return fp
        }
        val attrs = runCatching { Files.readAttributes(norm, BasicFileAttributes::class.java) }.getOrNull()
            ?: return null
        val fileKey = attrs.fileKey()?.toString().orEmpty()
        if (!attrs.isDirectory) {
            return "F|${attrs.size()}|${attrs.lastModifiedTime().toMillis()}|$fileKey"
        }
        val effectiveRoot = scanRoot?.toAbsolutePath()?.normalize() ?: norm
        val md = MessageDigest.getInstance("SHA-256")
        fun feed(part: String) {
            md.update(part.toByteArray(StandardCharsets.UTF_8))
            md.update(0.toByte())
        }
        feed("R|$fileKey")
        val children = runCatching {
            Files.list(norm).use { stream -> stream.toList() }
        }.getOrDefault(emptyList())
            .filter { sub ->
                !sub.name.startsWith('.') &&
                    !runCatching { sub.isHidden() }.getOrDefault(false) &&
                    !ignoreRules.isIgnored(effectiveRoot, sub)
            }
            .sortedBy { it.name }

        var containerCount = 0
        children.forEach { child ->
            val cAttrs = runCatching { Files.readAttributes(child, BasicFileAttributes::class.java) }.getOrNull()
                ?: return@forEach
            val isContainer = cAttrs.isDirectory || isSupportedArchivePath(child)
            if (isContainer) containerCount++
            if (cAttrs.isDirectory) {
                feed("CD|${child.name}|${cAttrs.fileKey()?.toString().orEmpty()}")
                val grandChildren = runCatching {
                    Files.list(child).use { stream -> stream.toList() }
                }.getOrDefault(emptyList())
                    .filter { sub ->
                        !sub.name.startsWith('.') &&
                            !runCatching { sub.isHidden() }.getOrDefault(false) &&
                            !ignoreRules.isIgnored(effectiveRoot, sub)
                    }
                    .sortedBy { it.name }
                grandChildren.forEach { sub ->
                    val sAttrs = runCatching { Files.readAttributes(sub, BasicFileAttributes::class.java) }.getOrNull()
                        ?: return@forEach
                    if (sAttrs.isDirectory) {
                        feed("GD|${sub.name}|${sAttrs.fileKey()?.toString().orEmpty()}")
                    } else {
                        feed("GF|${sub.name}|${sAttrs.size()}|${sAttrs.lastModifiedTime().toMillis()}|${sAttrs.fileKey()?.toString().orEmpty()}")
                    }
                }
            } else {
                feed("CF|${child.name}|${cAttrs.size()}|${cAttrs.lastModifiedTime().toMillis()}|${cAttrs.fileKey()?.toString().orEmpty()}")
            }
        }
        val hex = md.digest().take(16).joinToString("") { "%02x".format(it) }
        return "D|$containerCount|${children.size}|$hex"
    }

    private fun hasMeaningfulLibraryChange(
        repository: LibraryRepository,
        item: LibraryRepository.LocalLibraryItem,
        manga: SourceManga,
        chapters: List<SourceChapter>,
    ): Boolean {
        if (item.chapterCount != chapters.size) return true
        if (item.shelfItem.entry.title != manga.title) return true
        if (item.shelfItem.entry.coverUrl != manga.coverUrl) return true
        val existingChapters = repository.chaptersOf(item.shelfItem.entry.id)
        if (existingChapters.size != chapters.size) return true
        for (i in chapters.indices) {
            val prev = existingChapters[i]
            val next = chapters[i]
            if (LibraryRepository.sourceChapterIdOf(prev.id) != next.id ||
                prev.name != next.name ||
                prev.pageCount != next.pageCount
            ) {
                return true
            }
        }
        return false
    }

    internal fun prepareSingleLocalRootReconcile(
        repository: LibraryRepository,
        localRoot: Path = localLibraryRoot(repository),
        ignoreRules: ScanIgnoreRules.CompiledRules = ScanIgnoreRules.fromRepository(repository),
        isSuppressed: (Path) -> Boolean = { false },
        shouldContinue: () -> Boolean = { true },
    ): StagedLocalRootReconcile? {
        val normRoot = localRoot.toAbsolutePath().normalize()
        if (isUncPath(normRoot) || !Files.isDirectory(normRoot)) {
            return StagedLocalRootReconcile(normRoot = normRoot)
        }
        if (!shouldContinue()) return null

        val existingItems = repository.localLibraryItemsSnapshot()
        val fpCache = fingerprintMapFor(repository)
        val knownPaths = HashSet<Path>()
        existingItems.forEach { item ->
            LocalMangaSource.decodePathId(item.shelfItem.entry.sourceMangaId)
                ?.toAbsolutePath()
                ?.normalize()
                ?.let { knownPaths.add(it) }
        }

        val imports = mutableListOf<StagedLocalImport>()
        val fpUpdates = LinkedHashMap<Path, String>()
        val retryTopTargets = LinkedHashSet<Path>()
        val clearCachePaths = LinkedHashSet<Path>()

        val nativeRootScan = if (NativeArchiveBridge.hasScannerSymbols() && ignoreRules.isNativeFastPathCompatible) {
            NativeArchiveBridge.scanDirectoryTree(
                rootPath = normRoot,
                mode = "root",
                ignoreNames = listOf(MARKER_NAME),
                ignoreGlobs = ignoreRules.nativeSegmentGlobs,
            )
        } else {
            null
        }
        val prefetchedFingerprints = LinkedHashMap<Path, String>()
        val children: List<Path> = if (nativeRootScan?.entries != null) {
            nativeRootScan.entries.mapNotNull { entry ->
                val p = runCatching { Paths.get(entry.path).toAbsolutePath().normalize() }.getOrNull()
                    ?: return@mapNotNull null
                entry.fingerprint?.takeIf { it.isNotBlank() }?.let { prefetchedFingerprints[p] = it }
                p
            }
        } else {
            runCatching {
                Files.list(normRoot).use { stream -> stream.toList() }
            }.getOrDefault(emptyList())
        }

        val pendingTargets = mutableListOf<Triple<Path, Path, String?>>()
        children.forEach { raw ->
            if (!shouldContinue()) return null
            val child = raw.toAbsolutePath().normalize()
            if (child.name == MARKER_NAME || child.name.startsWith('.') || child.name.startsWith(".gamanga-move-") ||
                runCatching { child.isHidden() }.getOrDefault(false)
            ) {
                return@forEach
            }
            if (isSuppressed(child) || repository.isLocalPathIgnored(child) || ignoreRules.isIgnored(normRoot, child)) {
                return@forEach
            }

            if (child.isDirectory() && hasUnreadyArchiveChild(child, normRoot, ignoreRules)) {
                retryTopTargets.add(child)
            }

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
                if (!shouldContinue()) return null
                val target = targetRaw.toAbsolutePath().normalize()
                if (target in knownPaths || isSuppressed(target) ||
                    repository.isLocalPathIgnored(target) || ignoreRules.isIgnored(normRoot, target)
                ) {
                    return@forEach
                }
                val topTarget = topLevelChildUnder(normRoot, target) ?: child
                if (Files.isRegularFile(target) && isSupportedArchivePath(target) &&
                    !LocalDirectoryWatcherSession.isArchiveReadyForInspect(target)
                ) {
                    retryTopTargets.add(topTarget)
                    return@forEach
                }
                if (Files.isDirectory(target) && hasUnreadyArchiveChild(target, normRoot, ignoreRules)) {
                    retryTopTargets.add(topTarget)
                }
                val fp = prefetchedFingerprints[target] ?: computePathFingerprint(target, ignoreRules, normRoot)
                knownPaths.add(target)
                pendingTargets.add(Triple(target, topTarget, fp))
            }
        }
        val inspectResults: List<Pair<app.gamanga.desktop.source.SourceManga, List<app.gamanga.desktop.source.SourceChapter>>?> =
            if (pendingTargets.size >= 3) {
                val workers = minOf(pendingTargets.size, (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 6))
                val out = arrayOfNulls<Pair<app.gamanga.desktop.source.SourceManga, List<app.gamanga.desktop.source.SourceChapter>>>(pendingTargets.size)
                val sem = kotlinx.coroutines.sync.Semaphore(workers)
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.coroutineScope {
                        pendingTargets.mapIndexed { idx, (target, _, _) ->
                            async(kotlinx.coroutines.Dispatchers.IO) {
                                sem.withPermit {
                                    if (!shouldContinue()) return@withPermit
                                    out[idx] = runCatching {
                                        LocalMangaSource.inspectPath(target, forceRefresh = true, ignoreRules = ignoreRules, scanRoot = normRoot)
                                    }.getOrNull()
                                }
                            }
                        }.awaitAll()
                    }
                }
                if (Thread.currentThread().isInterrupted || !shouldContinue()) return null
                out.toList()
            } else {
                pendingTargets.map { (target, _, _) ->
                    if (!shouldContinue()) return null
                    runCatching {
                        LocalMangaSource.inspectPath(target, forceRefresh = true, ignoreRules = ignoreRules, scanRoot = normRoot)
                    }.getOrNull()
                }
            }
        if (!shouldContinue()) return null
        pendingTargets.forEachIndexed { idx, (target, topTarget, fp) ->
            val inspected = inspectResults[idx]
            if (inspected != null && inspected.second.isNotEmpty()) {
                imports.add(
                    StagedLocalImport(
                        targetPath = target,
                        manga = inspected.first,
                        chapters = inspected.second,
                        addToShelf = false,
                        addedAt = null,
                        fingerprint = fp,
                        countAsAdded = true,
                    )
                )
            } else if (Files.isRegularFile(target) && isSupportedArchivePath(target)) {
                retryTopTargets.add(topTarget)
            }
        }

        var missing = 0
        existingItems.forEach { item ->
            if (!shouldContinue()) return null
            val path = LocalMangaSource.decodePathId(item.shelfItem.entry.sourceMangaId)
                ?.toAbsolutePath()
                ?.normalize()
                ?: return@forEach
            if (!path.startsWith(normRoot)) return@forEach
            val topTarget = topLevelChildUnder(normRoot, path)
            if (isSuppressed(path) || (topTarget != null && isSuppressed(topTarget))) return@forEach
            if (!Files.exists(path)) {
                missing++
                return@forEach
            }
            val prevFp = fpCache[path]
            val currentFp = prefetchedFingerprints[path] ?: computePathFingerprint(path, ignoreRules, normRoot)
            if (!needsDeepRescan(path, item.chapterCount, ignoreRules, normRoot, prevFp, currentFp)) {
                if (prevFp == null && currentFp != null) {
                    fpUpdates[path] = currentFp
                }
                return@forEach
            }
            if (Files.isRegularFile(path) && isSupportedArchivePath(path) &&
                !LocalDirectoryWatcherSession.isArchiveReadyForInspect(path)
            ) {
                topTarget?.let { retryTopTargets.add(it) }
                return@forEach
            }
            if (Files.isDirectory(path) && hasUnreadyArchiveChild(path, normRoot, ignoreRules)) {
                topTarget?.let { retryTopTargets.add(it) }
            }
            val inspected = runCatching {
                LocalMangaSource.inspectPath(path, forceRefresh = true, ignoreRules = ignoreRules, scanRoot = normRoot)
            }.getOrNull()
            if (inspected != null && inspected.second.isNotEmpty()) {
                val fingerprintChanged = prevFp != null && currentFp != null && prevFp != currentFp
                val meaningfulChange = fingerprintChanged ||
                    hasMeaningfulLibraryChange(repository, item, inspected.first, inspected.second)
                if (meaningfulChange) {
                    clearCachePaths.add(path)
                    imports.add(
                        StagedLocalImport(
                            targetPath = path,
                            manga = inspected.first,
                            chapters = inspected.second,
                            addToShelf = item.inShelf,
                            addedAt = item.addedAt,
                            fingerprint = currentFp,
                            countAsUpdated = true,
                        )
                    )
                } else if (currentFp != null) {
                    fpUpdates[path] = currentFp
                }
            } else if (Files.isRegularFile(path) && isSupportedArchivePath(path)) {
                topTarget?.let { retryTopTargets.add(it) }
            } else {
                missing++
            }
        }

        if (!shouldContinue()) return null
        return StagedLocalRootReconcile(
            normRoot = normRoot,
            imports = imports,
            fingerprintUpdates = fpUpdates,
            missingHintCount = missing,
            retryTopTargets = retryTopTargets,
            clearSolidCachePaths = clearCachePaths,
        )
    }

    internal fun prepareTopLevelTargetSync(
        repository: LibraryRepository,
        localRoot: Path,
        topTarget: Path,
        ignoreRules: ScanIgnoreRules.CompiledRules = ScanIgnoreRules.fromRepository(repository),
        isSuppressed: (Path) -> Boolean = { false },
        shouldContinue: () -> Boolean = { true },
    ): StagedLocalRootReconcile? {
        val normRoot = localRoot.toAbsolutePath().normalize()
        val normTarget = topTarget.toAbsolutePath().normalize()
        if (!normTarget.startsWith(normRoot) || normTarget == normRoot) {
            return StagedLocalRootReconcile(normRoot = normRoot)
        }
        if (normTarget.name == MARKER_NAME || normTarget.name.startsWith('.') || normTarget.name.startsWith(".gamanga-move-")) {
            return StagedLocalRootReconcile(normRoot = normRoot)
        }
        if (isSuppressed(normTarget) || !shouldContinue()) return null

        val existingItems = repository.localLibraryItemsSnapshot()
        val matchedExisting = existingItems.mapNotNull { item ->
            val p = LocalMangaSource.decodePathId(item.shelfItem.entry.sourceMangaId)
                ?.toAbsolutePath()
                ?.normalize()
                ?: return@mapNotNull null
            if (p == normTarget || p.startsWith(normTarget)) item to p else null
        }

        if (!Files.exists(normTarget)) {
            return StagedLocalRootReconcile(
                normRoot = normRoot,
                missingHintCount = matchedExisting.size,
                clearSolidCachePaths = setOf(normTarget),
            )
        }
        if (runCatching { normTarget.isHidden() }.getOrDefault(false) ||
            repository.isLocalPathIgnored(normTarget) || ignoreRules.isIgnored(normRoot, normTarget)
        ) {
            return StagedLocalRootReconcile(
                normRoot = normRoot,
                missingHintCount = matchedExisting.size,
            )
        }

        val imports = mutableListOf<StagedLocalImport>()
        val retryTopTargets = LinkedHashSet<Path>()
        val clearCachePaths = LinkedHashSet<Path>().apply { add(normTarget) }
        var missingHint = 0
        val knownPaths = HashSet<Path>()

        matchedExisting.forEach { (item, existingPath) ->
            if (!shouldContinue()) return null
            knownPaths.add(existingPath)
            if (!Files.exists(existingPath)) {
                missingHint++
                return@forEach
            }
            if (Files.isRegularFile(existingPath) && isSupportedArchivePath(existingPath) &&
                !LocalDirectoryWatcherSession.isArchiveReadyForInspect(existingPath)
            ) {
                retryTopTargets.add(normTarget)
                return@forEach
            }
            if (Files.isDirectory(existingPath) && hasUnreadyArchiveChild(existingPath, normRoot, ignoreRules)) {
                retryTopTargets.add(normTarget)
            }
            val currentFp = computePathFingerprint(existingPath, ignoreRules, normRoot)
            val inspected = runCatching {
                LocalMangaSource.inspectPath(
                    path = existingPath,
                    forceRefresh = true,
                    ignoreRules = ignoreRules,
                    scanRoot = normRoot,
                )
            }.getOrNull()
            if (inspected != null && inspected.second.isNotEmpty()) {
                imports.add(
                    StagedLocalImport(
                        targetPath = existingPath,
                        manga = inspected.first,
                        chapters = inspected.second,
                        addToShelf = item.inShelf,
                        addedAt = item.addedAt,
                        fingerprint = currentFp,
                        countAsUpdated = true,
                    )
                )
            } else if (Files.isRegularFile(existingPath) && isSupportedArchivePath(existingPath)) {
                retryTopTargets.add(normTarget)
            } else {
                missingHint++
            }
        }

        val discovered = if (normTarget in knownPaths) {
            emptyList()
        } else if (normTarget.isDirectory()) {
            if (hasUnreadyArchiveChild(normTarget, normRoot, ignoreRules)) {
                retryTopTargets.add(normTarget)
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

        discovered.forEach { raw ->
            if (!shouldContinue()) return null
            val target = raw.toAbsolutePath().normalize()
            if (target in knownPaths || isSuppressed(target) ||
                repository.isLocalPathIgnored(target) || ignoreRules.isIgnored(normRoot, target)
            ) {
                return@forEach
            }
            if (Files.isRegularFile(target) && isSupportedArchivePath(target) &&
                !LocalDirectoryWatcherSession.isArchiveReadyForInspect(target)
            ) {
                retryTopTargets.add(normTarget)
                return@forEach
            }
            val currentFp = computePathFingerprint(target, ignoreRules, normRoot)
            val inspected = runCatching {
                LocalMangaSource.inspectPath(
                    path = target,
                    forceRefresh = true,
                    ignoreRules = ignoreRules,
                    scanRoot = normRoot,
                )
            }.getOrNull()
            if (inspected != null && inspected.second.isNotEmpty()) {
                imports.add(
                    StagedLocalImport(
                        targetPath = target,
                        manga = inspected.first,
                        chapters = inspected.second,
                        addToShelf = false,
                        addedAt = null,
                        fingerprint = currentFp,
                        countAsAdded = true,
                    )
                )
                knownPaths.add(target)
            } else if (Files.isRegularFile(target) && isSupportedArchivePath(target)) {
                retryTopTargets.add(normTarget)
            }
        }

        if (!shouldContinue()) return null
        return StagedLocalRootReconcile(
            normRoot = normRoot,
            imports = imports,
            missingHintCount = missingHint,
            retryTopTargets = retryTopTargets,
            clearSolidCachePaths = clearCachePaths,
        )
    }

    internal fun commitStagedLocalReconcile(
        repository: LibraryRepository,
        staged: StagedLocalRootReconcile,
        canCommit: () -> Boolean = { true },
    ): LocalTargetSyncOutcome? = scanLock.withLock {
        if (!canCommit()) return@withLock null
        staged.clearSolidCachePaths.forEach { p ->
            LocalArchiveContainer.clearSolidCacheUnderDir(p)
        }
        val fpCache = fingerprintMapFor(repository)
        var added = 0
        var updated = 0
        var fpDirty = false

        for (imp in staged.imports) {
            if (!canCommit()) return@withLock null
            if (imp.addedAt != null) {
                repository.importToLocalLibrary(
                    manga = imp.manga,
                    chapters = imp.chapters,
                    addToShelf = imp.addToShelf,
                    addedAt = imp.addedAt,
                )
            } else {
                repository.importToLocalLibrary(
                    manga = imp.manga,
                    chapters = imp.chapters,
                    addToShelf = imp.addToShelf,
                )
            }
            imp.fingerprint?.let { fp ->
                if (fpCache.put(imp.targetPath, fp) != fp) fpDirty = true
            }
            if (imp.countAsAdded) added++
            if (imp.countAsUpdated) updated++
        }

        staged.fingerprintUpdates.forEach { (path, fp) ->
            if (fpCache.put(path, fp) != fp) fpDirty = true
        }
        if (fpDirty && canCommit()) {
            persistFingerprints(repository, fpCache)
        }
        if (added > 0 || updated > 0) {
            ImageCache.clearFailedLocal()
        }
        LocalTargetSyncOutcome(
            addedCount = added,
            updatedCount = updated,
            missingHintCount = staged.missingHintCount,
            needsRetry = staged.retryTopTargets.isNotEmpty(),
        )
    }

    fun scanSingleLocalRootIncrementally(
        repository: LibraryRepository,
        localRoot: Path = localLibraryRoot(repository),
    ): LocalRootScanReport {
        val staged = prepareSingleLocalRootReconcile(repository, localRoot)
            ?: return LocalRootScanReport(0, 0, 0)
        val outcome = commitStagedLocalReconcile(repository, staged)
            ?: return LocalRootScanReport(0, 0, 0)
        return LocalRootScanReport(
            addedCount = outcome.addedCount,
            updatedCount = outcome.updatedCount,
            missingCount = outcome.missingHintCount,
            skippedUnreadyCount = staged.retryTopTargets.size,
        )
    }

    fun syncTopLevelTarget(
        repository: LibraryRepository,
        localRoot: Path,
        topTarget: Path,
        ignoreRules: ScanIgnoreRules.CompiledRules = ScanIgnoreRules.fromRepository(repository),
    ): LocalTargetSyncOutcome {
        val staged = prepareTopLevelTargetSync(repository, localRoot, topTarget, ignoreRules)
            ?: return LocalTargetSyncOutcome()
        return commitStagedLocalReconcile(repository, staged) ?: LocalTargetSyncOutcome()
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

    /**
     * 统一增量扫描入口：本地托管根复用 [prepareSingleLocalRootReconcile] + [commitStagedLocalReconcile]
     * （享受 Win32 `FindFirstFileExW` + `blake3` 加速、传输中归档自动跳过与无阻塞扫描），
     * 仅对根外历史导入条目做补充增量校验。
     */
    fun scanRootIncrementally(
        repository: LibraryRepository,
        rootDir: Path = localLibraryRoot(repository),
        lightweightAuto: Boolean = false,
        smbProbeTimeoutMs: Long = 1_500L,
        includeLocalRoot: Boolean = true,
    ): LocalRootScanReport {
        val normLocalRoot = rootDir.toAbsolutePath().normalize()
        val ignoreRules = ScanIgnoreRules.fromRepository(repository)
        var added = 0
        var updated = 0
        var missing = 0
        var skippedUnready = 0

        if (includeLocalRoot) {
            val reachable = if (lightweightAuto) {
                isDirectoryReachableWithin(normLocalRoot, smbProbeTimeoutMs)
            } else {
                Files.isDirectory(normLocalRoot)
            }
            if (reachable) {
                val staged = prepareSingleLocalRootReconcile(
                    repository = repository,
                    localRoot = normLocalRoot,
                    ignoreRules = ignoreRules,
                )
                if (staged != null) {
                    skippedUnready += staged.retryTopTargets.size
                    val outcome = commitStagedLocalReconcile(repository, staged)
                    if (outcome != null) {
                        added += outcome.addedCount
                        updated += outcome.updatedCount
                        missing += outcome.missingHintCount
                    }
                }
            }
        }

        // 仅补充校验不在托管本地根目录内的已有本地/SMB 条目（耗时 I/O 在锁外执行，提交短持 scanLock）。
        val externalItems = repository.localLibraryItemsSnapshot().filter { item ->
            val srcId = item.shelfItem.entry.sourceMangaId
            if (app.gamanga.desktop.source.WebDavLibrarySource.isWebDavMangaId(srcId) ||
                LocalAggregateStore.isAggregateSourceId(srcId)
            ) {
                return@filter false
            }
            val p = LocalMangaSource.decodePathId(srcId)?.toAbsolutePath()?.normalize()
                ?: return@filter true
            !p.startsWith(normLocalRoot)
        }
        if (externalItems.isNotEmpty()) {
            val fpCache = fingerprintMapFor(repository)
            var fpDirty = false
            externalItems.forEach { item ->
                val path = LocalMangaSource.decodePathId(item.shelfItem.entry.sourceMangaId)
                    ?.toAbsolutePath()
                    ?.normalize()
                if (path == null) {
                    missing++
                    return@forEach
                }
                if (lightweightAuto && isUncPath(path)) return@forEach
                if (!Files.exists(path)) {
                    missing++
                    return@forEach
                }
                if (Files.isRegularFile(path) && isSupportedArchivePath(path) &&
                    !LocalDirectoryWatcherSession.isArchiveReadyForInspect(path)
                ) {
                    skippedUnready++
                    return@forEach
                }
                val prevFp = if (!isUncPath(path)) fpCache[path] else null
                val currentFp = if (!isUncPath(path)) computePathFingerprint(path, ignoreRules, null) else null
                if (!needsDeepRescan(path, item.chapterCount, ignoreRules, null, prevFp, currentFp)) {
                    if (prevFp == null && currentFp != null && fpCache.put(path, currentFp) != currentFp) {
                        fpDirty = true
                    }
                    return@forEach
                }
                val inspected = runCatching {
                    LocalMangaSource.inspectPath(path, forceRefresh = true, ignoreRules = ignoreRules, scanRoot = null)
                }.getOrNull()
                if (inspected != null && inspected.second.isNotEmpty()) {
                    val fingerprintChanged = prevFp != null && currentFp != null && prevFp != currentFp
                    val meaningfulChange = fingerprintChanged ||
                        hasMeaningfulLibraryChange(repository, item, inspected.first, inspected.second)
                    if (meaningfulChange) {
                        scanLock.withLock {
                            LocalArchiveContainer.clearSolidCacheUnderDir(path)
                            repository.importToLocalLibrary(
                                manga = inspected.first,
                                chapters = inspected.second,
                                addToShelf = item.inShelf,
                                addedAt = item.addedAt,
                            )
                        }
                        updated++
                    }
                    if (currentFp != null && fpCache.put(path, currentFp) != currentFp) fpDirty = true
                } else {
                    missing++
                }
            }
            if (fpDirty) {
                scanLock.withLock { persistFingerprints(repository, fpCache) }
            }
        }

        return LocalRootScanReport(
            addedCount = added,
            updatedCount = updated,
            missingCount = missing,
            skippedUnreadyCount = skippedUnready,
        )
    }

    internal fun needsDeepRescan(
        path: Path,
        recordedChapters: Int,
        ignoreRules: ScanIgnoreRules.CompiledRules = ScanIgnoreRules.defaultCompiled(),
        scanRoot: Path? = null,
        previousFingerprint: String? = null,
        currentFingerprint: String? = null,
    ): Boolean {
        if (recordedChapters <= 0) return true
        if (previousFingerprint != null && currentFingerprint != null) {
            if (previousFingerprint != currentFingerprint) return true
            if (currentFingerprint.startsWith("B3|")) {
                val containerCount = currentFingerprint.split('|').getOrNull(1)?.toIntOrNull()
                if (containerCount != null) {
                    return containerCount > 0 && containerCount != recordedChapters
                }
            }
        } else if (previousFingerprint == null && currentFingerprint != null) {
            return true
        }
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
        // CONSTRAINT: 严禁把符号链接或 Windows NTFS 目录联结作为迁库源/目标根，防止迁移或清理穿透到库外目录。
        require(!SafeFileOps.isLinkOrJunction(newPath)) {
            "已拒绝：目标目录是符号链接或目录联结，不能作为书库浏览器位置"
        }
        require(!SafeFileOps.isLinkOrJunction(oldPath)) {
            "已拒绝：当前书库根目录是符号链接或目录联结，请先手工迁移后再更改路径"
        }

        Files.createDirectories(newPath)

        val oldChildren = if (Files.isDirectory(oldPath, LinkOption.NOFOLLOW_LINKS)) {
            runCatching { Files.list(oldPath).use { s -> s.toList() } }.getOrDefault(emptyList())
                .filter { p ->
                    val name = p.fileName.toString()
                    name != MARKER_NAME && !name.startsWith(".gamanga-move-")
                }
        } else {
            emptyList()
        }

        oldChildren.forEach { child ->
            require(!SafeFileOps.isLinkOrJunction(child)) {
                "已拒绝：书库目录内包含符号链接或目录联结「${child.fileName}」，请先手工移除后再迁移"
            }
            val target = newPath.resolve(child.fileName.toString())
            require(!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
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
                    if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                        check(SafeFileOps.copyTreeSafelyNoFollow(child, stageTarget)) {
                            "复制失败：${child.fileName}（请检查是否包含符号链接、目录联结或文件占用）"
                        }
                    } else {
                        Files.copy(child, stageTarget, LinkOption.NOFOLLOW_LINKS)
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
                val ok = runCatching {
                    SafeFileOps.deleteTreeSafelyNoFollow(oldSrc, boundaryRoot = oldPath)
                }.getOrDefault(false)
                if (!ok && Files.exists(oldSrc, LinkOption.NOFOLLOW_LINKS)) {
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
            published.forEach {
                runCatching { SafeFileOps.deleteTreeSafelyNoFollow(it, boundaryRoot = newPath) }
            }
            throw e
        } finally {
            staging?.let {
                runCatching { SafeFileOps.deleteTreeSafelyNoFollow(it, boundaryRoot = newPath) }
            }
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
