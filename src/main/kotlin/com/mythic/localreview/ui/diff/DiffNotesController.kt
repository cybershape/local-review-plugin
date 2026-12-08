package com.mythic.localreview.ui.diff

import com.intellij.diff.FrameDiffTool
import com.intellij.diff.contents.DocumentContent
import com.intellij.diff.requests.ContentDiffRequest
import com.intellij.diff.tools.util.base.DiffViewerBase
import com.intellij.diff.tools.util.base.DiffViewerListener
import com.intellij.diff.util.Side as DiffSide
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.mythic.localreview.export.DiffNotePrompts
import com.mythic.localreview.format.Anchor
import com.mythic.localreview.format.Annotation
import com.mythic.localreview.format.AnnotationStatus
import com.mythic.localreview.format.Lines
import com.mythic.localreview.format.Reply
import com.mythic.localreview.format.Side
import com.mythic.localreview.format.linesOfBlob
import com.mythic.localreview.ui.DiffKey
import com.mythic.localreview.ui.DiffNotesService
import com.mythic.localreview.ui.comments.CommentCard
import com.mythic.localreview.ui.comments.CommentCardActions
import com.mythic.localreview.ui.comments.InlineComposer
import com.mythic.localreview.ui.comments.InlineReplyComposer
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * Ephemeral annotations on an ordinary diff (no review involved): the hover "+", inline cards and replies, stored only in the
 * project session's memory ([DiffNotesService]). Installed by [ReviewDiffExtension] on any text diff without a review context.
 * The working-tree side stays editable; when it changes, the lines are re-read and cards whose snapshot no longer match say "stale".
 */
