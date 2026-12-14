package app.gamanga.desktop.core.translate

import app.gamanga.desktop.data.LibraryRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 本地 OCR 与智能擦除插件下载线路（默认国内免费镜像优先，自动回退官方源）。
 */
enum class PluginDownloadMirror(val id: String, val label: String, val shortLabel: String) {
    DOMESTIC_FIRST("domestic_first", "国内镜像优先", "国内镜像优先"),
    OFFICIAL_HF("official_hf", "Hugging Face 官方优先", "HF 官方优先");

    companion object {
        fun of(id: String?): PluginDownloadMirror =
            entries.firstOrNull { it.id == id } ?: DOMESTIC_FIRST
    }
}

/** 漫画气泡/文字检测模型档位。 */
enum class OcrDetectorTier(
    val id: String,
    val label: String,
    val shortLabel: String,
    val packId: LocalOcrPackId,
) {
    BALANCED_INT8("balanced_int8", "GPU 推荐版（43.8 MB · DirectML 加速）", "GPU 推荐版", LocalOcrPackId.DETECTOR_BALANCED),
    FAST_INT8("fast_int8", "CPU 轻量版（11.1 MB · 仅 CPU）", "CPU 轻量版", LocalOcrPackId.DETECTOR_FAST);

    companion object {
        fun of(id: String?): OcrDetectorTier =
            entries.firstOrNull { it.id == id } ?: BALANCED_INT8
    }
}

/** 文本识别模型档位（基础多语 PP-OCRv6 小型 vs 扩展高精度 Hayai-OCR v2.7）。 */
enum class OcrRecognizerTier(
    val id: String,
    val label: String,
    val shortLabel: String,
    val packId: LocalOcrPackId,
) {
    PPOCR_V6_SMALL("ppocr_v6_small", "PP-OCRv6 小型（中英日 · 开箱）", "PP-OCRv6 小型", LocalOcrPackId.PPOCR_V6_SMALL),
    HAYAI_V27_QUANT("hayai_v27_quant", "Hayai-OCR v2.7 量化（日英高精度）", "Hayai-OCR v2.7", LocalOcrPackId.OCR_HAYAI_V27_QUANT);

    companion object {
        fun of(id: String?): OcrRecognizerTier =
            entries.firstOrNull { it.id == id } ?: PPOCR_V6_SMALL
    }
}

/** 文字检测处理策略（默认固定准确优先，保证小字与竖排召回率）。 */
enum class OcrDetectPriority(val id: String, val label: String, val maxSidePx: Int) {
    ACCURACY("accuracy", "准确优先", 1600);

    companion object {
        fun of(id: String?): OcrDetectPriority = ACCURACY
    }
}

/**
 * 本地 OCR 与擦除插件包标识（基础必选包 + 3 个按需扩展包）。
 */
enum class LocalOcrPackId(val id: String, val requiredForBase: Boolean) {
    BASE_RUNTIME("base_runtime", true),
    DETECTOR_BALANCED("detector_balanced", true),
    PPOCR_V6_SMALL("ppocr_v6_small", true),
    INPAINT_LAMA_INT8("inpaint_lama_int8", false),
    OCR_HAYAI_V27_QUANT("ocr_hayai_v27_quant", false),
    DETECTOR_FAST("detector_fast", false),
}

data class PluginFileArtifact(
    /** 相对 `plugins/translate/` 的落盘路径（纯 ASCII）。 */
    val relativePath: String,
    /** Hugging Face 仓库路径，格式 `owner/repo`；为空表示直接走自定义 URL 或本地编译产物。 */
    val hfRepo: String = "",
    /** Hugging Face 仓库内文件路径（resolve/main/<hfPath>）。 */
    val hfPath: String = "",
    /** 可选国内直链（如魔搭 ModelScope 或国内镜像直链），优先于通用 hf-mirror。 */
    val domesticDirectUrl: String = "",
    /** 预期大小估算（字节），用于界面展示。 */
    val approxBytes: Long,
    /** 可选 SHA-256 校验值（小写 64 位 hex，留空则仅校验非空与完整性）。 */
    val sha256: String = "",
)

/** 本地 OCR 插件清单分组类别（用于设置页分段排版与统一前缀标识）。 */
enum class LocalOcrPackCategory(val label: String) {
    RUNTIME("推理底座"),
    OCR("OCR 文字识别"),
    DETECTOR("漫画气泡检测"),
    INPAINT("智能背景擦除"),
}

data class LocalOcrPackSpec(
    val id: LocalOcrPackId,
    val category: LocalOcrPackCategory,
    val title: String,
    val badge: String,
    val description: String,
    val approxSizeLabel: String,
    val requiredForBase: Boolean,
    val files: List<PluginFileArtifact>,
    /** 仅需本地编译或外部投放（暂无公网直链）时为 true。 */
    val localBuildOnly: Boolean = false,
)

