package app.gamanga.desktop.ui.shell

import androidx.compose.runtime.Composable

/** 应用外壳：通过 [content] 插槽承载页面，隔离具体界面实现。 */
@Composable
internal fun AppShell(
    selected: NavItem,
    onSelect: (NavItem) -> Unit,
    onClose: () -> Unit,
    localLibraryOpen: Boolean = false,
    onOpenLocalLibrary: () -> Unit = {},
    content: @Composable () -> Unit,
) {
    NormalShell(
        selected = selected,
        onSelect = onSelect,
        onClose = onClose,
        localLibraryOpen = localLibraryOpen,
        onOpenLocalLibrary = onOpenLocalLibrary,
        content = content,
    )
}
