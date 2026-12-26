package app.gamanga.desktop.core

import app.gamanga.desktop.ExitSyncOutcome
import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.SmartCollectionRule
import app.gamanga.desktop.data.WebDavClient
import app.gamanga.desktop.data.backup.BackupManager
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.runExitAutoSyncWithBudget
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.prefs.Preferences
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MotionAndExitSyncTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `motion mode resolves system on off and migrates legacy recommend pref`() {
        assertEquals(true, AppMotionStore.resolveReduced(MotionMode.ON, systemAnimationEnabled = true))
        assertEquals(false, AppMotionStore.resolveReduced(MotionMode.OFF, systemAnimationEnabled = false))
        assertEquals(true, AppMotionStore.resolveReduced(MotionMode.SYSTEM, systemAnimationEnabled = false))
        assertEquals(false, AppMotionStore.resolveReduced(MotionMode.SYSTEM, systemAnimationEnabled = true))

        // 验证 Windows FFM 读取动画开关在当前宿主可执行不崩溃
        val sysEnabled = Win32FfmInterop.isWindowsClientAreaAnimationEnabled()
        assertTrue(sysEnabled || !sysEnabled)

        val db = GamangaDatabaseFactory.create(temp.newFile("motion.db").toPath())
        val repo = LibraryRepository(db)
        val isolatedPrefs = Preferences.userRoot().node("Gamanga/test-motion-${System.nanoTime()}")
        try {
            // 新安装/无旧设置时默认关闭减弱动效
            AppMotionStore.loadFrom(repo, legacyPrefs = isolatedPrefs, systemAnimationEnabled = false)
            assertEquals(MotionMode.OFF, AppMotionStore.mode.value)
            assertFalse(AppMotionStore.reduced.value)

            MotionPrefs.setReduced(true, isolatedPrefs)
            AppMotionStore.loadFrom(repo, legacyPrefs = isolatedPrefs, systemAnimationEnabled = true)
            assertEquals(MotionMode.ON, AppMotionStore.mode.value)
            assertTrue(AppMotionStore.reduced.value)

            AppMotionStore.setMode(MotionMode.OFF, repo, legacyPrefs = isolatedPrefs, systemAnimationEnabled = false)
            assertEquals(MotionMode.OFF, AppMotionStore.mode.value)
            assertFalse(AppMotionStore.reduced.value)
            assertFalse(MotionPrefs.isReduced(isolatedPrefs))
        } finally {
            runCatching { isolatedPrefs.removeNode() }
        }
    }

    @Test
    fun `sync dirty generation tracks library mutations cleanly`() {
        val db = GamangaDatabaseFactory.create(temp.newFile("syncgen.db").toPath())
        val repo = LibraryRepository(db)
        val backup = BackupManager(db, repo)

        assertFalse(backup.hasPendingChangesForAutoSync())
        val demo1 = SourceId.plugin("demo1")
        val demo2 = SourceId.plugin("demo2")
        repo.addToLibrary(MangaEntry("plugin:demo1:1", "测试", demo1, "1"))
        assertTrue(backup.hasPendingChangesForAutoSync())

        val gen1 = repo.currentSyncGeneration()
        repo.toggleBookmark("plugin:demo1:1", "c1", "第1话", 0)
        assertTrue(repo.currentSyncGeneration() > gen1)

        val gen2 = repo.currentSyncGeneration()
        repo.importFromSource(
            type = demo2,
            manga = SourceManga("99", "导入测试", null, null),
            chapters = listOf(SourceChapter("c1", "第1话", 0)),
        )
        assertTrue(repo.currentSyncGeneration() > gen2)

        val gen3 = repo.currentSyncGeneration()
        repo.setFavorite("plugin:demo2:99", true)
        assertTrue(repo.currentSyncGeneration() > gen3)

        val gen4 = repo.currentSyncGeneration()
        repo.createOrGetTag("同步测试标签")
        assertTrue(repo.currentSyncGeneration() > gen4)

        val gen5 = repo.currentSyncGeneration()
        repo.saveSmartCollection("同步测试合集", SmartCollectionRule(), pinToBar = true).getOrThrow()
        assertTrue(repo.currentSyncGeneration() > gen5)

        val zip = runBlocking { backup.exportBackup() }
        val gen6 = repo.currentSyncGeneration()
        runBlocking { backup.restoreBackup(zip) }
        assertTrue(repo.currentSyncGeneration() > gen6)
        assertTrue(backup.hasPendingChangesForAutoSync())
    }

    @Test
    fun `resolveConfiguredDir distinguishes unset default from explicit empty root`() {
        assertEquals(WebDavClient.BACKUP_DIR, WebDavClient.resolveConfiguredDir(null))
        assertEquals("", WebDavClient.resolveConfiguredDir(""))
        assertEquals("", WebDavClient.resolveConfiguredDir("   "))
        assertEquals("CustomDir", WebDavClient.resolveConfiguredDir(" CustomDir "))

        val db = GamangaDatabaseFactory.create(temp.newFile("webdav-dir.db").toPath())
        val repo = LibraryRepository(db)
        val backup = BackupManager(db, repo)
        repo.setPref(WebDavClient.PREF_URL, "https://dav.example.test/dav/")
        repo.setPref(WebDavClient.PREF_USER, "tester")
        repo.setPref(WebDavClient.PREF_PASS, "secret")
        // 未设置 PREF_DIR 时走默认子目录
        val defaultClient = assertNotNull(backup.createConfiguredWebDavClient())
        assertEquals(WebDavClient.BACKUP_DIR, defaultClient.dir)
        // 明确保存空字符串时必须保持空字符串（根目录），不得回退默认子目录
        repo.setPref(WebDavClient.PREF_DIR, "")
        val rootClient = assertNotNull(backup.createConfiguredWebDavClient())
        assertEquals("", rootClient.dir)
    }

    @Test
    fun `runExitAutoSyncWithBudget cancels slow HTTP transfer within timeout budget`() {
        val releaseServer = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/dav/") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.flush()
            releaseServer.await(10, TimeUnit.SECONDS)
            runCatching { exchange.close() }
        }
        server.start()
        try {
            val port = server.address.port
            val client = WebDavClient(
                baseUrl = "http://127.0.0.1:$port/dav/",
                user = "u",
                pass = "p",
                dir = "",
                requestTimeoutMs = 5_000L,
            )
            val start = System.currentTimeMillis()
            val outcome = runBlocking {
                runExitAutoSyncWithBudget(budgetMs = 350L) {
                    client.list()
                }
            }
            val elapsed = System.currentTimeMillis() - start
            assertEquals(ExitSyncOutcome.TIMED_OUT, outcome)
            assertTrue(elapsed < 2_500L, "退出同步超时必须在预算内及时中断，实际耗时=${elapsed}ms")
        } finally {
            releaseServer.countDown()
            server.stop(0)
        }
    }
}
