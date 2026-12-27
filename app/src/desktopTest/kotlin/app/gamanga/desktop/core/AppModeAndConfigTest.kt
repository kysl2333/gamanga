package app.gamanga.desktop.core

import app.gamanga.desktop.core.translate.AiTranslateSettings
import app.gamanga.desktop.data.DownloadStatus
import app.gamanga.desktop.data.DownloadTask
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.PageDiskCache
import app.gamanga.desktop.data.ScanIgnoreRules
import app.gamanga.desktop.data.WebDavClient
import app.gamanga.desktop.data.backup.SettingsConfigCodec
import app.gamanga.desktop.data.backup.SettingsSectionDefaults
import app.gamanga.desktop.model.HistoryEntry
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.ui.library.filterFavoriteItems
import app.gamanga.desktop.ui.shell.NavItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppModeAndConfigTest {

    @Test
    fun dockItemsSlimOnlyInPureLocalMode() {
        val normal = visibleDockItemsFor(AppModeSettings(pureLocalMode = false))
        assertEquals(
            listOf(NavItem.LIBRARY, NavItem.FAVORITES, NavItem.BROWSE, NavItem.HISTORY, NavItem.DOWNLOADS, NavItem.STATS, NavItem.SETTINGS),
            normal,
        )

        val normalNoFav = visibleDockItemsFor(
            AppModeSettings(pureLocalMode = false, dockHiddenItems = setOf(NavItem.FAVORITES.name)),
        )
        assertEquals(
            listOf(NavItem.LIBRARY, NavItem.BROWSE, NavItem.HISTORY, NavItem.DOWNLOADS, NavItem.STATS, NavItem.SETTINGS),
            normalNoFav,
        )

        val local = visibleDockItemsFor(AppModeSettings(pureLocalMode = true))
        assertEquals(
            listOf(NavItem.LIBRARY, NavItem.FAVORITES, NavItem.LOCAL_LIBRARY, NavItem.DOWNLOADS, NavItem.STATS, NavItem.SETTINGS),
            local,
        )
        // 纯本地模式下菜单栏定制包含「历史」候选，但默认关闭隐藏；开启后与底部 Dock 联动展示
        assertTrue(NavItem.HISTORY in orderedDockCandidatesFor(AppModeSettings(pureLocalMode = true)))
        assertTrue(isDockItemHidden(NavItem.HISTORY, AppModeSettings(pureLocalMode = true)))
        val localWithHistory = visibleDockItemsFor(
            AppModeSettings(pureLocalMode = true, pureLocalShowHistory = true),
        )
        assertEquals(
            listOf(NavItem.LIBRARY, NavItem.FAVORITES, NavItem.LOCAL_LIBRARY, NavItem.HISTORY, NavItem.DOWNLOADS, NavItem.STATS, NavItem.SETTINGS),
            localWithHistory,
        )

        val localNoFav = visibleDockItemsFor(
            AppModeSettings(pureLocalMode = true, dockHiddenItems = setOf(NavItem.FAVORITES.name)),
        )
        assertEquals(
            listOf(NavItem.LIBRARY, NavItem.LOCAL_LIBRARY, NavItem.DOWNLOADS, NavItem.STATS, NavItem.SETTINGS),
            localNoFav,
        )
    }

    @Test
    fun dockCustomizationSupportsVisibilityLockAndOrder() {
        val customHidden = AppModeSettings(
            pureLocalMode = true,
            dockHiddenItems = setOf(
                NavItem.LIBRARY.name,
                NavItem.SETTINGS.name,
                NavItem.LOCAL_LIBRARY.name,
                NavItem.STATS.name,
                NavItem.DOWNLOADS.name,
            ),
            dockOrder = listOf(NavItem.SETTINGS.name, NavItem.FAVORITES.name, NavItem.LIBRARY.name),
        )
        // LIBRARY 与 SETTINGS 始终不可隐藏，LOCAL_LIBRARY 与 STATS 可隐藏，排序生效
        assertEquals(
            listOf(NavItem.SETTINGS, NavItem.FAVORITES, NavItem.LIBRARY),
            visibleDockItemsFor(customHidden),
        )
        // 正常模式下右侧独立本地书库按钮也受 dockHiddenItems 控制
        val normalHiddenLocal = AppModeSettings(
            pureLocalMode = false,
            dockHiddenItems = setOf(NavItem.LOCAL_LIBRARY.name),
        )
        assertFalse(isLocalLibraryDockButtonVisible(normalHiddenLocal))
        assertTrue(isLocalLibraryDockButtonVisible(AppModeSettings(pureLocalMode = false)))

        // 即使 STATS 在 Dock 中被隐藏，通过书架小框跳转仍可留在 STATS 页
        assertEquals(NavItem.STATS, sanitizeNavForMode(NavItem.STATS, customHidden))
    }

    @Test
    fun sanitizeNavFallsBackWhenModeOrRecommendChanges() {
        val pureLocal = AppModeSettings(pureLocalMode = true, showRecommend = true)
        assertEquals(NavItem.LIBRARY, sanitizeNavForMode(NavItem.BROWSE, pureLocal))
        assertEquals(NavItem.LIBRARY, sanitizeNavForMode(NavItem.DISCOVER, pureLocal))
        assertEquals(NavItem.LIBRARY, sanitizeNavForMode(NavItem.HISTORY, pureLocal))
        assertEquals(
            NavItem.HISTORY,
            sanitizeNavForMode(NavItem.HISTORY, pureLocal.copy(pureLocalShowHistory = true)),
        )
        assertEquals(NavItem.FAVORITES, sanitizeNavForMode(NavItem.FAVORITES, pureLocal))
        assertEquals(NavItem.DOWNLOADS, sanitizeNavForMode(NavItem.DOWNLOADS, pureLocal))
        assertEquals(NavItem.LOCAL_LIBRARY, sanitizeNavForMode(NavItem.LOCAL_LIBRARY, pureLocal))
        assertEquals(NavItem.RECOMMEND, sanitizeNavForMode(NavItem.RECOMMEND, pureLocal))

        val noFavorites = AppModeSettings(pureLocalMode = true, dockHiddenItems = setOf(NavItem.FAVORITES.name))
        assertEquals(NavItem.LIBRARY, sanitizeNavForMode(NavItem.FAVORITES, noFavorites))

        val normalNoRecommend = AppModeSettings(pureLocalMode = false, showRecommend = false)
        assertEquals(NavItem.LIBRARY, sanitizeNavForMode(NavItem.RECOMMEND, normalNoRecommend))
        assertEquals(NavItem.LIBRARY, sanitizeNavForMode(NavItem.LOCAL_LIBRARY, normalNoRecommend))
        assertEquals(NavItem.BROWSE, sanitizeNavForMode(NavItem.BROWSE, normalNoRecommend))
    }

    @Test
    fun filterShelfAndDownloadsKeepLocalAndSelfHostedInPureLocalMode() {
        fun shelfItem(id: String, source: SourceId) = LibraryRepository.ShelfItem(
            entry = MangaEntry(
                id = id,
                title = id,
                source = source,
                sourceMangaId = id,
                coverUrl = null,
                author = null,
            ),
            unreadCount = 1L,
            coverColorArgb = 0L,
            pinned = false,
            chapterIndex = null,
            chapterName = null,
            percent = 0,
            lastReadAt = 1000L,
        )

        val demo1 = SourceId.plugin("demo1")
        val demo2 = SourceId.plugin("demo2")
        val shelf = listOf(
            shelfItem("local:1", SourceId.LOCAL),
            shelfItem("komga:1", SourceId.KOMGA),
            shelfItem("kavita:1", SourceId.KAVITA),
            shelfItem("opds:1", SourceId.OPDS),
            shelfItem("plugin:demo1:1", demo1),
            shelfItem("plugin:demo2:1", demo2),
        )
        assertEquals(shelf, filterShelfForMode(shelf, pureLocalMode = false))
        assertEquals(
            listOf("local:1", "komga:1", "kavita:1", "opds:1"),
            filterShelfForMode(shelf, pureLocalMode = true).map { it.entry.id },
        )

        fun dl(mangaId: String) = DownloadTask(
            id = "$mangaId#ch1",
            mangaId = mangaId,
            chapterId = "ch1",
            chapterName = "第1话",
            mangaTitle = mangaId,
            pageCount = 10,
            downloadedPages = 10,
            status = DownloadStatus.COMPLETED,
        )
        val tasks = listOf(dl("komga:1"), dl("kavita:1"), dl("opds:1"), dl("plugin:demo1:1"), dl("plugin:demo2:1"))
            .associateBy { it.id }
        assertEquals(tasks.keys, filterDownloadTasksForMode(tasks, pureLocalMode = false).keys)
        assertEquals(
            setOf("komga:1#ch1", "kavita:1#ch1", "opds:1#ch1"),
            filterDownloadTasksForMode(tasks, pureLocalMode = true).keys,
        )

        assertFalse(shouldWarmUpBrowserOnStartup(AppModeSettings(pureLocalMode = true), hasBrowserRequiredSource = true))
        assertFalse(shouldWarmUpBrowserOnStartup(AppModeSettings(pureLocalMode = false), hasBrowserRequiredSource = false))
        assertTrue(shouldWarmUpBrowserOnStartup(AppModeSettings(pureLocalMode = false), hasBrowserRequiredSource = true))
    }

    @Test
    fun filterFavoritesIsolatesOnlineInPureLocalModeAndRestoresInNormalMode() {
        fun favItem(id: String, title: String, source: SourceId) = LibraryRepository.ShelfItem(
            entry = MangaEntry(
                id = id,
                title = title,
                source = source,
                sourceMangaId = id,
                coverUrl = null,
                author = null,
            ),
            unreadCount = 0L,
            coverColorArgb = 0L,
            pinned = false,
            chapterIndex = null,
            chapterName = null,
            percent = 0,
            lastReadAt = 2000L,
        )

        val demo1 = SourceId.plugin("demo1")
        val demo2 = SourceId.plugin("demo2")
        val favorites = listOf(
            favItem("local:1", "本地收藏漫画", SourceId.LOCAL),
            favItem("komga:1", "局域网收藏漫画", SourceId.KOMGA),
            favItem("kavita:1", "Kavita 收藏", SourceId.KAVITA),
            favItem("opds:1", "OPDS 收藏", SourceId.OPDS),
            favItem("plugin:demo1:1", "在线收藏漫画", demo1),
            favItem("plugin:demo2:1", "插件在线收藏", demo2),
        )

        // 纯本地模式仅展示本地与局域网自建源，隔离在线作品
        assertEquals(
            listOf("local:1", "komga:1", "kavita:1", "opds:1"),
            filterFavoritesForMode(favorites, pureLocalMode = true).map { it.entry.id },
        )
        assertEquals(
            listOf("local:1", "komga:1"),
            filterFavoriteItems(favorites, pureLocalMode = true, query = "收藏漫画").map { it.entry.id },
        )
        assertTrue(filterFavoriteItems(favorites, pureLocalMode = true, query = "在线").isEmpty())

        // 恢复正常模式后完整展示全部收藏（含在线作品）
        assertEquals(favorites, filterFavoritesForMode(favorites, pureLocalMode = false))
        assertEquals(
            listOf("plugin:demo1:1", "plugin:demo2:1"),
            filterFavoriteItems(favorites, pureLocalMode = false, query = "在线").map { it.entry.id },
        )
    }

    @Test
    fun filterHistoryKeepsLocalAndSelfHostedInPureLocalMode() {
        fun entry(id: String, source: SourceId) = HistoryEntry(
            mangaId = id,
            source = source,
            sourceMangaId = id,
            title = id,
            coverUrl = null,
            chapterId = "$id#1",
            chapterName = "第1话",
            page = 0,
            totalPages = 10,
            updatedAt = 1000L,
        )

        val entries = listOf(
            entry("local-1", SourceId.LOCAL),
            entry("komga-1", SourceId.KOMGA),
            entry("kavita-1", SourceId.KAVITA),
            entry("opds-1", SourceId.OPDS),
            entry("plugin-demo1-1", SourceId.plugin("demo1")),
            entry("plugin-demo2-1", SourceId.plugin("demo2")),
        )

        assertEquals(entries, filterHistoryForMode(entries, pureLocalMode = false))
        val filtered = filterHistoryForMode(entries, pureLocalMode = true)
        assertEquals(
            listOf("local-1", "komga-1", "kavita-1", "opds-1"),
            filtered.map { it.mangaId },
        )
        assertFalse(shouldRunOnlineBackgroundTasks(AppModeSettings(pureLocalMode = true)))
        assertTrue(shouldRunOnlineBackgroundTasks(AppModeSettings(pureLocalMode = false)))
    }

    @Test
    fun settingsJsonRoundTripStripsSecretsAndDevicePaths() {
        val rawPrefs = mapOf(
            AppModeSettings.KEY_PURE_LOCAL_MODE to "1",
            AppModeSettings.KEY_SHOW_RECOMMEND to "0",
            AppModeSettings.KEY_SHOW_SHELF_CATEGORIES to "1",
            AppModeSettings.KEY_SEARCH_AS_SECONDARY_PAGE to "1",
            PageDiskCache.PREF_MAX_MB to "1024",
            AiTranslateSettings.KEY_MODEL to "gemini-2.5-flash",
            // 敏感凭据与本机路径必须全部剥离
            AiTranslateSettings.PREF_CREDENTIAL to "dpapi:v1:secretBlob",
            WebDavClient.PREF_PASS to "my-secret-password",
            WebDavClient.PREF_URL to "https://dav.example.com",
            LibraryRepository.cookiePrefKey("demo.example") to "session=abc",
            LibraryRepository.PREF_PROXY_HOST to "127.0.0.1",
            LibraryRepository.PREF_LOCAL_LIBRARY_ROOT to "D:\\Manga",
            LibraryRepository.PREF_WINDOW_SIZE to "1440,960",
            // 即使白名单键被塞入敏感值前缀也必须拦截
            AiTranslateSettings.KEY_CUSTOM_RULES to "sk-1234567890abcdef",
        )

        val json = SettingsConfigCodec.encodeSettingsJson(rawPrefs, exportedAt = 123456789L)
        assertFalse(json.contains("dpapi:v1:"))
        assertFalse(json.contains("my-secret-password"))
        assertFalse(json.contains("session=abc"))
        assertFalse(json.contains("127.0.0.1"))
        assertFalse(json.contains("D:\\\\Manga"))
        assertFalse(json.contains("sk-1234567890abcdef"))

        val plan = SettingsConfigCodec.decodeSettingsJson(json)
        assertEquals("1", plan.accepted[AppModeSettings.KEY_PURE_LOCAL_MODE])
        assertEquals("0", plan.accepted[AppModeSettings.KEY_SHOW_RECOMMEND])
        assertEquals("1", plan.accepted[AppModeSettings.KEY_SEARCH_AS_SECONDARY_PAGE])
        assertEquals("1024", plan.accepted[PageDiskCache.PREF_MAX_MB])
        assertEquals("gemini-2.5-flash", plan.accepted[AiTranslateSettings.KEY_MODEL])
        assertTrue(plan.skippedKeys.isEmpty())
    }

    @Test
    fun settingsJsonImportRejectsForeignAndSensitiveEntries() {
        val crafted = """
            {
              "schemaVersion": 1,
              "type": "gamanga-settings",
              "prefs": {
                "ui.pureLocalMode": "1",
                "plugin.aiTranslate.credential": "dpapi:v1:abc",
                "webdav.pass": "pwd",
                "cookies.demo.example": "tok",
                "unknown.key": "123",
                "plugin.aiTranslate.customRules": "Bearer evil-token"
              }
            }
        """.trimIndent()

        val plan = SettingsConfigCodec.decodeSettingsJson(crafted)
        assertEquals(mapOf("ui.pureLocalMode" to "1"), plan.accepted)
        assertEquals(5, plan.skippedKeys.size)

        assertFailsWith<IllegalArgumentException> {
            SettingsConfigCodec.decodeSettingsJson("""{"type":"other","prefs":{}}""")
        }
    }

    @Test
    fun sectionDefaultsAreAllExportable() {
        assertFalse(AppModeSettings().searchAsSecondaryPage)
        assertEquals("0", SettingsSectionDefaults.generalDefaults[AppModeSettings.KEY_SEARCH_AS_SECONDARY_PAGE])
        val allDefaults = SettingsSectionDefaults.generalDefaults +
            SettingsSectionDefaults.libraryDefaults +
            SettingsSectionDefaults.storageDefaults +
            SettingsSectionDefaults.sourceNetworkDefaults
        assertTrue(allDefaults.isNotEmpty())
        allDefaults.forEach { (k, v) ->
            assertTrue(SettingsConfigCodec.isExportablePref(k, v), "Default key $k should be exportable")
        }
        assertTrue(SettingsConfigCodec.ALLOWLIST_KEYS.contains(ScanIgnoreRules.PREF_SCAN_IGNORE_RULES))
        assertTrue(SettingsConfigCodec.ALLOWLIST_KEYS.contains(ScanIgnoreRules.PREF_SCAN_IGNORE_DEFAULT_ENABLED))
        assertTrue(SettingsConfigCodec.ALLOWLIST_KEYS.contains(AiTranslateSettings.KEY_GLOSSARY_IN_VISION))
    }
}
