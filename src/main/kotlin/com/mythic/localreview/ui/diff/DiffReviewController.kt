package com.mythic.localreview.ui.diff

import com.intellij.diff.FrameDiffTool
import com.intellij.diff.requests.ContentDiffRequest
import com.intellij.diff.tools.fragmented.UnifiedDiffViewer
import com.intellij.diff.tools.simple.SimpleDiffViewer
import com.intellij.diff.tools.util.base.DiffViewerBase
import com.intellij.diff.tools.util.base.DiffViewerListener
import com.intellij.diff.tools.util.side.OnesideTextDiffViewer
import com.intellij.diff.util.Side as DiffSide
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.JBUI
import com.mythic.localreview.export.AgentPrompts
import com.mythic.localreview.format.Anchor
import com.mythic.localreview.format.Annotation
import com.mythic.localreview.format.AnnotationStatus
import com.mythic.localreview.format.CommentState
import com.mythic.localreview.format.Interval
import com.mythic.localreview.format.Reply
import com.mythic.localreview.format.Side
import com.mythic.localreview.ui.Hunk
import com.mythic.localreview.ui.ReviewListener
import com.mythic.localreview.ui.ReviewService
import com.mythic.localreview.ui.comments.CommentCard
import com.mythic.localreview.ui.comments.CommentCardActions
import com.mythic.localreview.ui.comments.InlineComposer
import com.mythic.localreview.ui.comments.InlineReplyComposer
import com.mythic.localreview.ui.exportInput
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * Attaches the review UI to one diff viewer: inline comment cards, a hover "+" to add comments, and per-hunk
 * reviewed markers. Everything is derived from the review's state, so it re-renders on any change.
 *
 * Line comments and region marks are offered only on a side whose lines are known by the format's line model and whose editor shows exactly those
 * lines (SPEC: a tool whose viewer shows other line numbers than the blob's must not offer them).
 */
class DiffReviewController(
    private val viewer: FrameDiffTool.DiffViewer,
    private val ctx: ReviewFileContext,
    private val request: ContentDiffRequest,
) : Disposable {
    private val project = ctx.project
    private val review = ctx.review
    private val change = ctx.change
    private val service = ReviewService.getInstance(project)

    private val targets: List<EditorTarget> = targetsOf(viewer)

    private class Entry(val comment: Annotation, val inline: Inline?, val host: JPanel, val pins: Pins) {
        fun dispose() {
            inline?.dispose()
            pins.clear()
        }
    }

    private val entries = HashMap<String, Entry>()
    private val drafts = ArrayList<Inline>()
    private val draftPins = ArrayList<Pins>()
    private val guards = ArrayList<WriteGuard>()
    private val hoverResets = ArrayList<() -> Unit>()

    /** A line of [t]'s editor that carries a hunk checkbox (else line 0), used to reserve the "+" gutter lane. */
    private fun spacerLineFor(t: EditorTarget): Int {
        val doc = t.editor.document
        return (hunks.firstOrNull { it.target === t }?.line ?: 0).coerceIn(0, doc.lineCount - 1)
    }
    private val hunkMarkers = ArrayList<Pair<EditorEx, RangeHighlighter>>()
    private var hunks: List<ViewerHunk> = emptyList()

    @Volatile
    private var disposed = false

    /** A hunk as the viewer shows it: its changed lines on each side that has line features, and the editor line that carries its checkbox. */
    private class ViewerHunk(val hunk: Hunk, val target: EditorTarget, val line: Int)

    /**
     * Whether the editor of [side] shows exactly the text the format's line model decoded from the blob. Then its line numbers are the stored ones: the
     * document has one phantom line after a final newline, and a real project file that was edited meanwhile fails the text comparison.
     */
    private var sideOk: Map<Side, Boolean> = computeSideOk()

    private fun computeSideOk(): Map<Side, Boolean> = Side.entries.associateWith { side ->
        val lines = ctx.lines(side) ?: return@associateWith false
        val doc = documentOf(side.toDiff()) ?: return@associateWith false
        val textOk = ctx.text(side)?.let { doc.text == it } ?: true
        textOk && (doc.lineCount == lines.size || doc.lineCount == lines.size + 1 || (lines.isEmpty() && doc.lineCount == 1))
    }

    private fun documentOf(side: DiffSide) = documentOf(viewer, side)

    private val listener = ReviewListener { SwingUtilities.invokeLater { if (!disposed) sync() } }

    init {
        Disposer.register(viewer, this)
        for (t in targets) {
            val file = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getFile(t.editor.document)
            if (file != null && file.isInLocalFileSystem) guards += WriteGuard(t.editor).also { it.install() }
            val preview = Pins().also { draftPins += it }
            hoverResets += installHover(t, targets, this, preview, { spacerLineFor(t) }, ::commentable, { tt, line -> resolvePin(tt, line, ctx::lines, sideOk) }, ::startComposer)
            t.editor.scrollPane.viewport.addComponentListener(object : java.awt.event.ComponentAdapter() {
                override fun componentResized(e: java.awt.event.ComponentEvent?) = refitAll()
            })
        }
        service.addListener(this, listener)
        (viewer as? DiffViewerBase)?.addListener(object : DiffViewerListener() {
            override fun onAfterRediff() {
                // The pane may show a real project file (so Ctrl+click works); if that file was edited meanwhile, its numbering is no longer the format's.
                val now = computeSideOk()
                if (now != sideOk) {
                    sideOk = now
                    entries.values.forEach { it.dispose() }
                    entries.clear()
                }
                computeHunks()
                sync()
            }
        })
    }

    override fun dispose() {
        disposed = true
        guards.forEach { it.release() }
        clearRendered()
    }

    /**
     * A project file shown in a review pane is the real, shared document. The viewer is read-only for typing, but some actions (Markdown's Ctrl+B
     * toggles bold) and refactorings edit the document anyway, and autosave would write that into the user's file. So while a review pane has focus, its
     * document is read-only; it is writable again as soon as focus leaves, and when the pane closes. A document that was not writable stays as it was.
     */
    private inner class WriteGuard(private val editor: EditorEx) {
        private val doc = editor.document
        private var held = false

        fun acquire() {
            if (!held && doc.isWritable) {
                doc.setReadOnly(true)
                held = true
            }
        }

        fun release() {
            if (held) {
                doc.setReadOnly(false)
                held = false
            }
        }

        fun install() {
            editor.contentComponent.addFocusListener(object : java.awt.event.FocusAdapter() {
                override fun focusGained(e: java.awt.event.FocusEvent?) = acquire()
                override fun focusLost(e: java.awt.event.FocusEvent?) = release()
            })
            if (editor.contentComponent.hasFocus()) acquire()
        }
    }

    private fun clearRendered() {
        entries.values.forEach { it.dispose() }
        entries.clear()
        drafts.forEach { it.dispose() }
        drafts.clear()
        draftPins.forEach { it.clear() }
        draftPins.clear()
        hunkMarkers.forEach { (ed, hl) -> if (!ed.isDisposed) ed.markupModel.removeHighlighter(hl) }
        hunkMarkers.clear()
    }

    private fun refitAll() {
        entries.values.forEach { it.inline?.refresh() }
        drafts.forEach { it.refresh() }
    }

    // ---- sync ---------------------------------------------------------------------------------------------

    /** The comments to draw in this file: about this path, and still where they were written (current, or unchanged since). */
    private fun desired(): List<Annotation> = review.comments().filter { c ->
        val path = when (val a = c.anchor) {
            Anchor.Review -> null
            is Anchor.File -> a.path
            is Anchor.Lines -> a.path
            is Anchor.Diff -> null
        }
        path == change.path && when (review.commentState(c)) {
            CommentState.Current, CommentState.Unchanged -> true
            else -> false
        }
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
        syncHunkMarkers()
    }

    /** Where a comment is drawn: the end of its range on the new side if it has one there, else on the old side; a file comment goes above the first line. */
    private fun render(c: Annotation, priority: Int) {
        val target: EditorTarget
        val line: Int
        val above: Boolean
        when (val a = c.anchor) {
            Anchor.Review -> return
            is Anchor.Diff -> return
            is Anchor.File -> {
                val side = if (change.blob(Side.NEW) != null) DiffSide.RIGHT else DiffSide.LEFT
                target = targets.firstOrNull { it.hasSide(side) } ?: targets.first()
                line = 0
                above = true
            }
            is Anchor.Lines -> {
                val placed = placeRanges(a.ranges, targets, sideOk) ?: return
                target = placed.first
                line = placed.second
                above = false
            }
        }
        if (line < 0 || line >= target.editor.document.lineCount) return
        val host = JPanel(BorderLayout()).apply { isOpaque = false }
        showCard(host, c)
        val inline = addInlay(target.editor, line, above, host, priority)
        val pins = Pins()
        (c.anchor as? Anchor.Lines)?.ranges?.filter { sideOk[it.side] == true }?.forEach { highlight(pins, targets, it.side, it.startLine, it.endLine, kindTint(c)) }
        entries[c.id] = Entry(c, inline, host, pins)
    }

    private fun showCard(host: JPanel, c: Annotation) {
        host.removeAll()
        host.add(CommentCard(c, cardActions), BorderLayout.CENTER)
        host.revalidate()
    }

    private val cardActions = object : CommentCardActions {
        override fun edit(c: Annotation) {
            val e = entries[c.id] ?: return
            e.host.removeAll()
            val composer = InlineComposer(
                initial = c,
                onSave = { kind, body, rule -> if (service.editComment(c, kind, body, rule)) null else "Not saved: see the notification." },
                onCancel = { showCard(e.host, c); e.inline?.refresh() },
            )
            e.host.add(composer, BorderLayout.CENTER)
            e.inline?.refresh()
            composer.focusText()
        }

        override fun setStatus(c: Annotation, status: AnnotationStatus) {
            service.setStatus(c, status)
        }

        override fun delete(c: Annotation) {
            if (service.deleteComment(c)) service.notify("Comment deleted.", NotificationType.INFORMATION, "Undo" to { service.restoreComment(c) })
        }

        override fun copyPrompt(c: Annotation) {
            val a = review
            com.intellij.openapi.ide.CopyPasteManager.getInstance().setContents(StringSelection(AgentPrompts.forComment(exportInput(a), c)))
            service.notify("Prompt for this comment copied to the clipboard.")
        }

        override fun reply(c: Annotation) {
            val e = entries[c.id] ?: return
            val composer = InlineReplyComposer(
                initial = "",
                saveLabel = "Reply",
                onSave = { text -> if (service.addReply(c, text)) null else "Not saved: see the notification." },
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
                onSave = { text -> if (service.editReply(c, r.id, text)) null else "Not saved: see the notification." },
                onCancel = { showCard(e.host, c); e.inline?.refresh() },
            )
            e.host.add(composer, BorderLayout.CENTER)
            e.inline?.refresh()
            composer.focusText()
        }

        override fun deleteReply(c: Annotation, r: Reply) {
            if (service.deleteReply(c, r.id)) service.notify("Reply deleted.", NotificationType.INFORMATION, "Undo" to { service.restoreReply(c, r.id) })
        }
    }

    // ---- adding comments --------------------------------------------------------------------------------------------

    /** Whether the 0-based [line] of [side] can carry a comment: that side has line features, and the line exists (there is none after a final newline). */
    private fun commentable(side: DiffSide, line: Int): Boolean {
        val s = side.toReview()
        val lines = ctx.lines(s) ?: return false
        return sideOk[s] == true && line in 0 until lines.size
    }

    private fun startComposer(t: EditorTarget, clickedLine: Int) {
        val (ranges, endLine) = resolvePin(t, clickedLine, ctx::lines, sideOk) ?: return
        val editor = t.editor
        val anchor = Anchor.Lines(change.path, change.oldPath, review.pin, ranges)

        // The lines this comment will be pinned to stay highlighted while it is being written, apart from the text selection.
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
            onSave = { kind, body, rule ->
                if (service.addComment(kind, body, anchor, rule) != null) { dismiss(); null } else "Not saved: see the notification."
            },
            onCancel = ::dismiss,
        )
        host.add(composer, BorderLayout.CENTER)
        handle = addInlay(editor, endLine, false, host, Int.MAX_VALUE)
        if (handle != null) drafts += handle
        composer.focusText()
    }

    // ---- hunks --------------------------------------------------------------------------------------------------

    private fun interval(start0: Int, endExclusive0: Int): Interval? = if (endExclusive0 > start0) Interval(start0 + 1, endExclusive0) else null

    /** The hunk of the viewer with the sides that have line features: a region mark exists only for lines of the format's line model. */
    private fun hunkOf(old: Interval?, new: Interval?): Hunk? {
        val h = Hunk(old.takeIf { sideOk[Side.OLD] == true }, new.takeIf { sideOk[Side.NEW] == true })
        return h.takeIf { it.old != null || it.new != null }
    }

    private fun computeHunks() {
        val out = ArrayList<ViewerHunk>()
        when (viewer) {
            is SimpleDiffViewer -> {
                val target = targets.last()
                for (c in viewer.diffChanges) {
                    if (!c.isValid) continue
                    val h = hunkOf(
                        interval(c.getStartLine(DiffSide.LEFT), c.getEndLine(DiffSide.LEFT)),
                        interval(c.getStartLine(DiffSide.RIGHT), c.getEndLine(DiffSide.RIGHT)),
                    ) ?: continue
                    out += ViewerHunk(h, target, c.getStartLine(DiffSide.RIGHT))
                }
            }
            is UnifiedDiffViewer -> {
                val target = targets.first()
                for (c in viewer.diffChanges.orEmpty()) {
                    val f = c.lineFragment
                    val h = hunkOf(interval(f.startLine1, f.endLine1), interval(f.startLine2, f.endLine2)) ?: continue
                    out += ViewerHunk(h, target, c.line1)
                }
            }
            is OnesideTextDiffViewer -> {
                val doc = viewer.content.document
                val n = ctx.lines(viewer.side.toReview())?.size ?: 0
                if (n > 0) {
                    val whole = Interval(1, n)
                    val h = if (viewer.side == DiffSide.LEFT) hunkOf(whole, null) else hunkOf(null, whole)
                    if (h != null && doc.lineCount > 0) out += ViewerHunk(h, targets.first(), 0)
                }
            }
        }
        hunks = out
    }

    private fun syncHunkMarkers() {
        hunkMarkers.forEach { (ed, hl) -> if (!ed.isDisposed) ed.markupModel.removeHighlighter(hl) }
        hunkMarkers.clear()
        for ((i, h) in hunks.withIndex()) {
            val editor = h.target.editor
            val doc = editor.document
            if (doc.lineCount == 0) continue
            val line = h.line.coerceIn(0, doc.lineCount - 1)
            val hl = editor.markupModel.addRangeHighlighter(
                null, doc.getLineStartOffset(line), doc.getLineEndOffset(line), HighlighterLayer.LAST, HighlighterTargetArea.LINES_IN_RANGE,
            )
            val reviewed = service.isHunkReviewed(change, h.hunk)
            hl.gutterIconRenderer = HunkRenderer("$i:${h.hunk}", reviewed) { toggleHunk(h) }
            hunkMarkers += editor to hl
        }
        // Hunk lines changed: re-seat the lane spacer so it shares a line with a hunk checkbox (gutter width is per line).
        hoverResets.forEach { it() }
    }

    private fun toggleHunk(h: ViewerHunk) {
        val reviewedNow = service.isHunkReviewed(change, h.hunk)
        service.setHunkReviewed(change, hunks.map { it.hunk }, h.hunk, !reviewedNow)
    }

    private class HunkRenderer(val key: String, val viewed: Boolean, val onClick: () -> Unit) : GutterIconRenderer() {
        override fun getIcon(): Icon = ViewedIcon(viewed)
        override fun getTooltipText() = if (viewed) "Hunk reviewed. Click to unmark" else "Mark this hunk as reviewed"
        override fun getClickAction(): AnAction = object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = onClick()
        }
        override fun isNavigateAction() = true
        override fun getAlignment() = Alignment.RIGHT
        override fun equals(other: Any?) = other is HunkRenderer && other.key == key && other.viewed == viewed
        override fun hashCode() = key.hashCode() * 31 + viewed.hashCode()
    }
}

