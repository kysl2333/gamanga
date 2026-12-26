package app.gamanga.desktop.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.moveTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.plugin.InstalledPluginRecord
import app.gamanga.desktop.plugin.PluginAccountSchema
import app.gamanga.desktop.plugin.PluginAccountSnapshot
import app.gamanga.desktop.plugin.PluginRepositoryEntry
import app.gamanga.desktop.ui.settings.SourcePluginsCardContent
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PluginManagerUiTest {

    @get:Rule val rule = createComposeRule()

    @Test
    fun emptyStateShowsImportAndRepoActions() {
        var importClicked = false
        rule.setContent {
            MaterialTheme {
                Box(Modifier.size(860.dp, 620.dp)) {
                    SourcePluginsCardContent(
                        plugins = emptyList(),
                        onImportLocal = { importClicked = true },
                        onToggleEnabled = { _, _ -> },
                        onUninstall = {},
                        onFetchRepository = { emptyList() },
                        onInstallFromRepository = {},
                    )
                }
            }
        }
        rule.onNodeWithTag("plugin-empty-state").assertIsDisplayed()
        rule.onNodeWithTag("plugin-import-local").performMouseInput { click() }
        rule.runOnIdle { assertTrue(importClicked) }
    }

    @Test
    fun installedPluginShowsBadgesErrorAndUninstallConfirmation() {
        val sample = InstalledPluginRecord(
            key = "demo_src",
            name = "Demo Source",
            version = "1.2.3",
            url = "https://example.org",
            sha256 = "a".repeat(64),
            enabled = true,
            loaded = false,
            requiresBrowser = true,
            installedAtMs = 1_000L,
            loadError = "script syntax error",
        )
        var uninstalledKey: String? = null
        rule.setContent {
            MaterialTheme {
                Box(Modifier.size(860.dp, 620.dp)) {
                    SourcePluginsCardContent(
                        plugins = listOf(sample),
                        onImportLocal = {},
                        onToggleEnabled = { _, _ -> },
                        onUninstall = { uninstalledKey = it.key },
                        onFetchRepository = { emptyList() },
                        onInstallFromRepository = {},
                    )
                }
            }
        }
        rule.onNodeWithTag("plugin-row-demo_src").assertIsDisplayed()
        rule.onNodeWithText("Demo Source").assertIsDisplayed()
        rule.onNodeWithText("需浏览器").assertIsDisplayed()
        rule.onNodeWithText("加载异常").assertIsDisplayed()

        rule.onNodeWithTag("plugin-uninstall-demo_src").performMouseInput { click() }
        rule.onNodeWithText("卸载插件「Demo Source」？").assertIsDisplayed()
        rule.onNodeWithText("卸载插件").performMouseInput { click() }
        rule.runOnIdle { assertEquals("demo_src", uninstalledKey) }
    }

    @Test
    fun repositoryDialogFetchesIndexAndInstallsSelectedPlugin() {
        val entry = PluginRepositoryEntry(
            key = "repo_comic",
            name = "Repo Comic",
            version = "2.0.0",
            fileName = "repo_comic.js",
            description = "Community source",
            resolvedScriptUrl = "https://example.org/repo_comic.js",
        )
        var installedEntry: PluginRepositoryEntry? = null
        var plugins by mutableStateOf<List<InstalledPluginRecord>>(emptyList())

        rule.setContent {
            MaterialTheme {
                Box(Modifier.size(860.dp, 720.dp)) {
                    SourcePluginsCardContent(
                        plugins = plugins,
                        onImportLocal = {},
                        onToggleEnabled = { _, _ -> },
                        onUninstall = {},
                        onFetchRepository = { listOf(entry) },
                        onInstallFromRepository = {
                            installedEntry = it
                        },
                    )
                }
            }
        }

        rule.onNodeWithTag("plugin-open-repo").performMouseInput { click() }
        rule.onNodeWithTag("plugin-repo-dialog").assertIsDisplayed()
        rule.onNodeWithText("https://example.org/plugins/index.json").performClick()
        rule.onNodeWithText("https://example.org/plugins/index.json")
            .performTextInput("https://example.org/index.json")
        rule.onNodeWithTag("plugin-repo-fetch").performMouseInput { click() }
        rule.waitForIdle()
        rule.onNodeWithTag("plugin-repo-item-repo_comic").assertIsDisplayed()
        rule.onNodeWithTag("plugin-repo-install-repo_comic").performMouseInput { click() }
        rule.runOnIdle { assertEquals("repo_comic", installedEntry?.key) }
    }

    @Test
    fun repositoryDialogPreFillsSavedRepoAndSupportsSwitchAndRemove() {
        val repoUrl = "https://example.org/saved/index.json"
        var fetchedUrl: String? = null
        var removedUrl: String? = null

        rule.setContent {
            MaterialTheme {
                Box(Modifier.size(860.dp, 720.dp)) {
                    SourcePluginsCardContent(
                        plugins = emptyList(),
                        savedRepositories = listOf(repoUrl),
                        onRemoveRepository = { removedUrl = it },
                        onImportLocal = {},
                        onToggleEnabled = { _, _ -> },
                        onUninstall = {},
                        onFetchRepository = { url ->
                            fetchedUrl = url
                            emptyList()
                        },
                        onInstallFromRepository = {},
                    )
                }
            }
        }

        rule.onNodeWithTag("plugin-open-repo").performMouseInput { click() }
        rule.onNodeWithTag("plugin-saved-repo-0").assertIsDisplayed()
        rule.onNodeWithTag("plugin-saved-repo-0").performMouseInput { click() }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(repoUrl, fetchedUrl) }

        rule.onNodeWithTag("plugin-saved-repo-remove-0").performMouseInput { click() }
        rule.runOnIdle { assertEquals(repoUrl, removedUrl) }
    }

    @Test
    fun accountDialogRendersOnlyDeclaredCapabilitiesAndSupportsLoginLogout() {
        val sample = InstalledPluginRecord(
            key = "acct_src",
            name = "Account Source",
            version = "1.0.0",
            url = "https://example.org",
            sha256 = "b".repeat(64),
            enabled = true,
            loaded = true,
            requiresBrowser = false,
            installedAtMs = 1_000L,
            hasAccount = true,
            isLogged = false,
        )
        val snapshotLoggedOut = PluginAccountSnapshot(
            key = "acct_src",
            name = "Account Source",
            isLogged = false,
            schema = PluginAccountSchema(hasLogin = true, hasLogout = true),
        )
        var submittedAcc: String? = null
        var submittedPwd: String? = null
        var logoutCalled = false
        var plugins by mutableStateOf(listOf(sample))
        var currentSnap by mutableStateOf(snapshotLoggedOut)

        rule.setContent {
            MaterialTheme {
                Box(Modifier.size(860.dp, 720.dp)) {
                    SourcePluginsCardContent(
                        plugins = plugins,
                        onImportLocal = {},
                        onToggleEnabled = { _, _ -> },
                        onUninstall = {},
                        onFetchRepository = { emptyList() },
                        onInstallFromRepository = {},
                        onLoadAccount = { currentSnap },
                        onLoginPassword = { _, acc, pwd ->
                            submittedAcc = acc
                            submittedPwd = pwd
                            plugins = listOf(sample.copy(isLogged = true, accountLabel = acc))
                            currentSnap = snapshotLoggedOut.copy(isLogged = true, accountLabel = acc)
                        },
                        onLogout = {
                            logoutCalled = true
                            plugins = listOf(sample.copy(isLogged = false, accountLabel = null))
                            currentSnap = snapshotLoggedOut
                        },
                    )
                }
            }
        }

        rule.onNodeWithTag("plugin-account-acct_src").assertIsDisplayed()
        rule.onNodeWithContentDescription("登录账号").assertIsDisplayed()
        rule.onNodeWithTag("plugin-account-acct_src").performMouseInput { click() }
        rule.waitForIdle()

        // Only password block should be visible (no cookie/webview blocks declared).
        rule.onNodeWithTag("plugin-account-username").assertIsDisplayed()
        rule.onNodeWithTag("plugin-account-cookies-submit").assertDoesNotExist()
        rule.onNodeWithTag("plugin-account-webview-open").assertDoesNotExist()

        rule.onNodeWithTag("plugin-account-username").performTextInput("alice")
        rule.onNodeWithTag("plugin-account-password").performTextInput("secret123")
        rule.onNodeWithTag("plugin-account-login-submit").performMouseInput { click() }
        rule.waitForIdle()
        rule.runOnIdle {
            assertEquals("alice", submittedAcc)
            assertEquals("secret123", submittedPwd)
        }

        rule.onNodeWithText("已登录").assertDoesNotExist()
        rule.onNodeWithContentDescription("账号（已登录）").assertIsDisplayed()
        rule.onNodeWithTag("plugin-account-acct_src").performMouseInput { click() }
        rule.waitForIdle()
        rule.onNodeWithTag("plugin-account-logout").performMouseInput { click() }
        rule.waitForIdle()
        rule.runOnIdle { assertTrue(logoutCalled) }
    }

    @Test
    fun settingsCardShowsRefreshUpdatesPlainUpdateHintAndRepoUpdatedDate() {
        val sample = InstalledPluginRecord(
            key = "upd_src",
            name = "Update Source",
            version = "1.0.0",
            url = "https://example.org",
            sha256 = "c".repeat(64),
            enabled = true,
            loaded = true,
            requiresBrowser = false,
            installedAtMs = 1_000L,
        )
        val repoEntry = PluginRepositoryEntry(
            key = "upd_src",
            name = "Update Source",
            version = "1.2.0",
            fileName = "upd_src.js",
            description = "Has update",
            resolvedScriptUrl = "https://example.org/upd_src.js",
            updatedAt = "2026-12-20",
        )
        var checkedUpdates = false
        var updatedKey: String? = null
        var availableUpdates by mutableStateOf<Map<String, PluginRepositoryEntry>>(emptyMap())

        rule.setContent {
            MaterialTheme {
                Box(Modifier.size(860.dp, 720.dp)) {
                    SourcePluginsCardContent(
                        plugins = listOf(sample),
                        savedRepositories = listOf("https://example.org/index.json"),
                        availableUpdates = availableUpdates,
                        onCheckUpdates = {
                            checkedUpdates = true
                            availableUpdates = mapOf("upd_src" to repoEntry)
                        },
                        onUpdatePlugin = { _, entry ->
                            updatedKey = entry.key
                            availableUpdates = emptyMap()
                        },
                        onImportLocal = {},
                        onToggleEnabled = { _, _ -> },
                        onUninstall = {},
                        onFetchRepository = { listOf(repoEntry) },
                        onInstallFromRepository = {},
                    )
                }
            }
        }

        rule.onNodeWithTag("plugin-check-updates").assertIsDisplayed()
        rule.onNodeWithTag("plugin-check-updates").performMouseInput { click() }
        rule.waitForIdle()
        rule.runOnIdle { assertTrue(checkedUpdates) }

        rule.onNodeWithTag("plugin-update-hint-upd_src").assertIsDisplayed()
        rule.onNodeWithText("点击更新").assertIsDisplayed()
        rule.onNodeWithTag("plugin-update-hint-upd_src").performMouseInput { click() }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals("upd_src", updatedKey) }

        rule.onNodeWithTag("plugin-open-repo").performMouseInput { click() }
        rule.onNodeWithTag("plugin-saved-repo-0").performMouseInput { click() }
        rule.waitForIdle()
        rule.onNodeWithText("标识：upd_src · 更新：2026-12-20").assertIsDisplayed()
    }

    @Test
    fun configIconOmitsHoverTooltipWhileAccountIconKeepsIt() {
        val sample = InstalledPluginRecord(
            key = "tip_src",
            name = "Tooltip Source",
            version = "1.0.0",
            url = "https://example.org",
            sha256 = "d".repeat(64),
            enabled = true,
            loaded = true,
            requiresBrowser = false,
            installedAtMs = 1_000L,
            hasAccount = true,
            isLogged = false,
        )
        val settingsSnap = app.gamanga.desktop.plugin.PluginSettingsSnapshot(
            key = "tip_src",
            name = "Tooltip Source",
            defaultUrl = "https://example.org",
            customBaseUrl = "",
            schema = emptyList(),
            values = emptyMap(),
        )
        rule.setContent {
            MaterialTheme {
                Box(Modifier.size(860.dp, 620.dp)) {
                    SourcePluginsCardContent(
                        plugins = listOf(sample),
                        onImportLocal = {},
                        onToggleEnabled = { _, _ -> },
                        onUninstall = {},
                        onFetchRepository = { emptyList() },
                        onInstallFromRepository = {},
                        onLoadSettings = { settingsSnap },
                        onSaveSettings = { _, _, _ -> },
                        onLoadAccount = {
                            PluginAccountSnapshot(
                                key = "tip_src",
                                name = "Tooltip Source",
                                isLogged = false,
                                schema = PluginAccountSchema(hasLogin = true, hasLogout = true),
                            )
                        },
                    )
                }
            }
        }

        rule.onNodeWithTag("plugin-configure-tip_src").performMouseInput { moveTo(center) }
        rule.waitForIdle()
        rule.onNodeWithText("插件配置").assertDoesNotExist()

        rule.onNodeWithTag("plugin-account-tip_src").performMouseInput { moveTo(center) }
        rule.waitForIdle()
        rule.onNodeWithText("登录账号").assertIsDisplayed()
    }

    @Test
    fun extractClipboardRepoIndexUrlValidatesIndexUrlsAndRejectsNoise() {
        assertEquals(
            "https://example.org/plugins/index.json",
            app.gamanga.desktop.ui.settings.extractClipboardRepoIndexUrl("  https://example.org/plugins/index.json  "),
        )
        assertEquals(
            "https://example.org/plugins/index.json?v=1",
            app.gamanga.desktop.ui.settings.extractClipboardRepoIndexUrl("https://example.org/plugins/index.json?v=1"),
        )
        assertEquals(null, app.gamanga.desktop.ui.settings.extractClipboardRepoIndexUrl("https://example.org/plugins/"))
        assertEquals(null, app.gamanga.desktop.ui.settings.extractClipboardRepoIndexUrl("https://example.org/a.json\nextra"))
        assertEquals(null, app.gamanga.desktop.ui.settings.extractClipboardRepoIndexUrl("file:///C:/temp/index.json"))
        assertEquals(null, app.gamanga.desktop.ui.settings.extractClipboardRepoIndexUrl("http://localhost/index.json"))
        assertEquals(null, app.gamanga.desktop.ui.settings.extractClipboardRepoIndexUrl("http://127.0.0.1/index.json"))
        assertEquals(null, app.gamanga.desktop.ui.settings.extractClipboardRepoIndexUrl("http://127.0.0.2/index.json"))
        assertEquals(null, app.gamanga.desktop.ui.settings.extractClipboardRepoIndexUrl("http://192.168.1.1/index.json"))
        assertEquals(null, app.gamanga.desktop.ui.settings.extractClipboardRepoIndexUrl("http://[::ffff:127.0.0.1]/index.json"))
        assertEquals(null, app.gamanga.desktop.ui.settings.extractClipboardRepoIndexUrl("https://user:pass@example.org/index.json"))
        assertEquals(null, app.gamanga.desktop.ui.settings.extractClipboardRepoIndexUrl("https://@example.org/index.json"))
    }

    @Test
    fun repositoryDialogDetectsClipboardIndexAndOpensDiscussions() {
        val clipUrl = "https://example.org/community/index.json"
        var fetchedUrl: String? = null
        var openedDiscussions = false

        rule.setContent {
            MaterialTheme {
                Box(Modifier.size(860.dp, 720.dp)) {
                    app.gamanga.desktop.ui.settings.PluginRepositoryDialog(
                        installedVersions = emptyMap(),
                        readClipboardText = { clipUrl },
                        onOpenCommunityDiscussions = { openedDiscussions = true },
                        onFetchIndex = { url ->
                            fetchedUrl = url
                            emptyList()
                        },
                        onInstallEntry = {},
                        onDismiss = {},
                    )
                }
            }
        }

        rule.waitForIdle()
        rule.onNodeWithTag("plugin-repo-clipboard-banner").assertIsDisplayed()
        rule.onNodeWithTag("plugin-repo-clipboard-apply").performMouseInput { click() }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(clipUrl, fetchedUrl) }
        rule.onNodeWithTag("plugin-repo-clipboard-banner").assertDoesNotExist()

        rule.onNodeWithTag("plugin-repo-discussions").performMouseInput { click() }
        rule.runOnIdle { assertTrue(openedDiscussions) }
    }
}
