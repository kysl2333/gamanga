package app.gamanga.desktop.core

import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.backup.BackupManager
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.SourceType
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.prefs.Preferences
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        repo.addToLibrary(MangaEntry("goda:1", "测试", SourceType.GODA, "1"))
        assertTrue(backup.hasPendingChangesForAutoSync())

        val gen1 = repo.currentSyncGeneration()
        repo.toggleBookmark("goda:1", "c1", "第1话", 0)
        assertTrue(repo.currentSyncGeneration() > gen1)
    }
}
