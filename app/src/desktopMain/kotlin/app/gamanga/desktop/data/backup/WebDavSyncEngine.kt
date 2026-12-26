package app.gamanga.desktop.data.backup

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.WebDavClient
import app.gamanga.desktop.data.WebDavDownloadResult
import app.gamanga.desktop.data.WebDavEntry
import app.gamanga.desktop.data.WebDavPutResult
import app.gamanga.desktop.data.WebDavPutStatus
import app.gamanga.desktop.data.joinRelativePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Path
import kotlin.math.abs
import kotlin.random.Random

/**
 * WebDAV 覆盖式备份与双向合并同步状态机。
 *
 * CONSTRAINT: 严格使用同端点互斥锁串行化操作，优先走原子 `PUT .tmp -> MOVE`，
 * 仅在服务端明确不支持 `MOVE`（405/501）时回退条件 `PUT`，防止半成品覆盖云端主槽。
 */
internal class WebDavSyncEngine(
    private val repository: LibraryRepository,
    private val dbFilePath: Path?,
    private val captureLocalSnapshot: () -> BackupSnapshot,
    private val applySnapshotToDatabase: (
        snapshot: BackupSnapshot,
        skipDeviceLocalPrefs: Boolean,
        applyDeletions: Boolean,
        markDirty: Boolean,
        preserveLocalDiskPrefs: Boolean,
    ) -> RestoreReport,
    private val resolveLocalModifiedAt: () -> Long,
    private val encodeArchive: (BackupSnapshot) -> ByteArray,
    private val readArchiveJson: (ByteArray) -> String?,
    private val onSyncSucceeded: (Long) -> Unit,
) {
    suspend fun backupToWebDav(
        client: WebDavClient,
        keep: Int = BackupManager.DEFAULT_KEEP,
        force: Boolean = false,
        localModifiedAt: Long = resolveLocalModifiedAt(),
    ): WebDavBackupReport = client.withEndpointLock {
        repository.flushAsyncWrites()
        val genBefore = repository.currentSyncGeneration()
        val bytes = withContext(Dispatchers.IO) { encodeArchive(captureLocalSnapshot()) }
        client.ensureDir(client.dir)
        // CONSTRAINT: PROPFIND 异常绝不能静默降级为空目录，否则会绕过防反向备份并覆盖销毁云端最新快照。
        val entries = client.list()
        val remoteLatest = entries.firstOrNull { it.name == BackupManager.LATEST_BACKUP_NAME }
        val remoteAt = parseHttpDate(remoteLatest?.lastModified)

        if (backupDecision(localModifiedAt, remoteAt, force) == BackupDecision.RefuseRemoteNewer) {
            throw BackupRemoteNewerException(remoteAt ?: 0L, localModifiedAt)
        }

        // CONSTRAINT: 覆盖前仅用 COPY 保留 prev，禁止先 MOVE 清空主槽，确保上传失败或取消时主槽仍可读。
        if (remoteLatest != null) {
            val copiedToPrev = suspendRunCatching {
                client.copy(
                    joinRelativePath(client.dir, BackupManager.LATEST_BACKUP_NAME),
                    joinRelativePath(client.dir, BackupManager.PREV_BACKUP_NAME),
                )
            }.getOrDefault(false)
            if (!copiedToPrev) AppLog.w("WebDav", "服务器不支持 COPY，本次不保留 prev 版本")
        }

        val putResult = client.uploadAtomic(
            path = joinRelativePath(client.dir, BackupManager.LATEST_BACKUP_NAME),
            bytes = bytes,
            ifMatch = if (!force && remoteLatest != null) remoteLatest.etag else null,
            ifNoneMatch = if (!force && remoteLatest == null) "*" else null,
        )
        when (putResult.status) {
            WebDavPutStatus.SUCCESS -> Unit
            WebDavPutStatus.PRECONDITION_FAILED ->
                throw BackupUploadException("云端备份在上传前已被其他设备更新（HTTP 412），请先执行双向同步或重试")
            WebDavPutStatus.REJECTED ->
                throw BackupUploadException(webDavPutErrorMessage(putResult.statusCode, "上传"))
        }

        val legacy = entries.map { it.name }
            .filter { it.startsWith("gamanga_") && it.endsWith(".zip") }
        val deleted = ArrayList<String>()
        if (legacy.size > keep) {
            legacy.sortedDescending().drop(keep).forEach { old ->
                val removed = suspendRunCatching { client.delete(joinRelativePath(client.dir, old)) }.getOrDefault(false)
                if (removed) deleted += old
            }
        }
        AppLog.i(
            "WebDav",
            "覆盖式备份完成：${bytes.size} 字节 · 本地 $localModifiedAt · 云端旧 ${remoteAt ?: "无"}" +
                if (deleted.isEmpty()) "" else " · 清理旧备份 ${deleted.size} 份",
        )
        if (repository.currentSyncGeneration() == genBefore) {
            onSyncSucceeded(genBefore)
        }
        WebDavBackupReport(BackupManager.LATEST_BACKUP_NAME, bytes.size.toLong(), deleted)
    }

    suspend fun syncWithWebDav(client: WebDavClient): WebDavSyncReport = client.withEndpointLock {
        repository.flushAsyncWrites()
        val genBefore = repository.currentSyncGeneration()
        val report = syncWithTransportUnlocked(client.asSyncTransport())
        if (repository.currentSyncGeneration() == genBefore) {
            onSyncSucceeded(genBefore)
        }
        report
    }

    suspend fun syncWithTransport(transport: BackupManager.WebDavSyncTransport): WebDavSyncReport =
        WebDavClient.endpointMutexFor(transport.endpointKey()).withLock {
            repository.flushAsyncWrites()
            val genBefore = repository.currentSyncGeneration()
            val report = syncWithTransportUnlocked(transport)
            if (repository.currentSyncGeneration() == genBefore) {
                onSyncSucceeded(genBefore)
            }
            report
        }

    private suspend fun syncWithTransportUnlocked(transport: BackupManager.WebDavSyncTransport): WebDavSyncReport =
        withContext(Dispatchers.IO) {
            var lastConflictEtag: String? = null
            var lastConflictSha256: String? = null
            for (attempt in 0..BackupManager.MAX_SYNC_CONFLICT_RETRIES) {
                currentCoroutineContext().ensureActive()
                if (attempt == 0) {
                    transport.ensureBackupDir()
                }
                // CONSTRAINT: 列目录失败必须 fail-fast 中止同步，禁止误判云端为空而用本机数据覆盖云端。
                val entries = transport.listBackups()
                val remoteEntry = entries.firstOrNull { it.name == BackupManager.LATEST_BACKUP_NAME }
                val hasPrevBackup = entries.any { it.name == BackupManager.PREV_BACKUP_NAME }
                val localSnapshot = captureLocalSnapshot()

                if (remoteEntry == null) {
                    if (hasPrevBackup) {
                        throw BackupFormatException(
                            "云端主备份（${BackupManager.LATEST_BACKUP_NAME}）缺失但存在上一版备份（${BackupManager.PREV_BACKUP_NAME}），已中止同步以防覆盖云端数据；请在 WebDAV 目录核对或手动恢复上一版",
                        )
                    }
                    val zip = encodeArchive(localSnapshot)
                    val putResult = transport.uploadBackupConditional(
                        fileName = BackupManager.LATEST_BACKUP_NAME,
                        bytes = zip,
                        ifNoneMatch = "*",
                    )
                    when (putResult.status) {
                        WebDavPutStatus.SUCCESS -> {
                            return@withContext WebDavSyncReport(
                                remoteExisted = false,
                                uploadedMerged = true,
                                totalMangaCount = localSnapshot.manga.size,
                                stats = BackupMergeStats(
                                    addedLocalMangaCount = 0,
                                    addedRemoteMangaCount = localSnapshot.manga.size,
                                    updatedLocalProgressCount = 0,
                                    updatedRemoteProgressCount = localSnapshot.progress.size,
                                    newlyReadChaptersCount = 0,
                                    mergedCategoryCount = localSnapshot.categories.size,
                                    mergedBookmarkCount = localSnapshot.bookmarks.size,
                                ),
                            )
                        }
                        WebDavPutStatus.PRECONDITION_FAILED -> {
                            if (attempt < BackupManager.MAX_SYNC_CONFLICT_RETRIES) {
                                AppLog.w("WebDav", "首次同步命中 412 冲突，重拉重合并（第 ${attempt + 1} 次）")
                                backoffOnConflict(attempt)
                                continue
                            }
                            throw BackupUploadException("云端主备份并发写入冲突过多（HTTP 412），请稍后重试")
                        }
                        WebDavPutStatus.REJECTED ->
                            throw BackupUploadException(webDavPutErrorMessage(putResult.statusCode, "首次同步上传"))
                    }
                }

                val remoteDownload = transport.downloadBackupWithMeta(BackupManager.LATEST_BACKUP_NAME)
                val expectedEtag = remoteDownload.etag ?: remoteEntry.etag
                val remoteSha256 = sha256Hex(remoteDownload.bytes)
                val mergeNowMs = resolveSkewSafeTimestamp(remoteDownload.serverDateEpochMs)
                val remoteSnapshot = try {
                    val remoteJson = readArchiveJson(remoteDownload.bytes)
                        ?: throw BackupFormatException("云端备份损坏：缺少 ${BackupManager.ENTRY_NAME}")
                    parseBackupSnapshotJson(remoteJson)
                } catch (e: BackupFormatException) {
                    val prevHint = if (hasPrevBackup) {
                        "；检测到上一版备份 ${BackupManager.PREV_BACKUP_NAME} 仍完整保留，请从 WebDAV 手动下载上一版恢复"
                    } else {
                        ""
                    }
                    throw BackupFormatException("云端主备份已损坏或校验失败：${e.message}$prevHint")
                }

                val cleanRemote = remoteSnapshot.withoutLocalDiskData()
                val remoteHadLocalDisk = cleanRemote !== remoteSnapshot
                val compatibility = BackupCompatibility.evaluateSnapshot(cleanRemote)
                val mergeResult = mergeBackupSnapshots(localSnapshot, cleanRemote, nowMs = mergeNowMs)
                val shouldPushRemote = mergeResult.needsRemotePush || remoteHadLocalDisk

                if (mergeResult.needsLocalApply) {
                    dbFilePath?.let { dbPath ->
                        GamangaDatabaseFactory.preserveAutoBackupBeforeRestore(dbPath, keep = 5)
                    }
                    applySnapshotToDatabase(
                        mergeResult.merged,
                        true,
                        true,
                        false,
                        true,
                    )
                }

                if (shouldPushRemote) {
                    // CONSTRAINT: 优先 COPY 保留 prev；服务器不支持 COPY 时直接上传已下载的远端字节为 prev，绝不 MOVE 清空主槽。
                    val copiedPrev = suspendRunCatching {
                        transport.backupPrev(BackupManager.LATEST_BACKUP_NAME, BackupManager.PREV_BACKUP_NAME)
                    }.getOrDefault(false)
                    if (!copiedPrev) {
                        suspendRunCatching {
                            transport.uploadBackup(BackupManager.PREV_BACKUP_NAME, remoteDownload.bytes)
                        }
                    }
                    val mergedZip = encodeArchive(mergeResult.merged)
                    val isRepeatedFalse412 = lastConflictEtag != null &&
                        lastConflictEtag == expectedEtag &&
                        lastConflictSha256 == remoteSha256
                    val putResult = if (isRepeatedFalse412) {
                        AppLog.w("WebDav", "远端内容与 ETag 未变化却持续返回 412，降级为无条件原子写入")
                        transport.uploadBackupConditional(
                            fileName = BackupManager.LATEST_BACKUP_NAME,
                            bytes = mergedZip,
                            ifMatch = null,
                            ifNoneMatch = null,
                        )
                    } else {
                        transport.uploadBackupConditional(
                            fileName = BackupManager.LATEST_BACKUP_NAME,
                            bytes = mergedZip,
                            ifMatch = expectedEtag,
                        )
                    }
                    when (putResult.status) {
                        WebDavPutStatus.SUCCESS -> {
                            lastConflictEtag = null
                            lastConflictSha256 = null
                        }
                        WebDavPutStatus.PRECONDITION_FAILED -> {
                            lastConflictEtag = expectedEtag
                            lastConflictSha256 = remoteSha256
                            if (attempt < BackupManager.MAX_SYNC_CONFLICT_RETRIES) {
                                AppLog.w("WebDav", "同步回推命中 412 冲突，重拉重合并（第 ${attempt + 1} 次）")
                                backoffOnConflict(attempt)
                                continue
                            }
                            throw BackupUploadException("云端主备份并发写入冲突过多（HTTP 412），请稍后重试")
                        }
                        WebDavPutStatus.REJECTED ->
                            throw BackupUploadException(webDavPutErrorMessage(putResult.statusCode, "同步回推上传"))
                    }
                }

                AppLog.i(
                    "WebDav",
                    "双向同步完成：本地+${mergeResult.stats.addedLocalMangaCount}本/" +
                        "更新进度${mergeResult.stats.updatedLocalProgressCount}本，云端+${mergeResult.stats.addedRemoteMangaCount}本/" +
                        "回推=$shouldPushRemote",
                )
                return@withContext WebDavSyncReport(
                    remoteExisted = true,
                    uploadedMerged = shouldPushRemote,
                    totalMangaCount = mergeResult.merged.manga.size,
                    stats = mergeResult.stats,
                    compatibility = compatibility,
                )
            }
            throw BackupUploadException("云端主备份并发写入冲突过多（HTTP 412），请稍后重试")
        }

    private suspend fun backoffOnConflict(attempt: Int) {
        val base = 150L * (attempt + 1)
        val jitter = Random.nextLong(0L, 300L)
        delay(base + jitter)
    }

    internal fun resolveSkewSafeTimestamp(serverDateEpochMs: Long?, localNowMs: Long = System.currentTimeMillis()): Long {
        if (serverDateEpochMs == null || serverDateEpochMs <= 0L) return localNowMs
        val skewMs = abs(serverDateEpochMs - localNowMs)
        if (skewMs > CLOCK_SKEW_WARN_THRESHOLD_MS) {
            AppLog.w(
                "WebDav",
                "检测到本地与云端时钟偏差约 ${skewMs / 1000}s，已按服务端时间钳制同步合并基准时间戳",
            )
            return serverDateEpochMs
        }
        return localNowMs
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            hex.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
        }
        return hex.toString()
    }

    private fun webDavPutErrorMessage(statusCode: Int, action: String): String = when (statusCode) {
        405, 501 -> "$action 失败：服务器不支持所需的 WebDAV 写入能力（HTTP $statusCode）"
        401, 403 -> "$action 失败：账号鉴权或目录权限不足（HTTP $statusCode）"
        else -> "$action 被服务器拒绝（HTTP $statusCode）"
    }

    private fun WebDavClient.asSyncTransport(): BackupManager.WebDavSyncTransport {
        val c = this
        return object : BackupManager.WebDavSyncTransport {
            override fun endpointKey(): String = c.normalizedEndpointKey()
            override suspend fun ensureBackupDir(): Boolean = c.ensureDir(c.dir)
            override suspend fun listBackups(): List<WebDavEntry> = c.list()
            override suspend fun downloadBackup(fileName: String): ByteArray =
                c.download(joinRelativePath(c.dir, fileName))
            override suspend fun downloadBackupWithMeta(fileName: String): WebDavDownloadResult =
                c.downloadWithMeta(joinRelativePath(c.dir, fileName))
            override suspend fun backupPrev(latestName: String, prevName: String): Boolean =
                c.copy(joinRelativePath(c.dir, latestName), joinRelativePath(c.dir, prevName))
            override suspend fun uploadBackup(fileName: String, bytes: ByteArray): Boolean =
                c.upload(joinRelativePath(c.dir, fileName), bytes)
            override suspend fun uploadBackupConditional(
                fileName: String,
                bytes: ByteArray,
                ifMatch: String?,
                ifNoneMatch: String?,
            ): WebDavPutResult =
                c.uploadAtomic(
                    path = joinRelativePath(c.dir, fileName),
                    bytes = bytes,
                    ifMatch = ifMatch,
                    ifNoneMatch = ifNoneMatch,
                )
        }
    }

    companion object {
        const val CLOCK_SKEW_WARN_THRESHOLD_MS = 5L * 60L * 1000L
        private const val HEX_CHARS = "0123456789abcdef"
    }
}
