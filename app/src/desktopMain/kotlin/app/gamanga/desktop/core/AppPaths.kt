package app.gamanga.desktop.core

import java.io.File
import java.nio.file.Path
import java.nio.file.Paths
import java.util.UUID

/**
 * 统一应用数据、日志目录与目录可写性探针，避免在各模块重复拼接路径。
 */
object AppPaths {

    fun defaultDataDir(): Path = Paths.get(
        System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home"),
        "Gamanga",
    )

    fun defaultLogDir(): Path = defaultDataDir().resolve("logs")

    fun isWritableDirCandidate(dir: File, probePrefix: String = ".gamanga-write-probe-"): Boolean = runCatching {
        if (!dir.exists() && !dir.mkdirs()) return false
        if (!dir.isDirectory) return false
        val probe = File(dir, "$probePrefix${UUID.randomUUID()}.tmp")
        probe.writeBytes(byteArrayOf(1))
        probe.delete()
        true
    }.getOrDefault(false)
}
