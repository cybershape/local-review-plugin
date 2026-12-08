package com.mythic.localreview.ui.diff

import com.intellij.diff.FrameDiffTool
import com.intellij.diff.tools.fragmented.UnifiedDiffViewer
import com.intellij.diff.tools.util.side.OnesideTextDiffViewer
import com.intellij.diff.tools.util.side.TwosideTextDiffViewer
import com.intellij.diff.util.Side as DiffSide
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.EditorMouseMotionListener
import com.intellij.openapi.editor.event.SelectionEvent
import com.intellij.openapi.editor.event.SelectionListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.EditorEmbeddedComponentManager
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.JBUI
import com.mythic.localreview.format.AnchorRange
import com.mythic.localreview.format.Annotation
import com.mythic.localreview.format.Lines
import com.mythic.localreview.format.Side
import com.mythic.localreview.format.captureSnapshot
import com.mythic.localreview.ui.comments.INLINE_WIDTH
import com.mythic.localreview.ui.comments.WidthAdjustable
import com.mythic.localreview.ui.color
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * The inline-comment machinery shared by the review controller and the ephemeral diff-notes controller: editor targets and their
 * line mapping, pinned-range highlights, block-inlay embedding, the hover "+" and the ranges a click would anchor to.
 */

internal val PIN_ACCENT = com.intellij.ui.JBColor(Color(0xF0, 0xA0, 0x20, 0x60), Color(0xF0, 0xA0, 0x20, 0x50))

internal fun DiffSide.toReview(): Side = if (this == DiffSide.LEFT) Side.OLD else Side.NEW
internal fun Side.toDiff(): DiffSide = if (this == Side.OLD) DiffSide.LEFT else DiffSide.RIGHT

/** One editor of a diff viewer plus how its lines map to (side, line) pairs of the compared files. */
internal abstract class EditorTarget(val editor: EditorEx) {
    /** Editor line for a 0-based line of [side], or -1 if that side's line is not shown in this editor. */
    abstract fun toEditorLine(side: DiffSide, line: Int): Int

    /** (side, 0-based line) a new comment at [editorLine] would attach to, or null if not commentable. */
    abstract fun fromEditorLine(editorLine: Int): Pair<DiffSide, Int>?

    /** The 0-based line of each side shown at [editorLine] (-1 for a side that does not have it): old, new. */
    abstract fun bothSides(editorLine: Int): IntArray?

    abstract fun hasSide(side: DiffSide): Boolean
}

internal class SideTarget(editor: EditorEx, val side: DiffSide) : EditorTarget(editor) {
    override fun toEditorLine(side: DiffSide, line: Int) = if (side == this.side) line else -1
    override fun fromEditorLine(editorLine: Int) = side to editorLine
    override fun bothSides(editorLine: Int) = IntArray(2) { if (it == side.index) editorLine else -1 }
    override fun hasSide(side: DiffSide) = side == this.side
}

internal class UnifiedTarget(val viewer: UnifiedDiffViewer) : EditorTarget(viewer.editor) {
    override fun toEditorLine(side: DiffSide, line: Int) = viewer.transferLineToOnesideStrict(side, line)
    override fun fromEditorLine(editorLine: Int): Pair<DiffSide, Int>? {
        val r = viewer.transferLineFromOnesideStrict(editorLine) ?: return null
        return r.second to r.first[r.second.index]
    }
    override fun bothSides(editorLine: Int): IntArray? = viewer.transferLineFromOnesideStrict(editorLine)?.first
    override fun hasSide(side: DiffSide) = true
}

internal fun targetsOf(viewer: FrameDiffTool.DiffViewer): List<EditorTarget> = when (viewer) {
    is TwosideTextDiffViewer -> listOf(SideTarget(viewer.editor1, DiffSide.LEFT), SideTarget(viewer.editor2, DiffSide.RIGHT))
    is UnifiedDiffViewer -> listOf(UnifiedTarget(viewer))
    is OnesideTextDiffViewer -> listOf(SideTarget(viewer.editor, viewer.side))
    else -> emptyList()
}

