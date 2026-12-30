package io.codzee.review.review

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.util.EnvironmentUtil
import io.codzee.review.auth.CodzeeAccountService
import io.codzee.review.git.ChangeCollector
import io.codzee.review.git.ProcessGitRunner
import io.codzee.review.ui.ConsentDialog
import io.codzee.review.ui.FindingHighlights
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Path

/** The findings of [review], each at its place in the files as they are now. */
class Placed(val review: Review, val findings: List<PlacedFinding>)

/** One project's reviews: connects the review logic to the IDE's files and editors. */
@Service(Service.Level.PROJECT)
class CodzeeReviewService(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val account = CodzeeAccountService.getInstance()
    private val highlights = FindingHighlights(project)
    private val placedNow = MutableStateFlow<Placed?>(null)
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val placed: StateFlow<Placed?> = placedNow.asStateFlow()

    val controller = ReviewController(
        api = account.api,
        account = account.controller,
        // An IDE started from the Dock doesn't have the terminal's PATH, so git gets the user's shell environment.
        collector = ChangeCollector(ProcessGitRunner({ EnvironmentUtil.getEnvironmentMap() })),
        memory = project.service<ReviewMemoryService>(),
        scope = scope,
        folders = ::folders,
        trusted = { TrustedProjects.isProjectTrusted(project) },
        prepare = { withContext(Dispatchers.EDT) { FileDocumentManager.getInstance().saveAllDocuments() } },
        confirm = { withContext(Dispatchers.EDT) { ConsentDialog(project).showAndGet() } },
    )

    init {
        val bus = project.messageBus.connect(this)
        bus.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileOpened(source: FileEditorManager, file: VirtualFile) = filesChanged()
        })
        bus.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) = filesChanged()
        })
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) = filesChanged()
        }, this)

        scope.launch { controller.state.map { it.review }.distinctUntilChanged().collectLatest { place(it) } }
        scope.launch {
            changes.collectLatest {
                delay(SETTLE_MS)
                place(controller.state.value.review)
            }
        }
    }

    /** A file or document changed: check again, once typing stops, which findings still fit. */
    private fun filesChanged() {
        if (controller.state.value.review != null) changes.tryEmit(Unit)
    }

    /** The file a finding is about, or null when it is gone or its path would leave the repository. */
    fun fileOf(review: Review, path: String): VirtualFile? {
        val parts = safeRelativePath(path) ?: return null
        return try {
            val file = parts.fold(review.root) { folder, part -> folder.resolve(part) }
            if (!file.toRealPath().startsWith(review.root.toRealPath())) return null
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)?.takeIf { it.isValid && !it.isDirectory }
        } catch (_: IOException) {
            null
        } catch (_: java.nio.file.InvalidPathException) {
            null
        }
    }

    override fun dispose() = Unit

    private suspend fun place(review: Review?) {
        if (review == null) {
            placedNow.value = null
            withContext(Dispatchers.EDT) { highlights.clear() }
            return
        }
        val files = withContext(Dispatchers.IO) { review.findings.map { it.file }.distinct().associateWith { fileOf(review, it) } }
        val documents = mutableMapOf<String, Pair<Document, Long>>()
        val texts = readAction {
            documents.clear()
            files.mapValues { (path, file) ->
                val document = file?.takeIf { it.isValid }?.let(FileDocumentManager.getInstance()::getDocument)
                document?.also { documents[path] = it to it.modificationStamp }?.text
            }
        }
        val placed = withContext(Dispatchers.Default) { placeFindings(review.findings, review.sentHashes, texts) }
        withContext(Dispatchers.EDT) {
            if (controller.state.value.review !== review) return@withContext
            // Typed in meanwhile: never highlight lines of a text that is no longer there.
            if (documents.values.any { (document, stamp) -> document.modificationStamp != stamp }) {
                filesChanged()
                return@withContext
            }
            placedNow.value = Placed(review, placed)
            highlights.show(placed.filter { !it.outOfDate }.mapNotNull { p ->
                val finding = review.findings[p.index]
                documents[finding.file]?.let { FindingHighlights.Mark(it.first, finding, p) }
            })
        }
    }

    private suspend fun folders(): List<Path> {
        val active = withContext(Dispatchers.EDT) { FileEditorManager.getInstance(project).selectedFiles.firstOrNull() }
        return readAction {
            val inProject = active?.takeIf { it.isInLocalFileSystem && ProjectFileIndex.getInstance(project).isInContent(it) }?.parent
            val roots = ProjectRootManager.getInstance(project).contentRoots.filter { it.isInLocalFileSystem && it.isDirectory }
            listOfNotNull(inProject?.toNioPath(), project.basePath?.let(Path::of)) + roots.map { it.toNioPath() }
        }.distinct()
    }

    companion object {
        private const val SETTLE_MS = 300L

        fun getInstance(project: Project): CodzeeReviewService = project.service()
    }
}
