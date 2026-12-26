package app.gamanga.desktop.plugin

import app.gamanga.desktop.source.ImageByteTransforms
import app.gamanga.desktop.source.ImageFallbackTarget
import app.gamanga.desktop.source.ImageLoadFailureResolvers
import app.gamanga.desktop.source.NativeArchiveBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.util.Base64

/**
 * 插件图片响应变换、分片反混淆（`modifyImage`）、失败回退（`onLoadFailed`）与安全请求头清洗管线。
 *
 * 将字节级图片处理与 Skia 像素重排职责从 [JsPluginSourceAdapter] 拆出，统一管理预算上限与所有者清理。
 */
internal class PluginImagePipeline(
    private val ownerId: String,
    private val handle: NativePluginHandle,
    private val executor: PluginHostExecutor,
    private val limits: PluginSandboxLimits,
    private val json: Json,
) {
    fun registerImageTransformIfNeeded(
        finalUrl: String,
        cfg: JsonObject,
        baseUrl: String,
        allowModifyImage: Boolean = true,
    ) {
        val onResponseId = cfg["onResponseId"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val modifyImageScript = if (allowModifyImage) {
            cfg["modifyImage"].asStringOrNull()?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val modifyImageFnId = if (allowModifyImage) {
            cfg["modifyImageFnId"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        if (onResponseId == null && modifyImageScript == null && modifyImageFnId == null) {
            ImageByteTransforms.unregister(finalUrl, ownerId)
        } else {
            ImageByteTransforms.registerWithRawOption(
                url = finalUrl,
                ownerId = ownerId,
            ) { rawBytes, preferRawRgba ->
                transformImageBytes(
                    rawBytes = rawBytes,
                    onResponseId = onResponseId,
                    modifyImageScript = modifyImageScript,
                    modifyImageFnId = modifyImageFnId,
                    preferRawRgba = preferRawRgba,
                )
            }
        }

        val onLoadFailedId = cfg["onLoadFailedId"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        if (onLoadFailedId == null) {
            ImageLoadFailureResolvers.unregister(finalUrl, ownerId)
        } else {
            ImageLoadFailureResolvers.register(
                url = finalUrl,
                ownerId = ownerId,
            ) {
                val nextCfg = executor.invoke(
                    method = "invokeImageOnLoadFailed",
                    args = buildJsonObject { put("callbackId", onLoadFailedId) },
                ) as? JsonObject ?: return@register null
                val rawNextUrl = nextCfg["url"].asStringOrNull()?.trim() ?: return@register null
                val safeNextUrl = PluginSandboxPolicy.resolveAndSanitizeMediaUrl(rawNextUrl, baseUrl)
                    ?: return@register null
                val nextHeaders = sanitizePluginHeaders(PluginManifestParser.extractStringMap(nextCfg["headers"].asObjectOrNull()))
                registerImageTransformIfNeeded(
                    finalUrl = safeNextUrl,
                    cfg = nextCfg,
                    baseUrl = baseUrl,
                    allowModifyImage = allowModifyImage,
                )
                ImageFallbackTarget(
                    url = safeNextUrl,
                    headers = nextHeaders,
                )
            }
        }
    }

    fun clearOwner() {
        ImageByteTransforms.clearOwner(ownerId)
        ImageLoadFailureResolvers.clearOwner(ownerId)
    }

    private suspend fun transformImageBytes(
        rawBytes: ByteArray,
        onResponseId: String?,
        modifyImageScript: String?,
        modifyImageFnId: String?,
        preferRawRgba: Boolean = false,
    ): ByteArray {
        require(rawBytes.size in 1..MAX_IMAGE_TRANSFORM_BYTES) {
            "Image payload size out of transform budget: ${rawBytes.size}"
        }
        var current = rawBytes
        if (onResponseId != null) {
            require(current.size <= MAX_ON_RESPONSE_BYTES) {
                "Image payload size exceeds onResponse JS heap budget: ${current.size}"
            }
            val (statusRaw, outBytes) = executor.withCallLock {
                withContext(Dispatchers.IO) {
                    handle.invokeImageOnResponse(
                        callbackId = onResponseId,
                        input = current,
                        timeoutMs = limits.defaultCallTimeoutMs,
                    )
                }
            }
            val statusObj = runCatching { json.parseToJsonElement(statusRaw).asObjectOrNull() }.getOrNull()
            val resolvedBytes = if (statusObj?.get("ok").asBooleanOrNull() == true && outBytes != null) {
                outBytes
            } else {
                val err = statusObj?.get("error").asStringOrNull()
                    ?: "onResponse returned non-binary payload"
                // CONSTRAINT: 原生二进制直传仅支持同步/微任务 onResponse；若回调挂起等待宿主效果（Network/setTimeout），
                // 自动回退到 executor.invoke 异步泵驱动，保持对异步 onResponse 插件的完整兼容。
                if (err.contains("unresolved", ignoreCase = true)) {
                    val b64 = executor.invoke(
                        method = "invokeImageOnResponse",
                        args = buildJsonObject {
                            put("callbackId", onResponseId)
                            put("dataBase64", Base64.getEncoder().encodeToString(current))
                        },
                    ).asStringOrNull()
                        ?: throw PluginExecutionException("onResponse returned non-binary payload")
                    require(b64.length in 1..MAX_IMAGE_TRANSFORM_BASE64_LEN) {
                        "onResponse base64 output size out of transform budget: ${b64.length}"
                    }
                    Base64.getDecoder().decode(b64)
                } else {
                    throw PluginExecutionException(err)
                }
            }
            require(resolvedBytes.size in 1..MAX_IMAGE_TRANSFORM_BYTES) {
                "onResponse output size out of transform budget: ${resolvedBytes.size}"
            }
            current = resolvedBytes
        }
        if (modifyImageScript != null || modifyImageFnId != null) {
            val probed = withContext(Dispatchers.Default) {
                NativeArchiveBridge.probeImage(current)
            }
            var cachedPlanObj: JsonObject? = null
            if (probed != null) {
                val planObj = invokeModifyImagePlan(probed.width, probed.height, modifyImageScript, modifyImageFnId)
                cachedPlanObj = planObj
                val nativeDescrambled = withContext(Dispatchers.Default) {
                    NativeArchiveBridge.descrambleImageToRgba(current, planObj.toString())
                }
                if (nativeDescrambled != null) {
                    current = withContext(Dispatchers.Default) {
                        encodeModifiedOutput(
                            rgba = nativeDescrambled.rgbaBytes,
                            width = nativeDescrambled.width,
                            height = nativeDescrambled.height,
                            preferRawRgba = preferRawRgba,
                        )
                    }
                    return current
                }
            }
            val (width, height, rgba) = withContext(Dispatchers.Default) {
                decodeToRgba8888(current)
            }
            // CONSTRAINT: Reuse cached plan when probe dimensions match so fallback never invokes planModifyImage twice.
            val planObj = if (cachedPlanObj != null && probed != null && probed.width == width && probed.height == height) {
                cachedPlanObj
            } else {
                invokeModifyImagePlan(width, height, modifyImageScript, modifyImageFnId)
            }
            current = withContext(Dispatchers.Default) {
                val rearranged = NativePluginBridge.rearrangeRgbaWithSize(
                    rgba = rgba,
                    width = width,
                    height = height,
                    opsJson = planObj.toString(),
                )
                encodeModifiedOutput(
                    rgba = rearranged.rgba,
                    width = rearranged.width,
                    height = rearranged.height,
                    preferRawRgba = preferRawRgba,
                )
            }
        }
        return current
    }

    private suspend fun invokeModifyImagePlan(
        width: Int,
        height: Int,
        modifyImageScript: String?,
        modifyImageFnId: String?,
    ): JsonObject {
        val planArgs = buildJsonObject {
            put("width", width)
            put("height", height)
            if (modifyImageFnId != null) {
                put("callbackId", modifyImageFnId)
            } else {
                put("script", modifyImageScript!!)
            }
        }
        return executor.invoke(
            method = "planModifyImage",
            args = planArgs,
        ) as? JsonObject ?: throw PluginExecutionException("modifyImage returned invalid plan")
    }

    private fun encodeModifiedOutput(
        rgba: ByteArray,
        width: Int,
        height: Int,
        preferRawRgba: Boolean,
    ): ByteArray = if (preferRawRgba) {
        NativeArchiveBridge.encodeGrgbRawRgba(rgba, width, height)
    } else {
        encodeRgba8888ToPng(rgba, width, height)
    }

    companion object {
        private const val MAX_IMAGE_TRANSFORM_BYTES = 32 * 1024 * 1024
        private const val MAX_IMAGE_TRANSFORM_BASE64_LEN = ((MAX_IMAGE_TRANSFORM_BYTES + 2) / 3) * 4
        private const val MAX_ON_RESPONSE_BYTES = 12 * 1024 * 1024
        private const val MAX_RGBA_BYTES = 256L * 1024L * 1024L
        private val FORBIDDEN_THUMBNAIL_HEADERS = setOf(
            "host",
            "connection",
            "content-length",
            "expect",
            "transfer-encoding",
            "upgrade",
            "keep-alive",
            "te",
            "trailer",
            "proxy-connection",
            "proxy-authorization",
        )

        /** 过滤逐跳控制头及含控制字符（CR/LF 等）的不安全请求头，防止头注入。 */
        internal fun sanitizePluginHeaders(rawHeaders: Map<String, String>): Map<String, String> =
            rawHeaders
                .filterKeys { k ->
                    val trimmed = k.trim()
                    trimmed.isNotEmpty() &&
                        trimmed.lowercase() !in FORBIDDEN_THUMBNAIL_HEADERS &&
                        k.none { it.code < 0x20 || it.code == 0x7F }
                }
                .filterValues { v -> v.none { it.code < 0x20 || it.code == 0x7F } }

        private fun decodeToRgba8888(encodedBytes: ByteArray): Triple<Int, Int, ByteArray> {
            return Image.makeFromEncoded(encodedBytes).use { img ->
                val w = img.width
                val h = img.height
                require(w in 1..16_384 && h in 1..16_384) {
                    "Unsupported image dimensions for modifyImage: ${w}x$h"
                }
                val rgbaBytes = w.toLong() * h.toLong() * 4L
                require(rgbaBytes in 1L..MAX_RGBA_BYTES) {
                    "Decoded RGBA size exceeds modifyImage budget: $rgbaBytes"
                }
                val info = ImageInfo(
                    w,
                    h,
                    ColorType.RGBA_8888,
                    ColorAlphaType.UNPREMUL,
                )
                val rowBytes = Math.multiplyExact(w, 4)
                val rgba = Bitmap().use { bmp ->
                    check(bmp.allocPixels(info)) { "Failed to allocate RGBA bitmap for modifyImage" }
                    check(img.readPixels(bmp)) { "Failed to read RGBA pixels for modifyImage" }
                    bmp.readPixels(info, rowBytes, 0, 0)
                        ?: throw IllegalStateException("Failed to extract RGBA bytes for modifyImage")
                }
                Triple(w, h, rgba)
            }
        }

        private fun encodeRgba8888ToPng(rgba: ByteArray, width: Int, height: Int): ByteArray {
            val info = ImageInfo(
                width,
                height,
                ColorType.RGBA_8888,
                ColorAlphaType.UNPREMUL,
            )
            val rowBytes = Math.multiplyExact(width, 4)
            return Image.makeRaster(info, rgba, rowBytes).use { img ->
                img.encodeToData(EncodedImageFormat.PNG)?.use { it.bytes }
                    ?: throw IllegalStateException("Failed to encode descrambled image to PNG")
            }
        }

        /** 复用原生归档桥接器的统一 GRGB 打包入口。 */
        internal fun packGrgbRgba(rgba: ByteArray, width: Int, height: Int): ByteArray =
            app.gamanga.desktop.source.NativeArchiveBridge.encodeGrgbRawRgba(rgba, width, height)
    }
}
