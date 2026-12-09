package app.gamanga.desktop.ui.library

import androidx.compose.runtime.Composable
import app.gamanga.desktop.ui.common.AppFileDialog
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import java.io.File

/**
 * 自定义封面的选图弹窗（底层复用统一的应用内文件选择器 [AppFileDialog]）。
 */
@Composable
fun CoverPickerDialog(
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onPickFile: (File) -> Unit,
    onPickUrl: (String) -> Unit,
) {
    AppFileDialog(
        request = AppFileDialogRequest(
            mode = AppFileDialogMode.PICK_COVER,
            title = "自定义封面",
            confirmText = "使用这张图",
            extensions = setOf("jpg", "jpeg", "png", "webp", "bmp"),
            scopeKey = "cover",
            busy = busy,
            error = error,
            onDismiss = onDismiss,
            onPickFiles = { files -> files.firstOrNull()?.let(onPickFile) },
            onPickUrl = onPickUrl,
        ),
        onDismiss = onDismiss,
        onPickFiles = { files -> files.firstOrNull()?.let(onPickFile) },
        onPickUrl = onPickUrl,
    )
}
