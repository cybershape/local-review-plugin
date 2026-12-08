package com.mythic.localreview.ui

import com.mythic.localreview.format.Anchor
import com.mythic.localreview.format.AnchorRange
import com.mythic.localreview.format.AnnotationStatus
import com.mythic.localreview.format.Kind
import com.mythic.localreview.format.RULE_CANDIDATE_TAG
import com.mythic.localreview.format.Side
import com.mythic.localreview.format.Snapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiffNotesTest {
    private val key = DiffKey("left", "right")
    private val anchor = Anchor.Diff("src/a.kt", null, listOf(AnchorRange(Side.NEW, 3, 3, Snapshot(listOf("val x = 1"), emptyList(), emptyList()))))
    private val rule = RuleInput(false, null)

    private fun add(n: DiffNotes, body: String = "fix") = n.add(key, Kind.CHANGE_REQUEST, body, anchor, rule)

    @Test
    fun addEditAndStatus() {
        val n = DiffNotes()
        val c = add(n)
        assertEquals(listOf(c), n.notes(key))
        assertEquals(listOf(c), n.all())
        assertTrue(n.edit(key, c, Kind.QUESTION, "why?", RuleInput(true, "always ask")))
        val edited = n.notes(key).single()
        assertEquals(c.id, edited.id)
        assertEquals(c.createdAt, edited.createdAt)
        assertEquals(Kind.QUESTION, edited.kind)
        assertEquals("why?", edited.body)
        assertEquals(listOf(RULE_CANDIDATE_TAG), edited.tags)
        assertEquals("always ask", edited.ruleText)
        assertTrue(edited.updatedAt >= c.updatedAt)
        assertTrue(n.setStatus(key, edited, AnnotationStatus.RESOLVED))
        assertEquals(AnnotationStatus.RESOLVED, n.notes(key).single().status)
    }

    @Test
    fun deleteIsGoneAndUndoRestores() {
        val n = DiffNotes()
        val c = add(n)
        assertTrue(n.delete(key, c))
        assertTrue(n.notes(key).isEmpty())
        assertTrue(n.all().isEmpty())
        assertFalse(n.delete(key, c))
        n.restore(key, c)
        assertEquals(listOf(c), n.notes(key))
    }

    @Test
    fun repliesLifecycle() {
        val n = DiffNotes()
        val c = add(n)
        assertTrue(n.addReply(key, c, "because"))
        val r = n.notes(key).single().replies.single()
        assertEquals("because", r.body)
        assertTrue(n.editReply(key, c, r.id, "because X"))
        assertEquals("because X", n.notes(key).single().replies.single().body)
        assertTrue(n.deleteReply(key, c, r.id))
        assertTrue(n.notes(key).single().replies.single().deleted)
        assertTrue(n.restoreReply(key, c, r.id))
        assertFalse(n.notes(key).single().replies.single().deleted)
        assertFalse(n.editReply(key, c, "nope", "x"))
        assertFalse(n.deleteReply(key, c, "nope"))
        assertFalse(n.restoreReply(key, c, "nope"))
    }

    @Test
    fun keysAreIndependent() {
        val n = DiffNotes()
        val c = add(n)
        val other = DiffKey("l2", "r2")
        n.add(other, Kind.COMMENT, "note", anchor, rule)
        assertEquals(listOf(c), n.notes(key))
        assertEquals(2, n.all().size)
        n.clear(key)
        assertTrue(n.notes(key).isEmpty())
        assertEquals(1, n.all().size)
        n.clearAll()
        assertTrue(n.all().isEmpty())
    }

    @Test
    fun listenersFireOnEveryChangeButNotOnForget() {
        val n = DiffNotes()
        var fired = 0
        val l: () -> Unit = { fired++ }
        n.addListener(l)
        val c = add(n)
        n.edit(key, c, Kind.QUESTION, "x", rule)
        n.setStatus(key, c, AnnotationStatus.RESOLVED)
        n.addReply(key, c, "r")
        n.delete(key, c)
        n.restore(key, c)
        n.clear(key)
        add(n)
        n.clearAll()
        assertEquals(9, fired)
        n.removeListener(l)
        add(n)
        assertEquals(9, fired)
        n.addListener(l)
        n.forget()
        assertEquals(9, fired)
        assertTrue(n.all().isEmpty())
    }

    @Test
    fun failedOperationsDoNotFire() {
        val n = DiffNotes()
        var fired = 0
        n.addListener { fired++ }
        val c = add(n)
        val other = DiffKey("l2", "r2")
        assertFalse(n.edit(other, c, Kind.COMMENT, "x", rule))
        assertFalse(n.delete(other, c))
        assertFalse(n.setStatus(other, c, AnnotationStatus.RESOLVED))
        n.clear(other)
        assertEquals(1, fired)
    }
}