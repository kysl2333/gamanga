package app.gamanga.desktop.core.upscale

import app.gamanga.desktop.core.translate.LocalOcrPluginCatalog
import app.gamanga.desktop.core.translate.PluginDownloadMirror
import app.gamanga.desktop.core.translate.PluginFileArtifact
import app.gamanga.desktop.data.LibraryRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 漫画超分辨率内置模型选项（轻量 ArtCNN 2× + 高精度 Real-CUGAN 2× Vulkan/DirectML）。 */
enum class UpscaleModelId(
    val id: String,
    val label: String,
    val shortLabel: String,
    val range255: Boolean,
    val isUltraLight: Boolean = false,
    val requiresGpu: Boolean = false,
) {
    ARTCNN_C4F32_2X(
        id = "artcnn_c4f32_2x",
        label = "轻量（ArtCNN 2×）",
        shortLabel = "轻量",
        range255 = false,
        isUltraLight = true,
        requiresGpu = false,
    ),
    REAL_CUGAN_2X(
        id = "real_cugan_2x",
        label = "高精度（Real-CUGAN 2×）",
        shortLabel = "高精度",
        range255 = true,
        isUltraLight = false,
        requiresGpu = true,
    );

    companion object {
        fun of(id: String?): UpscaleModelId =
            entries.firstOrNull { it.id == id } ?: ARTCNN_C4F32_2X
    }
}

data class UpscaleModelSpec(
    val id: UpscaleModelId,
    val title: String,
    val badge: String,
    val description: String,
    val approxSizeLabel: String,
    val artifact: PluginFileArtifact,
)

/**
 * 漫画超分辨率插件模型清单（2 档 2× AI ONNX 模型）。
 *
 * CONSTRAINT: 全部模型均走纯 ASCII 路径存入 `plugins/upscale/models/`，
 * 下载优先走国内免费镜像（GitHub 国内代理 / hf-mirror.com）并自动回退官方源，严格校验 SHA-256。
 */
object MangaUpscalePluginCatalog {

    val specs: List<UpscaleModelSpec> = listOf(
        UpscaleModelSpec(
            id = UpscaleModelId.ARTCNN_C4F32_2X,
            title = "轻量（ArtCNN 2×）",
            badge = "核显推荐",
            description = "实时动漫亮度卷积网络（ArtCNN C4F32 DS，48k 参数，MIT 协议），线条干净无油画感，黑白漫原生单通道 3× 提速、彩漫 YCbCr 核显零压力。",
            approxSizeLabel = "189 KB",
            artifact = PluginFileArtifact(
                relativePath = "models/ArtCNN_C4F32_DS.onnx",
                domesticMirrorUrls = listOf(
                    "https://gh-proxy.com/https://github.com/Artoriuz/ArtCNN/releases/download/v1.6.2/ArtCNN_C4F32_DS.onnx",
                    "https://ghproxy.net/https://github.com/Artoriuz/ArtCNN/releases/download/v1.6.2/ArtCNN_C4F32_DS.onnx",
                ),
                officialDirectUrl = "https://github.com/Artoriuz/ArtCNN/releases/download/v1.6.2/ArtCNN_C4F32_DS.onnx",
                approxBytes = 193_088L,
                sha256 = "44b9e9bb2e5c3846f52cf354792a20b736554c39837561741fc17aec01046d85",
            ),
        ),
        UpscaleModelSpec(
            id = UpscaleModelId.REAL_CUGAN_2X,
            title = "高精度（Real-CUGAN 2×）",
            badge = "GPU 加速",
            description = "百万级动漫数据训练的经典 U-Net 超分（Real-CUGAN 2×），独显与兼容显卡优先走 NCNN + Vulkan；核显自动走 FP16 共享 DirectML 异步计算队列、非翻译态温和预读 1 页并与本地 OCR 翻译显存互斥防驱动超时（纯 CPU 模式禁用）。",
            approxSizeLabel = "5.2–9.2 MB",
            artifact = PluginFileArtifact(
                relativePath = "models/Real-CUGAN_v3_2x_fp32.onnx",
                hfRepo = "lingxin07/QualityScaler-Go_models",
                hfPath = "Real-CUGAN_v3_2x/Real-CUGAN_v3_2x_fp32.onnx",
                approxBytes = 5_172_789L,
                sha256 = "94a33ba26f17fd9b3b78930aa3da40040abdb3ea44d2e402e0a640683d8624cc",
            ),
        ),
    )

    fun specOf(id: UpscaleModelId): UpscaleModelSpec = specs.first { it.id == id }

    fun isSpecAutoDownloadable(spec: UpscaleModelSpec): Boolean =
        spec.artifact.isAutoDownloadEligible()

    fun resolveDownloadUrls(
        artifact: PluginFileArtifact,
        mirror: PluginDownloadMirror,
    ): List<String> = LocalOcrPluginCatalog.resolveDownloadUrls(artifact, mirror)
}

data class UpscaleSettings(
    /** 设置页总开关：完整版首次安装默认开启，轻量版未装模型默认关闭。 */
    val pluginEnabled: Boolean = false,
    /** 阅读器内是否开启超分：首次安装默认关闭，用户在阅读器内开启后自动持久化继承。 */
    val enabled: Boolean = false,
    val model: UpscaleModelId = UpscaleModelId.ARTCNN_C4F32_2X,
    val gpuAcceleration: Boolean = true,
    val downloadMirror: PluginDownloadMirror = PluginDownloadMirror.DOMESTIC_FIRST,
)

object MangaUpscaleStore {

    const val PREF_PLUGIN_ENABLED = "upscale.pluginEnabled"
    const val PREF_ENABLED = "upscale.enabled"
    const val PREF_MODEL = "upscale.model"
    const val PREF_GPU = "upscale.gpu"
    const val PREF_MIRROR = "upscale.mirror"

    private val _settings = MutableStateFlow(UpscaleSettings())
    val settings: StateFlow<UpscaleSettings> = _settings.asStateFlow()

    fun loadFrom(repository: LibraryRepository) {
        val storedReaderEnabled = repository.getPref(PREF_ENABLED)
        val readerEnabled = storedReaderEnabled == "1"
        val storedPluginEnabled = repository.getPref(PREF_PLUGIN_ENABLED)
        val pluginEnabled = when {
            storedPluginEnabled != null -> storedPluginEnabled == "1"
            readerEnabled -> true
            else -> MangaUpscalePluginManager.isRuntimeReady() &&
                UpscaleModelId.entries.any { MangaUpscalePluginManager.isModelInstalled(it) }
        }
        _settings.value = UpscaleSettings(
            pluginEnabled = pluginEnabled,
            enabled = readerEnabled,
            model = UpscaleModelId.of(repository.getPref(PREF_MODEL)),
            gpuAcceleration = repository.getPref(PREF_GPU) != "0",
            downloadMirror = PluginDownloadMirror.of(repository.getPref(PREF_MIRROR)),
        )
    }

    fun save(next: UpscaleSettings, repository: LibraryRepository) {
        _settings.value = next
        repository.setPrefAsync(PREF_PLUGIN_ENABLED, if (next.pluginEnabled) "1" else "0")
        repository.setPrefAsync(PREF_ENABLED, if (next.enabled) "1" else "0")
        repository.setPrefAsync(PREF_MODEL, next.model.id)
        repository.setPrefAsync(PREF_GPU, if (next.gpuAcceleration) "1" else "0")
        repository.setPrefAsync(PREF_MIRROR, next.downloadMirror.id)
    }
}
