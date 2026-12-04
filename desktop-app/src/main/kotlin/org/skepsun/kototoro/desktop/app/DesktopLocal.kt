package org.skepsun.kototoro.desktop.app

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.Path.Companion.toOkioPath
import org.skepsun.kototoro.core.source.SourceContent
import org.skepsun.kototoro.core.ui.buttons.FilledTonalButton
import org.skepsun.kototoro.core.ui.progress.LinearProgressIndicator
import org.skepsun.kototoro.local.shared.LocalSourceRuntime
import java.nio.file.Files
import java.nio.file.Path

/** The on-device page's filter chips: Android's local list by content type, plus the works with saved chapters. */
internal enum class DesktopLocalFilter { ALL, MANGA, NOVEL, VIDEO, DOWNLOADED }

internal data class DesktopLocalState(
    /** Files imported into `<data>/local`, newest first, all three content types. */
    val imported: List<SourceContent> = emptyList(),
    /** Online works with at least one completely saved chapter, read from the download records. */
    val downloaded: List<SourceContent> = emptyList(),
    val savedChapters: Map<Long, Int> = emptyMap(),
    val filter: DesktopLocalFilter = DesktopLocalFilter.ALL,
    val loading: Boolean = false,
    val importing: Boolean = false,
    /** Null outside selection; the ids of imported works picked for removal otherwise. */
    val selection: Set<Long>? = null,
    val notice: String? = null,
)

/**
 * Android's on-device destination (`NavItem.LOCAL`, 本地): what can be read without a network. Imported files go
 * through the shared `core-local` runtime ([DesktopSession.localRuntime]) — CBZ/ZIP manga, EPUB/TXT novels and video
 * files — and open in the normal details page and readers; downloaded chapters of online works are listed beside them,
 * as Android's local list shows its saved works.
 *
 * Its state lives in its own flow, off the controller's operation gate, so a long import never blocks navigation.
 */