/** The original document of one side (not the unified projection), or null if the viewer does not show that side. */
internal fun documentOf(viewer: FrameDiffTool.DiffViewer, side: DiffSide): Document? = when (viewer) {
    is TwosideTextDiffViewer -> viewer.getContent(side)?.document
    is UnifiedDiffViewer -> viewer.getDocument(side)
    is OnesideTextDiffViewer -> if (viewer.side == side) viewer.content.document else null
    else -> null
}

/** Highlighters that show which lines a comment is pinned to (or would be), drawn apart from the editor's own selection colour. */
internal class Pins {
    val marks = ArrayList<Pair<EditorEx, RangeHighlighter>>()

    fun clear() {
        marks.forEach { (ed, hl) -> if (!ed.isDisposed) ed.markupModel.removeHighlighter(hl) }
        marks.clear()
    }
}

internal fun kindTint(c: Annotation): Color = c.kind.color.let { Color(it.red, it.green, it.blue, 0x2E) }

/** Highlights the lines [start]..[end] (1-based) of [side] in whichever editor shows them; in a unified diff only the lines that side has. */
internal fun highlight(pins: Pins, targets: List<EditorTarget>, side: Side, start: Int, end: Int, color: Color) {
    val ds = side.toDiff()
    val target = targets.firstOrNull { it.hasSide(ds) && it.toEditorLine(ds, start - 1) >= 0 } ?: targets.firstOrNull { it.hasSide(ds) } ?: return
    val editor = target.editor
    val doc = editor.document
    val attrs = TextAttributes().apply { backgroundColor = color }
    fun add(a: Int, b: Int) {
        if (a < 0 || b >= doc.lineCount) return
        val hl = editor.markupModel.addRangeHighlighter(doc.getLineStartOffset(a), doc.getLineEndOffset(b), HighlighterLayer.SELECTION - 1, attrs, HighlighterTargetArea.LINES_IN_RANGE)
        hl.setErrorStripeMarkColor(color)
        pins.marks += editor to hl
    }
    var runStart = -1
    var prev = -2
    for (l in start..end) {
        val e = target.toEditorLine(ds, l - 1)
        when {
            e < 0 -> { if (runStart >= 0) add(runStart, prev); runStart = -1; prev = -2 }
            runStart >= 0 && e == prev + 1 -> prev = e
            else -> { if (runStart >= 0) add(runStart, prev); runStart = e; prev = e }
        }
    }
    if (runStart >= 0) add(runStart, prev)
}

/** Where a lines anchor is drawn: the end of its range on the new side if it has one there, else on the old side. */
internal fun placeRanges(ranges: List<AnchorRange>, targets: List<EditorTarget>, sideOk: Map<Side, Boolean>): Pair<EditorTarget, Int>? {
    val r = ranges.firstOrNull { it.side == Side.NEW && sideOk[Side.NEW] == true } ?: ranges.firstOrNull { sideOk[it.side] == true } ?: return null
    val side = r.side.toDiff()
    val target = targets.firstOrNull { it.hasSide(side) && it.toEditorLine(side, r.endLine - 1) >= 0 } ?: return null
    val line = target.toEditorLine(side, r.endLine - 1)
    return if (line < 0 || line >= target.editor.document.lineCount) null else target to line
}

/** An inline component embedded in an editor; its content width follows the editor's visible width. */
internal class Inline(val inlay: Inlay<*>, val host: JComponent, val editor: EditorEx) {
    fun fit() {
        val w = (editor.scrollPane.viewport.width - JBUI.scale(56)).coerceIn(JBUI.scale(260), JBUI.scale(INLINE_WIDTH))
        (host as? JPanel)?.components?.forEach { if (it is WidthAdjustable) it.contentWidth = w }
    }

    fun refresh() {
        fit()
        host.revalidate()
        inlay.update()
    }

    fun dispose() = Disposer.dispose(inlay)
}

