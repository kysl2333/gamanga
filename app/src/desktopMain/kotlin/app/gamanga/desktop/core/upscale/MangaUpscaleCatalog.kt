package app.gamanga.desktop.core.upscale

import app.gamanga.desktop.core.translate.LocalOcrPluginCatalog
import app.gamanga.desktop.core.translate.PluginDownloadMirror
import app.gamanga.desktop.core.translate.PluginFileArtifact
import app.gamanga.desktop.data.LibraryRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 漫画超分辨率内置模型选项（2× 放大，纯 ONNX DirectML/CPU 推理）。 */
enum class UpscaleModelId(
    val id: String,
    val label: String,
    val shortLabel: String,
    val range255: Boolean,
    val directMlCompatible: Boolean = true,
) {
    SPAN_2X(
        id = "span_2x",
        label = "SPAN 2×（轻量极速）",
        shortLabel = "SPAN 2×",
        range255 = false,
        directMlCompatible = true,
    ),
    REAL_CUGAN_2X(
        id = "real_cugan_2x",
        label = "Real-CUGAN 2×（动漫精修）",
        shortLabel = "Real-CUGAN",
        range255 = true,
        // CONSTRAINT: sidecar onnx_dml_fix 在加载时将负填充 Pad 跳连改写为等价 Slice，确保 DirectML GPU 色准与秒级推理。
        directMlCompatible = true,
    );

    companion object {
        fun of(id: String?): UpscaleModelId =
            entries.firstOrNull { it.id == id } ?: SPAN_2X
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
 * 漫画超分辨率插件模型清单。
 *
 * CONSTRAINT: 全部模型均走纯 ASCII 路径存入 `plugins/upscale/models/`，
 * 下载优先走国内免费镜像（hf-mirror.com）并自动回退 Hugging Face 官方源，严格校验 SHA-256。
 */
object MangaUpscalePluginCatalog {

    val specs: List<UpscaleModelSpec> = listOf(
        UpscaleModelSpec(
            id = UpscaleModelId.SPAN_2X,
            title = "SPAN 2×（HFA2k 轻量二次元）",
            badge = "极速推荐",
            description = "现代轻量 SPAN 架构（2xHFA2k_LUDVAE_SPAN），去压缩噪点与线条锐化均衡，推理极快适合边翻页与条漫流畅阅读。",
            approxSizeLabel = "1.6 MB",
            artifact = PluginFileArtifact(
                relativePath = "models/2xHFA2k_LUDVAE_SPAN_fp32_opset17.onnx",
                hfRepo = "nesaorg/2xHFA2k_LUDVAE_SPAN_fp32_opset17",
                hfPath = "2xHFA2k_LUDVAE_SPAN_fp32_opset17.onnx",
                approxBytes = 1_655_053L,
                sha256 = "9302e8bdacfb66da0c83d6121cb55b39f34341896fc6b7141133640f9c0f85b4",
            ),
        ),
        UpscaleModelSpec(
            id = UpscaleModelId.REAL_CUGAN_2X,
            title = "Real-CUGAN v3 2×（动漫精修）",
            badge = "画质优先",
            description = "百万级动漫数据训练的经典 U-Net 超分（Real-CUGAN v3 2×），线条锐利且保留原画风与黑白网点，速度与画质均衡。",
            approxSizeLabel = "5.2 MB",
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

    fun resolveDownloadUrls(
        artifact: PluginFileArtifact,
        mirror: PluginDownloadMirror,
    ): List<String> = LocalOcrPluginCatalog.resolveDownloadUrls(artifact, mirror)
}

data class UpscaleSettings(
    val enabled: Boolean = false,
    val model: UpscaleModelId = UpscaleModelId.SPAN_2X,
    val gpuAcceleration: Boolean = true,
    val downloadMirror: PluginDownloadMirror = PluginDownloadMirror.DOMESTIC_FIRST,
)

object MangaUpscaleStore {

    const val PREF_ENABLED = "upscale.enabled"
    const val PREF_MODEL = "upscale.model"
    const val PREF_GPU = "upscale.gpu"
    const val PREF_MIRROR = "upscale.mirror"

    private val _settings = MutableStateFlow(UpscaleSettings())
    val settings: StateFlow<UpscaleSettings> = _settings.asStateFlow()

    fun loadFrom(repository: LibraryRepository) {
        _settings.value = UpscaleSettings(
            enabled = repository.getPref(PREF_ENABLED) == "1",
            model = UpscaleModelId.of(repository.getPref(PREF_MODEL)),
            gpuAcceleration = repository.getPref(PREF_GPU) != "0",
            downloadMirror = PluginDownloadMirror.of(repository.getPref(PREF_MIRROR)),
        )
    }

    fun save(next: UpscaleSettings, repository: LibraryRepository) {
        _settings.value = next
        repository.setPrefAsync(PREF_ENABLED, if (next.enabled) "1" else "0")
        repository.setPrefAsync(PREF_MODEL, next.model.id)
        repository.setPrefAsync(PREF_GPU, if (next.gpuAcceleration) "1" else "0")
        repository.setPrefAsync(PREF_MIRROR, next.downloadMirror.id)
    }
}