internal class DesktopLocalShelf(
    private val session: DesktopSession,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(DesktopLocalState())
    val state: StateFlow<DesktopLocalState> = mutableState.asStateFlow()
    private val lock = Mutex()

    fun refresh() {
        mutableState.update { it.copy(loading = true) }
        scope.launch {
            try {
                lock.withLock { reload() }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableState.update { it.copy(notice = desktopText("local.loadFailed", error.message ?: "")) }
            } finally {
                mutableState.update { it.copy(loading = false) }
            }
        }
    }

    private suspend fun reload() {
        val imported = buildList {
            for (source in listOf(LocalSourceRuntime.MANGA, LocalSourceRuntime.NOVEL, LocalSourceRuntime.VIDEO)) {
                var offset = 0
                while (true) {
                    val batch = session.localRuntime.getList(source.name, offset, LocalSourceRuntime.ORDER_NEWEST, null)
                    addAll(batch)
                    if (batch.isEmpty() || offset > 100_000) break
                    offset += batch.size
                }
            }
        }
        val complete = session.downloadStore.records.value.filter { it.isComplete }
        val savedChapters = complete.groupingBy { it.contentId }.eachCount()
        val downloaded = if (savedChapters.isEmpty()) emptyList() else {
            val found = session.library.findMany(savedChapters.keys).associateBy { it.id }
            // Keep the download order the records have (newest saved last), newest first on the page.
            complete.asReversed().map { it.contentId }.distinct().mapNotNull(found::get)
        }
        mutableState.update { previous ->
            previous.copy(imported = imported, downloaded = downloaded, savedChapters = savedChapters,
                selection = previous.selection?.intersect(imported.mapTo(HashSet()) { it.id }))
        }
    }

    fun filter(filter: DesktopLocalFilter) = mutableState.update { it.copy(filter = filter, selection = null) }

    fun dismissNotice() = mutableState.update { it.copy(notice = null) }

    fun importFiles(files: List<Path>) = runImport { files.map { file ->
        runCatching { session.localRuntime.import(file.toOkioPath(), file.fileName.toString()) }
    } }

    /** A folder of episodes becomes one video work, in natural name order (Android imports a video directory so). */
    fun importVideoFolder(folder: Path) = runImport {
        val files = Files.list(folder).use { stream ->
            stream.iterator().asSequence().filter { Files.isRegularFile(it) }
                .map { it.toOkioPath() to it.fileName.toString() }.toList()
        }
        listOf(runCatching { session.localRuntime.importVideoFolder(files, folder.fileName.toString()) })
    }

    private fun runImport(block: suspend () -> List<Result<SourceContent>>) {
        if (mutableState.value.importing) return
        mutableState.update { it.copy(importing = true, notice = null) }
        scope.launch {
            try {
                val results = lock.withLock { block().also { reload() } }
                val failures = results.mapNotNull { it.exceptionOrNull() }
                failures.firstOrNull { it is CancellationException }?.let { throw it }
                val imported = results.count { it.isSuccess }
                mutableState.update {
                    it.copy(notice = when {
                        failures.isEmpty() -> desktopText("local.imported", imported)
                        imported == 0 -> desktopText("local.importFailed", failures.first().message ?: "")
                        else -> desktopText("local.importedPartly", imported, failures.size, failures.first().message ?: "")
                    })
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableState.update { it.copy(notice = desktopText("local.importFailed", error.message ?: "")) }
            } finally {
                mutableState.update { it.copy(importing = false) }
            }
        }
    }

    fun startSelection() = mutableState.update { it.copy(selection = emptySet()) }

    fun endSelection() = mutableState.update { it.copy(selection = null) }

    fun toggle(content: SourceContent) {
        if (!LocalSourceRuntime.owns(content.source.name)) return
        mutableState.update { state ->
            val current = state.selection ?: emptySet()
            state.copy(selection = if (content.id in current) current - content.id else current + content.id)
        }
    }

    /** Deletes the copied files; reading history and favourites stay, as Android keeps them for a re-import. */
    fun removeSelected() {
        val ids = mutableState.value.selection.orEmpty()
        if (ids.isEmpty()) return
        scope.launch {
            try {
                lock.withLock {
                    ids.forEach { session.localRuntime.remove(it) }
                    reload()
                }
                mutableState.update { it.copy(selection = null, notice = desktopText("local.removed", ids.size)) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableState.update { it.copy(notice = desktopText("local.loadFailed", error.message ?: "")) }
            }
        }
    }
}

private fun localFilterLabel(filter: DesktopLocalFilter): String = when (filter) {
    DesktopLocalFilter.ALL -> desktopText("local.filter.all")
    DesktopLocalFilter.MANGA -> desktopText("discover.kind.manga")
    DesktopLocalFilter.NOVEL -> desktopText("discover.kind.novel")
    DesktopLocalFilter.VIDEO -> desktopText("discover.kind.video")
    DesktopLocalFilter.DOWNLOADED -> desktopText("local.filter.downloaded")
}

/** The supported file types, the ones `core-local` reads (`LocalFormat.of`). */
private val LOCAL_EXTENSIONS = setOf("cbz", "zip", "epub", "txt", "mp4", "mkv", "webm", "avi", "mov", "m4v", "flv",
    "ts", "wmv", "rmvb", "3gp")

/** The system's own picker: on macOS `FileDialog` is the native panel, with several files at once. */
private fun chooseLocalFiles(): List<Path> {
    val dialog = java.awt.FileDialog(null as java.awt.Frame?, desktopText("local.importFiles"), java.awt.FileDialog.LOAD)
    dialog.isMultipleMode = true
    dialog.setFilenameFilter { _, name -> name.substringAfterLast('.', "").lowercase() in LOCAL_EXTENSIONS }
    dialog.isVisible = true
    return dialog.files.orEmpty().map { it.toPath() }
}

private fun chooseVideoFolder(): Path? {
    val mac = System.getProperty("os.name").orEmpty().lowercase().contains("mac")
    if (mac) {
        // The native panel picks folders only while this property is set.
        val previous = System.getProperty("apple.awt.fileDialogForDirectories")
        System.setProperty("apple.awt.fileDialogForDirectories", "true")
        try {
            val dialog = java.awt.FileDialog(null as java.awt.Frame?, desktopText("local.importFolder"),
                java.awt.FileDialog.LOAD)
            dialog.isVisible = true
            val name = dialog.file ?: return null
            return Path.of(dialog.directory.orEmpty(), name)
        } finally {
            if (previous == null) System.clearProperty("apple.awt.fileDialogForDirectories")
            else System.setProperty("apple.awt.fileDialogForDirectories", previous)
        }
    }
    val chooser = javax.swing.JFileChooser().apply { fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY }
    return if (chooser.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) chooser.selectedFile.toPath() else null
}

@Composable
internal fun DesktopLocalPage(controller: DesktopController, state: DesktopAppState, enabled: Boolean) {
    val shelf = controller.localShelf
    val current by shelf.state.collectAsState()
    LaunchedEffect(Unit) { shelf.refresh() }
    val visible = remember(current.imported, current.downloaded, current.filter) {
        when (current.filter) {
            DesktopLocalFilter.ALL -> current.imported + current.downloaded
            DesktopLocalFilter.MANGA -> current.imported.filter { it.source == LocalSourceRuntime.MANGA }
            DesktopLocalFilter.NOVEL -> current.imported.filter { it.source == LocalSourceRuntime.NOVEL }
            DesktopLocalFilter.VIDEO -> current.imported.filter { it.source == LocalSourceRuntime.VIDEO }
            DesktopLocalFilter.DOWNLOADED -> current.downloaded
        }
    }
    val names = remember(state.sources) { state.sources.associate { it.source.name to it.displayName } }
    val inset = LocalDesktopTopInset.current
    val selection = current.selection
    val header: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (selection == null) {
                    FilledTonalButton(onClick = { chooseLocalFiles().takeIf { it.isNotEmpty() }?.let(shelf::importFiles) },
                        enabled = enabled && !current.importing, modifier = Modifier.testTag("local-import-files")) {
                        Text(desktopText("local.importFiles"))
                    }
                    FilledTonalButton(onClick = { chooseVideoFolder()?.let(shelf::importVideoFolder) },
                        enabled = enabled && !current.importing, modifier = Modifier.testTag("local-import-folder")) {
                        Text(desktopText("local.importFolder"))
                    }
                    Spacer(Modifier.weight(1f))
                    if (current.imported.isNotEmpty()) TextButton(onClick = shelf::startSelection, enabled = enabled,
                        modifier = Modifier.testTag("local-select")) { Text(desktopText("local.manage")) }
                } else {
                    Text(desktopText("local.selected", selection.size), modifier = Modifier.weight(1f))
                    TextButton(onClick = shelf::removeSelected, enabled = enabled && selection.isNotEmpty(),
                        modifier = Modifier.testTag("local-remove")) { Text(AndroidStrings["remove"]) }
                    TextButton(onClick = shelf::endSelection, modifier = Modifier.testTag("local-select-done")) {
                        Text(desktopText("local.done"))
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                DesktopLocalFilter.entries.forEach { filter ->
                    org.skepsun.kototoro.core.ui.chips.CompactChoicePill(
                        selected = filter == current.filter, onClick = { shelf.filter(filter) }, enabled = enabled,
                        label = localFilterLabel(filter), modifier = Modifier.testTag("local-filter:${filter.name}"))
                }
            }
            if (current.importing) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(desktopText("local.importing"), color = Muted, fontSize = 13.sp)
            }
            current.notice?.let { notice ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("local-notice")) {
                    Text(notice, color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Box(Modifier.width(8.dp))
                    TextButton(onClick = shelf::dismissNotice) { Text(desktopText("local.dismiss")) }
                }
            }
            Text(desktopText("local.hint"), color = Muted, fontSize = 12.sp)
        }
    }
    Box(Modifier.fillMaxSize().testTag("local-panel")) {
        if (visible.isNotEmpty()) {
            ContentGrid(
                contents = visible,
                enabled = enabled,
                covers = controller.session.covers,
                onOpen = controller::details,
                listMode = state.libraryDisplay.listMode,
                gridSize = state.libraryDisplay.gridSize,
                selectedIds = selection,
                onToggleSelection = shelf::toggle,
                metaOf = { item ->
                    current.savedChapters[item.id]?.let { desktopText("local.savedChapters", it) }
                        ?: when (item.source) {
                            LocalSourceRuntime.NOVEL -> desktopText("discover.kind.novel")
                            LocalSourceRuntime.VIDEO -> desktopText("discover.kind.video")
                            LocalSourceRuntime.MANGA -> desktopText("discover.kind.manga")
                            else -> names[item.source.name] ?: item.source.name
                        }
                },
                contentPadding = PaddingValues(top = inset),
                header = header,
            )
        } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = inset),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            header()
            if (!current.loading) {
                EmptyPanel(AndroidStrings["text_local_holder_primary"], AndroidStrings["text_local_holder_secondary"])
            }
        }
    }
}
