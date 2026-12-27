package app.gamanga.desktop.core

import app.gamanga.desktop.source.HttpException
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class UpdateCheckerTest {

    @Test
    fun `compareAppVersion handles v prefix multi digit segments and prerelease tags`() {
        assertTrue(compareAppVersion("1.2.1", "v1.3.0") > 0)
        assertTrue(compareAppVersion("1.2.1", "1.10.0") > 0)
        assertEquals(0, compareAppVersion("v1.2.1", "1.2.1"))
        assertTrue(compareAppVersion("1.3.0-beta.1", "1.3.0") > 0)
        assertTrue(compareAppVersion("1.7.0-alpha.2", "1.7.0-alpha.10") > 0)
        assertTrue(compareAppVersion("1.2.0-1", "1.2.0") > 0)
        assertEquals(0, compareAppVersion("1.2.0+build.1", "1.2.0+build.2"))
        assertTrue(compareAppVersion("1.3.0", "1.2.9") < 0)
    }

    @Test
    fun `sanitizeReleaseUrl blocks encoded traversal port query and fragment`() {
        assertEquals(
            "https://github.com/kysl2333/gamanga/releases/tag/v1.7.0",
            sanitizeReleaseUrl("https://github.com/kysl2333/gamanga/releases/tag/v1.7.0"),
        )
        assertEquals(
            UpdateChecker.RELEASES_PAGE_URL,
            sanitizeReleaseUrl("https://github.com/kysl2333/gamanga/%2e%2e/%2e%2e/evil/repo"),
        )
        assertEquals(
            UpdateChecker.RELEASES_PAGE_URL,
            sanitizeReleaseUrl("https://github.com:8443/kysl2333/gamanga/releases/tag/v1.7.0"),
        )
        assertEquals(
            UpdateChecker.RELEASES_PAGE_URL,
            sanitizeReleaseUrl("https://github.com/kysl2333/gamanga/releases?evil=1"),
        )
    }

    @Test
    fun `resolveConditionalOutcome restores update prompt on 304 when cached version is newer`() {
        val notMod = UpdateCheckOutcome.NotModified(checkedAt = 999L, etag = "\"abc\"")
        val resolvedNewer = UpdateChecker.resolveConditionalOutcome(
            outcome = notMod,
            currentVersion = "1.6.0",
            cachedLatestVersion = "1.7.0",
        )
        val avail = assertIs<UpdateCheckOutcome.UpdateAvailable>(resolvedNewer)
        assertEquals("1.7.0", avail.latestVersion)

        val resolvedSame = UpdateChecker.resolveConditionalOutcome(
            outcome = notMod,
            currentVersion = "1.7.0",
            cachedLatestVersion = "1.7.0",
        )
        assertIs<UpdateCheckOutcome.UpToDate>(resolvedSame)
        assertTrue(UpdateChecker.isIgnoredVersionStale("1.7.0", "1.7.0"))
    }

    @Test
    fun `parseGitHubLatestRelease detects available update up to date and sanitizes untrusted urls`() {
        val newerJson = """
            {
              "tag_name": "v1.4.0",
              "name": "Gaaa漫画 v1.4.0",
              "html_url": "https://github.com/kysl2333/gamanga/releases/tag/v1.4.0",
              "published_at": "2026-12-09T10:00:00Z",
              "body": "## 更新内容\n- 本地漫画书库\n- 书架多维分类"
            }
        """.trimIndent()
        val available = parseGitHubLatestRelease(newerJson, currentVersion = "1.2.1", nowMs = 1234L)
        assertIs<UpdateCheckOutcome.UpdateAvailable>(available)
        assertEquals("1.4.0", available.latestVersion)
        assertEquals("2026-12-09", available.publishedAt)
        assertTrue(available.summary.contains("本地漫画书库"))
        assertEquals("https://github.com/kysl2333/gamanga/releases/tag/v1.4.0", available.releaseUrl)

        val untrustedUrlJson = """
            {
              "tag_name": "v1.4.0",
              "html_url": "https://evil.example.invalid/phish"
            }
        """.trimIndent()
        val sanitized = assertIs<UpdateCheckOutcome.UpdateAvailable>(
            parseGitHubLatestRelease(untrustedUrlJson, currentVersion = "1.2.1")
        )
        assertEquals(UpdateChecker.RELEASES_PAGE_URL, sanitized.releaseUrl)

        val sameJson = """{"tag_name": "v1.2.1", "html_url": "https://github.com/kysl2333/gamanga/releases/tag/v1.2.1"}"""
        assertIs<UpdateCheckOutcome.UpToDate>(
            parseGitHubLatestRelease(sameJson, currentVersion = "1.2.1")
        )
    }

    @Test
    fun `checkLatest maps http rate limit and network errors cleanly`() = runBlocking {
        val limited = UpdateChecker.checkLatest("1.2.1") {
            throw HttpException(UpdateChecker.LATEST_RELEASE_API, 403, "rate limit exceeded")
        }
        assertIs<UpdateCheckOutcome.Failed>(limited)
        assertTrue(limited.message.contains("限制") || limited.message.contains("受限"))

        val offline = UpdateChecker.checkLatest("1.2.1") {
            error("Connection refused")
        }
        assertIs<UpdateCheckOutcome.Failed>(offline)
        assertEquals(UpdateChecker.RELEASES_PAGE_URL, offline.releasesUrl)
    }

    @Test
    fun `selectUpdatePackage picks slim overlay for compatible full installs and full on schema bump`() {
        val shaSlim = "a".repeat(64)
        val shaFull = "b".repeat(64)
        val manifestJson = """
            {
              "schema_version": 1,
              "version": "1.7.0",
              "compat": { "jcef_compat": 2, "ort_compat": 1, "model_compat": 1 },
              "silent_install_args": ["/VERYSILENT", "/LAUNCHAFTERUPDATE=1"],
              "packages": {
                "slim-setup": { "filename": "Gamanga-1.7.0-windows-x64-slim-setup.exe", "size": 75000000, "sha256": "$shaSlim" },
                "full-setup": { "filename": "Gamanga-1.7.0-windows-x64-full-setup.exe", "size": 520000000, "sha256": "$shaFull" }
              }
            }
        """.trimIndent()
        val manifest = requireNotNull(parseReleaseUpdateManifest(manifestJson))
        assertEquals("1.7.0", manifest.version)

        val slimInstall = requireNotNull(
            selectUpdatePackage(installedHasFullBundles = false, installedCompat = null, manifest = manifest)
        )
        assertEquals(UpdatePackageTier.SLIM_SETUP, slimInstall.tier)
        assertEquals(shaSlim, slimInstall.entry.sha256)

        val fullCompat = requireNotNull(
            selectUpdatePackage(
                installedHasFullBundles = true,
                installedCompat = BundleCompat(jcefCompat = 2, ortCompat = 1, modelCompat = 1),
                manifest = manifest,
            )
        )
        assertEquals(UpdatePackageTier.SLIM_SETUP, fullCompat.tier)

        val fullDrift = requireNotNull(
            selectUpdatePackage(
                installedHasFullBundles = true,
                installedCompat = BundleCompat(jcefCompat = 1, ortCompat = 1, modelCompat = 1),
                manifest = manifest,
            )
        )
        assertEquals(UpdatePackageTier.FULL_SETUP, fullDrift.tier)
        assertEquals(shaFull, fullDrift.entry.sha256)

        val fullUnknown = requireNotNull(
            selectUpdatePackage(installedHasFullBundles = true, installedCompat = null, manifest = manifest)
        )
        assertEquals(UpdatePackageTier.FULL_SETUP, fullUnknown.tier)
    }

    @Test
    fun `parseReleaseUpdateManifest enforces schema version silent arg allowlist safe filename and bom`() {
        val sha = "c".repeat(64)
        val badSchema = """
            {
              "schema_version": 2,
              "version": "1.7.0",
              "compat": { "jcef_compat": 1, "ort_compat": 1, "model_compat": 1 },
              "packages": { "full-setup": { "filename": "ok.exe", "size": 10, "sha256": "$sha" } }
            }
        """.trimIndent()
        assertEquals(null, parseReleaseUpdateManifest(badSchema))

        val badSilentArg = """
            {
              "schema_version": 1,
              "version": "1.7.0",
              "compat": { "jcef_compat": 1, "ort_compat": 1, "model_compat": 1 },
              "silent_install_args": ["/VERYSILENT", "/DIR=C:\\Evil"],
              "packages": { "full-setup": { "filename": "ok.exe", "size": 10, "sha256": "$sha" } }
            }
        """.trimIndent()
        assertEquals(null, parseReleaseUpdateManifest(badSilentArg))

        val badFilename = """
            {
              "schema_version": 1,
              "version": "1.7.0",
              "compat": { "jcef_compat": 1, "ort_compat": 1, "model_compat": 1 },
              "packages": { "full-setup": { "filename": "C:evil.exe", "size": 10, "sha256": "$sha" } }
            }
        """.trimIndent()
        assertEquals(null, parseReleaseUpdateManifest(badFilename))

        val fullOnly = requireNotNull(
            parseReleaseUpdateManifest(
                """
                {
                  "schema_version": 1,
                  "version": "1.7.0",
                  "compat": { "jcef_compat": 1, "ort_compat": 1, "model_compat": 1 },
                  "packages": { "full-setup": { "filename": "Gamanga-full-setup.exe", "size": 100, "sha256": "$sha" } }
                }
                """.trimIndent()
            )
        )
        val compatFallback = requireNotNull(
            selectUpdatePackage(
                installedHasFullBundles = true,
                installedCompat = BundleCompat(1, 1, 1),
                manifest = fullOnly,
            )
        )
        assertEquals("slim_missing_fallback_full", compatFallback.reason)

        val bomCompat = parseBundleCompat("\uFEFF{\"jcef_compat\":1,\"ort_compat\":1,\"model_compat\":1}")
        assertEquals(BundleCompat(1, 1, 1), bomCompat)

        val reservedDevice = """
            {
              "schema_version": 1,
              "version": "1.7.0",
              "compat": { "jcef_compat": 1, "ort_compat": 1, "model_compat": 1 },
              "packages": { "full-setup": { "filename": "NUL.exe", "size": 10, "sha256": "$sha" } }
            }
        """.trimIndent()
        assertEquals(null, parseReleaseUpdateManifest(reservedDevice))

        val reservedDeviceSpaced = """
            {
              "schema_version": 1,
              "version": "1.7.0",
              "compat": { "jcef_compat": 1, "ort_compat": 1, "model_compat": 1 },
              "packages": { "full-setup": { "filename": "NUL .exe", "size": 10, "sha256": "$sha" } }
            }
        """.trimIndent()
        assertEquals(null, parseReleaseUpdateManifest(reservedDeviceSpaced))

        val stringCompat = parseBundleCompat("""{"jcef_compat":"1","ort_compat":1,"model_compat":1}""")
        assertEquals(null, stringCompat)

        val nullSilentArgs = requireNotNull(
            parseReleaseUpdateManifest(
                """
                {
                  "schema_version": 1,
                  "version": "1.7.0",
                  "compat": { "jcef_compat": 1, "ort_compat": 1, "model_compat": 1 },
                  "silent_install_args": null,
                  "packages": { "full-setup": { "filename": "Gamanga-full-setup.exe", "size": 100, "sha256": "$sha" } }
                }
                """.trimIndent()
            )
        )
        assertEquals(emptyList(), nullSilentArgs.silentInstallArgs)
    }
}