/** A checkbox: empty outline when not reviewed, green with a tick when reviewed. */
private class ViewedIcon(private val viewed: Boolean) : Icon {
    override fun getIconWidth() = JBUI.scale(14)
    override fun getIconHeight() = JBUI.scale(14)
    override fun paintIcon(c: java.awt.Component?, g: java.awt.Graphics, x: Int, y: Int) {
        val g2 = g.create() as java.awt.Graphics2D
        try {
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            val s = iconWidth
            val arc = JBUI.scale(4)
            if (viewed) {
                g2.color = com.intellij.ui.JBColor(java.awt.Color(0x3E9B4F), java.awt.Color(0x4EA55F))
                g2.fillRoundRect(x, y, s, s, arc, arc)
                g2.color = java.awt.Color.WHITE
                g2.stroke = java.awt.BasicStroke(JBUI.scale(2).toFloat(), java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND)
                g2.drawPolyline(
                    intArrayOf(x + s * 22 / 100, x + s * 42 / 100, x + s * 78 / 100),
                    intArrayOf(y + s * 52 / 100, y + s * 72 / 100, y + s * 28 / 100), 3,
                )
            } else {
                g2.color = com.intellij.ui.JBColor(java.awt.Color(0x8C8C8C), java.awt.Color(0x8A8A8A))
                g2.stroke = java.awt.BasicStroke(JBUI.scale(1).toFloat() * 1.3f)
                g2.drawRoundRect(x, y, s - 1, s - 1, arc, arc)
            }
        } finally {
            g2.dispose()
        }
    }
}
