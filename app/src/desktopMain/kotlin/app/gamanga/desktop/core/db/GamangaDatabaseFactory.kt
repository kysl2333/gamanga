package app.gamanga.desktop.core.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.db.GamangaDatabase
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Properties

/**
 * 数据库损坏或结构无法无损自修复时抛出的显式恢复异常。
 *
 * CONSTRAINT: 绝不能在无法无损修复时静默 DROP 全库，必须保全原库与 WAL 副本后显式暴露恢复路径。
 */
class DatabaseRecoveryRequiredException(
    val dbFile: Path,
    val backupPath: Path?,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * SQLDelight 驱动工厂（desktop）。
 *
 * 库文件落在 `%LOCALAPPDATA%\Gamanga\gamanga.db`（Windows 惯例，
 * 与 Suwayomi 的 `AppData\Local\Tachidesk` 一致——各自的本地数据互不干扰）。
 * 老版本（Mihon Desktop/mihon.db）首次启动时自动搬到新位置，不丢数据。
 *
 * 启动引导 = **保全优先，幂等自修复，绝不静默清库**：
 * 1. 先检查文件头合法性；遇到缺表/缺列或版本迁移前先保全原库与 WAL/SHM 副本。
 * 2. 按 `PRAGMA user_version` 跑迁移梯子（[STEPS]）；若迁移后仍缺表/缺列，再执行一次全量幂等补表/补列自修复。
 * 3. 仍无法满足必需表和必要列时，保留原库与备份文件并抛出 [DatabaseRecoveryRequiredException]。
 */
object GamangaDatabaseFactory {

    private const val TAG = "DatabaseFactory"
    private val SQLITE_HEADER_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
    private val BACKUP_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")

    private val REQUIRED_SCHEMA: Map<String, Set<String>> = linkedMapOf(
        "manga" to setOf(
            "id", "title", "source", "sourceMangaId", "coverUrl", "coverColorHex",
            "author", "addedAt", "inLibrary", "isFavorite", "bangumiSubjectId",
        ),
        "chapter" to setOf(
            "id", "mangaId", "name", "chapterIndex", "isRead", "lastOpenedAt", "pageCount", "readAt",
        ),
        "readingProgress" to setOf("mangaId", "chapterId", "page", "totalPages", "updatedAt"),
        "appPrefs" to setOf("key", "value", "updatedAt"),
        "downloadChapter" to setOf(
            "id", "mangaId", "chapterId", "name", "pageCount", "downloadedPages",
            "status", "error", "totalBytes", "updatedAt", "createdAt",
        ),
        "readingTime" to setOf("day", "seconds"),
        "mangaReaderPref" to setOf("mangaId", "mode", "direction", "zoom", "coverOffset", "updatedAt"),
        "bookmark" to setOf("id", "mangaId", "chapterId", "chapterName", "page", "note", "createdAt"),
        "category" to setOf("id", "name", "sortOrder", "createdAt"),
        "mangaCategory" to setOf("mangaId", "categoryId"),
        "mangaMetaOverride" to setOf(
            "mangaId", "customTitle", "customAuthor", "customDescription", "customYear", "updatedAt",
        ),
        "tag" to setOf("id", "name", "normalizedName", "createdAt"),
        "mangaTag" to setOf("mangaId", "tagId"),
        "smartCollection" to setOf("id", "name", "ruleJson", "pinToBar", "sortOrder", "updatedAt"),
        "syncTombstone" to setOf("entityType", "entityKey", "state", "updatedAt"),
        "dailyReadingLog" to setOf(
            "day", "mangaId", "seconds", "pagesRead", "chaptersCompleted", "lastReadAt", "updatedAt",
        ),
        "localAggregateBook" to setOf(
            "mangaId", "title", "volumeSourcesJson", "updatedAt",
        ),
    )

    internal data class SchemaInspection(
        val missingTables: Set<String>,
        val missingColumns: Map<String, Set<String>>,
    ) {
        val isComplete: Boolean get() = missingTables.isEmpty() && missingColumns.isEmpty()
    }

    fun create(): GamangaDatabase {
        val appData = Paths.get(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"))
        val dbFile = appData.resolve("Gamanga").resolve("gamanga.db")
        // 改名迁移（Mihon Desktop → GA漫画）：新库不存在且老库在，就搬过来
        val legacy = appData.resolve("Mihon Desktop").resolve("mihon.db")
        if (Files.notExists(dbFile) && Files.exists(legacy)) {
            Files.createDirectories(dbFile.parent)
            runCatching { Files.move(legacy, dbFile) } // 搬不动就算了，重建空库也不影响启动
        }
        return create(dbFile)
    }

    fun create(dbFile: Path): GamangaDatabase {
        Files.createDirectories(dbFile.parent)
        validateSqliteHeaderOrPreserve(dbFile)
        val hadExistingData = Files.isRegularFile(dbFile) &&
            runCatching { Files.size(dbFile) }.getOrDefault(0L) > 0L

        // CONSTRAINT: SQLDelight 文件库底层使用 ThreadedConnectionManager，每条无事务 SQL 后即关闭连接，
        // 必须经由 JDBC Properties 注入连接级 PRAGMA，否则仅在初始化连接执行的设置会在后续连接上静默失效。
        val props = Properties().apply {
            setProperty("journal_mode", "WAL")
            setProperty("synchronous", "NORMAL")
            setProperty("busy_timeout", "5000")
            setProperty("temp_store", "MEMORY")
            setProperty("foreign_keys", "true")
        }
        val driver = JdbcSqliteDriver("jdbc:sqlite:${dbFile.toAbsolutePath()}", props)
        var preservedBackup: Path? = null
        try {
            configurePragmas(driver)
            preservedBackup = ensureSchema(driver, dbFile, checkIntegrity = hadExistingData)
            return GamangaDatabase(driver)
        } catch (e: DatabaseRecoveryRequiredException) {
            runCatching { driver.close() }
            throw e
        } catch (e: Throwable) {
            val backup = preservedBackup ?: preserveDatabaseSnapshot(dbFile)
            runCatching { driver.close() }
            throw DatabaseRecoveryRequiredException(
                dbFile = dbFile,
                backupPath = backup,
                message = "数据库初始化或迁移失败，已保留原库与备份（${backup ?: dbFile}）：${e.message ?: e::class.simpleName}",
                cause = e,
            )
        }
    }

    /**
     * 建连时开启 SQLite WAL 与连接级约束，防止后台写库阻塞 UI 读盘。
     *
     * CONSTRAINT: `PRAGMA journal_mode = WAL` 与 `busy_timeout` 在 SQLite 会返回结果集，
     * 必须通过 JDBC `Statement.execute`（允许返回 ResultSet）执行。
     */
    private fun configurePragmas(driver: JdbcSqliteDriver) {
        driver.getConnection().createStatement().use { st ->
            st.execute("PRAGMA journal_mode = WAL")
            st.execute("PRAGMA synchronous = NORMAL")
            st.execute("PRAGMA busy_timeout = 5000")
            st.execute("PRAGMA temp_store = MEMORY")
        }
    }

    /** 校验已有非空文件是否为合法 SQLite 头，损坏时先保全原件再进入恢复异常。 */
    private fun validateSqliteHeaderOrPreserve(dbFile: Path) {
        if (!Files.isRegularFile(dbFile)) return
        val size = runCatching { Files.size(dbFile) }.getOrDefault(0L)
        if (size == 0L) return
        val header = ByteArray(SQLITE_HEADER_MAGIC.size)
        val read = Files.newInputStream(dbFile).use { it.read(header) }
        if (read < SQLITE_HEADER_MAGIC.size || !header.contentEquals(SQLITE_HEADER_MAGIC)) {
            val backup = preserveDatabaseSnapshot(dbFile)
            throw DatabaseRecoveryRequiredException(
                dbFile = dbFile,
                backupPath = backup,
                message = "数据库文件头损坏，已保全原库副本（${backup ?: dbFile}），拒绝清空重建",
            )
        }
    }

    /**
     * 在执行修复或遇到异常前，保全原库及关联 WAL/SHM 文件。
     *
     * CONSTRAINT: 必须在写修复或抛出恢复异常前复制原件与 WAL/SHM，避免未 checkpoint 的用户数据丢失。
     */
    internal fun preserveDatabaseSnapshot(dbFile: Path): Path? {
        if (!Files.isRegularFile(dbFile)) return null
        val size = runCatching { Files.size(dbFile) }.getOrDefault(0L)
        if (size <= 0L) return null
        return runCatching {
            val backupDir = dbFile.parent.resolve(".db-backups")
            Files.createDirectories(backupDir)
            val stamp = LocalDateTime.now().format(BACKUP_TIME_FMT)
            val baseName = "${dbFile.fileName}.$stamp.bak"
            val target = backupDir.resolve(baseName)
            Files.copy(dbFile, target, StandardCopyOption.REPLACE_EXISTING)
            listOf("-wal", "-shm").forEach { suffix ->
                val sidecar = dbFile.resolveSibling("${dbFile.fileName}$suffix")
                if (Files.isRegularFile(sidecar)) {
                    Files.copy(
                        sidecar,
                        backupDir.resolve("$baseName$suffix"),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            }
            AppLog.w(TAG, "已保全数据库快照：$target")
            target
        }.getOrNull()
    }

    /** 迁移 + 校验 + 幂等无损自修复。遇到无法无损修复的结构损坏时保全原库并抛出 [DatabaseRecoveryRequiredException]。 */
    private fun ensureSchema(driver: JdbcSqliteDriver, dbFile: Path, checkIntegrity: Boolean): Path? {
        if (checkIntegrity) {
            val integrity = quickCheckIntegrity(driver)
            if (!integrity.equals("ok", ignoreCase = true)) {
                val backup = preserveDatabaseSnapshot(dbFile)
                throw DatabaseRecoveryRequiredException(
                    dbFile = dbFile,
                    backupPath = backup,
                    message = "数据库完整性校验失败（quick_check=$integrity），已保全原库与备份（${backup ?: dbFile}），拒绝清空重建",
                )
            }
        }
        val current = userVersion(driver)
        var backupPath: Path? = null
        val needsUpgrade = current in 1L until STEPS.last().version
        if (needsUpgrade) {
            backupPath = preserveDatabaseSnapshot(dbFile)
        }
        for (step in STEPS) {
            if (step.version <= current) continue
            step.apply(driver)
            driver.execute(null, "PRAGMA user_version = ${step.version}", 0)
        }
        var inspection = inspectSchema(driver)
        if (!inspection.isComplete) {
            if (backupPath == null) {
                backupPath = preserveDatabaseSnapshot(dbFile)
            }
            AppLog.w(
                TAG,
                "检测到 schema 不完整（missingTables=${inspection.missingTables}, missingColumns=${inspection.missingColumns}），执行幂等无损自修复",
            )
            // CONSTRAINT: 绝不对缺表/缺列的数据库执行全表 DROP；重跑幂等建表与补列步骤保留全部可读用户数据。
            for (step in STEPS) {
                step.apply(driver)
            }
            driver.execute(null, "PRAGMA user_version = ${STEPS.last().version}", 0)
            inspection = inspectSchema(driver)
        }
        if (!inspection.isComplete) {
            throw DatabaseRecoveryRequiredException(
                dbFile = dbFile,
                backupPath = backupPath,
                message = "数据库结构经幂等自修复后仍不完整（missingTables=${inspection.missingTables}, missingColumns=${inspection.missingColumns}），已保全原库，请进入恢复流程",
            )
        }
        return backupPath
    }

    /** 单步迁移。[version] 为迁移后的 schema 版本号（= user_version 目标值）。 */
    private class Step(val version: Long, val apply: (JdbcSqliteDriver) -> Unit)

    /**
     * schema 迁移梯子（只增不减）。
     *
     * 不用 SQLDelight 的 migrate：生成的 `Schema.migrate` 是空实现（没有 .sqm
     * 迁移文件），driver 也不会自动调它；版本号自己管更直接。
     *
     * **规矩：`Manga.sq` 每次加表/加列，这里必须同步补一步幂等迁移。**
     * 否则老库缺列，带新列的查询（如 insertChapter）会直接 "no such column"
     * 崩给用户。只做「加表 / 加列」这类 SQLite 支持的迁移；改列类型、删列
     * SQLite 办不了，只能清场重建（丢该库数据，慎用）。
     */
    private val STEPS: List<Step> = listOf(
        // v1：首发 schema（M1 形态，与 Manga.sq 保持一致）。
        // IF NOT EXISTS：老库表已齐时全是 no-op；崩在 Schema.create 中途的库
        // 缺哪张补哪张，已有的表和数据原样保留。
        Step(1) { driver ->
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS manga (" +
                    "id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, source TEXT NOT NULL, " +
                    "sourceMangaId TEXT NOT NULL, coverUrl TEXT, coverColorHex TEXT, author TEXT, " +
                    "addedAt INTEGER NOT NULL DEFAULT 0)",
                0
            )
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS chapter (" +
                    "id TEXT NOT NULL PRIMARY KEY, mangaId TEXT NOT NULL, name TEXT NOT NULL, " +
                    "chapterIndex INTEGER NOT NULL, isRead INTEGER NOT NULL DEFAULT 0, " +
                    "FOREIGN KEY (mangaId) REFERENCES manga(id) ON DELETE CASCADE)",
                0
            )
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS readingProgress (" +
                    "mangaId TEXT NOT NULL PRIMARY KEY, chapterId TEXT NOT NULL, page INTEGER NOT NULL, " +
                    "totalPages INTEGER NOT NULL, updatedAt INTEGER NOT NULL DEFAULT 0, " +
                    "FOREIGN KEY (mangaId) REFERENCES manga(id) ON DELETE CASCADE)",
                0
            )
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS appPrefs (key TEXT NOT NULL PRIMARY KEY, value TEXT NOT NULL)",
                0
            )
            driver.execute(null, "CREATE INDEX IF NOT EXISTS chapter_mangaId ON chapter(mangaId)", 0)
        },
        // v2：chapter 加页数列。部分源接口直接给出每章页数；
        // 不给页数的源在阅读时按实际页数回填，详情页章节列表据此显示「N 页」。
        Step(2) { driver ->
            addColumnIfMissing(driver, "chapter", "pageCount INTEGER NOT NULL DEFAULT 0")
        },
        // v3（下载）：downloadChapter 表（章节图片落盘 + 任务状态）。
        // 老库缺表时补建；已有下载行原样保留（IF NOT EXISTS，不清库）。
        // 文件级数据在 DownloadManager 的 rootDir，不在库里。
        Step(3) { driver ->
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS downloadChapter (" +
                    "id TEXT NOT NULL PRIMARY KEY, mangaId TEXT NOT NULL, chapterId TEXT NOT NULL, " +
                    "name TEXT NOT NULL, pageCount INTEGER NOT NULL DEFAULT 0, " +
                    "downloadedPages INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL, error TEXT, " +
                    "totalBytes INTEGER NOT NULL DEFAULT 0, updatedAt INTEGER NOT NULL DEFAULT 0, " +
                    "FOREIGN KEY (mangaId) REFERENCES manga(id) ON DELETE CASCADE)",
                0
            )
            driver.execute(
                null,
                "CREATE INDEX IF NOT EXISTS downloadChapter_mangaId ON downloadChapter(mangaId)",
                0
            )
        },
        // v4：downloadChapter 加入队时间列。下载列表改按 createdAt
        // 稳定排序——旧排序用 updatedAt，每页进度都改它，任务行在列表里来回跳
        // （用户实测「正在下载的两个任务在列表中来回跳动」）。老行回填
        // updatedAt（入队先后 ≈ 最后更新先后，保序不洗牌）。
        Step(4) { driver ->
            addColumnIfMissing(driver, "downloadChapter", "createdAt INTEGER NOT NULL DEFAULT 0")
            driver.execute(
                null,
                "UPDATE downloadChapter SET createdAt = updatedAt WHERE createdAt = 0",
                0
            )
        },
        // v5：「点过」时间列。详情页灰显的判据是「点过」而不是「已读」——
        // 「变灰不代表已读，只表示点过这一章」。
        //
        // ⚠️ 梯子**必须按版本升序**：ensureSchema 只读一次 user_version，然后逐条
        // 「version > current 才执行」并推进版本号。把 v5 写在 v4 前面，v3 的老库
        // 会先执行 v5（版本跳到 5）→ v4 被判定「已应用」而跳过 → createdAt 列永远补不上。
        Step(5) { driver ->
            addColumnIfMissing(driver, "chapter", "lastOpenedAt INTEGER NOT NULL DEFAULT 0")
        },
        // v6：观看时长表。只存「天 → 秒」，不存明细——统计页只要总数与今日。
        Step(6) { driver ->
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS readingTime (" +
                    "day TEXT NOT NULL PRIMARY KEY, seconds INTEGER NOT NULL DEFAULT 0)",
                0
            )
        },
        // v7：「是否在书架」列。用户实测「看了个书架里没有的动漫，历史里没记录」——
        // 历史页的 selectHistory 要 JOIN manga 拿书名/封面，而书架外的书根本没有 manga 行，
        // 于是 INNER JOIN 直接把进度丢了。现在允许写入 inLibrary = 0 的「幽灵行」：
        // 只服务历史/进度，书架查询一律过滤掉。
        //
        // DEFAULT 1 = **老库里的行全部视为书架内**（这正是它们原本的含义），零数据变更。
        Step(7) { driver ->
            addColumnIfMissing(driver, "manga", "inLibrary INTEGER NOT NULL DEFAULT 1")
        },
        Step(8) { driver ->
            driver.execute(
                null,
                "CREATE INDEX IF NOT EXISTS chapter_mangaId_chapterIndex ON chapter(mangaId, chapterIndex)",
                0
            )
            driver.execute(
                null,
                "CREATE INDEX IF NOT EXISTS readingProgress_updatedAt ON readingProgress(updatedAt DESC)",
                0
            )
            driver.execute(
                null,
                "CREATE INDEX IF NOT EXISTS downloadChapter_status_createdAt ON downloadChapter(status, createdAt)",
                0
            )
        },
        Step(9) { driver ->
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS mangaReaderPref (" +
                    "mangaId TEXT NOT NULL PRIMARY KEY, mode TEXT NOT NULL, direction TEXT NOT NULL, " +
                    "zoom REAL NOT NULL, coverOffset INTEGER NOT NULL DEFAULT 0, updatedAt INTEGER NOT NULL DEFAULT 0)",
                0
            )
        },
        Step(10) { driver ->
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS bookmark (" +
                    "id TEXT NOT NULL PRIMARY KEY, mangaId TEXT NOT NULL, chapterId TEXT NOT NULL, " +
                    "chapterName TEXT NOT NULL, page INTEGER NOT NULL, note TEXT NOT NULL DEFAULT '', " +
                    "createdAt INTEGER NOT NULL DEFAULT 0)",
                0
            )
            driver.execute(
                null,
                "CREATE INDEX IF NOT EXISTS bookmark_mangaId_createdAt ON bookmark(mangaId, createdAt DESC)",
                0
            )
        },
        Step(11) { driver ->
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS category (" +
                    "id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL UNIQUE, " +
                    "sortOrder INTEGER NOT NULL DEFAULT 0, createdAt INTEGER NOT NULL DEFAULT 0)",
                0
            )
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS mangaCategory (" +
                    "mangaId TEXT NOT NULL, categoryId TEXT NOT NULL, " +
                    "PRIMARY KEY (mangaId, categoryId), " +
                    "FOREIGN KEY (mangaId) REFERENCES manga(id) ON DELETE CASCADE, " +
                    "FOREIGN KEY (categoryId) REFERENCES category(id) ON DELETE CASCADE)",
                0
            )
            driver.execute(
                null,
                "CREATE INDEX IF NOT EXISTS mangaCategory_categoryId ON mangaCategory(categoryId)",
                0
            )
        },
        Step(12) { driver ->
            addColumnIfMissing(driver, "chapter", "readAt INTEGER NOT NULL DEFAULT 0")
        },
        Step(13) { driver ->
            driver.execute(
                null,
                "CREATE INDEX IF NOT EXISTS chapter_mangaId_isRead ON chapter(mangaId, isRead)",
                0
            )
            driver.execute(
                null,
                "CREATE INDEX IF NOT EXISTS manga_inLibrary_addedAt ON manga(inLibrary, addedAt DESC)",
                0
            )
            driver.execute(
                null,
                "CREATE INDEX IF NOT EXISTS manga_source_addedAt ON manga(source, addedAt DESC)",
                0
            )
        },
        Step(14) { driver ->
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS mangaMetaOverride (" +
                    "mangaId TEXT NOT NULL PRIMARY KEY, " +
                    "customTitle TEXT, " +
                    "customAuthor TEXT, " +
                    "customDescription TEXT, " +
                    "customYear INTEGER, " +
                    "updatedAt INTEGER NOT NULL DEFAULT 0, " +
                    "FOREIGN KEY (mangaId) REFERENCES manga(id) ON DELETE CASCADE)",
                0
            )
        },
        Step(15) { driver ->
            addColumnIfMissing(driver, "manga", "isFavorite INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(driver, "manga", "bangumiSubjectId INTEGER")
            driver.execute(
                null,
                "CREATE INDEX IF NOT EXISTS manga_isFavorite_addedAt ON manga(isFavorite, addedAt DESC)",
                0
            )
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS tag (" +
                    "id TEXT NOT NULL PRIMARY KEY, " +
                    "name TEXT NOT NULL, " +
                    "normalizedName TEXT NOT NULL UNIQUE, " +
                    "createdAt INTEGER NOT NULL DEFAULT 0)",
                0
            )
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS mangaTag (" +
                    "mangaId TEXT NOT NULL, " +
                    "tagId TEXT NOT NULL, " +
                    "PRIMARY KEY (mangaId, tagId), " +
                    "FOREIGN KEY (mangaId) REFERENCES manga(id) ON DELETE CASCADE, " +
                    "FOREIGN KEY (tagId) REFERENCES tag(id) ON DELETE CASCADE)",
                0
            )
            driver.execute(
                null,
                "CREATE INDEX IF NOT EXISTS mangaTag_tagId_mangaId ON mangaTag(tagId, mangaId)",
                0
            )
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS smartCollection (" +
                    "id TEXT NOT NULL PRIMARY KEY, " +
                    "name TEXT NOT NULL UNIQUE, " +
                    "ruleJson TEXT NOT NULL, " +
                    "pinToBar INTEGER NOT NULL DEFAULT 1, " +
                    "sortOrder INTEGER NOT NULL DEFAULT 0, " +
                    "updatedAt INTEGER NOT NULL DEFAULT 0)",
                0
            )
        },
        Step(16) { driver ->
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS syncTombstone (" +
                    "entityType TEXT NOT NULL, " +
                    "entityKey TEXT NOT NULL, " +
                    "state INTEGER NOT NULL DEFAULT 0, " +
                    "updatedAt INTEGER NOT NULL DEFAULT 0, " +
                    "PRIMARY KEY (entityType, entityKey))",
                0
            )
            driver.execute(
                null,
                "CREATE INDEX IF NOT EXISTS syncTombstone_updatedAt ON syncTombstone(updatedAt)",
                0
            )
        },
        Step(17) { driver ->
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS dailyReadingLog (" +
                    "day TEXT NOT NULL, " +
                    "mangaId TEXT NOT NULL, " +
                    "seconds INTEGER NOT NULL DEFAULT 0, " +
                    "pagesRead INTEGER NOT NULL DEFAULT 0, " +
                    "chaptersCompleted INTEGER NOT NULL DEFAULT 0, " +
                    "lastReadAt INTEGER NOT NULL DEFAULT 0, " +
                    "updatedAt INTEGER NOT NULL DEFAULT 0, " +
                    "PRIMARY KEY (day, mangaId))",
                0
            )
            driver.execute(
                null,
                "CREATE INDEX IF NOT EXISTS dailyReadingLog_day ON dailyReadingLog(day)",
                0
            )
            driver.execute(
                null,
                "CREATE INDEX IF NOT EXISTS dailyReadingLog_mangaId_day ON dailyReadingLog(mangaId, day)",
                0
            )
        },
        Step(18) { driver ->
            driver.execute(
                null,
                "CREATE TABLE IF NOT EXISTS localAggregateBook (" +
                    "mangaId TEXT NOT NULL PRIMARY KEY, " +
                    "title TEXT NOT NULL, " +
                    "volumeSourcesJson TEXT NOT NULL, " +
                    "updatedAt INTEGER NOT NULL DEFAULT 0, " +
                    "FOREIGN KEY (mangaId) REFERENCES manga(id) ON DELETE CASCADE)",
                0
            )
        },
        Step(19) { driver ->
            addColumnIfMissing(driver, "appPrefs", "updatedAt INTEGER NOT NULL DEFAULT 0")
        }
    )

    /** 恢复或破坏性双向同步前自动留存应急数据库快照（轮转保留最近 [keep] 份）。 */
    fun preserveAutoBackupBeforeRestore(
        dbFile: Path = app.gamanga.desktop.core.AppPaths.defaultDataDir().resolve("gamanga.db"),
        keep: Int = 5,
    ): Path? {
        if (!Files.isRegularFile(dbFile)) return null
        val backupDir = dbFile.parent?.resolve("backups") ?: return null
        return runCatching {
            Files.createDirectories(backupDir)
            val stamp = LocalDateTime.now().format(BACKUP_TIME_FMT)
            val dst = backupDir.resolve("auto-pre-restore-$stamp.db")
            Files.copy(dbFile, dst, StandardCopyOption.REPLACE_EXISTING)
            val wal = dbFile.resolveSibling("${dbFile.fileName}-wal")
            if (Files.isRegularFile(wal)) {
                runCatching { Files.copy(wal, backupDir.resolve("auto-pre-restore-$stamp.db-wal"), StandardCopyOption.REPLACE_EXISTING) }
            }
            val existing = Files.list(backupDir).use { stream ->
                stream
                    .filter { p ->
                        val n = p.fileName?.toString().orEmpty()
                        n.startsWith("auto-pre-restore-") && n.endsWith(".db")
                    }
                    .sorted(compareByDescending<Path> { it.fileName.toString() })
                    .toList()
            }
            existing.drop(keep.coerceAtLeast(1)).forEach { old ->
                runCatching { Files.deleteIfExists(old) }
                runCatching { Files.deleteIfExists(old.resolveSibling("${old.fileName}-wal")) }
            }
            dst
        }.onFailure { err ->
            AppLog.w(TAG, "自动应急快照创建失败：${err.message}")
        }.getOrNull()
    }

    /**
     * 迁移梯子的版本序列（测试用）。
     *
     * 存在的理由：`ensureSchema` 只读一次 user_version，然后逐条「version > current 才执行」
     * 并推进版本号——**梯子必须严格升序**。曾经把 v5 写在 v4 前面，v3 老库会先跑 v5
     * （版本跳到 5）→ v4 被当成「已应用」跳过 → 那一列永远补不上。这条断言就是防这个。
     */
    internal fun migrationVersions(): List<Long> = STEPS.map { it.version }

    /** 梯子最末版本号（= 全新库写进 user_version 的值）。测试用它，别再写死数字。 */
    internal fun latestMigrationVersion(): Long = STEPS.last().version

    /** 经原始 JDBC 校验所有必需表与必要列（SQLDelight 的 .sq 查询过不了 schema 校验，不能用它）。 */
    internal fun inspectSchema(driver: JdbcSqliteDriver): SchemaInspection {
        val presentTables = mutableSetOf<String>()
        val missingColumns = linkedMapOf<String, Set<String>>()
        driver.getConnection().createStatement().use { st ->
            st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'").use { rs ->
                while (rs.next()) presentTables += rs.getString(1)
            }
            val expectedTables = GamangaDatabase.allTableNames().toSet() + REQUIRED_SCHEMA.keys
            val missingTables = expectedTables - presentTables
            for ((table, reqCols) in REQUIRED_SCHEMA) {
                if (table !in presentTables) continue
                val cols = mutableSetOf<String>()
                st.executeQuery("PRAGMA table_info($table)").use { rs ->
                    while (rs.next()) cols += rs.getString(2)
                }
                val missing = reqCols - cols
                if (missing.isNotEmpty()) missingColumns[table] = missing
            }
            return SchemaInspection(missingTables = missingTables, missingColumns = missingColumns)
        }
    }

    /** 对已有非空库执行快速完整性校验，及时拦截页数据或索引损坏。 */
    private fun quickCheckIntegrity(driver: JdbcSqliteDriver): String =
        driver.getConnection().createStatement().use { st ->
            st.executeQuery("PRAGMA quick_check(1)").use { rs ->
                if (rs.next()) rs.getString(1).orEmpty().trim() else ""
            }
        }

    /** `PRAGMA user_version`：存在库文件头里的 schema 版本。0 = 从未记过（含所有老库）。 */
    private fun userVersion(driver: JdbcSqliteDriver): Long =
        driver.getConnection().createStatement().use { st ->
            st.executeQuery("PRAGMA user_version").use { rs ->
                if (rs.next()) rs.getLong(1) else 0L
            }
        }

    /**
     * 缺列才 ALTER（幂等）。user_version=0 的老库形状未知，每一步迁移都要
     * 先自查再动手——直接 ALTER 在列已存在时会抛 "duplicate column name"。
     */
    private fun addColumnIfMissing(driver: JdbcSqliteDriver, table: String, def: String) {
        val column = def.substringBefore(' ').trim()
        if (column.isBlank()) return
        driver.getConnection().createStatement().use { st ->
            // PRAGMA table_info 的列序：cid, name, type, notnull, dflt_value, pk
            st.executeQuery("PRAGMA table_info($table)").use { rs ->
                while (rs.next()) {
                    if (rs.getString(2) == column) return
                }
            }
        }
        driver.execute(null, "ALTER TABLE $table ADD COLUMN $def", 0)
    }
}
