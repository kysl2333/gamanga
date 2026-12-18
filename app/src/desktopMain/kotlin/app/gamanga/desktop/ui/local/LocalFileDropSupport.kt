package app.gamanga.desktop.ui.local

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import app.gamanga.desktop.source.FolderImportMode
import app.gamanga.desktop.source.LocalMangaSource
import app.gamanga.desktop.source.isSupportedArchivePath
import app.gamanga.desktop.ui.shell.LocalComposeWindow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Component
import java.awt.Container
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDragEvent
import java.awt.dnd.DropTargetDropEvent
import java.awt.dnd.DropTargetEvent
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * 筛选并规整用户拖入的文件/文件夹列表，提取可直接导入本地书库的路径集合。
 */
internal fun collectImportableTargets(
    files: List<File>,
    mode: FolderImportMode = FolderImportMode.AUTO_SMART,
): List<Path> {
    val result = linkedSetOf<Path>()
    files.forEach { raw ->
        val path = runCatching { raw.toPath().toAbsolutePath().normalize() }.getOrNull() ?: return@forEach
        when {
            Files.isDirectory(path) -> result.addAll(LocalMangaSource.discoverMangaTargets(path, mode))
            isSupportedArchivePath(path) -> result.add(path)
        }
    }
    return result.toList()
}

/**
 * 在 IO 调度器上异步执行目录/归档导入目标发现，避免在文件选择或拖放回调里阻塞 EDT。
 */
internal suspend fun collectImportableTargetsAsync(
    files: List<File>,
    mode: FolderImportMode = FolderImportMode.AUTO_SMART,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): List<Path> = withContext(ioDispatcher) {
    collectImportableTargets(files, mode)
}

/**
 * 在当前宿主 AWT Window（及内部 Skia/Container 节点）上注册系统文件拖拽监听，
 * 并在退出作用域时恢复原有的 DropTarget。
 */
@Composable
fun RegisterFileDropTarget(
    enabled: Boolean = true,
    onDragStateChange: (Boolean) -> Unit,
    onFilesDropped: (List<File>) -> Unit,
) {
    val window = LocalComposeWindow.current ?: return
    val dragCallback by rememberUpdatedState(onDragStateChange)
    val dropCallback by rememberUpdatedState(onFilesDropped)

    DisposableEffect(window, enabled) {
        if (!enabled) {
            onDispose { }
        } else {
            val targets = collectAwtComponents(window)
            val previousTargets = HashMap<Component, DropTarget?>(targets.size)
            val createdTargets = mutableListOf<DropTarget>()
            val listener = object : DropTargetAdapter() {
                private fun hasFileList(flavors: Array<DataFlavor>): Boolean =
                    flavors.any { it.isFlavorJavaFileListType }

                override fun dragEnter(dtde: DropTargetDragEvent) {
                    if (hasFileList(dtde.currentDataFlavors)) {
                        dtde.acceptDrag(DnDConstants.ACTION_COPY)
                        dragCallback(true)
                    } else {
                        dtde.rejectDrag()
                    }
                }

                override fun dragOver(dtde: DropTargetDragEvent) {
                    if (hasFileList(dtde.currentDataFlavors)) {
                        dtde.acceptDrag(DnDConstants.ACTION_COPY)
                        dragCallback(true)
                    } else {
                        dtde.rejectDrag()
                    }
                }

                override fun dragExit(dte: DropTargetEvent) {
                    dragCallback(false)
                }

                override fun drop(dtde: DropTargetDropEvent) {
                    dragCallback(false)
                    if (!dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                        dtde.rejectDrop()
                        return
                    }
                    dtde.acceptDrop(DnDConstants.ACTION_COPY)
                    val dropped = runCatching {
                        @Suppress("UNCHECKED_CAST")
                        (dtde.transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<*>)
                            ?.filterIsInstance<File>()
                            .orEmpty()
                    }.getOrDefault(emptyList())
                    dtde.dropComplete(dropped.isNotEmpty())
                    if (dropped.isNotEmpty()) {
                        dropCallback(dropped)
                    }
                }
            }

            targets.forEach { comp ->
                previousTargets[comp] = comp.dropTarget
                val dt = DropTarget(comp, DnDConstants.ACTION_COPY, listener, true)
                comp.dropTarget = dt
                createdTargets += dt
            }

            onDispose {
                dragCallback(false)
                createdTargets.forEach { runCatching { it.removeDropTargetListener(listener) } }
                previousTargets.forEach { (comp, old) ->
                    runCatching { comp.dropTarget = old }
                }
            }
        }
    }
}

private fun collectAwtComponents(root: Component): List<Component> {
    val list = mutableListOf(root)
    if (root is Container) {
        root.components.forEach { child ->
            list += collectAwtComponents(child)
        }
    }
    return list
}

internal fun batchInspectAndImport(
    targets: List<Path>,
    onInspect: (Path) -> Pair<app.gamanga.desktop.source.SourceManga, List<app.gamanga.desktop.source.SourceChapter>>? = {
        LocalMangaSource.inspectPath(it)
    },
    onImport: (app.gamanga.desktop.source.SourceManga, List<app.gamanga.desktop.source.SourceChapter>) -> Unit,
): Int {
    var imported = 0
    targets.forEach { path ->
        val inspected = runCatching { onInspect(path) }.getOrNull()
        if (inspected != null && inspected.second.isNotEmpty()) {
            onImport(inspected.first, inspected.second)
            imported++
        }
    }
    return imported
}
