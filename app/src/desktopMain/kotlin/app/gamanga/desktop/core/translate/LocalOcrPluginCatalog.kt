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

/** 文本识别模型档位（当前仅开放已实现的 PP-OCRv6 小型；保留历史枚举项以兼容旧配置迁移）。 */
enum class OcrRecognizerTier(
    val id: String,
    val label: String,
    val shortLabel: String,
    val packId: LocalOcrPackId,
    val implemented: Boolean = true,
) {
    PPOCR_V6_SMALL("ppocr_v6_small", "PP-OCRv6 小型（中英日通用）", "PP-OCRv6 小型", LocalOcrPackId.PPOCR_V6_SMALL, implemented = true),
    HAYAI_V27_QUANT("hayai_v27_quant", "Hayai-OCR v2.7 量化（日英高精度）", "Hayai-OCR v2.7", LocalOcrPackId.OCR_HAYAI_V27_QUANT, implemented = false);

    companion object {
        val selectableEntries: List<OcrRecognizerTier> = entries.filter { it.implemented }

        fun normalizeImplemented(tier: OcrRecognizerTier): OcrRecognizerTier =
            if (tier.implemented) tier else PPOCR_V6_SMALL

        fun of(id: String?): OcrRecognizerTier {
            val matched = entries.firstOrNull { it.id == id }
            return if (matched != null && matched.implemented) matched else PPOCR_V6_SMALL
        }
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
    PANEL_DETECTOR("panel_detector", false),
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
    /** 可选额外国内镜像候选列表（如 GitHub Releases 国内代理），按顺序回退。 */
    val domesticMirrorUrls: List<String> = emptyList(),
    /** 可选官方直链（如 GitHub Releases 原始地址），用于非 Hugging Face 托管产物。 */
    val officialDirectUrl: String = "",
    /** 预期大小估算（字节），用于界面展示与下载大小合理性校验。 */
    val approxBytes: Long,
    /** SHA-256 校验值（64 位十六进制）；所有允许自动下载的模型产物均必须填写且非空。 */
    val sha256: String = "",
) {
    fun hasValidSha256(): Boolean = SHA256_HEX_REGEX.matches(sha256.trim())

    fun hasRemoteSource(): Boolean =
        (hfRepo.isNotBlank() && hfPath.isNotBlank()) ||
            domesticDirectUrl.isNotBlank() ||
            domesticMirrorUrls.any { it.isNotBlank() } ||
            officialDirectUrl.isNotBlank()

    /**
     * CONSTRAINT: 仅当远端来源、正数大小估算与 64 位十六进制 SHA-256 摘要全部齐备时才允许自动下载；
     * 缺少摘要的条目只能以本地手动投放方式使用。
     */
    fun isAutoDownloadEligible(): Boolean =
        hasRemoteSource() && approxBytes > 0L && hasValidSha256()

    companion object {
        val SHA256_HEX_REGEX: Regex = Regex("^[0-9a-fA-F]{64}$")
    }
}

/** 本地 OCR 插件清单分组类别（用于设置页分段排版与统一前缀标识）。 */
enum class LocalOcrPackCategory(val label: String) {
    RUNTIME("推理底座"),
    OCR("OCR 文字识别"),
    DETECTOR("漫画气泡检测"),
    INPAINT("智能背景擦除"),
    PANEL("分格导览检测"),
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

    private val allPacks: List<LocalOcrPackSpec> = listOf(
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
                    approxBytes = 9_929_594L,
                    sha256 = "090f04abcd9d9a7498bc4ebf677e4cb9bdce1fe4197ddb7e529f1ef44e1ff94f",
                ),
                PluginFileArtifact(
                    relativePath = "models/ppocr-v6/PP-OCRv6_rec_small.onnx",
                    hfRepo = "DjB314/RapidOCR",
                    hfPath = "v3.9.2/onnx/PP-OCRv6/rec/PP-OCRv6_rec_small.onnx",
                    domesticDirectUrl = "https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/v3.9.2/onnx/PP-OCRv6/rec/PP-OCRv6_rec_small.onnx",
                    approxBytes = 21_234_383L,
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
                    approxBytes = 540L,
                    sha256 = "e5cf0e59b888ef29155edb40b28f42184b1e22523fca3b38ba62261e743cb91b",
                ),
                PluginFileArtifact(
                    relativePath = "models/hayai-v27/tokenizer.json",
                    hfRepo = "JustANormalTinkerer/hayai-ocr-v2.7-supernova",
                    hfPath = "tokenizer.json",
                    approxBytes = 1_247_253L,
                    sha256 = "f8a0a909c628a684fe463094614e236a8b1d3609e7770f77e7beafaf1056bf13",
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
                    approxBytes = 43_838_857L,
                    sha256 = "b5022ad46416b6fe4f88b0cc082cfd2ff5b1cfc624088c2f19879485493f5913",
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
                    approxBytes = 11_120_765L,
                    sha256 = "5fe9e4f576e49d4e7e8b0e029d6d3cdc252abd4694113e1cae120e62c931ea79",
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
        LocalOcrPackSpec(
            id = LocalOcrPackId.PANEL_DETECTOR,
            category = LocalOcrPackCategory.PANEL,
            title = "AI 分镜检测 · RF-DETR 漫画分格模型",
            badge = "可选",
            description = "基于 RF-DETR-Medium（Manga109-s 训练，Apache-2.0，Panel detection by Manga Panel Detector (forkger)）识别无框/异形格与对话排版方向；按需下载，卸载即释放空间。未下载时阅读器仍可使用内置轮廓切分。",
            approxSizeLabel = "约 121 MB",
            requiredForBase = false,
            localBuildOnly = false,
            files = listOf(
                PluginFileArtifact(
                    relativePath = "models/panel/panel_detector.onnx",
                    hfRepo = "forkger/manga-panel-rfdetr",
                    hfPath = "manga-panel-rfdetr-med-576.onnx",
                    approxBytes = 121L * 1024 * 1024,
                    sha256 = "38d42cd9717359914aa40376ec554c7741e4abf37c989ce8a16e6c7c9bc37a29",
                ),
            ),
        ),
    )

    // CONSTRAINT: 仅对外暴露推理引擎已实际实现的插件包，隐藏未实现的识别器扩展包，避免用户下载无效模型。
    val packs: List<LocalOcrPackSpec> = allPacks.filterNot { it.id == LocalOcrPackId.OCR_HAYAI_V27_QUANT }

    fun specOf(id: LocalOcrPackId): LocalOcrPackSpec =
        allPacks.first { it.id == id }

    fun isPackAutoDownloadable(spec: LocalOcrPackSpec): Boolean =
        !spec.localBuildOnly && spec.files.isNotEmpty() && spec.files.all { it.isAutoDownloadEligible() }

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
                artifact.domesticMirrorUrls.forEach { if (it.isNotBlank()) urls += it }
                if (hfMirrorUrl.isNotBlank()) urls += hfMirrorUrl
                if (hfOfficialUrl.isNotBlank()) urls += hfOfficialUrl
                if (artifact.officialDirectUrl.isNotBlank()) urls += artifact.officialDirectUrl
            }
            PluginDownloadMirror.OFFICIAL_HF -> {
                if (hfOfficialUrl.isNotBlank()) urls += hfOfficialUrl
                if (artifact.officialDirectUrl.isNotBlank()) urls += artifact.officialDirectUrl
                if (hfMirrorUrl.isNotBlank()) urls += hfMirrorUrl
                if (artifact.domesticDirectUrl.isNotBlank()) urls += artifact.domesticDirectUrl
                artifact.domesticMirrorUrls.forEach { if (it.isNotBlank()) urls += it }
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
        val rawRecognizer = repository.getPref(LocalOcrSettings.KEY_RECOGNIZER_TIER)
        val resolvedRecognizer = OcrRecognizerTier.of(rawRecognizer)
        // CONSTRAINT: 历史配置若曾选中尚未实现的识别器档位，加载时自动安全迁移到默认实现档位并回写持久化。
        if (rawRecognizer != null && rawRecognizer != resolvedRecognizer.id) {
            repository.setPrefAsync(LocalOcrSettings.KEY_RECOGNIZER_TIER, resolvedRecognizer.id)
        }
        val loaded = LocalOcrSettings(
            // 首次安装时：完整版已随包携带基础包则默认开启，轻量版未安装则默认关闭
            enabled = if (storedEnabled != null) storedEnabled == "1" else LocalOcrPluginManager.isBaseReady(),
            detectorTier = OcrDetectorTier.of(repository.getPref(LocalOcrSettings.KEY_DETECTOR_TIER)),
            recognizerTier = resolvedRecognizer,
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
            recognizerTier = OcrRecognizerTier.normalizeImplemented(next.recognizerTier),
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
