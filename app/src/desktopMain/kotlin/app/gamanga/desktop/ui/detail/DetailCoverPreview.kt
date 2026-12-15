package app.gamanga.desktop.ui.detail

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.SmoothLoadingArc
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.MenuItemRow
import app.gamanga.desktop.ui.shell.WindowMenu
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

data class CoverPreviewRequest(
    val displayUrl: String,
    val rawCoverUrl: String,
    val sourceType: SourceType,
    val title: String,
)

/** 窗口级封面全屏预览入口：由主窗口、本地书库窗口和阅读器窗口注入，保证盖住底栏。 */
val LocalCoverPreview = staticCompositionLocalOf<((CoverPreviewRequest) -> Unit)?> { null }

@Composable
fun DetailCoverPreview(
    request: CoverPreviewRequest,
    onDismiss: () -> Unit,
) {
    val loadUrl = remember(request) { request.displayUrl.ifBlank { request.rawCoverUrl } }
    var image by remember(loadUrl) {
        mutableStateOf(
            ImageCache.peek(loadUrl)
                ?: ImageCache.peek(loadUrl, maxSide = ImageCache.COVER_MAX_SIDE)
        )
    }
    var loading by remember(loadUrl) { mutableStateOf(true) }
    LaunchedEffect(loadUrl) {
        loading = true
        ImageCache.load(
            url = loadUrl,
            foreground = true,
            retryFailed = true,
        )?.let { image = it }
        loading = false
    }

    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val scope = rememberCoroutineScope()
    var origin by remember { mutableStateOf(Offset.Zero) }
    var menu by remember { mutableStateOf<Offset?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val fileDialog = LocalFileDialogState.current
    val canCopyUrl = request.rawCoverUrl.startsWith("http://") || request.rawCoverUrl.startsWith("https://")
    LaunchedEffect(message) {
        if (message != null) {
            delay(3000)
            message = null
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xCC000000))
            .focusRequester(focus)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    if (menu != null) menu = null else onDismiss()
                    true
                } else {
                    false
                }
            }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent()
                        if (e.type == PointerEventType.Press && e.buttons.isPrimaryPressed) {
                            if (menu != null) menu = null else onDismiss()
                            e.changes.forEach { it.consume() }
                        }
                    }
                }
            },
    ) {
        Box(
            Modifier
                .align(Alignment.Center)
                .padding(horizontal = 48.dp, vertical = 56.dp)
                .onGloballyPositioned { origin = it.localToWindow(Offset.Zero) }
                .pointerInput(request) {
                    awaitPointerEventScope {
                        while (true) {
                            val e = awaitPointerEvent()
                            if (e.type != PointerEventType.Press) continue
                            when {
                                e.buttons.isSecondaryPressed -> {
                                    menu = origin + e.changes.first().position
                                    e.changes.forEach { it.consume() }
                                }
                                e.buttons.isPrimaryPressed -> {
                                    if (menu != null) menu = null
                                    e.changes.forEach { it.consume() }
                                }
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            image?.let { bmp ->
                Image(
                    bitmap = bmp,
                    contentDescription = request.title,
                    modifier = Modifier
                        .shadow(20.dp, RoundedCornerShape(12.dp))
                        .clip(RoundedCornerShape(12.dp)),
                    contentScale = ContentScale.Fit,
                )
            }
            if (loading) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = Color(0x99000000),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
                ) {
                    Box(Modifier.padding(8.dp)) {
                        SmoothLoadingArc(
                            size = 18.dp,
                            color = Color.White,
                            strokeWidth = 2.dp,
                        )
                    }
                }
            }
            menu?.let { anchor ->
                WindowMenu(anchor, onDismiss = { menu = null }) {
                    if (canCopyUrl) {
                        MenuItemRow("复制图片链接", DockIcons.Picture, false) {
                            menu = null
                            runCatching {
                                Toolkit.getDefaultToolkit().systemClipboard.setContents(
                                    StringSelection(request.rawCoverUrl),
                                    null,
                                )
                            }
                            message = "已复制图片链接"
                        }
                    }
                    MenuItemRow("保存图片", DockIcons.Picture, false) {
                        menu = null
                        val defaultName = defaultCoverFileName(request.title.ifBlank { "封面" })
                        fun saveTo(target: java.io.File) {
                            scope.launch {
                                try {
                                    val result = withContext(Dispatchers.IO) {
                                        writeCoverTo(request.rawCoverUrl, request.sourceType, target)
                                    }
                                    message = if (result.isSuccess) "图片已保存" else "保存失败，请重试"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    message = "保存失败，请重试"
                                }
                            }
                        }
                        if (fileDialog != null) {
                            fileDialog.open(
                                AppFileDialogRequest(
                                    mode = AppFileDialogMode.SAVE_FILE,
                                    title = "保存封面图片",
                                    confirmText = "保存图片",
                                    extensions = setOf("jpg", "jpeg", "png", "webp"),
                                    defaultFileName = defaultName,
                                    scopeKey = "save-cover",
                                    onPickFiles = { files -> files.firstOrNull()?.let(::saveTo) },
                                )
                            )
                        } else {
                            chooseCoverSaveFile(defaultName)?.let(::saveTo)
                        }
                    }
                }
            }
        }

        val closeInteraction = remember { MutableInteractionSource() }
        val closeHovered by closeInteraction.collectIsHoveredAsState()
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .padding(20.dp)
                .size(36.dp)
                .shadow(4.dp, CircleShape)
                .clip(CircleShape)
                .background(if (closeHovered) Tokens.Color.HoverNeutral else Tokens.Color.BgElevatedSolid)
                .hoverable(closeInteraction)
                .clickable(interactionSource = closeInteraction, indication = null, onClick = onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            val closeIconInk = Tokens.Color.TextPrimary
            Canvas(Modifier.size(14.dp)) {
                val stroke = 1.8.dp.toPx()
                val pad = stroke / 2f
                drawLine(
                    color = closeIconInk,
                    start = Offset(pad, pad),
                    end = Offset(size.width - pad, size.height - pad),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = closeIconInk,
                    start = Offset(size.width - pad, pad),
                    end = Offset(pad, size.height - pad),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
        }

        Surface(
            shape = RoundedCornerShape(Tokens.Radius.Capsule),
            color = Color(0xAA000000),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp),
        ) {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (request.title.isNotBlank()) {
                    Text(
                        request.title,
                        color = Color.White,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text("点击空白处或按 Esc 关闭", color = Color(0xCCFFFFFF), fontSize = 12.sp)
            }
        }

        message?.let { text ->
            Surface(
                shape = RoundedCornerShape(Tokens.Radius.Capsule),
                color = Tokens.Color.BgElevatedSolid,
                border = BorderStroke(1.dp, Tokens.Color.BorderHairline),
                shadowElevation = 4.dp,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 20.dp),
            ) {
                Text(
                    text,
                    color = Tokens.Color.TextPrimary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }
    }
}