/**
 * 本地 OCR 与智能擦除插件目录清单。
 *
 * CONSTRAINT: 全部模型均选用 Apache-2.0 / MIT 开源友好权重，且按纯 ASCII 路径存入 `plugins/translate/`，
 * 下载优先走国内免费镜像（ModelScope / hf-mirror.com）并自动回退官方源。
 */
object LocalOcrPluginCatalog {

    const val HF_OFFICIAL_HOST = "https://huggingface.co"
    const val HF_DOMESTIC_MIRROR_HOST = "https://hf-mirror.com"

    val packs: List<LocalOcrPackSpec> = listOf(
        LocalOcrPackSpec(
            id = LocalOcrPackId.BASE_RUNTIME,
            category = LocalOcrPackCategory.RUNTIME,
            title = "推理底座 · Rust 本地 AI 引擎（进程内 DLL · DirectML + CPU）",
            badge = "必选底座",
            description = "进程内动态库（gamanga_ai_core.dll + DirectML GPU / CPU 自动回退，零子进程拉起防杀软误报），可由仓库 sidecar/ocr-worker 编译生成至 translate/bin/。",
            approxSizeLabel = "约 35 MB",
            requiredForBase = true,
            localBuildOnly = true,
            files = listOf(
                PluginFileArtifact(
                    relativePath = "bin/gamanga_ai_core.dll",
                    approxBytes = 4L * 1024 * 1024,
                ),
            ),
        ),
        LocalOcrPackSpec(
            id = LocalOcrPackId.PPOCR_V6_SMALL,
            category = LocalOcrPackCategory.OCR,
            title = "OCR · PP-OCRv6 小型多语识别包",
            badge = "必选基础",
            description = "PaddleOCR 最新一代 PP-OCRv6 small（单模型支持中 / 日 / 英等 50 语，魔搭 ModelScope 国内直连，内置字符字典）。",
            approxSizeLabel = "约 30 MB",
            requiredForBase = true,
            files = listOf(
                PluginFileArtifact(
                    relativePath = "models/ppocr-v6/PP-OCRv6_det_small.onnx",
                    hfRepo = "DjB314/RapidOCR",
                    hfPath = "v3.9.2/onnx/PP-OCRv6/det/PP-OCRv6_det_small.onnx",
                    domesticDirectUrl = "https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/v3.9.2/onnx/PP-OCRv6/det/PP-OCRv6_det_small.onnx",
                    approxBytes = 9_930_000L,
                    sha256 = "090f04abcd9d9a7498bc4ebf677e4cb9bdce1fe4197ddb7e529f1ef44e1ff94f",
                ),
                PluginFileArtifact(
                    relativePath = "models/ppocr-v6/PP-OCRv6_rec_small.onnx",
                    hfRepo = "DjB314/RapidOCR",
                    hfPath = "v3.9.2/onnx/PP-OCRv6/rec/PP-OCRv6_rec_small.onnx",
                    domesticDirectUrl = "https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/v3.9.2/onnx/PP-OCRv6/rec/PP-OCRv6_rec_small.onnx",
                    approxBytes = 21_240_000L,
                    sha256 = "6f327246b50388f3c176ae304bd95767ea6dc0c9ae92153ef8cbe210b3c14884",
                ),
            ),
        ),
        LocalOcrPackSpec(
            id = LocalOcrPackId.OCR_HAYAI_V27_QUANT,
            category = LocalOcrPackCategory.OCR,
            title = "OCR · Hayai-OCR v2.7 量化版（日英高精度）",
            badge = "扩展包",
            description = "基于 JustANormalTinkerer/hayai-ocr-v2.7-supernova 的整框（crop-level）视觉语言 OCR，一包通吃日漫竖排与英漫复杂字体。",
            approxSizeLabel = "约 160 MB",
            requiredForBase = false,
            files = listOf(
                PluginFileArtifact(
                    relativePath = "models/hayai-v27/config.json",
                    hfRepo = "JustANormalTinkerer/hayai-ocr-v2.7-supernova",
                    hfPath = "config.json",
                    approxBytes = 4_096L,
                ),
                PluginFileArtifact(
                    relativePath = "models/hayai-v27/tokenizer.json",
                    hfRepo = "JustANormalTinkerer/hayai-ocr-v2.7-supernova",
                    hfPath = "tokenizer.json",
                    approxBytes = 1_300_000L,
                ),
            ),
        ),
        LocalOcrPackSpec(
            id = LocalOcrPackId.DETECTOR_BALANCED,
            category = LocalOcrPackCategory.DETECTOR,
            title = "漫画气泡检测 · GPU 推荐版",
            badge = "必选基础",
            description = "RT-DETR v2 DirectML 兼容版（detector_int8.onnx），原生支持 N/A/I 显卡 GPU 加速且小字气泡检出率更高。",
            approxSizeLabel = "43.8 MB",
            requiredForBase = true,
            files = listOf(
                PluginFileArtifact(
                    relativePath = "models/detector/detector_int8.onnx",
                    hfRepo = "ogkalu/comic-text-and-bubble-detector",
                    hfPath = "detector_int8.onnx",
                    approxBytes = 45_920_000L,
                ),
            ),
        ),
        LocalOcrPackSpec(
            id = LocalOcrPackId.DETECTOR_FAST,
            category = LocalOcrPackCategory.DETECTOR,
            title = "漫画气泡检测 · CPU 轻量版",
            badge = "扩展包",
            description = "RT-DETR v2 精简版（detector-v4-s_int8.onnx），体积仅 11.1 MB；该权重仅支持 CPU 推理，无独显/核显加速需求时可选。",
            approxSizeLabel = "11.1 MB",
            requiredForBase = false,
            files = listOf(
                PluginFileArtifact(
                    relativePath = "models/detector/detector-v4-s_int8.onnx",
                    hfRepo = "ogkalu/comic-text-and-bubble-detector",
                    hfPath = "detector-v4-s_int8.onnx",
                    approxBytes = 11_640_000L,
                ),
            ),
        ),
        LocalOcrPackSpec(
            id = LocalOcrPackId.INPAINT_LAMA_INT8,
            category = LocalOcrPackCategory.INPAINT,
            title = "智能背景擦除 · LaMa FP16 GPU",
            badge = "扩展包",
            description = "纯白气泡保持 0ms 纯色填充；遇到网点底与彩漫压图文字时调用 LaMa FP16 模型（无 FFT 算子限制，全平台 DirectML GPU 加速）。",
            approxSizeLabel = "约 107 MB",
            requiredForBase = false,
            files = listOf(
                PluginFileArtifact(
                    relativePath = "models/inpaint/lama-manga-512-fp16w.onnx",
                    hfRepo = "c0ffeeOverdose/arn-manga-models",
                    hfPath = "lama-manga-512-fp16w.onnx",
                    approxBytes = 111_851_312L,
                    sha256 = "135e4eadb08c16372b8f212686aa59e03a3b185b7a33b9e947ee1e59d8d5e3c6",
                ),
            ),
        ),
    )