class DiffNotesController private constructor(
    private val project: Project,
    private val viewer: FrameDiffTool.DiffViewer,
    private val key: DiffKey,
    private val path: String,
    private val oldPath: String?,
) : Disposable {
    private val notes = DiffNotesService.getInstance(project).notes
    private val targets = targetsOf(viewer)

    private class Entry(val comment: Annotation, val inline: Inline?, val host: JPanel, val pins: Pins) {
        fun dispose() {
            inline?.dispose()
            pins.clear()
        }
    }

    private val entries = HashMap<String, Entry>()
    private val drafts = ArrayList<Inline>()
    private val draftPins = ArrayList<Pins>()

    @Volatile
    private var disposed = false

    private var lines: Map<Side, Lines?> = computeLines()
    private var sideOk: Map<Side, Boolean> = computeSideOk()

    /** The lines of each side by the format's line model, read from the side's own document (not the unified projection). */
    private fun computeLines(): Map<Side, Lines?> = Side.entries.associateWith { s ->
        documentOf(viewer, s.toDiff())?.let { linesOfBlob(it.text.toByteArray(Charsets.UTF_8)) }
    }

    private fun computeSideOk(): Map<Side, Boolean> = Side.entries.associateWith { s ->
        val l = lines[s] ?: return@associateWith false
        val doc = documentOf(viewer, s.toDiff()) ?: return@associateWith false
        doc.lineCount == l.size || doc.lineCount == l.size + 1 || (l.isEmpty() && doc.lineCount == 1)
    }

    init {
        Disposer.register(viewer, this)
        for (t in targets) {
            val preview = Pins().also { draftPins += it }
            installHover(t, targets, this, preview, { 0 }, ::commentable, { tt, line -> resolvePin(tt, line, { lines[it] }, sideOk) }, ::startComposer)
            t.editor.scrollPane.viewport.addComponentListener(object : java.awt.event.ComponentAdapter() {
                override fun componentResized(e: java.awt.event.ComponentEvent?) = refitAll()
            })
        }
        // The working-tree side is a live document: re-read the lines and the stale hints whenever it is edited.
        for (doc in Side.entries.mapNotNull { documentOf(viewer, it.toDiff()) }.distinct()) {
            doc.addDocumentListener(object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) {
                    SwingUtilities.invokeLater { if (!disposed) refresh() }
                }
            }, this)
        }
        DiffNotesService.getInstance(project).addListener(this) { SwingUtilities.invokeLater { if (!disposed) sync() } }
        (viewer as? DiffViewerBase)?.addListener(object : DiffViewerListener() {
            override fun onAfterRediff() {
                SwingUtilities.invokeLater { if (!disposed) refresh() }
            }
        })
        sync()
    }

    override fun dispose() {
        disposed = true
        clearRendered()
    }

    private fun clearRendered() {
        entries.values.forEach { it.dispose() }
        entries.clear()
        drafts.forEach { it.dispose() }
        drafts.clear()
        draftPins.forEach { it.clear() }
        draftPins.clear()
    }

    private fun refitAll() {
        entries.values.forEach { it.inline?.refresh() }
        drafts.forEach { it.refresh() }
    }

    private fun refresh() {
        lines = computeLines()
        sideOk = computeSideOk()
        entries.values.forEach { it.dispose() }
        entries.clear()
        sync()
    }

    // ---- sync ---------------------------------------------------------------------------------------------

    /** The annotations to draw: about this file of this comparison, not deleted. Resolved ones stay, faded by the card. */
    private fun desired(): List<Annotation> = notes.notes(key).filter { c ->
        !c.deleted && (c.anchor as? Anchor.Diff)?.path == path
    }

    private fun sync() {
        if (disposed || targets.isEmpty()) return
        val desired = desired()
        val byId = desired.associateBy { it.id }
        for (id in entries.keys.toList()) {
            val e = entries[id]!!
            if (id !in byId || e.comment != byId[id]) {
                e.dispose()
                entries.remove(id)
            }
        }
        for ((i, c) in desired.withIndex()) if (c.id !in entries) render(c, i)
    }

    private fun render(c: Annotation, priority: Int) {
        val a = c.anchor as? Anchor.Diff ?: return
        val (target, line) = placeRanges(a.ranges, targets, sideOk) ?: return
        val host = JPanel(BorderLayout()).apply { isOpaque = false }
        showCard(host, c)
        val inline = addInlay(target.editor, line, false, host, priority)
        val pins = Pins()
        a.ranges.filter { sideOk[it.side] == true }.forEach { highlight(pins, targets, it.side, it.startLine, it.endLine, kindTint(c)) }
        entries[c.id] = Entry(c, inline, host, pins)
    }

    private fun showCard(host: JPanel, c: Annotation) {
        host.removeAll()
        host.add(CommentCard(c, cardActions, stale = DiffNotePrompts.isStale(c) { lines[it] }), BorderLayout.CENTER)
        host.revalidate()
    }

    private val cardActions = object : CommentCardActions {
        override fun edit(c: Annotation) {
            val e = entries[c.id] ?: return
            e.host.removeAll()
            val composer = InlineComposer(
                initial = c,
                onSave = { kind, body, rule -> if (notes.edit(key, c, kind, body, rule)) null else "The annotation is gone." },
                onCancel = { showCard(e.host, c); e.inline?.refresh() },
            )
            e.host.add(composer, BorderLayout.CENTER)
            e.inline?.refresh()
            composer.focusText()
        }

        override fun setStatus(c: Annotation, status: AnnotationStatus) {
            notes.setStatus(key, c, status)
        }

        override fun delete(c: Annotation) {
            if (notes.delete(key, c)) notify("Annotation deleted.", "Undo" to { notes.restore(key, c) })
        }

        override fun copyPrompt(c: Annotation) {
            CopyPasteManager.getInstance().setContents(StringSelection(DiffNotePrompts.forNote(c)))
            notify("Prompt for this annotation copied to the clipboard.")
        }

        override fun reply(c: Annotation) {
            val e = entries[c.id] ?: return
            val composer = InlineReplyComposer(
                initial = "",
                saveLabel = "Reply",
                onSave = { text -> if (notes.addReply(key, c, text)) null else "The annotation is gone." },
                onCancel = { showCard(e.host, c); e.inline?.refresh() },
            )
            e.host.add(composer, BorderLayout.SOUTH)
            e.inline?.refresh()
            composer.focusText()
        }

        override fun editReply(c: Annotation, r: Reply) {
            val e = entries[c.id] ?: return
            e.host.removeAll()
            val composer = InlineReplyComposer(
                initial = r.body,
                saveLabel = "Save",
                onSave = { text -> if (notes.editReply(key, c, r.id, text)) null else "The annotation is gone." },
                onCancel = { showCard(e.host, c); e.inline?.refresh() },
            )
            e.host.add(composer, BorderLayout.CENTER)
            e.inline?.refresh()
            composer.focusText()
        }

        override fun deleteReply(c: Annotation, r: Reply) {
            if (notes.deleteReply(key, c, r.id)) notify("Reply deleted.", "Undo" to { notes.restoreReply(key, c, r.id) })
        }
    }

    private fun notify(message: String, vararg actions: Pair<String, () -> Unit>) {
        val n = NotificationGroupManager.getInstance().getNotificationGroup("Local Diff Review").createNotification(message, NotificationType.INFORMATION)
        for ((label, run) in actions) {
            n.addAction(com.intellij.notification.NotificationAction.createSimpleExpiring(label) { run() })
        }
        n.notify(project)
    }

    // ---- adding annotations -------------------------------------------------------------------------------

    private fun commentable(side: DiffSide, line: Int): Boolean {
        val s = side.toReview()
        val l = lines[s] ?: return false
        return sideOk[s] == true && line in 0 until l.size
    }

    private fun startComposer(t: EditorTarget, clickedLine: Int) {
        val (ranges, endLine) = resolvePin(t, clickedLine, { lines[it] }, sideOk) ?: return
        val anchor = Anchor.Diff(path, oldPath, ranges)

        val pins = Pins().also { draftPins += it }
        ranges.forEach { highlight(pins, targets, it.side, it.startLine, it.endLine, PIN_ACCENT) }

        val host = JPanel(BorderLayout()).apply { isOpaque = false }
        var handle: Inline? = null
        fun dismiss() {
            handle?.let { drafts.remove(it); it.dispose() }
            pins.clear()
            draftPins.remove(pins)
        }
        val composer = InlineComposer(
            initial = null,
            onSave = { kind, body, rule -> notes.add(key, kind, body, anchor, rule); dismiss(); null },
            onCancel = ::dismiss,
        )
        host.add(composer, BorderLayout.CENTER)
        handle = addInlay(t.editor, endLine, false, host, Int.MAX_VALUE)
        if (handle != null) drafts += handle
        composer.focusText()
    }

    companion object {
        /** Installs the notes controller on an ordinary text diff, if its sides can carry annotations at all. */
        fun tryInstall(viewer: FrameDiffTool.DiffViewer, request: ContentDiffRequest, project: Project) {
            if (targetsOf(viewer).isEmpty()) return
            val id = identityOf(request, project) ?: return
            val hasLines = Side.entries.any { s ->
                documentOf(viewer, s.toDiff())?.let { linesOfBlob(it.text.toByteArray(Charsets.UTF_8)) } != null
            }
            if (!hasLines) return
            DiffNotesController(project, viewer, id.key, id.path, id.oldPath)
        }

        private class Identity(val key: DiffKey, val path: String, val oldPath: String?)

        /**
         * The comparison's identity (the two sides' titles, stable while either side is edited) and the file's path: the highlight
         * file of a content when it has one, relativized to the project, else the content title. No git information is required.
         */
        private fun identityOf(request: ContentDiffRequest, project: Project): Identity? {
            val titles = request.contentTitles
            val left = titles.getOrNull(0).orEmpty()
            val right = titles.getOrNull(1).orEmpty()
            val files = request.contents.map { (it as? DocumentContent)?.highlightFile }
            val base = project.basePath?.let { Path.of(it).toAbsolutePath().normalize() }
            fun rel(f: VirtualFile?): String? {
                val p = f?.path ?: return null
                val n = Path.of(p).toAbsolutePath().normalize()
                val r = base?.relativize(n) ?: return p
                return if (r.startsWith("..") || r.isAbsolute) p else r.joinToString("/")
            }
            val rPath = rel(files.getOrNull(1)) ?: rel(files.getOrNull(0)) ?: right.ifEmpty { left }.ifEmpty { return null }
            val lPath = rel(files.getOrNull(0))
            return Identity(DiffKey(left, right), rPath, lPath?.takeIf { it != rPath })
        }
    }
}