internal fun addInlay(editor: EditorEx, line: Int, above: Boolean, component: JPanel, priority: Int): Inline? {
    val doc = editor.document
    val offset = if (above) doc.getLineStartOffset(line) else doc.getLineEndOffset(line)
    val wrapper = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(4, 12)
        add(component, BorderLayout.WEST)
    }
    val inlay = EditorEmbeddedComponentManager.getInstance().addComponent(
        editor, wrapper,
        EditorEmbeddedComponentManager.Properties(EditorEmbeddedComponentManager.ResizePolicy.none(), null, false, above, false, true, priority, offset),
    ) ?: return null
    return Inline(inlay, component, editor).also { it.fit() }
}

/**
 * The ranges a comment on the selected editor lines gets (ALGORITHMS 6): in a side-by-side diff one range on that side; in a unified diff one range
 * per side, each from the first to the last selected line that exists on that side (an unchanged line is on both). A single click is one line, on the
 * new side if the line is there.
 */
internal fun rangesFor(t: EditorTarget, clickedLine: Int, first: Int, last: Int, hasSelection: Boolean): List<Pair<Side, IntRange>> {
    if (t is SideTarget) {
        val side = t.side.toReview()
        return listOf(side to (first..last))
    }
    val perSide = Side.entries.associateWith { ArrayList<Int>() }
    val range = if (hasSelection) first..last else clickedLine..clickedLine
    for (l in range) {
        val both = t.bothSides(l) ?: continue
        if (both[0] >= 0) perSide.getValue(Side.OLD) += both[0]
        if (both[1] >= 0) perSide.getValue(Side.NEW) += both[1]
    }
    if (!hasSelection) {
        // One click: one line on one side; prefer the new side.
        val n = perSide.getValue(Side.NEW)
        return if (n.isNotEmpty()) listOf(Side.NEW to (n.first()..n.first())) else perSide.getValue(Side.OLD).firstOrNull()?.let { listOf(Side.OLD to (it..it)) }.orEmpty()
    }
    return Side.entries.mapNotNull { s -> perSide.getValue(s).takeIf { it.isNotEmpty() }?.let { s to (it.min()..it.max()) } }
}

/** The ranges (with snapshots) and the last editor line that a comment started by clicking `+` on [clickedLine] would get, or null if nothing can be pinned there. */
internal fun resolvePin(t: EditorTarget, clickedLine: Int, linesOf: (Side) -> Lines?, sideOk: Map<Side, Boolean>): Pair<List<AnchorRange>, Int>? {
    val editor = t.editor
    val doc = editor.document
    var startLine = clickedLine
    var endLine = clickedLine
    var hasSelection = false
    val sel = editor.selectionModel
    if (sel.hasSelection()) {
        val s = doc.getLineNumber(sel.selectionStart)
        var e = doc.getLineNumber(sel.selectionEnd)
        if (e > s && sel.selectionEnd == doc.getLineStartOffset(e)) e-- // a selection that ends at column 1 does not include that line
        if (clickedLine in s..e) {
            startLine = s
            endLine = e
            hasSelection = s != e || sel.selectionEnd - sel.selectionStart > 0
        }
    }
    val raw = if (t is SideTarget) {
        val a = t.fromEditorLine(startLine) ?: return null
        val b = t.fromEditorLine(endLine) ?: a
        listOf(a.first.toReview() to (a.second..maxOf(a.second, b.second)))
    } else rangesFor(t, clickedLine, startLine, endLine, hasSelection)
    val ranges = raw.mapNotNull { (side, r) ->
        val lines = linesOf(side) ?: return@mapNotNull null
        val start = r.first + 1
        val end = minOf(r.last + 1, lines.size)
        if (sideOk[side] != true || start > end) null else AnchorRange(side, start, end, captureSnapshot(lines, start, end))
    }
    return if (ranges.isEmpty()) null else ranges to endLine
}

/**
 * The hover "+" of one editor target: shows the add icon on the hovered commentable line, previews the ranges a click would pin,
 * and calls [compose] on click. [spacerLine] reserves the gutter lane. Returns the reset function (clears icon and preview).
 */