    fun specOf(id: LocalOcrPackId): LocalOcrPackSpec =
        packs.first { it.id == id }

    /**
     * 按用户选择的线路生成有序下载候选地址列表（失败时依次自动回退）。
     */
    fun resolveDownloadUrls(artifact: PluginFileArtifact, mirror: PluginDownloadMirror): List<String> {
        val urls = LinkedHashSet<String>()
        val hasHf = artifact.hfRepo.isNotBlank() && artifact.hfPath.isNotBlank()
        val hfMirrorUrl = if (hasHf) "$HF_DOMESTIC_MIRROR_HOST/${artifact.hfRepo}/resolve/main/${artifact.hfPath}" else ""
        val hfOfficialUrl = if (hasHf) "$HF_OFFICIAL_HOST/${artifact.hfRepo}/resolve/main/${artifact.hfPath}" else ""

        when (mirror) {
            PluginDownloadMirror.DOMESTIC_FIRST -> {
                if (artifact.domesticDirectUrl.isNotBlank()) urls += artifact.domesticDirectUrl
                if (hfMirrorUrl.isNotBlank()) urls += hfMirrorUrl
                if (hfOfficialUrl.isNotBlank()) urls += hfOfficialUrl
            }
            PluginDownloadMirror.OFFICIAL_HF -> {
                if (hfOfficialUrl.isNotBlank()) urls += hfOfficialUrl
                if (hfMirrorUrl.isNotBlank()) urls += hfMirrorUrl
                if (artifact.domesticDirectUrl.isNotBlank()) urls += artifact.domesticDirectUrl
            }
        }
        return urls.toList()
    }
}

/**
 * 本地 OCR 与智能擦除运行配置（参考 Snow Shot 性能与常驻控制面板）。
 */
