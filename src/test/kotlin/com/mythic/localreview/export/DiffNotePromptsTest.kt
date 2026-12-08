package com.mythic.localreview.export

import com.mythic.localreview.format.Anchor
import com.mythic.localreview.format.AnchorRange
import com.mythic.localreview.format.Annotation
import com.mythic.localreview.format.AnnotationStatus
import com.mythic.localreview.format.Kind
import com.mythic.localreview.format.Reply
import com.mythic.localreview.format.Side
import com.mythic.localreview.format.Snapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiffNotePromptsTest {
    private fun note(
        id: String = "n1", kind: Kind = Kind.CHANGE_REQUEST, body: String = "Fix this", path: String = "src/a.kt",
        start: Int = 3, end: Int = start, snippet: List<String> = listOf("val x = 1"), replies: List<Reply> = emptyList(),
        status: AnnotationStatus = AnnotationStatus.OPEN, deleted: Boolean = false, createdAt: Long = 1,
    ) = Annotation(
        id = id, kind = kind, tags = emptyList(), body = body, ruleText = null, status = status, statusNote = null,
        deleted = deleted, createdAt = createdAt, createdBy = "local", updatedAt = createdAt,
        anchor = Anchor.Diff(path, null, listOf(AnchorRange(Side.NEW, start, end, Snapshot(snippet, emptyList(), emptyList())))),
        ruleDecision = null, replies = replies,
    )

    @Test
    fun singleNotePrompt() {
        val expected = "Diff annotation at `src/a.kt` (head 3) (change request, id n1):\n\n" +
            "```kotlin\nval x = 1\n```\n\n" +
            "Fix this\n\n" +
            "Please make this change (or explain why it should not be made).\n"
        assertEquals(expected, DiffNotePrompts.forNote(note()))
    }

    @Test
    fun questionAndRepliesAndBothSides() {
        val c = note(kind = Kind.QUESTION, body = "Why?").let {
            it.copy(
                anchor = Anchor.Diff("src/a.kt", null, listOf(
                    AnchorRange(Side.OLD, 2, 2, Snapshot(listOf("old line"), emptyList(), emptyList())),
                    AnchorRange(Side.NEW, 3, 3, Snapshot(listOf("val x = 1"), emptyList(), emptyList())),
                )),
                replies = listOf(Reply("p1", "because", false, 2, "local", 2)),
            )
        }
        val p = DiffNotePrompts.forNote(c)
        assertTrue(p.startsWith("Diff annotation at `src/a.kt` (base 2, head 3) (question, id n1):"))
        assertTrue(p.contains("_base:_\n\n```kotlin\nold line\n```"))
        assertTrue(p.contains("_head:_\n\n```kotlin\nval x = 1\n```"))
        assertTrue(p.contains("Reply: because"))
        assertTrue(p.endsWith("Please answer this question. Only change code if the answer reveals a defect.\n"))
    }

    @Test
    fun groupedPromptSkipsClosedAndDeleted() {
        val open = note(id = "n1", path = "src/a.kt", createdAt = 1)
        val other = note(id = "n2", path = "src/b.py", body = "Rename", kind = Kind.COMMENT, createdAt = 2)
        val resolved = note(id = "n3", status = AnnotationStatus.RESOLVED, createdAt = 3)
        val deleted = note(id = "n4", deleted = true, createdAt = 4)
        val p = DiffNotePrompts.forNotes(listOf(deleted, resolved, other, open))
        assertTrue(p.startsWith("A human annotated a local diff"))
        assertTrue(p.contains("## `src/a.kt`\n\n"))
        assertTrue(p.contains("## `src/b.py`\n\n"))
        assertTrue(p.indexOf("## `src/a.kt`") < p.indexOf("## `src/b.py`"))
        assertFalse(p.contains("n3"))
        assertFalse(p.contains("n4"))
        assertTrue(p.contains("Please take this note into account."))
        assertEquals("", DiffNotePrompts.forNotes(listOf(resolved, deleted)))
        assertEquals("", DiffNotePrompts.forNotes(emptyList()))
    }

    @Test
    fun staleDetection() {
        val c = note(start = 3, end = 4, snippet = listOf("a", "b"))
        val same = listOf("x", "y", "a", "b", "z")
        assertFalse(DiffNotePrompts.isStale(c) { same })
        assertTrue(DiffNotePrompts.isStale(c) { listOf("x", "y", "a", "CHANGED", "z") })
        assertTrue(DiffNotePrompts.isStale(c) { listOf("a", "b") }) // range now out of bounds
        assertTrue(DiffNotePrompts.isStale(c) { null }) // side gone
        assertFalse(DiffNotePrompts.isStale(c.copy(anchor = Anchor.Review)) { null })
        // One stale range of two makes the note stale.
        val two = c.copy(anchor = Anchor.Diff("src/a.kt", null, listOf(
            AnchorRange(Side.OLD, 1, 1, Snapshot(listOf("old"), emptyList(), emptyList())),
            AnchorRange(Side.NEW, 3, 4, Snapshot(listOf("a", "b"), emptyList(), emptyList())),
        )))
        assertFalse(DiffNotePrompts.isStale(two) { if (it == Side.OLD) listOf("old") else same })
        assertTrue(DiffNotePrompts.isStale(two) { if (it == Side.OLD) listOf("changed") else same })
    }
}