package app.gamanga.desktop.data

import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.source.NativeArchiveBridge
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NativeDirScannerTest {

    @Test
    fun nativeScanFiltersDefaultGlobsAndDetectsIncrementalFingerprintChanges() {
        assertTrue(NativeArchiveBridge.hasScannerSymbols(), "expected ABI v6 scanner symbols")
        val root = Files.createTempDirectory("gamanga-native-scan-test")
        try {
            val series = Files.createDirectories(root.resolve("SeriesOne"))
            Files.write(series.resolve("001.jpg"), byteArrayOf(1, 2, 3))
            Files.write(root.resolve("OneShot.cbz"), byteArrayOf(9, 8, 7))
            Files.write(root.resolve("temp.cbz.part"), byteArrayOf(0))
            Files.write(root.resolve("Thumbs.db"), byteArrayOf(0))
            Files.createDirectories(root.resolve("@eaDir"))
            Files.createDirectories(root.resolve(".Trash-1000"))

            val rules = ScanIgnoreRules.defaultCompiled()
            assertTrue(rules.isNativeFastPathCompatible)

            val scanned = NativeArchiveBridge.scanDirectoryTree(
                rootPath = root,
                mode = "root",
                ignoreGlobs = rules.nativeSegmentGlobs,
            )
            assertNotNull(scanned)
            val entries = assertNotNull(scanned.entries)
            assertEquals(listOf("OneShot.cbz", "SeriesOne"), entries.map { it.name })
            assertTrue(entries[0].isArchive)
            assertTrue(entries[1].isDir)
            assertTrue(scanned.threadsUsed in 4..16)

            val fp1 = LocalLibraryTransfer.computePathFingerprint(series, rules, root)
            assertNotNull(fp1)
            assertTrue(fp1.startsWith("B3|0|1|"), "unexpected B3 fingerprint: $fp1")

            // Adding an ignored file must not change fingerprint.
            Files.write(series.resolve("downloading.part"), byteArrayOf(1, 2))
            val fpSame = LocalLibraryTransfer.computePathFingerprint(series, rules, root)
            assertEquals(fp1, fpSame)

            // Adding a real page must change fingerprint.
            Files.write(series.resolve("002.jpg"), byteArrayOf(4, 5, 6, 7))
            val fpChanged = LocalLibraryTransfer.computePathFingerprint(series, rules, root)
            assertNotNull(fpChanged)
            assertNotEquals(fp1, fpChanged)
            assertTrue(fpChanged.startsWith("B3|0|2|"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun regexRulesDisableNativeFastPathAndFallBackSafelyToJvm() {
        val regexRules = ScanIgnoreRules.compile("regex:^skip_.*$")
        assertFalse(regexRules.isNativeFastPathCompatible)
        assertTrue(regexRules.nativeSegmentGlobs.isEmpty())

        val root = Files.createTempDirectory("gamanga-regex-scan-test")
        try {
            val series = Files.createDirectories(root.resolve("Book"))
            Files.write(series.resolve("001.jpg"), byteArrayOf(1, 2, 3))
            val fp = LocalLibraryTransfer.computePathFingerprint(series, regexRules, root)
            assertNotNull(fp)
            assertTrue(fp.startsWith("D|"), "regex rules must fall back to JVM SHA-256 fingerprint: $fp")
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun needsDeepRescanUsesB3ContainerCountAndReconcileImportsSeries() {
        val root = Files.createTempDirectory("gamanga-reconcile-b3-test")
        try {
            val series = Files.createDirectories(root.resolve("Alpha"))
            val ch1 = Files.createDirectories(series.resolve("Ch01"))
            Files.write(ch1.resolve("001.jpg"), byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
            val ch2 = Files.createDirectories(series.resolve("Ch02"))
            Files.write(ch2.resolve("001.jpg"), byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))

            val rules = ScanIgnoreRules.defaultCompiled()
            val fp = assertNotNull(LocalLibraryTransfer.computePathFingerprint(series, rules, root))
            assertTrue(fp.startsWith("B3|2|2|"), "expected 2 containers, got $fp")

            assertFalse(
                LocalLibraryTransfer.needsDeepRescan(
                    path = series,
                    recordedChapters = 2,
                    ignoreRules = rules,
                    scanRoot = root,
                    previousFingerprint = fp,
                    currentFingerprint = fp,
                ),
            )
            assertTrue(
                LocalLibraryTransfer.needsDeepRescan(
                    path = series,
                    recordedChapters = 1,
                    ignoreRules = rules,
                    scanRoot = root,
                    previousFingerprint = fp,
                    currentFingerprint = fp,
                ),
            )

            val dbDir = Files.createTempDirectory("gamanga-native-scan-db")
            val db = GamangaDatabaseFactory.create(dbDir.resolve("test.db"))
            val repo = LibraryRepository(db)
            val staged = LocalLibraryTransfer.prepareSingleLocalRootReconcile(
                repository = repo,
                localRoot = root,
                ignoreRules = rules,
            )
            assertNotNull(staged)
            val expectedTargets = app.gamanga.desktop.source.LocalMangaSource.discoverMangaTargets(
                path = series,
                mode = app.gamanga.desktop.source.FolderImportMode.AUTO_SMART,
                ignoreRules = rules,
                scanRoot = root,
            )
            assertEquals(expectedTargets.size, staged.imports.size)
            assertTrue(staged.imports.isNotEmpty())
            assertTrue(staged.imports.all { it.fingerprint?.startsWith("B3|") == true })
            if (staged.imports.size == 1) {
                assertEquals(series.toAbsolutePath().normalize(), staged.imports[0].targetPath)
                assertEquals(fp, staged.imports[0].fingerprint)
                assertEquals(2, staged.imports[0].chapters.size)
            }
            dbDir.toFile().deleteRecursively()
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun transferringOrTruncatedArchivesAreSkippedWithoutBlockingRefresh() {
        val root = Files.createTempDirectory("gamanga-unready-scan-test")
        val dbDir = Files.createTempDirectory("gamanga-unready-scan-db")
        try {
            val truncRar = root.resolve("copying.rar")
            Files.write(truncRar, byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07)) // 仅 6 字节，远不足 20
            assertFalse(LocalDirectoryWatcherSession.isArchiveReadyForInspect(truncRar))

            val trunc7z = root.resolve("copying.7z")
            Files.write(trunc7z, byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0, 0))
            assertFalse(LocalDirectoryWatcherSession.isArchiveReadyForInspect(trunc7z))

            val db = GamangaDatabaseFactory.create(dbDir.resolve("test.db"))
            val repo = LibraryRepository(db)
            val lockedCbz = root.resolve("in_progress.cbz")
            Files.write(lockedCbz, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0, 0, 0, 0))

            java.nio.channels.FileChannel.open(
                lockedCbz,
                java.nio.file.StandardOpenOption.READ,
                java.nio.file.StandardOpenOption.WRITE,
            ).use { ch ->
                ch.tryLock().use {
                    val startMs = System.currentTimeMillis()
                    val report = LocalLibraryTransfer.scanRootIncrementally(
                        repository = repo,
                        rootDir = root,
                    )
                    val elapsedMs = System.currentTimeMillis() - startMs
                    assertTrue(elapsedMs < 3_000L, "scan blocked too long: ${elapsedMs}ms")
                    assertTrue(
                        report.skippedUnreadyCount >= 1,
                        "expected skippedUnreadyCount >= 1, got ${report.skippedUnreadyCount}",
                    )
                }
            }
        } finally {
            dbDir.toFile().deleteRecursively()
            root.toFile().deleteRecursively()
        }
    }
}
