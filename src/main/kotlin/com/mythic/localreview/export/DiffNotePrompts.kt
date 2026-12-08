package com.mythic.localreview.export

import com.mythic.localreview.format.Anchor
import com.mythic.localreview.format.Annotation
import com.mythic.localreview.format.AnnotationStatus
import com.mythic.localreview.format.Kind
import com.mythic.localreview.format.Side
import com.mythic.localreview.format.label

/**
 * Prompts for the ephemeral diff annotations (the memory-only layer, not reviews). The code snippets are the snapshots taken when
 * the annotation was written, so the prompt stays exact even if the file has changed since; [isStale] tells the UI when that happened.
 */
object DiffNotePrompts {
    /** One annotation, in the style of [AgentPrompts.forComment] but without review/branch context. */
    fun forNote(c: Annotation): String = buildString {
        append("Diff annotation at ${locationOf(c)} (${c.kind.label.lowercase()}, id ${c.id}):\n\n")
        for ((side, lines) in snippets(c)) {
            if (side != null) append("_${side}:_\n\n")
            append(fence(lines, langOf(anchorPath(c)))).append("\n\n")
        }
        append(c.body.trim()).append("\n\n")
        for (r in c.replies.filter { !it.deleted }) append("Reply: ").append(r.body.trim()).append("\n\n")
        append(
            when (c.kind) {
                Kind.CHANGE_REQUEST -> "Please make this change (or explain why it should not be made)."
                Kind.QUESTION -> "Please answer this question. Only change code if the answer reveals a defect."
                Kind.COMMENT -> "Please take this note into account."
            },
        )
        append('\n')
    }

    /** All open annotations of a session, grouped by file, with the same instructions as a review prompt. Empty when there is nothing open. */
    fun forNotes(notes: List<Annotation>): String {
        val live = notes.filter { !it.deleted && it.status == AnnotationStatus.OPEN }.sortedWith(compareBy({ it.createdAt }, { it.id }))
        if (live.isEmpty()) return ""
        return buildString {
            append("A human annotated a local diff and left the feedback below. Address it as follows.\n\n")
            append("1. **Change requests**: make the requested change. If you disagree or it is infeasible, say why instead of silently skipping it.\n")
            append("2. **Questions**: answer each one explicitly. Only change code if your answer reveals a defect.\n")
            append("3. **Notes**: consider them; act only where they clearly apply.\n")
            append("4. Refer to feedback by its `id` when you report back. List what you changed, what you answered, and what you declined.\n")
            append("\nThe code snippets are what the annotated lines said when the annotation was written; the file may have changed since.\n")
            append("\nDo not touch code that no feedback item refers to.\n\n---\n\n")
            for ((path, group) in live.groupBy { anchorPath(it) ?: "(unknown file)" }) {
                append("## `$path`\n\n")
                for (c in group) append(forNote(c)).append('\n')
            }
        }
    }

    /**
     * Whether any anchored range of [c] no longer says what its snapshot recorded, given the current lines of each side
     * (null for a side that is gone). The prompt keeps the original snapshot regardless; this only drives the UI's stale hint.
     */
    fun isStale(c: Annotation, current: (Side) -> List<String>?): Boolean {
        val ranges = (c.anchor as? Anchor.Diff)?.ranges ?: return false
        return ranges.any { r ->
            val lines = current(r.side) ?: return@any true
            r.startLine < 1 || r.endLine > lines.size || lines.subList(r.startLine - 1, r.endLine) != r.snapshot.lines
        }
    }
}