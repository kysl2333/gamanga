package app.gamanga.desktop.ui.shell

import androidx.compose.runtime.Composable
import app.gamanga.desktop.core.AppModeSettings

/** 应用外壳：通过 [content] 插槽承载页面，隔离具体界面实现。 */
@Composable
internal fun AppShell(
    selected: NavItem,
    onSelect: (NavItem) -> Unit,
    onClose: () -> Unit,
    closeReturnsHome: Boolean = false,
    localLibraryOpen: Boolean = false,
    onOpenLocalLibrary: () -> Unit = {},
    appMode: AppModeSettings = AppModeSettings(),
    topRightExtra: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    NormalShell(
        selected = selected,
        onSelect = onSelect,
        onClose = onClose,
        closeReturnsHome = closeReturnsHome,
        localLibraryOpen = localLibraryOpen,
        onOpenLocalLibrary = onOpenLocalLibrary,
        appMode = appMode,
        topRightExtra = topRightExtra,
        content = content,
    )
}