internal fun installHover(
    t: EditorTarget,
    targets: List<EditorTarget>,
    parent: Disposable,
    preview: Pins,
    spacerLine: () -> Int,
    commentable: (DiffSide, Int) -> Boolean,
    resolve: (EditorTarget, Int) -> Pair<List<AnchorRange>, Int>?,
    compose: (EditorTarget, Int) -> Unit,
): () -> Unit {
    val editor = t.editor
    var hoverLine = -1
    var highlighter: RangeHighlighter? = null

    fun updatePreview() {
        preview.clear()
        if (hoverLine < 0) return
        resolve(t, hoverLine)?.first?.forEach { highlight(preview, targets, it.side, it.startLine, it.endLine, PIN_ACCENT) }
    }

    fun place(line: Int, renderer: GutterIconRenderer) {
        highlighter?.let { if (!editor.isDisposed) editor.markupModel.removeHighlighter(it) }
        val doc = editor.document
        highlighter = editor.markupModel.addRangeHighlighter(
            null, doc.getLineStartOffset(line), doc.getLineEndOffset(line), HighlighterLayer.LAST, HighlighterTargetArea.LINES_IN_RANGE,
        ).also { it.gutterIconRenderer = renderer }
    }

    // An invisible placeholder keeps the gutter lane reserved so showing/hiding the "+" never shifts the layout.
    fun clear() {
        hoverLine = -1
        preview.clear()
        if (!editor.isDisposed && editor.document.lineCount > 0) place(spacerLine().coerceIn(0, editor.document.lineCount - 1), LaneSpacer)
    }

    fun moveTo(line: Int) {
        if (line == hoverLine) return
        val doc = editor.document
        if (line < 0 || line >= doc.lineCount) return clear()
        val at = t.fromEditorLine(line)
        if (at == null || !commentable(at.first, at.second)) return clear()
        hoverLine = line
        place(line, AddCommentRenderer(line) { compose(t, line) })
        updatePreview()
    }

    editor.addEditorMouseMotionListener(object : EditorMouseMotionListener {
        override fun mouseMoved(e: EditorMouseEvent) {
            moveTo(editor.xyToLogicalPosition(e.mouseEvent.point).line)
        }
    }, parent)
    editor.addEditorMouseListener(object : EditorMouseListener {
        override fun mouseExited(e: EditorMouseEvent) {
            // Keep the icon while the pointer is over the gutter: only clear when it leaves the editor entirely.
            val p = SwingUtilities.convertPoint(e.mouseEvent.component, e.mouseEvent.point, editor.component)
            if (!editor.component.contains(p)) clear()
        }
    }, parent)
    editor.selectionModel.addSelectionListener(object : SelectionListener {
        override fun selectionChanged(e: SelectionEvent) {
            if (hoverLine >= 0) updatePreview()
        }
    }, parent)
    clear()
    return { clear() }
}

internal class AddCommentRenderer(val line: Int, val onClick: () -> Unit) : GutterIconRenderer() {
    override fun getIcon(): Icon = AllIcons.General.InlineAdd
    override fun getTooltipText() = "Add review comment (selected lines, if any)"
    override fun getClickAction(): AnAction = object : DumbAwareAction() {
        override fun actionPerformed(e: AnActionEvent) = onClick()
    }
    override fun isNavigateAction() = true
    override fun getAlignment() = Alignment.LEFT
    override fun equals(other: Any?) = other is AddCommentRenderer && other.line == line
    override fun hashCode() = line
}

/** Invisible gutter-lane placeholder: keeps the "+" lane reserved so the gutter never changes width on hover. */
internal object LaneSpacer : GutterIconRenderer() {
    override fun getIcon(): Icon = com.intellij.util.ui.EmptyIcon.create(AllIcons.General.InlineAdd)
    override fun getAlignment() = Alignment.LEFT
    override fun equals(other: Any?) = other === this
    override fun hashCode() = 1
}