data class LocalOcrSettings(
    val enabled: Boolean = false,
    val detectorTier: OcrDetectorTier = OcrDetectorTier.BALANCED_INT8,
    val recognizerTier: OcrRecognizerTier = OcrRecognizerTier.PPOCR_V6_SMALL,
    val inpaintEnabled: Boolean = false,
    val detectPriority: OcrDetectPriority = OcrDetectPriority.ACCURACY,
    val gpuAcceleration: Boolean = true,
    /** 默认自动行为：仅在阅读器点击 AI 翻译按钮/触发翻译时拉起常驻，关闭所有阅读器立即释放。 */
    val residentProcess: Boolean = true,
    /** 默认自动行为：打开阅读器翻译时自动预热所选模型。 */
    val modelWarmup: Boolean = true,
    val idleShutdownMinutes: Int = 5,
    val mirrorMode: PluginDownloadMirror = PluginDownloadMirror.DOMESTIC_FIRST,
) {
    val effectiveWarmup: Boolean get() = residentProcess && modelWarmup

    companion object {
        const val KEY_ENABLED = "plugin.localOcr.enabled"
        const val KEY_DETECTOR_TIER = "plugin.localOcr.detectorTier"
        const val KEY_RECOGNIZER_TIER = "plugin.localOcr.recognizerTier"
        const val KEY_INPAINT_ENABLED = "plugin.localOcr.inpaintEnabled"
        const val KEY_DETECT_PRIORITY = "plugin.localOcr.detectPriority"
        const val KEY_GPU_ACCEL = "plugin.localOcr.gpuAcceleration"
        const val KEY_RESIDENT = "plugin.localOcr.residentProcess"
        const val KEY_WARMUP = "plugin.localOcr.modelWarmup"
        const val KEY_IDLE_MINUTES = "plugin.localOcr.idleShutdownMinutes"
        const val KEY_MIRROR = "plugin.localOcr.mirrorMode"
    }
}

object LocalOcrStore {
    private val _settings = MutableStateFlow(LocalOcrSettings())
    val settings: StateFlow<LocalOcrSettings> = _settings.asStateFlow()

    fun loadFrom(repository: LibraryRepository): LocalOcrSettings {
        val storedEnabled = repository.getPref(LocalOcrSettings.KEY_ENABLED)
        val loaded = LocalOcrSettings(
            // 首次安装时：完整版已随包携带基础包则默认开启，轻量版未安装则默认关闭
            enabled = if (storedEnabled != null) storedEnabled == "1" else LocalOcrPluginManager.isBaseReady(),
            detectorTier = OcrDetectorTier.of(repository.getPref(LocalOcrSettings.KEY_DETECTOR_TIER)),
            recognizerTier = OcrRecognizerTier.of(repository.getPref(LocalOcrSettings.KEY_RECOGNIZER_TIER)),
            inpaintEnabled = repository.getPref(LocalOcrSettings.KEY_INPAINT_ENABLED) == "1",
            detectPriority = OcrDetectPriority.of(repository.getPref(LocalOcrSettings.KEY_DETECT_PRIORITY)),
            gpuAcceleration = repository.getPref(LocalOcrSettings.KEY_GPU_ACCEL) != "0",
            residentProcess = repository.getPref(LocalOcrSettings.KEY_RESIDENT) != "0",
            modelWarmup = repository.getPref(LocalOcrSettings.KEY_WARMUP) != "0",
            idleShutdownMinutes = repository.getPref(LocalOcrSettings.KEY_IDLE_MINUTES)?.toIntOrNull()?.coerceIn(1, 60) ?: 5,
            mirrorMode = PluginDownloadMirror.of(repository.getPref(LocalOcrSettings.KEY_MIRROR)),
        )
        _settings.value = loaded
        return loaded
    }

    fun save(next: LocalOcrSettings, repository: LibraryRepository) {
        val normalized = next.copy(
            idleShutdownMinutes = next.idleShutdownMinutes.coerceIn(1, 60),
        )
        _settings.value = normalized
        repository.setPrefAsync(LocalOcrSettings.KEY_ENABLED, if (normalized.enabled) "1" else "0")
        repository.setPrefAsync(LocalOcrSettings.KEY_DETECTOR_TIER, normalized.detectorTier.id)
        repository.setPrefAsync(LocalOcrSettings.KEY_RECOGNIZER_TIER, normalized.recognizerTier.id)
        repository.setPrefAsync(LocalOcrSettings.KEY_INPAINT_ENABLED, if (normalized.inpaintEnabled) "1" else "0")
        repository.setPrefAsync(LocalOcrSettings.KEY_DETECT_PRIORITY, normalized.detectPriority.id)
        repository.setPrefAsync(LocalOcrSettings.KEY_GPU_ACCEL, if (normalized.gpuAcceleration) "1" else "0")
        repository.setPrefAsync(LocalOcrSettings.KEY_RESIDENT, if (normalized.residentProcess) "1" else "0")
        repository.setPrefAsync(LocalOcrSettings.KEY_WARMUP, if (normalized.modelWarmup) "1" else "0")
        repository.setPrefAsync(LocalOcrSettings.KEY_IDLE_MINUTES, normalized.idleShutdownMinutes.toString())
        repository.setPrefAsync(LocalOcrSettings.KEY_MIRROR, normalized.mirrorMode.id)
    }
}
