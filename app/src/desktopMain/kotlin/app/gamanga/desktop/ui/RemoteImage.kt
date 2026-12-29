package app.gamanga.desktop.ui

import app.gamanga.desktop.ui.theme.Tokens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.asSkiaColorFilter
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.RenderBackend
import app.gamanga.desktop.core.Win32FfmInterop
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.core.upscale.MangaUpscaleService
import app.gamanga.desktop.core.upscale.UpscaleModelId
import app.gamanga.desktop.data.PageDiskCache
import app.gamanga.desktop.model.CropRect
import app.gamanga.desktop.model.DECODE_MAX_PIXELS
import app.gamanga.desktop.model.DECODE_MAX_SIDE
import app.gamanga.desktop.model.READER_TILE_MAX_TOTAL_PIXELS
import app.gamanga.desktop.model.READER_TILE_MAX_WIDTH
import app.gamanga.desktop.model.ReaderCropSettings
import app.gamanga.desktop.model.TILE_HEIGHT_PX
import app.gamanga.desktop.model.decodeTargetSize
import app.gamanga.desktop.model.planVerticalTiles
import app.gamanga.desktop.model.resolveEffectiveCrop
import app.gamanga.desktop.model.shouldTileVertically
import app.gamanga.desktop.model.verticalTileScale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.MediaAccess
import app.gamanga.desktop.source.MediaRoute
import app.gamanga.desktop.source.routeMediaRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * 网络图片（封面 / 漫画页）。
 *
 * 不引图片库：Compose Desktop 自带 Skia，`Image.makeFromEncoded` 就能解 webp/jpg/png，
 * 外面套一个 LRU 缓存避免滚动时反复下载。
 *
 * [headers] 用于防盗链或鉴权请求头（如 `X-Image-Ticket`、`Referer`）。
 *
 * [dynamicRatio] 给竖向连排（条漫）用：源站不下发宽高时（width/height=0），
 * 调用方只能猜比例占位，猜错时 `FillWidth` 会在图下方露灰底或把图伸进下一格。
 * 开启后先按 [fallbackRatio] 占位，加载完成按**真实宽高比**重布，确保相邻图紧贴排列。
 */
