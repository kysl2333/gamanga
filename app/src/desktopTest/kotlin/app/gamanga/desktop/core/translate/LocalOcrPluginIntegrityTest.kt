package app.gamanga.desktop.core.translate

import app.gamanga.desktop.core.upscale.MangaUpscalePluginCatalog
import app.gamanga.desktop.core.upscale.MangaUpscalePluginManager
import app.gamanga.desktop.source.NativePdfBackendStatus
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalOcrPluginIntegrityTest {

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun allAutoDownloadableOcrAndUpscaleCatalogEntriesHaveValidSha256AndSize() {
        val autoPacks = LocalOcrPluginCatalog.packs.filterNot { it.localBuildOnly }
        assertTrue(autoPacks.isNotEmpty())

        LocalOcrPluginCatalog.packs.forEach { spec ->
            if (spec.localBuildOnly) {
                assertFalse(
                    LocalOcrPluginCatalog.isPackAutoDownloadable(spec),
                    "localBuildOnly pack ${spec.id} must not be auto-downloadable",
                )
            } else {
                assertTrue(
                    LocalOcrPluginCatalog.isPackAutoDownloadable(spec),
                    "auto-downloadable pack ${spec.id} must have complete integrity metadata",
                )
                spec.files.forEach { artifact ->
                    assertTrue(artifact.hasValidSha256(), "invalid sha256 for ${artifact.relativePath}")
                    assertTrue(artifact.approxBytes > 0L, "approxBytes must be positive for ${artifact.relativePath}")
                    assertTrue(
                        LocalOcrPluginCatalog.resolveDownloadUrls(artifact, PluginDownloadMirror.DOMESTIC_FIRST).isNotEmpty(),
                        "missing download urls for ${artifact.relativePath}",
                    )
                }
            }
        }

        MangaUpscalePluginCatalog.specs.forEach { spec ->
            assertTrue(
                MangaUpscalePluginCatalog.isSpecAutoDownloadable(spec),
                "upscale model ${spec.id} must have complete integrity metadata",
            )
            assertTrue(spec.artifact.hasValidSha256())
            assertTrue(spec.artifact.approxBytes > 0L)
        }
    }

    @Test
    fun blankOrMalformedSha256IsRejectedAndNeverSkipsVerification() {
        val missingSha = PluginFileArtifact(
            relativePath = "models/test/model.onnx",
            hfRepo = "example/repo",
            hfPath = "model.onnx",
            approxBytes = 1024L,
            sha256 = "",
        )
        val shortSha = missingSha.copy(sha256 = "abcdef123456")
        val nonHexSha = missingSha.copy(sha256 = "z".repeat(64))

        listOf(missingSha, shortSha, nonHexSha).forEach { artifact ->
            assertFalse(artifact.hasValidSha256())
            assertFalse(artifact.isAutoDownloadEligible())
            assertFailsWith<IllegalStateException> {
                LocalOcrPluginManager.requireValidExpectedSha256(artifact.sha256)
            }
        }

        val dir = Files.createTempDirectory("gamanga-ocr-blank-sha-").toFile()
        try {
            val part = File(dir, "model.onnx.part").apply { writeText("payload") }
            assertFailsWith<IllegalStateException> {
                LocalOcrPluginManager.verifyDownloadedArtifact(
                    part = part,
                    expectedSha256 = "",
                    expectedApproxBytes = part.length(),
                )
            }
            val upscaleTarget = File(dir, "upscale.onnx")
            runBlocking {
                assertFailsWith<IllegalStateException> {
                    MangaUpscalePluginManager.downloadSingleFile(
                        url = "http://127.0.0.1:1/unreachable.onnx",
                        target = upscaleTarget,
                        expectedSha256 = "",
                        expectedApproxBytes = 1024L,
                        onBytes = { _, _ -> },
                    )
                }
                assertFailsWith<IllegalStateException> {
                    MangaUpscalePluginManager.downloadSingleFile(
                        url = "http://127.0.0.1:1/unreachable.onnx",
                        target = upscaleTarget,
                        expectedSha256 = "not-a-valid-sha256",
                        expectedApproxBytes = 1024L,
                        onBytes = { _, _ -> },
                    )
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun commitVerifiedPartFilePreservesExistingTargetOnDigestOrSizeFailure() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-ocr-preserve-").toFile()
        try {
            val target = File(dir, "detector.onnx").apply { writeText("existing-good-model") }

            // 1. Mismatched SHA-256 must fail and keep existing target intact
            val badDigestPart = File(dir, "detector.onnx.part").apply { writeText("tampered-model-bytes") }
            assertFailsWith<IllegalStateException> {
                LocalOcrPluginManager.commitVerifiedPartFile(
                    part = badDigestPart,
                    target = target,
                    expectedSha256 = "0".repeat(64),
                    expectedApproxBytes = badDigestPart.length(),
                )
            }
            assertFalse(badDigestPart.exists())
            assertEquals("existing-good-model", target.readText())

            // 2. Implausible size (severely truncated vs expectedApproxBytes) must fail even if digest matches
            val tinyBytes = "tiny".toByteArray()
            val badSizePart = File(dir, "detector.onnx.part").apply { writeBytes(tinyBytes) }
            assertFailsWith<IllegalStateException> {
                LocalOcrPluginManager.commitVerifiedPartFile(
                    part = badSizePart,
                    target = target,
                    expectedSha256 = sha256Hex(tinyBytes),
                    expectedApproxBytes = 10_000L,
                )
            }
            assertFalse(badSizePart.exists())
            assertEquals("existing-good-model", target.readText())

            // 3. Blank SHA-256 must fail and keep existing target intact
            val blankShaPart = File(dir, "detector.onnx.part").apply { writeText("no-digest-bytes") }
            assertFailsWith<IllegalStateException> {
                LocalOcrPluginManager.commitVerifiedPartFile(
                    part = blankShaPart,
                    target = target,
                    expectedSha256 = "",
                    expectedApproxBytes = blankShaPart.length(),
                )
            }
            assertFalse(blankShaPart.exists())
            assertEquals("existing-good-model", target.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun commitVerifiedPartFileReplacesExistingTargetWhenDigestAndSizeMatch() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-ocr-commit-").toFile()
        try {
            val target = File(dir, "detector.onnx").apply { writeText("old-version") }
            val newBytes = "verified-new-model-payload".toByteArray()
            val part = File(dir, "detector.onnx.part").apply { writeBytes(newBytes) }

            LocalOcrPluginManager.commitVerifiedPartFile(
                part = part,
                target = target,
                expectedSha256 = sha256Hex(newBytes).uppercase(),
                expectedApproxBytes = newBytes.size.toLong(),
                replaceExisting = { staged, dst ->
                    assertTrue(dst.delete())
                    assertTrue(staged.renameTo(dst))
                },
            )

            assertFalse(part.exists())
            assertEquals("verified-new-model-payload", target.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun nativePdfBackendStatusExplicitlyDistinguishesCorePresenceFromPdfiumAvailability() {
        val statuses = NativePdfBackendStatus.entries.toSet()
        assertTrue(NativePdfBackendStatus.UNLOADED in statuses)
        assertTrue(NativePdfBackendStatus.NATIVE_PDFIUM in statuses)
        assertTrue(NativePdfBackendStatus.PDFBOX_CORE_MISSING in statuses)
        assertTrue(NativePdfBackendStatus.PDFBOX_PDFIUM_MISSING in statuses)
        assertTrue(NativePdfBackendStatus.PDFBOX_PDFIUM_INIT_FAILED in statuses)
    }

    @Test
    fun panelDetectorUnloadTargetsPanelInsteadOfOcr() {
        assertEquals("all", LocalOcrPluginManager.unloadTargetForPack(LocalOcrPackId.BASE_RUNTIME))
        assertEquals("panel", LocalOcrPluginManager.unloadTargetForPack(LocalOcrPackId.PANEL_DETECTOR))
        assertEquals("ocr", LocalOcrPluginManager.unloadTargetForPack(LocalOcrPackId.PPOCR_V6_SMALL))
        assertEquals("ocr", LocalOcrPluginManager.unloadTargetForPack(LocalOcrPackId.INPAINT_LAMA_INT8))

        assertEquals("all", LocalOcrPluginManager.unloadTargetForArtifactFile(File("bin/gamanga_ai_core.dll")))
        assertEquals("panel", LocalOcrPluginManager.unloadTargetForArtifactFile(File("translate/models/panel/panel_detector.onnx")))
        assertEquals("panel", LocalOcrPluginManager.unloadTargetForArtifactFile(File("models/panel/alt_panel.onnx")))
        assertEquals("panel", LocalOcrPluginManager.unloadTargetForArtifactFile(File("translate\\models\\panel\\alt_panel.onnx")))
        assertEquals("panel", LocalOcrPluginManager.unloadTargetForArtifactFile(File("panel_detector.onnx")))
        assertEquals("ocr", LocalOcrPluginManager.unloadTargetForArtifactFile(File("translate/models/ppocr-v6/PP-OCRv6_det_small.onnx")))
    }

    @Test
    fun deleteQuietlyWithRetryAndOrphanCleanupRemoveTempArtifacts() = runBlocking {
        val tempDir = Files.createTempDirectory("gamanga-safe-del-test").toFile()
        try {
            val part = File(tempDir, "model.onnx.part").apply { writeText("partial") }
            val old = File(tempDir, "model.onnx.old").apply { writeText("old") }
            assertTrue(app.gamanga.desktop.core.SafeFileOps.deleteQuietlyWithRetry(part))
            assertFalse(part.exists())
            assertTrue(app.gamanga.desktop.core.SafeFileOps.deleteDirQuietlyWithRetry(tempDir))
            assertFalse(old.exists())
            assertFalse(tempDir.exists())
        } finally {
            if (tempDir.exists()) tempDir.deleteRecursively()
        }
    }
}