@Composable
fun RemoteImage(
    url: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    headers: Map<String, String> = emptyMap(),
    dynamicRatio: Boolean = false,
    fallbackRatio: Float = 0.7f,
    /**
     * 采样质量。默认 `Low`（双线性、无 mipmap）。
     *
     * **阅读器整页必须传 `Medium`**：一页扫描图 3000×4000 被缩到 800×1000 左右显示，
     * `Low` 等于每帧让 GPU 从 48MB 的纹理里双线性采样——缩得越狠、采样点越散，
     * 带宽吃得越多，滚起来就是"卡卡的"。`Medium` = 双线性 + mipmap，
     * 按缩小的级别取更小的层，带宽降一个量级，顺带消掉缩放时的闪烁。
     * （`High` 是双三次，更慢，不要用在这个尺寸上。）
     */
    filterQuality: FilterQuality = FilterQuality.Low,
    /** 真实宽高比出来时回调一次（：调用方用它学习本章的真实比例，避免下次再猜错）。 */
    onRatioKnown: ((Float) -> Unit)? = null,
    /** 阅读器离屏预组合不应触发下载；其它调用点保持默认行为。 */
    loadEnabled: Boolean = true,
    /** 快速滑过时先等短暂稳定，再开始网络请求。 */
    loadDelayMillis: Long = 0,
    /** 快速滚动/惯性滑行期间暂缓未命中缓存页的加载，停稳后立即放行；缓存命中不受影响。 */
    deferWhileFastScrolling: (() -> Boolean)? = null,
    /** 快速滚动状态探测器：无论本地还是在线源，AI 超分均等待快滑停稳后才启动，避免连续塞满 GPU 队列。 */
    isFastScrolling: (() -> Boolean)? = deferWhileFastScrolling,
    /** 解码长边上限；默认原图预算，封面缩略图传入 [ImageCache.COVER_MAX_SIDE] 走独立小图池。 */
    maxDecodeSide: Int = DECODE_MAX_SIDE,
    /** 超长条漫启用纵向分片解码与拼接，保持原图清晰度。 */
    allowVerticalTiling: Boolean = false,
    /** 解码后允许的最大总像素；单/双页传 [ImageCache.readerDisplayMaxPixels]，条漫传 [ImageCache.readerVerticalMaxPixels]（或 `readerDisplayMaxPixelsFor(verticalMode)`）。 */
    maxDecodePixels: Long = DECODE_MAX_PIXELS,
    /** 可选画面滤镜（亮度/对比度/护眼/反色）。 */
    colorFilter: androidx.compose.ui.graphics.ColorFilter? = null,
    /** 外部显式刷新信号（递增时绕过失败缓存重新加载，例如本地书库/详情页点击刷新）。 */
    reloadKey: Int = 0,
    /** 图片加载完成且有像素内容时回调一次，便于宿主同步刷新关联状态。 */
    onLoadSuccess: (() -> Unit)? = null,
    /** 可选切白边配置（关闭/手动）；仅在绘制阶段即时裁切，零重解码延迟。 */
    cropSettings: ReaderCropSettings? = null,
    /** 可选画面旋转角度（0/90/180/270）；与切白边共同在绘制阶段即时生效。 */
    rotationDegrees: Int = 0,
    /** 可选 2× AI 超分辨率模型；非空时先立即展示原图，停稳后后台异步增强并无缝替换。 */
    upscaleModel: UpscaleModelId? = null,
    /** 超分辨率是否启用 DirectML GPU 加速。 */
    upscaleGpu: Boolean = true,
    /** 超分辨率显式切换代次；递增时即使仍停留在当前页也立即重触发超分。 */
    upscaleRevision: Int = 0,
    /** 图片在容器内的对齐方式（双页模式左页 CenterEnd / 右页 CenterStart 贴紧中缝，消除翻页瞬间的分离感）。 */
    alignment: Alignment = Alignment.Center,
    /** 渲染期网点抗摩尔纹模式（AUTO 仅在未启用超分且缩小时生效；FORCE 在启用 AI 超分时也生效）。 */
    antiMoireMode: app.gamanga.desktop.model.AntiMoireMode = app.gamanga.desktop.model.AntiMoireMode.OFF,
    /** 媒体访问边界：默认只允许远端 HTTP(S)，仅受信任本地文件/归档显式传 TRUSTED_LOCAL。 */
    mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
    /** 可选外部重试拦截器（如发现页单张封面重试需先重新走 CoverCache.resolve(forceRefresh=true)）。 */
    onRetryRequest: (() -> Unit)? = null,
    /** 外层 graphicsLayer 施加的稳定缩放倍率（如阅读器单/双页 1.0x 固定布局 + 矩阵缩放），用于按真实物理像素决策烘焙与抗摩尔纹阈值。 */
    renderScaleMultiplier: Float = 1f,
    /** 绘制期实时读取外层 graphicsLayer 缩放倍率，缩放首帧即可零重组跳过旧倍率烘焙并直出原图。 */
    liveRenderScaleProvider: (() -> Float)? = null,
) {
    val effectiveGen = if (mediaAccess == MediaAccess.TRUSTED_LOCAL) {
        0L
    } else {
        app.gamanga.desktop.source.Sources.generation.collectAsState().value
    }
    // CONSTRAINT: state 必须按 (url, headers, mediaAccess, maxDecodeSide, maxDecodePixels, allowVerticalTiling, effectiveGen) 重建，避免换页、切档位或重建源配置后复用旧位图。
    val cached = remember(url, headers, mediaAccess, maxDecodeSide, maxDecodePixels, allowVerticalTiling, effectiveGen) {
        if (allowVerticalTiling) ImageCache.peekTiles(url, headers, maxDecodeSide, maxDecodePixels, allowVerticalTiling = true, mediaAccess = mediaAccess)
        else ImageCache.peekPayload(url, headers, maxDecodeSide, maxDecodePixels, mediaAccess = mediaAccess)
    }
    val payloadState = remember(url, headers, mediaAccess, maxDecodeSide, maxDecodePixels, allowVerticalTiling, effectiveGen) { mutableStateOf(cached) }
    var finished by remember(url, headers, mediaAccess, maxDecodeSide, maxDecodePixels, allowVerticalTiling, effectiveGen) { mutableStateOf(cached != null) }
    var retryKey by remember(url, headers, mediaAccess, maxDecodeSide, maxDecodePixels, allowVerticalTiling, effectiveGen) { androidx.compose.runtime.mutableIntStateOf(0) }
    var consumedRetryKey by remember(url, headers, mediaAccess, maxDecodeSide, maxDecodePixels, allowVerticalTiling, effectiveGen) { androidx.compose.runtime.mutableIntStateOf(0) }
    var consumedReloadKey by remember(url, headers, mediaAccess, maxDecodeSide, maxDecodePixels, allowVerticalTiling, effectiveGen) { androidx.compose.runtime.mutableIntStateOf(reloadKey) }
    var ratio by remember(url, mediaAccess, effectiveGen) {
        mutableFloatStateOf(cached?.fullAspectRatio ?: fallbackRatio)
    }
    fun reportRatio(p: PageBitmapPayload?) {
        val real = p?.fullAspectRatio ?: return
        if (dynamicRatio) ratio = real
        onRatioKnown?.invoke(real)
    }
    LaunchedEffect(url, headers, mediaAccess, maxDecodeSide, maxDecodePixels, allowVerticalTiling, retryKey, reloadKey, loadEnabled, loadDelayMillis, effectiveGen) {
        if (!loadEnabled) return@LaunchedEffect
        val hit = payloadState.value ?: if (allowVerticalTiling) {
            ImageCache.peekTiles(url, headers, maxDecodeSide, maxDecodePixels, allowVerticalTiling = true, mediaAccess = mediaAccess)
        } else {
            ImageCache.peekPayload(url, headers, maxDecodeSide, maxDecodePixels, mediaAccess = mediaAccess)
        }
        if (hit != null) {
            // CONSTRAINT: 先同步上报真实宽高比再写入 payload，确保同一帧完成布局与绘制，
            // 避免双页窗口化翻到未加载页时按默认比例闪出一帧偏大画面。
            reportRatio(hit)
            payloadState.value = hit
            finished = true
            onLoadSuccess?.invoke()
            return@LaunchedEffect
        }
        val manualRetry = retryKey != consumedRetryKey || reloadKey != consumedReloadKey
        if (finished && !manualRetry) return@LaunchedEffect
        finished = false
        if (!manualRetry) {
            if (loadDelayMillis > 0) {
                kotlinx.coroutines.delay(loadDelayMillis)
            } else if (deferWhileFastScrolling != null) {
                var waited = 0L
                while (deferWhileFastScrolling() && waited < 96L) {
                    kotlinx.coroutines.delay(16L)
                    waited += 16L
                }
            }
        }
        consumedRetryKey = retryKey
        consumedReloadKey = reloadKey
        val loadedPayload = try {
            if (allowVerticalTiling) {
                ImageCache.loadTiles(
                    url,
                    headers,
                    foreground = true,
                    retryFailed = manualRetry,
                    maxSide = maxDecodeSide,
                    maxPixels = maxDecodePixels,
                    mediaAccess = mediaAccess,
                )
            } else {
                ImageCache.loadTiles(
                    url,
                    headers,
                    foreground = true,
                    retryFailed = manualRetry,
                    maxSide = maxDecodeSide,
                    maxPixels = maxDecodePixels,
                    allowVerticalTiling = false,
                    mediaAccess = mediaAccess,
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        reportRatio(loadedPayload)
        payloadState.value = loadedPayload
        finished = true
        if (loadedPayload != null) onLoadSuccess?.invoke()
    }
    val payload by payloadState
    var upscaledPayload by remember(url, headers, mediaAccess, upscaleModel, allowVerticalTiling, upscaleRevision, effectiveGen) {
        mutableStateOf(
            if (upscaleModel != null) MangaUpscaleService.peek(url, upscaleModel, allowVerticalTiling, headers) else null,
        )
    }
    LaunchedEffect(url, headers, mediaAccess, upscaleModel, upscaleGpu, allowVerticalTiling, payload, loadEnabled, upscaleRevision, effectiveGen) {
        if (!loadEnabled || url.isNullOrBlank() || upscaleModel == null || payload == null) {
            if (upscaleModel == null) upscaledPayload = null
            return@LaunchedEffect
        }
        MangaUpscaleService.peek(url, upscaleModel, allowVerticalTiling, headers)?.let { hit ->
            upscaledPayload = hit
            return@LaunchedEffect
        }
        // CONSTRAINT: 若预超分已在跑当前页，0ms 立即接管并提权为前景；
        // 仅在从头新起任务时等待快滑停稳并按模型/硬件差异化防抖，避免连环塞满 GPU 队列触发 TDR。
        if (!MangaUpscaleService.isInFlight(url, upscaleModel, allowVerticalTiling, headers)) {
            awaitFastScrollStop(isFastScrolling)
            val settleMs = when {
                upscaleModel.isUltraLight -> if (allowVerticalTiling) 160L else 60L
                LocalOcrClient.isUpscaleLowVramPacing() || LocalOcrClient.cachedIntegratedGpuDetected() ->
                    if (allowVerticalTiling) 420L else 220L
                else -> if (allowVerticalTiling) 220L else 80L
            }
            kotlinx.coroutines.delay(settleMs)
            awaitFastScrollStop(isFastScrolling)
        }
        val enhanced = MangaUpscaleService.upscaleForReader(
            url = url,
            headers = headers,
            model = upscaleModel,
            gpuAcceleration = upscaleGpu,
            allowVerticalTiling = allowVerticalTiling,
            maxSide = maxDecodeSide,
            maxPixels = maxDecodePixels,
            mediaAccess = mediaAccess,
        )
        if (enhanced != null) {
            upscaledPayload = enhanced
        }
    }
    val loaded = upscaledPayload ?: payload
    val upscaledActive = upscaledPayload != null
    val applyAntiMoire = antiMoireMode.isEnabled &&
        !RenderBackend.softwareRenderActive &&
        (antiMoireMode.forceWithUpscale || upscaleModel == null) &&
        (antiMoireMode == app.gamanga.desktop.model.AntiMoireMode.FORCE || loaded?.isMonochrome != false)
    val effectiveCrop = remember(cropSettings) {
        cropSettings?.let(::resolveEffectiveCrop)
    }
    val normalizedRotation = ((rotationDegrees % 360) + 360) % 360
    val quarterTurn = normalizedRotation == 90 || normalizedRotation == 270
    val croppedRatio = if (effectiveCrop != null && ratio > 0f) {
        (ratio * (effectiveCrop.width / effectiveCrop.height)).coerceIn(0.05f, 10f)
    } else {
        ratio
    }
    val displayedRatio = if (quarterTurn && croppedRatio > 0f) {
        (1f / croppedRatio).coerceIn(0.05f, 10f)
    } else {
        croppedRatio
    }
    // 120ms 静默宽限期：仅在真正处于未命中加载态时挂载协程，避免缓存命中图与超分替换白启停协程。
    val pendingLoad = url != null && loaded == null && !finished
    var showSpinner by remember(url, headers, mediaAccess, maxDecodeSide, maxDecodePixels, allowVerticalTiling, effectiveGen) {
        mutableStateOf(false)
    }
    if (pendingLoad) {
        LaunchedEffect(url, effectiveGen) {
            kotlinx.coroutines.delay(120L)
            showSpinner = true
        }
    } else if (showSpinner) {
        showSpinner = false
    }
    Box(
        modifier
            // clipToBounds：比例收敛前图片可能高于盒子，不裁会画到下一格上
            .then(
                if (dynamicRatio) {
                    Modifier.aspectRatio(displayedRatio, matchHeightConstraintsFirst = quarterTurn).clipToBounds()
                } else {
                    Modifier
                }
            )
            .background(Tokens.Color.ImagePlaceholder)
    ) {
        val useCustomCanvas = applyAntiMoire || effectiveCrop != null || normalizedRotation != 0
        val useSkiaReaderCanvas = useCustomCanvas ||
            dynamicRatio ||
            allowVerticalTiling ||
            maxDecodeSide > ImageCache.COVER_MAX_SIDE
        when {
            loaded != null && loaded.tiles.size == 1 && !useSkiaReaderCanvas -> Image(
                loaded.primary,
                contentDescription,
                Modifier.fillMaxSize(),
                alignment = alignment,
                contentScale = contentScale,
                filterQuality = filterQuality,
                colorFilter = colorFilter,
            )
            loaded != null && loaded.tiles.size == 1 && useSkiaReaderCanvas -> CroppedImageCanvas(
                image = loaded.primary,
                crop = effectiveCrop ?: CropRect.FULL,
                contentScale = contentScale,
                filterQuality = filterQuality,
                colorFilter = colorFilter,
                rotationDegrees = normalizedRotation,
                alignment = alignment,
                antiMoire = applyAntiMoire,
                upscaleActive = upscaledActive,
                renderScaleMultiplier = renderScaleMultiplier,
                liveRenderScaleProvider = liveRenderScaleProvider,
                modifier = Modifier.fillMaxSize(),
            )
            loaded != null && loaded.tiles.isNotEmpty() && effectiveCrop == null && quarterTurn -> Row(
                Modifier.fillMaxSize(),
            ) {
                val orderedTiles = if (normalizedRotation == 90) loaded.tiles.reversed() else loaded.tiles
                orderedTiles.forEach { tile ->
                    CroppedImageCanvas(
                        image = tile,
                        crop = CropRect.FULL,
                        contentScale = ContentScale.FillBounds,
                        filterQuality = filterQuality,
                        colorFilter = colorFilter,
                        rotationDegrees = normalizedRotation,
                        antiMoire = applyAntiMoire,
                        upscaleActive = upscaledActive,
                        renderScaleMultiplier = renderScaleMultiplier,
                        liveRenderScaleProvider = liveRenderScaleProvider,
                        modifier = Modifier
                            .fillMaxHeight()
                            .weight(tile.height.toFloat().coerceAtLeast(1f)),
                    )
                }
            }
            loaded != null && loaded.tiles.isNotEmpty() && effectiveCrop == null -> Column(
                Modifier.fillMaxSize().then(
                    if (normalizedRotation != 0) Modifier.graphicsLayer { rotationZ = normalizedRotation.toFloat() } else Modifier,
                ),
            ) {
                loaded.tiles.forEachIndexed { idx, tile ->
                    if (!useSkiaReaderCanvas) {
                        Image(
                            tile,
                            if (idx == 0) contentDescription else null,
                            Modifier.fillMaxWidth().weight(tile.height.toFloat().coerceAtLeast(1f)),
                            contentScale = ContentScale.FillBounds,
                            filterQuality = filterQuality,
                            colorFilter = colorFilter,
                        )
                    } else {
                        CroppedImageCanvas(
                            image = tile,
                            crop = CropRect.FULL,
                            contentScale = ContentScale.FillBounds,
                            filterQuality = filterQuality,
                            colorFilter = colorFilter,
                            antiMoire = applyAntiMoire,
                            upscaleActive = upscaledActive,
                            renderScaleMultiplier = renderScaleMultiplier,
                            liveRenderScaleProvider = liveRenderScaleProvider,
                            modifier = Modifier.fillMaxWidth().weight(tile.height.toFloat().coerceAtLeast(1f)),
                        )
                    }
                }
            }
            loaded != null && loaded.tiles.isNotEmpty() && effectiveCrop != null -> {
                val totalH = loaded.totalHeight.coerceAtLeast(1).toFloat()
                var accY = 0f
                val sliceEntries = buildList {
                    loaded.tiles.forEach { tile ->
                        val tileStart = accY / totalH
                        val tileEnd = (accY + tile.height) / totalH
                        accY += tile.height
                        val visStart = maxOf(tileStart, effectiveCrop.top)
                        val visEnd = minOf(tileEnd, effectiveCrop.bottom)
                        if (visEnd > visStart + 0.0005f) {
                            val span = (tileEnd - tileStart).coerceAtLeast(0.0001f)
                            val localTop = ((visStart - tileStart) / span).coerceIn(0f, 0.999f)
                            val localBottom = ((visEnd - tileStart) / span).coerceIn(minOf(localTop + 0.001f, 1f), 1f)
                            val tileCrop = CropRect(
                                left = effectiveCrop.left,
                                top = localTop,
                                right = effectiveCrop.right,
                                bottom = localBottom,
                            )
                            add(Triple(tile, tileCrop, ((visEnd - visStart) * totalH).coerceAtLeast(1f)))
                        }
                    }
                }
                if (quarterTurn) {
                    val orderedSlices = if (normalizedRotation == 90) sliceEntries.reversed() else sliceEntries
                    Row(Modifier.fillMaxSize()) {
                        orderedSlices.forEach { (tile, tileCrop, weight) ->
                            CroppedImageCanvas(
                                image = tile,
                                crop = tileCrop,
                                contentScale = ContentScale.FillBounds,
                                filterQuality = filterQuality,
                                colorFilter = colorFilter,
                                rotationDegrees = normalizedRotation,
                                antiMoire = applyAntiMoire,
                                upscaleActive = upscaledActive,
                                renderScaleMultiplier = renderScaleMultiplier,
                                liveRenderScaleProvider = liveRenderScaleProvider,
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .weight(weight),
                            )
                        }
                    }
                } else {
                    Column(
                        Modifier.fillMaxSize().then(
                            if (normalizedRotation != 0) Modifier.graphicsLayer { rotationZ = normalizedRotation.toFloat() } else Modifier,
                        ),
                    ) {
                        sliceEntries.forEach { (tile, tileCrop, weight) ->
                            CroppedImageCanvas(
                                image = tile,
                                crop = tileCrop,
                                contentScale = ContentScale.FillBounds,
                                filterQuality = filterQuality,
                                colorFilter = colorFilter,
                                antiMoire = applyAntiMoire,
                                upscaleActive = upscaledActive,
                                renderScaleMultiplier = renderScaleMultiplier,
                                liveRenderScaleProvider = liveRenderScaleProvider,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(weight),
                            )
                        }
                    }
                }
            }
            url == null -> Unit // 无图源：留灰底
            finished -> app.gamanga.desktop.ui.shell.TextAction(
                text = "加载失败 · 点击重试",
                onClick = {
                    if (onRetryRequest != null) {
                        onRetryRequest()
                    } else {
                        retryKey++
                    }
                },
                modifier = Modifier.align(Alignment.Center),
            )
            // 超过 120ms 仍在加载才显示，避免本地/SSD 缓存命中时闪烁转圈
            showSpinner -> if (dynamicRatio || allowVerticalTiling || maxDecodeSide > ImageCache.COVER_MAX_SIDE) {
                ReaderPageLoadingIndicator(
                    modifier = Modifier.align(Alignment.Center),
                    size = 38.dp,
                )
            } else {
                SmoothLoadingArc(
                    modifier = Modifier.align(Alignment.Center),
                    size = 22.dp,
                    color = Tokens.Color.CoverFallbackTint,
                    strokeWidth = 2.dp,
                )
            }
            else -> Unit
        }
    }
}

private val READER_MIPMAP_LINEAR = org.jetbrains.skia.FilterMipmap(
    org.jetbrains.skia.FilterMode.LINEAR,
    org.jetbrains.skia.MipmapMode.LINEAR,
)
private val readerDrawPaint = ThreadLocal.withInitial {
    org.jetbrains.skia.Paint().apply { isAntiAlias = true }
}

/**
 * 阅读器自适应 Skia 采样策略（全程保持锐利一致性，不按交互态降画质）：
 * - 1:1（误差 <0.008）直出 `SamplingMode.DEFAULT` 原像素；
 * - `< 0.55×` 深度缩小走硬件三线性 Mipmap（遵循 Skia 官方缩小建议）；
 * - 其余倍率（含所有放大）统一走锐利 `SamplingMode.CATMULL_ROM`。
 */
internal fun resolveReaderSamplingMode(
    renderScale: Float,
    @Suppress("UNUSED_PARAMETER") isInteracting: Boolean,
    filterQuality: FilterQuality,
): org.jetbrains.skia.SamplingMode {
    if (filterQuality == FilterQuality.None) return org.jetbrains.skia.SamplingMode.DEFAULT
    if (filterQuality == FilterQuality.Low) return org.jetbrains.skia.SamplingMode.LINEAR
    if (renderScale.isFinite() && renderScale > 0f) {
        if (kotlin.math.abs(renderScale - 1f) < 0.008f) return org.jetbrains.skia.SamplingMode.DEFAULT
        if (renderScale < app.gamanga.desktop.ui.reader.READER_MIPMAP_SCALE_THRESHOLD) return READER_MIPMAP_LINEAR
    }
    return org.jetbrains.skia.SamplingMode.CATMULL_ROM
}

internal data class CropRenderGeometry(
    val sx: Int,
    val sy: Int,
    val sw: Int,
    val sh: Int,
    val dstW: Int,
    val dstH: Int,
    val physW: Int,
    val physH: Int,
    val rot: Int,
    val quarterTurn: Boolean,
    val renderScale: Float,
    val tapRadius: Float,
)

internal fun computeCropRenderGeometry(
    imageWidth: Int,
    imageHeight: Int,
    crop: CropRect,
    contentScale: ContentScale,
    rotationDegrees: Int,
    antiMoire: Boolean,
    cw: Float,
    ch: Float,
    scaleMultiplier: Float = 1f,
    upscaleActive: Boolean = false,
): CropRenderGeometry? {
    if (cw <= 0f || ch <= 0f || imageWidth <= 0 || imageHeight <= 0) return null
    val safeScale = if (scaleMultiplier.isFinite() && scaleMultiplier > 0f) scaleMultiplier else 1f
    // 向内取整（ceil 起点、floor 终点），防止缩放重采样把裁切框外 1px 白边混入边缘形成细白线
    val sx = ceil(crop.left * imageWidth).toInt().coerceIn(0, imageWidth - 1)
    val sy = ceil(crop.top * imageHeight).toInt().coerceIn(0, imageHeight - 1)
    val ex = floor(crop.right * imageWidth).toInt().coerceIn(sx + 1, imageWidth)
    val ey = floor(crop.bottom * imageHeight).toInt().coerceIn(sy + 1, imageHeight)
    val sw = (ex - sx).coerceAtLeast(1)
    val sh = (ey - sy).coerceAtLeast(1)
    val rot = ((rotationDegrees % 360) + 360) % 360
    val quarterTurn = rot == 90 || rot == 270
    val targetW = if (quarterTurn) ch else cw
    val targetH = if (quarterTurn) cw else ch
    val (dstW, dstH) = when (contentScale) {
        ContentScale.FillBounds -> targetW.roundToInt().coerceAtLeast(1) to targetH.roundToInt().coerceAtLeast(1)
        ContentScale.FillWidth -> {
            val scale = targetW / sw.toFloat()
            targetW.roundToInt().coerceAtLeast(1) to (sh * scale).roundToInt().coerceAtLeast(1)
        }
        else -> {
            val scale = minOf(targetW / sw.toFloat(), targetH / sh.toFloat())
            (sw * scale).roundToInt().coerceAtLeast(1) to (sh * scale).roundToInt().coerceAtLeast(1)
        }
    }
    val physW = (dstW * safeScale).roundToInt().coerceAtLeast(1)
    val physH = (dstH * safeScale).roundToInt().coerceAtLeast(1)
    val renderScale = minOf(physW.toFloat() / sw.toFloat(), physH.toFloat() / sh.toFloat())
    val tapRadius = if (
        app.gamanga.desktop.ui.reader.shouldApplyAntiMoire(
            enabled = antiMoire,
            upscaleActive = false,
            renderScale = renderScale,
        )
    ) {
        app.gamanga.desktop.ui.reader.computeAntiMoireTapRadiusPx(renderScale, upscaleActive = upscaleActive)
    } else {
        0f
    }
    return CropRenderGeometry(sx, sy, sw, sh, dstW, dstH, physW, physH, rot, quarterTurn, renderScale, tapRadius)
}

@Composable
private fun CroppedImageCanvas(
    image: ImageBitmap,
    crop: CropRect,
    contentScale: ContentScale,
    filterQuality: FilterQuality,
    colorFilter: androidx.compose.ui.graphics.ColorFilter?,
    rotationDegrees: Int = 0,
    alignment: Alignment = Alignment.Center,
    antiMoire: Boolean = false,
    upscaleActive: Boolean = false,
    renderScaleMultiplier: Float = 1f,
    liveRenderScaleProvider: (() -> Float)? = null,
    modifier: Modifier = Modifier,
) {
    val cachedAntiMoireTexture = remember(image, antiMoire) {
        if (antiMoire) app.gamanga.desktop.ui.reader.AntiMoireTexture.create(image) else null
    }
    androidx.compose.runtime.DisposableEffect(cachedAntiMoireTexture) {
        onDispose { cachedAntiMoireTexture?.close() }
    }
    // CONSTRAINT: 未启用抗摩尔纹时独立缓存一份 Skia Image；启用时直接复用 AntiMoireTexture.skiaImage，避免双重分配与重复 close。
    val ownedSkiaImage = remember(image, cachedAntiMoireTexture) {
        if (cachedAntiMoireTexture == null) {
            runCatching {
                val bmp = image.asSkiaBitmap()
                if (!bmp.isImmutable) bmp.setImmutable()
                org.jetbrains.skia.Image.makeFromBitmap(bmp)
            }.getOrNull()
        } else {
            null
        }
    }
    androidx.compose.runtime.DisposableEffect(ownedSkiaImage) {
        onDispose { ownedSkiaImage?.let { runCatching { it.close() } } }
    }

    val safeSettledZoom = if (renderScaleMultiplier.isFinite() && renderScaleMultiplier > 0f) {
        renderScaleMultiplier
    } else {
        1f
    }

    // CONSTRAINT: 单一零重组 Draw-phase Skia 直绘管线：仅在 Canvas 绘制回调读取 liveZoom，
    // 全程保持锐利 Catmull-Rom / 1:1 原像素 / <0.55× 三线性 Mipmap 与 9-tap 抗摩尔纹不降级。
    Canvas(modifier) {
        val cw = size.width
        val ch = size.height
        val rawLiveZoom = liveRenderScaleProvider?.invoke() ?: safeSettledZoom
        val liveZoom = if (rawLiveZoom.isFinite() && rawLiveZoom > 0f) rawLiveZoom else safeSettledZoom
        val geom = computeCropRenderGeometry(
            imageWidth = image.width,
            imageHeight = image.height,
            crop = crop,
            contentScale = contentScale,
            rotationDegrees = rotationDegrees,
            antiMoire = antiMoire,
            cw = cw,
            ch = ch,
            scaleMultiplier = liveZoom,
            upscaleActive = upscaleActive,
        ) ?: return@Canvas
        val dstX = ((cw - geom.dstW) / 2f).roundToInt()
        val dstY = ((ch - geom.dstH) / 2f).roundToInt()
        val visW = if (geom.quarterTurn) geom.dstH else geom.dstW
        val shiftX = when (alignment) {
            Alignment.CenterEnd, Alignment.TopEnd, Alignment.BottomEnd -> (cw - visW) / 2f
            Alignment.CenterStart, Alignment.TopStart, Alignment.BottomStart -> -(cw - visW) / 2f
            else -> 0f
        }
        withTransform({
            if (shiftX != 0f) translate(left = shiftX)
            if (geom.rot != 0) rotate(geom.rot.toFloat(), pivot = Offset(cw / 2f, ch / 2f))
        }) {
            val antiMoireStrength = if (geom.tapRadius > 0f) {
                app.gamanga.desktop.ui.reader.computeAntiMoireBlendStrength(geom.renderScale)
            } else {
                0f
            }
            val drewShader = antiMoireStrength > 0f && app.gamanga.desktop.ui.reader.AntiMoireShader.drawFiltered(
                scope = this,
                image = image,
                sx = geom.sx,
                sy = geom.sy,
                sw = geom.sw,
                sh = geom.sh,
                dstX = dstX,
                dstY = dstY,
                dstW = geom.dstW,
                dstH = geom.dstH,
                tapRadius = geom.tapRadius,
                strength = antiMoireStrength,
                colorFilter = colorFilter,
                cachedTexture = cachedAntiMoireTexture,
                renderScale = geom.renderScale,
            )
            if (!drewShader) {
                val activeSkiaImg = cachedAntiMoireTexture?.takeIf { !it.isClosed }?.skiaImage
                    ?: ownedSkiaImage?.takeIf { !it.isClosed }
                val samplingMode = resolveReaderSamplingMode(
                    renderScale = geom.renderScale,
                    isInteracting = false,
                    filterQuality = filterQuality,
                )
                var drewDirect = false
                if (activeSkiaImg != null) {
                    drawIntoCanvas { canvas ->
                        val paint = readerDrawPaint.get()
                        if (!paint.isClosed) {
                            paint.colorFilter = colorFilter?.asSkiaColorFilter()
                            try {
                                canvas.skiaCanvas.drawImageRect(
                                    activeSkiaImg,
                                    org.jetbrains.skia.Rect.makeXYWH(
                                        geom.sx.toFloat(),
                                        geom.sy.toFloat(),
                                        geom.sw.toFloat(),
                                        geom.sh.toFloat(),
                                    ),
                                    org.jetbrains.skia.Rect.makeXYWH(
                                        dstX.toFloat(),
                                        dstY.toFloat(),
                                        geom.dstW.toFloat(),
                                        geom.dstH.toFloat(),
                                    ),
                                    samplingMode,
                                    paint,
                                    true,
                                )
                                drewDirect = true
                            } finally {
                                paint.colorFilter = null
                            }
                        }
                    }
                }
                if (!drewDirect) {
                    drawImage(
                        image = image,
                        srcOffset = IntOffset(geom.sx, geom.sy),
                        srcSize = IntSize(geom.sw, geom.sh),
                        dstOffset = IntOffset(dstX, dstY),
                        dstSize = IntSize(geom.dstW, geom.dstH),
                        filterQuality = filterQuality,
                        colorFilter = colorFilter,
                    )
                }
            }
        }
    }
}

internal data class ImageTicketExpiredEvent(
    val url: String,
    val status: Int,
    val ticketDigest: String,
)

/** 按章限流的票据失效刷新门控：每章单飞且限制自动刷新次数与冷却窗口，避免配额失控。 */
internal class ChapterTicketRefreshGate(
    private val maxAutoRefreshesPerChapter: Int = 1,
    private val cooldownMs: Long = 30_000L,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class ChapterState(
        var count: Int = 0,
        var inFlight: Boolean = false,
        var lastAttemptAtMs: Long = Long.MIN_VALUE,
    )

    private val states = HashMap<String, ChapterState>()

    fun tryAcquire(chapterId: String): Boolean {
        if (chapterId.isBlank()) return false
        val now = clockMillis()
        synchronized(states) {
            val st = states.getOrPut(chapterId) { ChapterState() }
            if (st.inFlight) return false
            if (st.count >= maxAutoRefreshesPerChapter) return false
            if (st.lastAttemptAtMs != Long.MIN_VALUE && now - st.lastAttemptAtMs < cooldownMs) return false
            st.inFlight = true
            st.count++
            st.lastAttemptAtMs = now
            return true
        }
    }

    fun release(chapterId: String) {
        synchronized(states) {
            states[chapterId]?.inFlight = false
        }
    }

    fun reset(chapterId: String? = null) {
        synchronized(states) {
            if (chapterId == null) states.clear() else states.remove(chapterId)
        }
    }
}

internal fun computeFullPageAspectRatio(totalWidth: Int, totalHeight: Int): Float? =
    if (totalWidth > 0 && totalHeight > 0) totalWidth.toFloat() / totalHeight.toFloat() else null

internal fun computeTiledFullPageAspectRatio(tileDimensions: List<Pair<Int, Int>>): Float? {
    val firstWidth = tileDimensions.firstOrNull()?.first ?: return null
    val summedHeight = tileDimensions.sumOf { it.second }
    return computeFullPageAspectRatio(firstWidth, summedHeight)
}

internal data class PageBitmapPayload(
    val tiles: List<ImageBitmap>,
    val cappedByBudget: Boolean = false,
    /** 为 true 表示此单图未经过条漫切片检查（如在单/双页模式下按降采样预算解码），切到条漫模式时可能需要重解切片。 */
    val needsVerticalTileRecheck: Boolean = false,
    /** 是否为黑白/灰阶页（解码期一次性检测）；彩色条漫/彩页在 AUTO 抗摩尔纹模式下跳过 SKSL 着色器。 */
    val isMonochrome: Boolean = true,
) {
    init {
        // CONSTRAINT: 解码期统一锁定不可变标记，使 Skia 共享像素零拷贝命中 GrResourceCache GPU 纹理缓存。
        tiles.forEach { bmp ->
            runCatching {
                val skiaBmp = bmp.asSkiaBitmap()
                if (!skiaBmp.isImmutable) skiaBmp.setImmutable()
            }
        }
    }

    val primary: ImageBitmap get() = tiles.first()
    val totalWidth: Int get() = tiles.firstOrNull()?.width ?: 0
    val totalHeight: Int get() = tiles.sumOf { it.height }
    val fullAspectRatio: Float? get() = computeFullPageAspectRatio(totalWidth, totalHeight)
    val totalBytes: Long get() = tiles.sumOf { it.width.toLong() * it.height.toLong() * 4L }
}

/**
 * 简易 LRU 图片缓存（按 URL + 请求头区分，按**字节预算**淘汰）。
 *
 * ## 内存与并发约束
 *
 * | 问题 | 现象 | 处理策略 |
 * |---|---|---|
 * | 同一张图被并发解多次 | 预加载 worker 和可见页同时要一张图 → 两份 48MB 解码、两次下载 | `inFlight` 表按 key 合并，后到者等前一个的结果 |
 * | 解码并发无上限 | 快速翻页时 6~8 张原图同时解码，瞬时几百 MB | 解码信号量限 2 个（下载仍可并发） |
 * | 超大长条图 | 800×20000 一张 64MB、2000×20000 一张 160MB，直接顶穿堆 | 按 `decodeTargetSize` 只对病态尺寸等比缩小（正常页不动，见 `ImageBudget.kt`） |
 * | 淘汰发生在插入之后 | 峰值 = 预算 + 新图 | 先按「预算 − 新图」腾地方再放 |
 * | 解码 OOM 直接冒到绘制回调 | 崩在 `awt.dll` 里，用户看到"闪退" | 捕获 `OutOfMemoryError` → 砍掉一半缓存 → 重试一次 |
 */
object ImageCache {

    /** 书架/详情/历史/浏览等封面缩略图的统一解码长边上限（3:4 封面约 0.75MB，HiDPI 下仍清晰且跨页共享缓存）。 */
    const val COVER_MAX_SIDE = 512

    /** 阅读器进度条本地实时缩略图长边上限（3:4 约 130KB，独立池预算内可驻留 ~60 页）。 */
    const val SEEK_THUMB_MAX_SIDE = 220

    internal data class AdaptivePagePoolConfig(
        val pageBudgetBytes: Long,
        val foregroundPermits: Int,
        val prefetchPermits: Int,
    )

    internal fun queryTotalSystemRamBytes(): Long = Win32FfmInterop.queryTotalSystemRamBytes()

    internal fun computeAdaptivePagePoolConfig(
        totalSystemRamBytes: Long,
        cpuCores: Int,
    ): AdaptivePagePoolConfig {
        val gib = 1024L * 1024L * 1024L
        val mib = 1024L * 1024L
        return when {
            (totalSystemRamBytes in 1L..(9L * gib)) || cpuCores <= 4 ->
                AdaptivePagePoolConfig(
                    pageBudgetBytes = 144L * mib,
                    foregroundPermits = 2,
                    prefetchPermits = 1,
                )
            totalSystemRamBytes <= 24L * gib ->
                AdaptivePagePoolConfig(
                    pageBudgetBytes = 224L * mib,
                    foregroundPermits = if (cpuCores >= 8) 4 else 3,
                    // CONSTRAINT: 16GB 统一内存核显机单页 16MP ARGB 约 64MB，保守维持 1 路后台预取避免 4+2 峰值突破 224MiB 池预算。
                    prefetchPermits = 1,
                )
            else ->
                AdaptivePagePoolConfig(
                    pageBudgetBytes = 320L * mib,
                    foregroundPermits = if (cpuCores >= 12) 5 else 4,
                    prefetchPermits = if (cpuCores >= 12) 3 else 2,
                )
        }
    }

    private val systemRamBytes = queryTotalSystemRamBytes()
    private val systemCpuCores = Runtime.getRuntime().availableProcessors()
    private val adaptivePoolConfig = computeAdaptivePagePoolConfig(
        totalSystemRamBytes = systemRamBytes,
        cpuCores = systemCpuCores,
    )
    private val adaptiveDisplayBudget = app.gamanga.desktop.model.computeAdaptiveReaderDisplayBudget(
        totalSystemRamBytes = systemRamBytes,
        cpuCores = systemCpuCores,
    )
    private val adaptiveVerticalBudget = app.gamanga.desktop.model.computeAdaptiveVerticalDisplayBudget(
        totalSystemRamBytes = systemRamBytes,
        cpuCores = systemCpuCores,
    )

    internal val readerDisplayMaxSide: Int = adaptiveDisplayBudget.first
    internal val readerDisplayMaxPixels: Long = adaptiveDisplayBudget.second
    internal val readerVerticalMaxSide: Int = adaptiveVerticalBudget.first
    internal val readerVerticalMaxPixels: Long = adaptiveVerticalBudget.second

    internal fun readerDisplayMaxSideFor(verticalMode: Boolean): Int =
        if (verticalMode) readerVerticalMaxSide else readerDisplayMaxSide

    internal fun readerDisplayMaxPixelsFor(verticalMode: Boolean): Long =
        if (verticalMode) readerVerticalMaxPixels else readerDisplayMaxPixels

    /** 阅读器原图池预算（兼顾 CPU SkBitmap 与 GPU 纹理实际约占账面 2.3 倍：<=9 GiB/<=4 核 144 MiB、<=24 GiB 224 MiB、>24 GiB 320 MiB）。 */
    private val PAGE_BUDGET_BYTES = adaptivePoolConfig.pageBudgetBytes

    /** 封面缩略图池预算（独立分账，避免被阅读器原图挤出，可装 40+ 张常用封面）。 */
    private const val COVER_BUDGET_BYTES = 32L * 1024 * 1024

    /** 进度条实时缩略图独立内存池预算（8 MB 封顶，与原图/封面池完全隔离）。 */
    private const val SEEK_THUMB_BUDGET_BYTES = 8L * 1024 * 1024

    internal class Pool(
        val budgetBytes: Long,
        private val notifyGcOnEvict: Boolean = false,
        private val gcEvictThresholdBytes: Long = 96L * 1024 * 1024,
    ) {
        val entries = object : LinkedHashMap<String, PageBitmapPayload>(64, 0.75f, true) {}
        var cachedBytes = 0L
        var evictedSinceGc = 0L
        var clearEpoch = 0L

        fun entryUrlOf(key: String): String = key.substringBefore('|')

        fun trimToLocked(target: Long, keep: String? = null, pinnedUrls: Set<String> = emptySet()) {
            val safeTarget = target.coerceAtLeast(0L)
            if (cachedBytes <= safeTarget) return
            // CONSTRAINT: 两轮淘汰优先驱逐未钉住的冷页，避免条漫缩小时预取把当前屏可见页踢出缓存引发颠簸。
            if (pinnedUrls.isNotEmpty()) {
                val it = entries.entries.iterator()
                while (cachedBytes > safeTarget && it.hasNext()) {
                    val e = it.next()
                    if (e.key == keep || entryUrlOf(e.key) in pinnedUrls) continue
                    val bytes = e.value.totalBytes
                    cachedBytes -= bytes
                    if (notifyGcOnEvict) evictedSinceGc += bytes
                    it.remove()
                }
            }
            if (cachedBytes > safeTarget) {
                val it = entries.entries.iterator()
                while (cachedBytes > safeTarget && it.hasNext()) {
                    val e = it.next()
                    if (e.key == keep) continue
                    val bytes = e.value.totalBytes
                    cachedBytes -= bytes
                    if (notifyGcOnEvict) evictedSinceGc += bytes
                    it.remove()
                }
            }
        }

        fun putLocked(key: String, payload: PageBitmapPayload, pinnedUrls: Set<String> = emptySet()): Boolean {
            val incoming = payload.totalBytes
            // CONSTRAINT: 先腾空间再写入，避免峰值达到「预算 + 新图」。
            trimToLocked(budgetBytes - incoming, keep = key, pinnedUrls = pinnedUrls)
            entries.put(key, payload)?.let {
                cachedBytes -= it.totalBytes
                if (notifyGcOnEvict) evictedSinceGc += it.totalBytes
            }
            cachedBytes += incoming
            if (notifyGcOnEvict && evictedSinceGc >= gcEvictThresholdBytes) {
                evictedSinceGc = 0L
                return true
            }
            return false
        }

        fun clearLocked() {
            entries.clear()
            cachedBytes = 0L
            evictedSinceGc = 0L
            clearEpoch++
        }
    }

    // CONSTRAINT: 依赖 JVM 参数 -XX:+ExplicitGCInvokesConcurrent，淘汰累计 96 MiB 后节流触发 G1 后台并发回收堆外 SkBitmap 原生像素。
    private val pagePool = Pool(PAGE_BUDGET_BYTES, notifyGcOnEvict = true, gcEvictThresholdBytes = 96L * 1024 * 1024)
    private val coverPool = Pool(COVER_BUDGET_BYTES, notifyGcOnEvict = false)
    private val seekThumbPool = Pool(SEEK_THUMB_BUDGET_BYTES, notifyGcOnEvict = false)
    @Volatile private var pinnedPageUrls: Set<String> = emptySet()

    internal fun updatePinnedPageUrls(urls: Set<String>) {
        pinnedPageUrls = if (urls.isEmpty()) emptySet() else HashSet(urls)
    }

    /** 当前可见页占用超过原图池 85% 时暂停远端预取，防止预取把屏幕上的可见页踢出缓存引发循环重解码。 */
    internal fun hasPrefetchHeadroom(): Boolean {
        val pinned = pinnedPageUrls
        if (pinned.isEmpty()) return true
        return synchronized(pagePool) {
            var pinnedBytes = 0L
            for ((k, v) in pagePool.entries) {
                if (pagePool.entryUrlOf(k) in pinned) {
                    pinnedBytes += v.totalBytes
                }
            }
            pinnedBytes * 100L < pagePool.budgetBytes * 85L
        }
    }
    private val lastGcAt = java.util.concurrent.atomic.AtomicLong(0L)
    private val idleReclaimLock = Any()
    private var idleReclaimJob: Job? = null

    // CONSTRAINT: ImageBitmap 持有 Skia Native 像素，JVM 堆对象极小，大量淘汰后需节流触发 GC 释放堆外内存。
    private fun maybeScheduleNativeReclaim() {
        val now = System.currentTimeMillis()
        val prev = lastGcAt.get()
        if (now - prev >= 3000L && lastGcAt.compareAndSet(prev, now)) {
            decodeScope.launch { System.gc() }
        }
    }

    /** 取消待执行的空闲 Native 回收，防止快速重新打开阅读器后误触发 GC 与工作集收缩。 */
    internal fun cancelIdleNativeReclaim() {
        synchronized(idleReclaimLock) {
            idleReclaimJob?.cancel()
            idleReclaimJob = null
        }
    }

    /** 阅读器全部关闭后的无节流空闲回收：延迟等待退场树释放引用，执行 GC 并提示系统收缩工作集。 */
    internal fun scheduleIdleNativeReclaim() {
        synchronized(idleReclaimLock) {
            idleReclaimJob?.cancel()
            idleReclaimJob = decodeScope.launch {
                kotlinx.coroutines.delay(350L)
                if (app.gamanga.desktop.ui.reader.ReaderWindows.open.isNotEmpty()) return@launch
                lastGcAt.set(System.currentTimeMillis())
                System.gc()
                kotlinx.coroutines.delay(150L)
                if (app.gamanga.desktop.ui.reader.ReaderWindows.open.isNotEmpty()) return@launch
                Win32FfmInterop.trimCurrentProcessWorkingSet()
            }
        }
    }

    internal fun requestNativeReclaim() = maybeScheduleNativeReclaim()

    /**
     * 可取消的短期在飞保留租约：将无等待者保留绑定到章节/页表代际；
     * 离开该代际、关闭阅读窗或清池时释放保留并禁止迟到写入缓存。
     */
    class RetainLease internal constructor() {
        private val activeFlag = java.util.concurrent.atomic.AtomicBoolean(true)
        internal val isActive: Boolean get() = activeFlag.get()

        fun release() {
            if (!activeFlag.compareAndSet(true, false)) return
            releaseRetainLease(this)
        }
    }

    fun acquireRetainLease(): RetainLease = RetainLease()

    /** 请求由所有等待者共同持有：一个页面离开不影响其他页面，最后一个离开且无活跃保留租约时才取消。 */
    private class Flight(
        val pool: Pool,
        val job: Deferred<PageBitmapPayload?>,
        val promoted: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
        val abandoned: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
        var waiters: Int = 0,
        var retainWithoutLease: Boolean = false,
        val retainLeases: MutableSet<RetainLease> = LinkedHashSet(),
    ) {
        fun hasActiveRetain(): Boolean {
            if (retainWithoutLease) return true
            retainLeases.removeIf { !it.isActive }
            return retainLeases.isNotEmpty()
        }
    }
    private val inFlight = HashMap<String, Flight>()
    private const val FAILED_AT_MAX_ENTRIES = 2048
    private const val MAX_LOCAL_IMAGE_FILE_BYTES = 128L * 1024 * 1024
    private val failedAtLock = Any()
    private val failedAt = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > FAILED_AT_MAX_ENTRIES
    }

    private fun releaseRetainLease(lease: RetainLease) {
        val toCancel = ArrayList<Flight>()
        synchronized(inFlight) {
            val it = inFlight.entries.iterator()
            while (it.hasNext()) {
                val flight = it.next().value
                if (flight.retainLeases.remove(lease) &&
                    flight.waiters == 0 &&
                    !flight.hasActiveRetain() &&
                    !flight.job.isCompleted
                ) {
                    flight.abandoned.set(true)
                    it.remove()
                    toCancel += flight
                }
            }
        }
        toCancel.forEach { it.job.cancel() }
    }

    private fun cancelOrphanFlightsForPool(targetPool: Pool?) {
        val toCancel = ArrayList<Flight>()
        synchronized(inFlight) {
            val it = inFlight.entries.iterator()
            while (it.hasNext()) {
                val flight = it.next().value
                if (targetPool != null && flight.pool !== targetPool) continue
                flight.retainWithoutLease = false
                flight.retainLeases.clear()
                if (flight.waiters == 0 && !flight.job.isCompleted) {
                    flight.abandoned.set(true)
                    it.remove()
                    toCancel += flight
                }
            }
        }
        toCancel.forEach { it.job.cancel() }
    }

    private val decodeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 解码并发分通道：前景与预取按核数与内存自适应放宽（本地/高核不饿死），封面与进度条缩略图独立分池。 */
    private val foregroundDecodePermits = Semaphore(adaptivePoolConfig.foregroundPermits)
    private val prefetchDecodePermits = Semaphore(adaptivePoolConfig.prefetchPermits)
    private val coverDecodePermits = Semaphore((systemCpuCores / 2).coerceIn(4, 6))
    private val seekThumbPermits = Semaphore(if (systemCpuCores >= 8 && systemRamBytes > 9L * 1024L * 1024L * 1024L) 2 else 1)

    /** 阅读器原图新解码入池版本号，供 AI 超分预调度在原图就绪瞬间自动唤醒。 */
    private val decodeVersionCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val _decodeVersion = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val decodeVersion: kotlinx.coroutines.flow.StateFlow<Long> = _decodeVersion

    private val _ticketExpired = kotlinx.coroutines.flow.MutableSharedFlow<ImageTicketExpiredEvent>(
        extraBufferCapacity = 16,
    )
    internal val ticketExpired: kotlinx.coroutines.flow.SharedFlow<ImageTicketExpiredEvent> = _ticketExpired

    private fun isCoverRequest(maxSide: Int): Boolean = maxSide <= COVER_MAX_SIDE

    private fun poolFor(maxSide: Int): Pool = if (isCoverRequest(maxSide)) coverPool else pagePool

    private fun baseKeyOf(
        url: String,
        headers: Map<String, String>,
        maxSide: Int = DECODE_MAX_SIDE,
        maxPixels: Long = DECODE_MAX_PIXELS,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
        generation: Long = app.gamanga.desktop.source.Sources.currentGeneration(),
    ): String {
        val id = PageDiskCache.deriveMediaCacheIdentity(url, headers, generation)
        val base = "$url|s=${id.scopeDigest}" +
            if (mediaAccess == MediaAccess.TRUSTED_LOCAL) "|local=1" else ""
        return if (maxSide == DECODE_MAX_SIDE && maxPixels == DECODE_MAX_PIXELS) base else "$base|s=$maxSide|p=$maxPixels"
    }

    private fun tileKeyOf(baseKey: String): String = "$baseKey|tile=1"

    fun isLocalSeekThumbSupported(
        url: String?,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
    ): Boolean {
        if (url.isNullOrBlank()) return false
        return when (routeMediaRef(url, mediaAccess)) {
            is MediaRoute.LocalFile, is MediaRoute.LocalArchive -> true
            is MediaRoute.WebDavMedia, is MediaRoute.HttpUrl, is MediaRoute.Rejected -> false
        }
    }

    fun peekSeekThumb(url: String?): ImageBitmap? {
        if (url.isNullOrBlank()) return null
        return synchronized(seekThumbPool) { seekThumbPool.entries[url]?.primary }
    }

    private const val SEEK_THUMB_TIMEOUT_MS = 3_000L
    private const val SEEK_THUMB_MAX_FILE_BYTES = 32L * 1024L * 1024L

    /**
     * 专供本地阅读器进度条的实时轻量缩略图加载：仅读取受信任本地文件或本地归档，严禁触发网络请求。
     * 大尺寸 JPEG/PNG 在 ImageIO 解码期跳过多余像素行避免全尺寸峰值分配，PDF 由 PDFium 直接低分渲染。
     */
    suspend fun loadLocalSeekThumb(
        url: String?,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
    ): ImageBitmap? {
        if (url.isNullOrBlank()) return null
        val route = routeMediaRef(url, mediaAccess)
        if (route !is MediaRoute.LocalFile && route !is MediaRoute.LocalArchive) return null
        peekSeekThumb(url)?.let { return it }
        return seekThumbPermits.withPermit {
            peekSeekThumb(url)?.let { return@withPermit it }
            kotlinx.coroutines.withTimeoutOrNull(SEEK_THUMB_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    try {
                        val bytes = when (route) {
                            is MediaRoute.LocalFile -> {
                                val path = java.nio.file.Paths.get(java.net.URI(route.uri))
                                if (!java.nio.file.Files.isRegularFile(path)) return@withContext null
                                val size = java.nio.file.Files.size(path)
                                if (size <= 0L || size > SEEK_THUMB_MAX_FILE_BYTES) return@withContext null
                                java.nio.file.Files.readAllBytes(path)
                            }
                            is MediaRoute.LocalArchive ->
                                app.gamanga.desktop.source.LocalArchiveImageReader.readBytesForThumbnail(route.uri, SEEK_THUMB_MAX_SIDE)
                            is MediaRoute.WebDavMedia, is MediaRoute.HttpUrl, is MediaRoute.Rejected -> null
                        } ?: return@withContext null
                        val bmp = decodeSeekThumbnail(bytes, SEEK_THUMB_MAX_SIDE)
                        val payload = PageBitmapPayload(listOf(bmp), cappedByBudget = false)
                        synchronized(seekThumbPool) {
                            seekThumbPool.putLocked(url, payload)
                        }
                        bmp
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
        }
    }

    internal fun jpegExifOrientation(bytes: ByteArray): Int {
        if (bytes.size < 4 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return 1
        fun u16BE(off: Int): Int = ((bytes[off].toInt() and 0xFF) shl 8) or (bytes[off + 1].toInt() and 0xFF)
        fun u16(off: Int, le: Boolean): Int = if (le) {
            (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8)
        } else {
            u16BE(off)
        }
        fun u32(off: Int, le: Boolean): Int = if (le) {
            (bytes[off].toInt() and 0xFF) or
                ((bytes[off + 1].toInt() and 0xFF) shl 8) or
                ((bytes[off + 2].toInt() and 0xFF) shl 16) or
                ((bytes[off + 3].toInt() and 0xFF) shl 24)
        } else {
            ((bytes[off].toInt() and 0xFF) shl 24) or
                ((bytes[off + 1].toInt() and 0xFF) shl 16) or
                ((bytes[off + 2].toInt() and 0xFF) shl 8) or
                (bytes[off + 3].toInt() and 0xFF)
        }
        var pos = 2
        while (pos + 2 <= bytes.size) {
            if (bytes[pos] != 0xFF.toByte()) return 1
            while (pos < bytes.size && bytes[pos] == 0xFF.toByte()) pos++
            if (pos >= bytes.size) return 1
            val marker = bytes[pos++].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) return 1
            if (marker == 0x01 || marker in 0xD0..0xD7) continue
            if (pos + 2 > bytes.size) return 1
            val segLen = u16BE(pos)
            if (segLen < 2 || pos + segLen > bytes.size) return 1
            if (marker == 0xE1 && segLen >= 16 &&
                bytes[pos + 2] == 'E'.code.toByte() &&
                bytes[pos + 3] == 'x'.code.toByte() &&
                bytes[pos + 4] == 'i'.code.toByte() &&
                bytes[pos + 5] == 'f'.code.toByte() &&
                bytes[pos + 6] == 0.toByte() &&
                bytes[pos + 7] == 0.toByte()
            ) {
                val tiffStart = pos + 8
                val tiffEnd = pos + segLen
                val le = when {
                    bytes[tiffStart] == 'I'.code.toByte() && bytes[tiffStart + 1] == 'I'.code.toByte() -> true
                    bytes[tiffStart] == 'M'.code.toByte() && bytes[tiffStart + 1] == 'M'.code.toByte() -> false
                    else -> return 1
                }
                if (u16(tiffStart + 2, le) != 42) return 1
                val ifdOffset = u32(tiffStart + 4, le)
                val ifdPos = tiffStart + ifdOffset
                if (ifdOffset < 8 || ifdPos < tiffStart || ifdPos + 2 > tiffEnd) return 1
                val count = u16(ifdPos, le)
                for (i in 0 until count) {
                    val entry = ifdPos + 2 + i * 12
                    if (entry + 12 > tiffEnd) break
                    if (u16(entry, le) == 0x0112) {
                        return u16(entry + 8, le).coerceIn(1, 8)
                    }
                }
                return 1
            }
            pos += segLen
        }
        return 1
    }

    internal fun decodeSeekThumbnail(
        bytes: ByteArray,
        maxSide: Int = SEEK_THUMB_MAX_SIDE,
    ): ImageBitmap {
        val maxPixels = maxSide.toLong() * maxSide.toLong() * 2L
        tiledResultToPayload(
            app.gamanga.desktop.source.NativeArchiveBridge.decodeImageTiles(
                bytes = bytes,
                maxSide = maxSide,
                maxPixels = maxPixels,
                allowVerticalTiling = false,
            ),
        )?.primary?.let { return it }
        if (parseGrgbHeader(bytes) != null || app.gamanga.desktop.source.NativeArchiveBridge.isNativeDecodedImageBytes(bytes)) {
            return decodeDownscaled(bytes, maxSide = maxSide, maxPixels = maxPixels)
        }
        decodeSubsampledViaImageIo(bytes, maxSide)?.let { return it }
        return decodeDownscaled(bytes, maxSide = maxSide, maxPixels = maxPixels)
    }

    private fun tiledResultToPayload(
        result: app.gamanga.desktop.source.NativeTiledImageResult?,
    ): PageBitmapPayload? {
        if (result == null || result.tiles.isEmpty()) return null
        val bitmaps = result.tiles.map { meta ->
            val info = org.jetbrains.skia.ImageInfo(
                meta.width,
                meta.height,
                org.jetbrains.skia.ColorType.RGBA_8888,
                org.jetbrains.skia.ColorAlphaType.UNPREMUL,
            )
            org.jetbrains.skia.Data.makeFromBytes(result.packedRgba, meta.byteOffset, meta.byteLen).use { data ->
                org.jetbrains.skia.Image.makeRaster(info, data, meta.width * 4).use { it.toComposeImageBitmap() }
            }
        }
        return PageBitmapPayload(
            tiles = bitmaps,
            cappedByBudget = result.cappedByBudget,
            needsVerticalTileRecheck = result.needsVerticalTileRecheck,
            isMonochrome = app.gamanga.desktop.ui.reader.detectMonochromeTiles(bitmaps),
        )
    }

    private fun decodeSubsampledViaImageIo(bytes: ByteArray, maxSide: Int): ImageBitmap? = runCatching {
        // CONSTRAINT: JDK ImageIO ignores JPEG EXIF Orientation; fall back to Skia when rotated.
        if (jpegExifOrientation(bytes) != 1) return@runCatching null
        javax.imageio.ImageIO.createImageInputStream(java.io.ByteArrayInputStream(bytes)).use { iis ->
            if (iis == null) return@runCatching null
            val readers = javax.imageio.ImageIO.getImageReaders(iis)
            if (!readers.hasNext()) return@runCatching null
            val reader = readers.next()
            try {
                reader.input = iis
                val w = reader.getWidth(0)
                val h = reader.getHeight(0)
                if (w <= 0 || h <= 0) return@runCatching null
                val longSide = maxOf(w, h)
                if (longSide <= maxSide * 2) return@runCatching null
                val step = (longSide / (maxSide * 2)).coerceAtLeast(2)
                val param = reader.defaultReadParam.apply {
                    setSourceSubsampling(step, step, 0, 0)
                }
                val sampled = reader.read(0, param) ?: return@runCatching null
                val target = decodeTargetSize(sampled.width, sampled.height, maxSide = maxSide, maxPixels = maxSide.toLong() * maxSide.toLong() * 2L)
                if (sampled.width == target.width && sampled.height == target.height) {
                    sampled.toComposeImageBitmap()
                } else {
                    val out = java.awt.image.BufferedImage(target.width, target.height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
                    val g = out.createGraphics()
                    try {
                        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                        g.drawImage(sampled, 0, 0, target.width, target.height, null)
                    } finally {
                        g.dispose()
                    }
                    out.toComposeImageBitmap()
                }
            } finally {
                reader.dispose()
            }
        }
    }.getOrNull()

    fun peek(
        url: String?,
        headers: Map<String, String> = emptyMap(),
        maxSide: Int = DECODE_MAX_SIDE,
        maxPixels: Long = DECODE_MAX_PIXELS,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
    ): ImageBitmap? = peekPayload(url, headers, maxSide, maxPixels, mediaAccess)?.primary

    internal fun peekPayload(
        url: String?,
        headers: Map<String, String> = emptyMap(),
        maxSide: Int = DECODE_MAX_SIDE,
        maxPixels: Long = DECODE_MAX_PIXELS,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
    ): PageBitmapPayload? {
        if (url == null) return null
        val pool = poolFor(maxSide)
        val key = baseKeyOf(url, headers, maxSide, maxPixels, mediaAccess)
        return synchronized(pool) { pool.entries[key] }
    }

    private fun peekTilesByKey(
        pool: Pool,
        baseKey: String,
        allowVerticalTiling: Boolean,
        isCover: Boolean,
    ): PageBitmapPayload? = synchronized(pool) {
        if (allowVerticalTiling && !isCover) {
            pool.entries[tileKeyOf(baseKey)]
                ?: pool.entries[baseKey]?.takeUnless { it.cappedByBudget && it.needsVerticalTileRecheck }
        } else {
            pool.entries[baseKey]
        }
    }

    internal fun peekTiles(
        url: String?,
        headers: Map<String, String> = emptyMap(),
        maxSide: Int = DECODE_MAX_SIDE,
        maxPixels: Long = DECODE_MAX_PIXELS,
        allowVerticalTiling: Boolean = true,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
        generation: Long = app.gamanga.desktop.source.Sources.currentGeneration(),
    ): PageBitmapPayload? {
        if (url == null) return null
        val pool = poolFor(maxSide)
        val baseKey = baseKeyOf(url, headers, maxSide, maxPixels, mediaAccess, generation)
        return peekTilesByKey(pool, baseKey, allowVerticalTiling, isCoverRequest(maxSide))
    }

    fun has(
        url: String?,
        headers: Map<String, String> = emptyMap(),
        maxSide: Int = DECODE_MAX_SIDE,
        maxPixels: Long = DECODE_MAX_PIXELS,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
    ): Boolean {
        if (url == null) return false
        val pool = poolFor(maxSide)
        val baseKey = baseKeyOf(url, headers, maxSide, maxPixels, mediaAccess)
        val tileKey = tileKeyOf(baseKey)
        return synchronized(pool) {
            pool.entries.containsKey(baseKey) || pool.entries.containsKey(tileKey)
        }
    }

    internal fun hasTiles(
        url: String?,
        headers: Map<String, String> = emptyMap(),
        maxSide: Int = DECODE_MAX_SIDE,
        maxPixels: Long = DECODE_MAX_PIXELS,
        allowVerticalTiling: Boolean = false,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
    ): Boolean {
        if (url == null) return false
        val pool = poolFor(maxSide)
        val baseKey = baseKeyOf(url, headers, maxSide, maxPixels, mediaAccess)
        return synchronized(pool) {
            if (allowVerticalTiling && !isCoverRequest(maxSide)) {
                pool.entries.containsKey(tileKeyOf(baseKey)) ||
                    pool.entries[baseKey]?.let { !(it.cappedByBudget && it.needsVerticalTileRecheck) } == true
            } else {
                pool.entries.containsKey(baseKey)
            }
        }
    }

    /** 所有阅读器窗口关闭后释放阅读器原图池并触发堆外 Skia 像素回收，保留书架/详情封面缓存避免返回主界面重新加载。 */
    fun trimPagesForIdle() {
        pinnedPageUrls = emptySet()
        synchronized(recentRawLock) {
            recentRawBytes.clear()
            recentRawTotalBytes = 0L
        }
        synchronized(pagePool) {
            pagePool.clearLocked()
        }
        synchronized(seekThumbPool) {
            seekThumbPool.clearLocked()
        }
        cancelOrphanFlightsForPool(pagePool)
        app.gamanga.desktop.ui.reader.GuidedViewService.clearCache()
        scheduleIdleNativeReclaim()
    }

    /** 源配置重建时清理进程内图片池与失败记录，防止旧源或旧凭据在内存池继续命中。 */
    fun clearOnSourceRebuild() {
        synchronized(recentRawLock) {
            recentRawBytes.clear()
            recentRawTotalBytes = 0L
        }
        val hadPages = synchronized(pagePool) {
            val nonEmpty = pagePool.entries.isNotEmpty()
            pagePool.clearLocked()
            nonEmpty
        }
        val hadCovers = synchronized(coverPool) {
            val nonEmpty = coverPool.entries.isNotEmpty()
            coverPool.clearLocked()
            nonEmpty
        }
        synchronized(failedAtLock) { failedAt.clear() }
        cancelOrphanFlightsForPool(null)
        app.gamanga.desktop.ui.reader.GuidedViewService.clearCache()
        if (hadPages || hadCovers) maybeScheduleNativeReclaim()
    }

    internal fun pageCachedBytesForTest(): Long = synchronized(pagePool) { pagePool.cachedBytes }

    internal fun coverCachedBytesForTest(): Long = synchronized(coverPool) { coverPool.cachedBytes }

    /** 清除全部本地/SMB 图片失败记录（用于 SMB 重连或手动刷新后立即恢复加载）。 */
    fun clearFailedLocal() {
        synchronized(failedAtLock) {
            failedAt.keys.removeIf { key ->
                key.startsWith("file:", ignoreCase = true) ||
                    key.startsWith("cbz://") ||
                    key.startsWith(app.gamanga.desktop.source.WebDavMediaReader.SCHEME_PREFIX, ignoreCase = true)
            }
        }
    }

    /** 清除指定图片地址（含不同解码尺寸变体）的失败记录。 */
    fun clearFailedUrl(url: String?) {
        if (url.isNullOrBlank()) return
        val prefix = "$url|"
        synchronized(failedAtLock) {
            failedAt.keys.removeIf { it.startsWith(prefix) }
        }
    }

    private fun readBoundedLocalFileBytes(uri: String): ByteArray {
        val path = java.nio.file.Paths.get(java.net.URI(uri))
        val size = java.nio.file.Files.size(path)
        if (size > MAX_LOCAL_IMAGE_FILE_BYTES) {
            throw IllegalStateException("Local image file exceeds size limit: $size bytes")
        }
        return java.nio.file.Files.readAllBytes(path)
    }

    private const val LOCAL_FAIL_COOLDOWN_MS = 10_000L
    private const val LOCAL_LOAD_TIMEOUT_MS = 15_000L

    private fun isLocalRoute(url: String, mediaAccess: MediaAccess): Boolean =
        when (routeMediaRef(url, mediaAccess)) {
            is MediaRoute.LocalFile, is MediaRoute.LocalArchive -> true
            is MediaRoute.WebDavMedia, is MediaRoute.HttpUrl, is MediaRoute.Rejected -> false
        }

    internal suspend fun loadBytesForRoute(
        url: String,
        mediaAccess: MediaAccess,
        readLocalFile: suspend (String) -> ByteArray = ::readBoundedLocalFileBytes,
        readLocalArchive: suspend (String) -> ByteArray = { uri ->
            app.gamanga.desktop.source.LocalArchiveImageReader.readBytes(uri)
        },
        readWebDavMedia: suspend (String) -> ByteArray = { uri ->
            app.gamanga.desktop.source.WebDavMediaReader.readBytes(uri)
        },
        fetchHttp: suspend (String) -> ByteArray,
    ): ByteArray? = when (val route = routeMediaRef(url, mediaAccess)) {
        is MediaRoute.LocalFile -> readLocalFile(route.uri)
        is MediaRoute.LocalArchive -> readLocalArchive(route.uri)
        is MediaRoute.WebDavMedia -> readWebDavMedia(route.uri)
        is MediaRoute.HttpUrl -> fetchHttp(route.url)
        is MediaRoute.Rejected -> null
    }

    internal fun clearAllForTest() {
        pinnedPageUrls = emptySet()
        synchronized(pagePool) { pagePool.clearLocked() }
        synchronized(coverPool) { coverPool.clearLocked() }
        synchronized(seekThumbPool) { seekThumbPool.clearLocked() }
        synchronized(recentRawLock) {
            recentRawBytes.clear()
            recentRawTotalBytes = 0L
        }
        synchronized(failedAtLock) { failedAt.clear() }
        cancelOrphanFlightsForPool(null)
    }

    private const val RECENT_RAW_MAX_ENTRIES = 4
    private const val RECENT_RAW_MAX_BYTES = 16L * 1024 * 1024
    private val recentRawLock = Any()
    private val recentRawBytes = object : LinkedHashMap<String, ByteArray>(8, 0.75f, true) {}
    private var recentRawTotalBytes = 0L

    private class RawFlight(val job: Deferred<ByteArray>, var waiters: Int = 0)
    private val rawDownloads = HashMap<String, RawFlight>()

    private fun rawKeyOf(
        url: String,
        headers: Map<String, String>,
        generation: Long = app.gamanga.desktop.source.Sources.currentGeneration(),
    ): String {
        val id = PageDiskCache.deriveMediaCacheIdentity(url, headers, generation)
        return "$url|s=${id.scopeDigest}"
    }

    private fun peekRecentRaw(rawKey: String): ByteArray? = synchronized(recentRawLock) {
        recentRawBytes[rawKey]
    }

    private fun putRecentRaw(rawKey: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > RECENT_RAW_MAX_BYTES) return
        synchronized(recentRawLock) {
            recentRawBytes.remove(rawKey)?.let { recentRawTotalBytes -= it.size }
            while (recentRawBytes.size >= RECENT_RAW_MAX_ENTRIES ||
                recentRawTotalBytes + bytes.size > RECENT_RAW_MAX_BYTES
            ) {
                val eldest = recentRawBytes.entries.firstOrNull() ?: break
                recentRawTotalBytes -= eldest.value.size
                recentRawBytes.remove(eldest.key)
            }
            recentRawBytes[rawKey] = bytes
            recentRawTotalBytes += bytes.size
        }
    }

    private fun putRecentRawIfEncoded(rawKey: String, bytes: ByteArray) {
        if (parseGrgbHeader(bytes) == null) {
            putRecentRaw(rawKey, bytes)
        }
    }

    private fun scheduleDiskCachePut(
        url: String,
        headers: Map<String, String>,
        bytes: ByteArray,
        generation: Long,
    ) {
        decodeScope.launch {
            runCatching {
                val diskPayload = encodeGrgbForDiskCache(bytes) ?: return@runCatching
                PageDiskCache.put(url, headers, diskPayload, generation)
            }
        }
    }

    /** 按 (url, headers) 单飞去重网络图片下载，防止原图、AI 超分与 AI 翻译并发重复请求同一漫画页。 */
    private suspend fun fetchImageBytesShared(
        url: String,
        headers: Map<String, String>,
        isCover: Boolean = false,
        useDiskCache: Boolean = !isCover,
        generation: Long = app.gamanga.desktop.source.Sources.currentGeneration(),
    ): ByteArray {
        val gen = generation
        val id = PageDiskCache.deriveMediaCacheIdentity(url, headers, gen)
        val rawKey = "$url|s=${id.scopeDigest}"
        peekRecentRaw(rawKey)?.let { return it }
        val allowDisk = useDiskCache && id.diskCacheable
        if (allowDisk) {
            PageDiskCache.get(url, headers, gen)?.let { diskBytes ->
                putRecentRaw(rawKey, diskBytes)
                return diskBytes
            }
        }
        val startPageEpoch = if (!isCover) synchronized(pagePool) { pagePool.clearEpoch } else -1L
        val flight = synchronized(rawDownloads) {
            val active = rawDownloads[rawKey] ?: RawFlight(
                decodeScope.async(start = CoroutineStart.LAZY) {
                    val bytes = fetchImageBytes(url, headers, isCover = isCover)
                    currentCoroutineContext().ensureActive()
                    if (!isCover && synchronized(pagePool) { pagePool.clearEpoch } == startPageEpoch) {
                        putRecentRawIfEncoded(rawKey, bytes)
                    }
                    if (allowDisk) {
                        scheduleDiskCachePut(url, headers, bytes, gen)
                    }
                    bytes
                },
            ).also { created ->
                rawDownloads[rawKey] = created
                created.job.invokeOnCompletion {
                    synchronized(rawDownloads) {
                        if (rawDownloads[rawKey] === created) rawDownloads.remove(rawKey)
                    }
                }
            }
            active.waiters++
            active
        }
        try {
            flight.job.start()
            return flight.job.await()
        } finally {
            synchronized(rawDownloads) {
                flight.waiters--
                if (flight.waiters == 0 && !flight.job.isCompleted) {
                    if (rawDownloads[rawKey] === flight) rawDownloads.remove(rawKey)
                    flight.job.cancel()
                }
            }
        }
    }

    private val foregroundLoads = java.util.concurrent.atomic.AtomicInteger(0)

    fun isForegroundBusy(): Boolean = foregroundLoads.get() > 0

    internal fun canPrefetch(
        url: String,
        headers: Map<String, String>,
        maxSide: Int = DECODE_MAX_SIDE,
        maxPixels: Long = DECODE_MAX_PIXELS,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
    ): Boolean {
        val key = baseKeyOf(url, headers, maxSide, maxPixels, mediaAccess)
        return synchronized(failedAtLock) { !failedAt.containsKey(key) }
    }

    /**
     * 解码并在超限时等比降采样。
     *
     * CONSTRAINT: Skia Image / Surface / Snapshot 均持有 C++ Native 像素缓冲，必须用 `.use {}` 立即释放，
     * 否则临时原生缓冲会滞留至老年代 GC 才回收，导致堆外内存成倍膨胀。
     */
    internal fun decodeDownscaled(
        bytes: ByteArray,
        maxSide: Int = DECODE_MAX_SIDE,
        maxPixels: Long = DECODE_MAX_PIXELS,
    ): ImageBitmap = decodeSkiaImage(bytes).use { img ->
        decodeSkiaImageDownscaled(img, maxSide = maxSide, maxPixels = maxPixels)
    }

    internal fun decodeSkiaImageDownscaled(
        img: org.jetbrains.skia.Image,
        maxSide: Int,
        maxPixels: Long,
        renderToTarget: (org.jetbrains.skia.Image, Int, Int) -> ImageBitmap = ::renderSkiaDownscaled,
    ): ImageBitmap {
        val target = decodeTargetSize(img.width, img.height, maxSide = maxSide, maxPixels = maxPixels)
        if (target.width == img.width && target.height == img.height) {
            return img.toComposeImageBitmap()
        }
        // CONSTRAINT: Never fall back to returning the oversized original image when downsampling fails;
        // propagate OOM and CancellationException to outer recovery/cancellation handlers, and for
        // transient raster allocation errors retry once at a smaller bounded dimension or fail cleanly.
        val result = try {
            renderToTarget(img, target.width, target.height)
        } catch (e: OutOfMemoryError) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (firstErr: Throwable) {
            val fallbackW = (target.width / 2).coerceAtLeast(1)
            val fallbackH = (target.height / 2).coerceAtLeast(1)
            if (fallbackW == target.width && fallbackH == target.height) {
                throw IllegalStateException(
                    "Downsample allocation failed for ${img.width}x${img.height} -> ${target.width}x${target.height}",
                    firstErr,
                )
            }
            try {
                renderToTarget(img, fallbackW, fallbackH)
            } catch (e: OutOfMemoryError) {
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (secondErr: Throwable) {
                secondErr.addSuppressed(firstErr)
                throw IllegalStateException(
                    "Downsample allocation failed for ${img.width}x${img.height} -> ${target.width}x${target.height}",
                    secondErr,
                )
            }
        }
        val outPixels = result.width.toLong() * result.height.toLong()
        if ((maxSide > 0 && (result.width > maxSide || result.height > maxSide)) ||
            (maxPixels > 0L && outPixels > maxPixels)
        ) {
            throw IllegalStateException(
                "Downsampled output ${result.width}x${result.height} exceeds budget (maxSide=$maxSide, maxPixels=$maxPixels)",
            )
        }
        return result
    }

    private fun renderSkiaDownscaled(
        img: org.jetbrains.skia.Image,
        targetW: Int,
        targetH: Int,
    ): ImageBitmap {
        val scale = minOf(targetW.toFloat() / img.width.coerceAtLeast(1), targetH.toFloat() / img.height.coerceAtLeast(1))
        val downscaleSampling = if (scale >= 0.5f) {
            org.jetbrains.skia.SamplingMode.CATMULL_ROM
        } else {
            READER_MIPMAP_LINEAR
        }
        return org.jetbrains.skia.Surface.makeRasterN32Premul(targetW, targetH).use { surface ->
            surface.canvas.drawImageRect(
                img,
                org.jetbrains.skia.Rect.makeWH(img.width.toFloat(), img.height.toFloat()),
                org.jetbrains.skia.Rect.makeWH(targetW.toFloat(), targetH.toFloat()),
                downscaleSampling,
                null,
                true,
            )
            surface.makeImageSnapshot().use { it.toComposeImageBitmap() }
        }
    }

    /** 直接由内存中的连续 RGBA8888 字节构建 Skia 位图载荷（零磁盘读写、零 PNG 编解码）。 */
    internal fun decodePayloadFromRawRgba(
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        maxSide: Int,
        maxPixels: Long,
        allowVerticalTiling: Boolean,
    ): PageBitmapPayload {
        require(width in 1..65536 && height in 1..65536) {
            "Invalid raw RGBA dimensions: ${width}x$height"
        }
        val rowBytes = Math.multiplyExact(width, 4)
        val expectedBytes = Math.multiplyExact(rowBytes.toLong(), height.toLong())
        require(rgbaBytes.size.toLong() == expectedBytes) {
            "Invalid raw RGBA payload: ${width}x$height bytes=${rgbaBytes.size}"
        }
        val info = org.jetbrains.skia.ImageInfo(
            width,
            height,
            org.jetbrains.skia.ColorType.RGBA_8888,
            org.jetbrains.skia.ColorAlphaType.UNPREMUL,
        )
        return org.jetbrains.skia.Image.makeRaster(info, rgbaBytes, rowBytes).use { img ->
            decodeSkiaImageToPayload(img, maxSide, maxPixels, allowVerticalTiling)
        }
    }

    /**
     * 优先按零解码 GRGB Raw RGBA 格式直读超分输出文件（省去 PNG 压缩与二次解码），
     * 若检测到旧版 DLL 输出的 PNG 或其他编码格式则无缝回退至 Skia 编码解码。
     */
    internal fun decodePayloadForUpscaleFile(
        file: java.io.File,
        maxSide: Int,
        maxPixels: Long,
        allowVerticalTiling: Boolean,
    ): PageBitmapPayload {
        val fileLen = file.length()
        if (fileLen > 16L) {
            var grgbResult: PageBitmapPayload? = null
            java.io.FileInputStream(file).use { fis ->
                val header = ByteArray(16)
                var headerRead = 0
                while (headerRead < 16) {
                    val n = fis.read(header, headerRead, 16 - headerRead)
                    if (n <= 0) break
                    headerRead += n
                }
                val rawHeader = if (headerRead == 16) parseGrgbHeader(header) else null
                if (rawHeader != null) {
                    val (w, h) = rawHeader
                    val expectedBytes = w.toLong() * h.toLong() * 4L
                    if (expectedBytes in 1L..Int.MAX_VALUE.toLong() && fileLen == 16L + expectedBytes) {
                        val pixels = ByteArray(expectedBytes.toInt())
                        var off = 0
                        while (off < pixels.size) {
                            val n = fis.read(pixels, off, pixels.size - off)
                            if (n <= 0) break
                            off += n
                        }
                        if (off != pixels.size) {
                            throw java.io.EOFException("Truncated GRGB upscale payload")
                        }
                        val info = org.jetbrains.skia.ImageInfo(
                            w,
                            h,
                            org.jetbrains.skia.ColorType.RGBA_8888,
                            org.jetbrains.skia.ColorAlphaType.UNPREMUL,
                        )
                        grgbResult = org.jetbrains.skia.Image.makeRaster(info, pixels, w * 4).use { img ->
                            decodeSkiaImageToPayload(img, maxSide, maxPixels, allowVerticalTiling)
                        }
                    }
                }
            }
            if (grgbResult != null) return grgbResult
        }
        return decodePayload(file.readBytes(), maxSide, maxPixels, allowVerticalTiling)
    }

    internal fun parseGrgbHeader(header: ByteArray): Pair<Int, Int>? =
        app.gamanga.desktop.source.NativeArchiveBridge.parseGrgbHeader(header)

    internal fun isCompleteGrgbFrame(bytes: ByteArray): Boolean =
        app.gamanga.desktop.source.NativeArchiveBridge.isCompleteGrgbFrame(bytes)

    private const val AI_INPUT_MAX_RAW_BYTES = 64L * 1024L * 1024L

    internal suspend fun fetchRawBytesForUpscale(
        url: String,
        headers: Map<String, String>,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
        allowGrgb: Boolean = false,
    ): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val bytes = loadBytesForRoute(
                url = url,
                mediaAccess = mediaAccess,
                readLocalFile = { uri ->
                    val path = java.nio.file.Paths.get(java.net.URI(uri))
                    val size = java.nio.file.Files.size(path)
                    if (size <= 0L || size > AI_INPUT_MAX_RAW_BYTES) {
                        throw IllegalStateException("Local image exceeds AI input byte budget ($size bytes)")
                    }
                    java.nio.file.Files.readAllBytes(path)
                },
            ) { httpUrl ->
                fetchImageBytesShared(httpUrl, headers, isCover = false, useDiskCache = true)
            }
            if (bytes == null || bytes.isEmpty() || bytes.size.toLong() > AI_INPUT_MAX_RAW_BYTES) {
                null
            } else if (allowGrgb && isCompleteGrgbFrame(bytes)) {
                bytes
            } else {
                // CONSTRAINT: 磁盘与旧版子进程只接受标准编码图像；原生 FFM 直通路径可显式开启 allowGrgb 零重编。
                encodeGrgbForDiskCache(bytes)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /** 解码任意受支持的图片字节或零解码 GRGB Raw RGBA 载荷为 Skia [org.jetbrains.skia.Image]（调用方负责 `.use {}`）。 */
    internal fun decodeSkiaImage(bytes: ByteArray): org.jetbrains.skia.Image {
        val rawHeader = parseGrgbHeader(bytes)
        if (rawHeader != null) {
            val (w, h) = rawHeader
            if (w in 1..65536 && h in 1..65536) {
                val rowBytes = Math.multiplyExact(w, 4)
                val expectedBytes = Math.multiplyExact(rowBytes.toLong(), h.toLong())
                if (bytes.size.toLong() == 16L + expectedBytes) {
                    val info = org.jetbrains.skia.ImageInfo(
                        w,
                        h,
                        org.jetbrains.skia.ColorType.RGBA_8888,
                        org.jetbrains.skia.ColorAlphaType.UNPREMUL,
                    )
                    return org.jetbrains.skia.Data.makeFromBytes(bytes, 16, bytes.size - 16).use { data ->
                        org.jetbrains.skia.Image.makeRaster(info, data, rowBytes)
                    }
                }
            }
        }
        if (app.gamanga.desktop.source.NativeArchiveBridge.isNativeDecodedImageBytes(bytes)) {
            app.gamanga.desktop.source.NativeArchiveBridge.decodeNativeImageRgba(bytes)?.let { decoded ->
                val rowBytes = Math.multiplyExact(decoded.width, 4)
                val info = org.jetbrains.skia.ImageInfo(
                    decoded.width,
                    decoded.height,
                    org.jetbrains.skia.ColorType.RGBA_8888,
                    org.jetbrains.skia.ColorAlphaType.UNPREMUL,
                )
                return org.jetbrains.skia.Image.makeRaster(info, decoded.rgbaBytes, rowBytes)
            }
        }
        return org.jetbrains.skia.Image.makeFromEncoded(bytes)
    }

    /** 零 FFM 拷贝解析常见图片头宽高（PNG/JPEG/WebP），避免常规单页探测把整图拷入原生 Arena。 */
    private fun readHeaderDimsZeroCopy(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size >= 24 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
            bytes[12] == 'I'.code.toByte() && bytes[13] == 'H'.code.toByte() &&
            bytes[14] == 'D'.code.toByte() && bytes[15] == 'R'.code.toByte()
        ) {
            val w = readBeInt(bytes, 16)
            val h = readBeInt(bytes, 20)
            if (w > 0 && h > 0) return w to h
        }
        if (bytes.size >= 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            var pos = 2
            while (pos + 4 <= bytes.size) {
                if (bytes[pos] != 0xFF.toByte()) break
                while (pos < bytes.size && bytes[pos] == 0xFF.toByte()) pos++
                if (pos >= bytes.size) break
                val marker = bytes[pos++].toInt() and 0xFF
                if (marker == 0xDA || marker == 0xD9) break
                if (marker == 0x01 || marker in 0xD0..0xD7) continue
                if (pos + 2 > bytes.size) break
                val segLen = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
                if (segLen < 2 || pos + segLen > bytes.size) break
                if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC && segLen >= 7) {
                    val h = ((bytes[pos + 3].toInt() and 0xFF) shl 8) or (bytes[pos + 4].toInt() and 0xFF)
                    val w = ((bytes[pos + 5].toInt() and 0xFF) shl 8) or (bytes[pos + 6].toInt() and 0xFF)
                    if (w > 0 && h > 0) {
                        val orient = jpegExifOrientation(bytes)
                        return if (orient in 5..8) h to w else w to h
                    }
                }
                pos += segLen
            }
        }
        if (bytes.size >= 30 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            val c0 = bytes[12]; val c1 = bytes[13]; val c2 = bytes[14]; val c3 = bytes[15]
            if (c0 == 'V'.code.toByte() && c1 == 'P'.code.toByte() && c2 == '8'.code.toByte() && c3 == 'X'.code.toByte()) {
                val w = 1 + readLe24(bytes, 24)
                val h = 1 + readLe24(bytes, 27)
                if (w > 0 && h > 0) return w to h
            } else if (c0 == 'V'.code.toByte() && c1 == 'P'.code.toByte() && c2 == '8'.code.toByte() && c3 == ' '.code.toByte() &&
                bytes[23] == 0x9D.toByte() && bytes[24] == 0x01.toByte() && bytes[25] == 0x2A.toByte()
            ) {
                val w = ((bytes[26].toInt() and 0xFF) or ((bytes[27].toInt() and 0xFF) shl 8)) and 0x3FFF
                val h = ((bytes[28].toInt() and 0xFF) or ((bytes[29].toInt() and 0xFF) shl 8)) and 0x3FFF
                if (w > 0 && h > 0) return w to h
            } else if (c0 == 'V'.code.toByte() && c1 == 'P'.code.toByte() && c2 == '8'.code.toByte() && c3 == 'L'.code.toByte() &&
                bytes[20] == 0x2F.toByte()
            ) {
                val b0 = bytes[21].toInt() and 0xFF
                val b1 = bytes[22].toInt() and 0xFF
                val b2 = bytes[23].toInt() and 0xFF
                val b3 = bytes[24].toInt() and 0xFF
                val w = 1 + (b0 or ((b1 and 0x3F) shl 8))
                val h = 1 + (((b1 ushr 6) or (b2 shl 2) or ((b3 and 0x0F) shl 10)))
                if (w > 0 && h > 0) return w to h
            }
        }
        return null
    }

    private fun readBeInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun readLe24(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16)

    internal fun decodePayload(
        bytes: ByteArray,
        maxSide: Int,
        maxPixels: Long,
        allowVerticalTiling: Boolean,
    ): PageBitmapPayload {
        if (parseGrgbHeader(bytes) == null) {
            val headerDims = readHeaderDimsZeroCopy(bytes)
            // CONSTRAINT: Keep regular small/medium pages zero-copy on Skia's native makeFromEncoded fast path;
            // route covers, tall webtoons, and oversized downscales through Rust streaming tiles.
            val shouldUseNativePipeline = if (headerDims != null) {
                val (w, h) = headerDims
                isCoverRequest(maxSide) ||
                    (allowVerticalTiling && shouldTileVertically(w, h, DECODE_MAX_SIDE)) ||
                    maxOf(w, h) > maxSide ||
                    w.toLong() * h.toLong() > maxPixels
            } else {
                isCoverRequest(maxSide) || app.gamanga.desktop.source.NativeArchiveBridge.isNativeDecodedImageBytes(bytes)
            }
            if (shouldUseNativePipeline) {
                tiledResultToPayload(
                    app.gamanga.desktop.source.NativeArchiveBridge.decodeImageTiles(
                        bytes = bytes,
                        maxSide = maxSide,
                        maxPixels = maxPixels,
                        allowVerticalTiling = allowVerticalTiling,
                    ),
                )?.let { return it }
            }
        }
        if (isCoverRequest(maxSide) &&
            parseGrgbHeader(bytes) == null &&
            !app.gamanga.desktop.source.NativeArchiveBridge.isNativeDecodedImageBytes(bytes)
        ) {
            decodeSubsampledViaImageIo(bytes, maxSide)?.let { subsampled ->
                return PageBitmapPayload(
                    tiles = listOf(subsampled),
                    cappedByBudget = true,
                    needsVerticalTileRecheck = false,
                )
            }
        }
        return decodeSkiaImage(bytes).use { img ->
            decodeSkiaImageToPayload(img, maxSide, maxPixels, allowVerticalTiling)
        }
    }

    internal fun decodeSkiaImageToPayload(
        img: org.jetbrains.skia.Image,
        maxSide: Int,
        maxPixels: Long,
        allowVerticalTiling: Boolean,
    ): PageBitmapPayload {
        val slices = if (allowVerticalTiling && !isCoverRequest(maxSide)) {
            planVerticalTiles(img.width, img.height, TILE_HEIGHT_PX, DECODE_MAX_SIDE)
        } else {
            emptyList()
        }
        if (slices.isEmpty()) {
            val target = decodeTargetSize(img.width, img.height, maxSide = maxSide, maxPixels = maxPixels)
            val capped = target.width != img.width || target.height != img.height
            // CONSTRAINT: 若已在条漫模式下检查过无需分片（高分但非超长图），标记 needsVerticalTileRecheck=false，
            // 否则后续 peekTiles/hasTiles 会因 cappedByBudget=true 产生 100% 缓存穿透。
            val needsRecheck = !allowVerticalTiling && !isCoverRequest(maxSide) &&
                shouldTileVertically(img.width, img.height, DECODE_MAX_SIDE)
            val bmp = decodeSkiaImageDownscaled(img, maxSide, maxPixels)
            return PageBitmapPayload(
                tiles = listOf(bmp),
                cappedByBudget = capped,
                needsVerticalTileRecheck = needsRecheck,
                isMonochrome = app.gamanga.desktop.ui.reader.detectMonochromeImage(bmp),
            )
        }
        val tileMaxWidth = minOf(maxSide, READER_TILE_MAX_WIDTH)
        val tileMaxPixels = minOf(maxPixels, READER_TILE_MAX_TOTAL_PIXELS)
        val scale = verticalTileScale(img.width, img.height, tileMaxWidth, tileMaxPixels)
        val dstWidth = maxOf(1, (img.width * scale).toInt())
        val downscaleSampling = if (scale >= 0.5f) {
            org.jetbrains.skia.SamplingMode.CATMULL_ROM
        } else {
            READER_MIPMAP_LINEAR
        }
        val tiles = slices.map { slice ->
            val dstHeight = maxOf(1, (slice.height * scale).toInt())
            org.jetbrains.skia.Surface.makeRasterN32Premul(dstWidth, dstHeight).use { surface ->
                surface.canvas.drawImageRect(
                    img,
                    org.jetbrains.skia.Rect.makeXYWH(
                        0f,
                        slice.top.toFloat(),
                        img.width.toFloat(),
                        slice.height.toFloat(),
                    ),
                    org.jetbrains.skia.Rect.makeWH(dstWidth.toFloat(), dstHeight.toFloat()),
                    downscaleSampling,
                    null,
                    true,
                )
                surface.makeImageSnapshot().use { it.toComposeImageBitmap() }
            }
        }
        return PageBitmapPayload(
            tiles = tiles,
            cappedByBudget = false,
            isMonochrome = app.gamanga.desktop.ui.reader.detectMonochromeTiles(tiles),
        )
    }

    suspend fun load(
        url: String?,
        headers: Map<String, String> = emptyMap(),
        foreground: Boolean = false,
        retryFailed: Boolean = false,
        maxSide: Int = DECODE_MAX_SIDE,
        maxPixels: Long = DECODE_MAX_PIXELS,
        allowVerticalTiling: Boolean = false,
        cancelOnNoWaiters: Boolean = true,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
        retainLease: RetainLease? = null,
    ): ImageBitmap? = loadTiles(
        url = url,
        headers = headers,
        foreground = foreground,
        retryFailed = retryFailed,
        maxSide = maxSide,
        maxPixels = maxPixels,
        allowVerticalTiling = allowVerticalTiling,
        cancelOnNoWaiters = cancelOnNoWaiters,
        mediaAccess = mediaAccess,
        retainLease = retainLease,
    )?.primary

    internal suspend fun loadTiles(
        url: String?,
        headers: Map<String, String> = emptyMap(),
        foreground: Boolean = false,
        retryFailed: Boolean = false,
        maxSide: Int = DECODE_MAX_SIDE,
        maxPixels: Long = DECODE_MAX_PIXELS,
        allowVerticalTiling: Boolean = true,
        cancelOnNoWaiters: Boolean = true,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
        retainLease: RetainLease? = null,
    ): PageBitmapPayload? {
        if (url == null) return null
        if (routeMediaRef(url, mediaAccess) is MediaRoute.Rejected) return null
        val gen = app.gamanga.desktop.source.Sources.currentGeneration()
        val isCover = isCoverRequest(maxSide)
        val pool = poolFor(maxSide)
        val baseKey = baseKeyOf(url, headers, maxSide, maxPixels, mediaAccess, gen)
        peekTilesByKey(pool, baseKey, allowVerticalTiling, isCover)?.let { return it }
        val flightKey = if (allowVerticalTiling && !isCover) tileKeyOf(baseKey) else baseKey
        val localRoute = isLocalRoute(url, mediaAccess)

        if (!retryFailed) {
            val failedTs = synchronized(failedAtLock) { failedAt[baseKey] }
            if (failedTs != null) {
                // 本地/SMB 图片在断盘恢复后应可自动自愈，超过冷却期自动放行；远端 HTTP 仍保持需显式重试
                if (localRoute && System.currentTimeMillis() - failedTs >= LOCAL_FAIL_COOLDOWN_MS) {
                    synchronized(failedAtLock) { failedAt.remove(baseKey) }
                } else {
                    return null
                }
            }
        }
        val startPoolEpoch = synchronized(pool) { pool.clearEpoch }
        val flight = synchronized(inFlight) {
            val active = inFlight[flightKey] ?: run {
                val promoted = java.util.concurrent.atomic.AtomicBoolean(foreground)
                val abandoned = java.util.concurrent.atomic.AtomicBoolean(false)
                Flight(
                    pool = pool,
                    job = decodeScope.async(start = CoroutineStart.LAZY) {
                        peekTilesByKey(pool, baseKey, allowVerticalTiling, isCover)
                            ?: downloadAndDecode(
                                url = url,
                                headers = headers,
                                baseKey = baseKey,
                                maxSide = maxSide,
                                maxPixels = maxPixels,
                                allowVerticalTiling = allowVerticalTiling,
                                pool = pool,
                                startPoolEpoch = startPoolEpoch,
                                mediaAccess = mediaAccess,
                                generation = gen,
                                isForeground = { promoted.get() },
                                isAbandoned = { abandoned.get() },
                            )
                    },
                    promoted = promoted,
                    abandoned = abandoned,
                ).also { created ->
                    inFlight[flightKey] = created
                    created.job.invokeOnCompletion {
                        synchronized(inFlight) { if (inFlight[flightKey] === created) inFlight.remove(flightKey) }
                    }
                }
            }
            if (foreground) active.promoted.set(true)
            if (retainLease != null) {
                if (retainLease.isActive) active.retainLeases.add(retainLease)
            } else if (!cancelOnNoWaiters) {
                active.retainWithoutLease = true
            }
            active.waiters++
            active
        }
        val trackForeground = foreground && !isCoverRequest(maxSide)
        if (trackForeground) foregroundLoads.incrementAndGet()
        try {
            flight.job.start()
            return if (localRoute) {
                kotlinx.coroutines.withTimeoutOrNull(LOCAL_LOAD_TIMEOUT_MS) { flight.job.await() }
            } else {
                flight.job.await()
            }
        } finally {
            if (trackForeground) foregroundLoads.decrementAndGet()
            var shouldCancel = false
            synchronized(inFlight) {
                flight.waiters--
                if (flight.waiters == 0 && !flight.hasActiveRetain() && !flight.job.isCompleted) {
                    flight.abandoned.set(true)
                    if (inFlight[flightKey] === flight) inFlight.remove(flightKey)
                    shouldCancel = true
                }
            }
            if (shouldCancel) flight.job.cancel()
        }
    }

    private suspend fun downloadAndDecode(
        url: String,
        headers: Map<String, String>,
        baseKey: String,
        maxSide: Int,
        maxPixels: Long,
        allowVerticalTiling: Boolean,
        pool: Pool,
        startPoolEpoch: Long,
        mediaAccess: MediaAccess,
        generation: Long,
        isForeground: () -> Boolean = { false },
        isAbandoned: () -> Boolean = { false },
    ): PageBitmapPayload? {
        return try {
            val route = routeMediaRef(url, mediaAccess)
            if (route is MediaRoute.Rejected) return null
            val payload = withContext(Dispatchers.IO) {
                when (route) {
                    is MediaRoute.LocalFile -> {
                        val bytes = readBoundedLocalFileBytes(route.uri)
                        decodeGuarded(bytes, maxSide, maxPixels, allowVerticalTiling, pool, isForeground)
                    }
                    is MediaRoute.LocalArchive -> {
                        val bytes = app.gamanga.desktop.source.LocalArchiveImageReader.readBytes(route.uri)
                        decodeGuarded(bytes, maxSide, maxPixels, allowVerticalTiling, pool, isForeground)
                    }
                    is MediaRoute.WebDavMedia -> {
                        val bytes = app.gamanga.desktop.source.WebDavMediaReader.readBytes(route.uri)
                        decodeGuarded(bytes, maxSide, maxPixels, allowVerticalTiling, pool, isForeground)
                    }
                    is MediaRoute.HttpUrl -> {
                        val httpUrl = route.url
                        val useDiskCache = !isCoverRequest(maxSide)
                        if (useDiskCache) {
                            val bytes = fetchImageBytesShared(httpUrl, headers, isCover = false, useDiskCache = true, generation = generation)
                            val decoded = runCatching {
                                decodeGuarded(bytes, maxSide, maxPixels, allowVerticalTiling, pool, isForeground)
                            }
                            if (decoded.isSuccess) {
                                decoded.getOrThrow()
                            } else {
                                val err = decoded.exceptionOrNull()!!
                                if (err is OutOfMemoryError || err is kotlinx.coroutines.CancellationException) throw err
                                val rk = rawKeyOf(httpUrl, headers, generation)
                                synchronized(recentRawLock) {
                                    recentRawBytes.remove(rk)?.let { recentRawTotalBytes -= it.size }
                                }
                                PageDiskCache.remove(httpUrl, headers, generation)
                                val netBytes = fetchImageBytes(httpUrl, headers, isCover = false)
                                putRecentRawIfEncoded(rk, netBytes)
                                decodeGuarded(netBytes, maxSide, maxPixels, allowVerticalTiling, pool, isForeground).also {
                                    scheduleDiskCachePut(httpUrl, headers, netBytes, generation)
                                }
                            }
                        } else {
                            val primaryResult = runCatching {
                                val bytes = fetchImageBytes(httpUrl, headers, isCover = isCoverRequest(maxSide))
                                decodeGuarded(bytes, maxSide, maxPixels, allowVerticalTiling, pool, isForeground)
                            }
                            if (primaryResult.isSuccess) {
                                primaryResult.getOrThrow()
                            } else {
                                val err = primaryResult.exceptionOrNull()!!
                                if (err is OutOfMemoryError || err is kotlinx.coroutines.CancellationException) throw err
                                val fallbackBytes = if (isCoverRequest(maxSide)) {
                                    app.gamanga.desktop.source.fetchKomgaFallbackCoverBytes(httpUrl, headers)
                                } else {
                                    null
                                }
                                if (fallbackBytes != null) {
                                    decodeGuarded(fallbackBytes, maxSide, maxPixels, allowVerticalTiling, pool, isForeground)
                                } else {
                                    throw err
                                }
                            }
                        }
                    }
                    is MediaRoute.Rejected -> throw IllegalArgumentException("Rejected media route")
                }
            }
            currentCoroutineContext().ensureActive()
            synchronized(failedAtLock) { failedAt.remove(baseKey) }
            val storageKey = if (payload.tiles.size > 1) tileKeyOf(baseKey) else baseKey
            var cached = false
            // CONSTRAINT: 租约释放、无等待者放弃或期间发生清池/源重建时，严禁迟到结果回填内存池或推进 decodeVersion。
            val pinnedNow = if (pool === pagePool) pinnedPageUrls else emptySet()
            val shouldReclaim = synchronized(pool) {
                if (isAbandoned() || pool.clearEpoch != startPoolEpoch) {
                    false
                } else {
                    cached = true
                    pool.putLocked(storageKey, payload, pinnedUrls = pinnedNow)
                }
            }
            if (cached && pool === pagePool) _decodeVersion.value = decodeVersionCounter.incrementAndGet()
            if (shouldReclaim) maybeScheduleNativeReclaim()
            payload
        } catch (e: kotlinx.coroutines.CancellationException) {
            // CONSTRAINT: 取消异常必须原样抛出，避免上层把取消误判为加载完成但无图。
            throw e
        } catch (t: Throwable) {
            if (t !is OutOfMemoryError) {
                synchronized(failedAtLock) {
                    failedAt[baseKey] = System.currentTimeMillis()
                }
            }
            val ticketHeader = headers.entries.firstOrNull {
                it.key.equals("X-Image-Ticket", ignoreCase = true)
            }?.value?.trim().orEmpty()
            if (t is app.gamanga.desktop.source.HttpException &&
                (t.status == 401 || t.status == 403) &&
                ticketHeader.isNotEmpty()
            ) {
                _ticketExpired.tryEmit(
                    ImageTicketExpiredEvent(
                        url = url,
                        status = t.status,
                        ticketDigest = app.gamanga.desktop.source.computeScopeFingerprint(ticketHeader),
                    ),
                )
            }
            val host = runCatching { java.net.URI(url).host }.getOrNull() ?: "local"
            val category = if (t is app.gamanga.desktop.source.HttpException) "http-${t.status}" else t.javaClass.simpleName
            val safeReason = t.message?.take(64)?.replace('\n', ' ')?.replace('\r', ' ')
                ?.let { app.gamanga.desktop.core.sanitizeText(it) }
                ?.takeIf { it.isNotBlank() }
            val suffix = if (safeReason != null && t !is app.gamanga.desktop.source.HttpException) " reason=$safeReason" else ""
            AppLog.w("ImageCache", "image failed host=$host image=${Integer.toHexString(url.hashCode())} category=$category$suffix")
            null
        }
    }

    /**
     * L2 盘缓存写入前转换零解码 GRGB 帧：非 GRGB 原样返回；
     * GRGB 在后台编码为紧凑 WEBP（失败回退 PNG），严禁将数十 MB 裸像素直接落盘。
     */
    internal fun encodeGrgbForDiskCache(bytes: ByteArray): ByteArray? {
        val rawHeader = parseGrgbHeader(bytes) ?: return bytes
        val (w, h) = rawHeader
        if (w !in 1..16_384 || h !in 1..16_384) return null
        val rowBytes = Math.multiplyExact(w, 4)
        val expectedBytes = Math.multiplyExact(rowBytes.toLong(), h.toLong())
        if (bytes.size.toLong() != 16L + expectedBytes) return null
        return runCatching {
            val info = org.jetbrains.skia.ImageInfo(
                w,
                h,
                org.jetbrains.skia.ColorType.RGBA_8888,
                org.jetbrains.skia.ColorAlphaType.UNPREMUL,
            )
            org.jetbrains.skia.Data.makeFromBytes(bytes, 16, bytes.size - 16).use { data ->
                org.jetbrains.skia.Image.makeRaster(info, data, rowBytes).use { img ->
                    img.encodeToData(org.jetbrains.skia.EncodedImageFormat.WEBP, 90)?.use { it.bytes }
                        ?.takeIf { it.isNotEmpty() }
                        ?: img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { it.bytes }
                            ?.takeIf { it.isNotEmpty() }
                }
            }
        }.getOrNull()
    }

    private suspend fun fetchImageBytes(
        url: String,
        headers: Map<String, String>,
        isCover: Boolean = false,
    ): ByteArray {
        val started = System.nanoTime()
        val bytes = Http.getImageBytes(url, headers, isCover = isCover, preferRawRgba = true)
        val elapsed = (System.nanoTime() - started) / 1_000_000
        if (elapsed >= 3000) {
            val host = runCatching { java.net.URI(url).host }.getOrNull() ?: "unknown"
            AppLog.i("ImageCache", "image slow host=$host image=${Integer.toHexString(url.hashCode())} networkMs=$elapsed bytes=${bytes.size}")
        }
        return bytes
    }

    private suspend fun decodeGuarded(
        bytes: ByteArray,
        maxSide: Int,
        maxPixels: Long,
        allowVerticalTiling: Boolean,
        pool: Pool,
        isForeground: () -> Boolean = { false },
    ): PageBitmapPayload {
        val permits = when {
            isCoverRequest(maxSide) -> coverDecodePermits
            isForeground() -> foregroundDecodePermits
            else -> prefetchDecodePermits
        }
        return try {
            permits.withPermit { decodePayload(bytes, maxSide = maxSide, maxPixels = maxPixels, allowVerticalTiling = allowVerticalTiling) }
        } catch (e: OutOfMemoryError) {
            AppLog.w(
                "ImageCache",
                "decode OOM (${bytes.size} bytes), trimming half cache and retrying once",
                e,
            )
            synchronized(pool) { pool.trimToLocked(pool.budgetBytes / 2) }
            maybeScheduleNativeReclaim()
            try {
                permits.withPermit { decodePayload(bytes, maxSide = maxSide, maxPixels = maxPixels, allowVerticalTiling = allowVerticalTiling) }
            } catch (again: OutOfMemoryError) {
                AppLog.w("ImageCache", "decode OOM retry failed", again)
                throw again
            }
        }
    }
}

private suspend fun awaitFastScrollStop(isFastScrolling: (() -> Boolean)?, maxWaitMs: Long = 2_500L) {
    if (isFastScrolling == null) return
    var waited = 0L
    while (isFastScrolling() && waited < maxWaitMs) {
        kotlinx.coroutines.delay(40L)
        waited += 40L
    }
}

