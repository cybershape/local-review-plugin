package com.mythic.localreview.ui

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.mythic.localreview.export.DiffNotePrompts
import com.mythic.localreview.format.Anchor
import com.mythic.localreview.format.AnchorRange
import com.mythic.localreview.format.AnnotationStatus
import com.mythic.localreview.format.Kind
import com.mythic.localreview.format.Side
import com.mythic.localreview.format.captureSnapshot
import com.mythic.localreview.format.splitLines

/** The ephemeral annotation layer on an ordinary diff: no review, no store, memory only. */
class DiffNotesIntegrationTest : BasePlatformTestCase() {
    private fun editorsOf(): List<Editor> = EditorFactory.getInstance().allEditors.toList()

    private fun inlayCount(e: Editor) = e.inlayModel.getBlockElementsInRange(0, e.document.textLength).size

    private fun gutterIcons(e: Editor) = e.markupModel.allHighlighters.count { it.gutterIconRenderer != null }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            UIUtil.dispatchAllInvocationEvents()
            check(System.nanoTime() < deadline) { "timed out waiting for $what" }
            Thread.sleep(20)
        }
    }

    private fun note(path: String, line: Int, text: List<String>): Anchor.Diff =
        Anchor.Diff(path, null, listOf(AnchorRange(Side.NEW, line, line, captureSnapshot(text, line, line))))

    fun testAnnotationsRenderUpdateAndLeaveOnAnOrdinaryDiff() {
        val leftText = "one\ntwo\nthree\n"
        val rightText = "one\nTWO\nthree\n"
        val request = SimpleDiffRequest(
            "t",
            DiffContentFactory.getInstance().create(project, leftText),
            DiffContentFactory.getInstance().create(project, rightText), "L", "R",
        )
        val disposable = Disposer.newDisposable()
        try {
            DiffManager.getInstance().createRequestPanel(project, disposable, null).setRequest(request)
            UIUtil.dispatchAllInvocationEvents()
            val right = editorsOf().first { it.document.text == rightText }
            assertTrue("the hover '+' lane is reserved", gutterIcons(right) >= 1)

            val notes = DiffNotesService.getInstance(project).notes
            val key = DiffKey("L", "R")
            val c = notes.add(key, Kind.CHANGE_REQUEST, "fix this", note("R", 2, splitLines(rightText)), RuleInput(false, null))
            waitFor("the card") { UIUtil.dispatchAllInvocationEvents(); inlayCount(right) == 1 }

            assertTrue(notes.edit(key, c, Kind.QUESTION, "why?", RuleInput(false, null)))
            waitFor("the edited card") { UIUtil.dispatchAllInvocationEvents(); notes.notes(key).single().body == "why?" && inlayCount(right) == 1 }

            assertTrue(notes.setStatus(key, notes.notes(key).single(), AnnotationStatus.RESOLVED))
            waitFor("a resolved annotation stays, faded") { UIUtil.dispatchAllInvocationEvents(); inlayCount(right) == 1 }

            assertTrue(notes.delete(key, notes.notes(key).single()))
            waitFor("a deleted annotation leaves the diff") { UIUtil.dispatchAllInvocationEvents(); inlayCount(right) == 0 }
            notes.restore(key, c)
            waitFor("undo brings it back") { UIUtil.dispatchAllInvocationEvents(); inlayCount(right) == 1 }

            // An annotation of another comparison must not show up here.
            notes.add(DiffKey("other", "comparison"), Kind.COMMENT, "elsewhere", note("R", 1, splitLines(rightText)), RuleInput(false, null))
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(1, inlayCount(right))
        } finally {
            Disposer.dispose(disposable)
        }
    }

    fun testWorkingTreeEditKeepsTheCardAndMarksItStale() {
        val rightText = "one\nTWO\nthree\n"
        val rightContent = DiffContentFactory.getInstance().createEditable(project, rightText, PlainTextFileType.INSTANCE)
        val request = SimpleDiffRequest(
            "t",
            DiffContentFactory.getInstance().create(project, "one\ntwo\nthree\n"),
            rightContent, "L", "R",
        )
        val disposable = Disposer.newDisposable()
        try {
            DiffManager.getInstance().createRequestPanel(project, disposable, null).setRequest(request)
            UIUtil.dispatchAllInvocationEvents()
            val right = editorsOf().first { it.document.text == rightText }

            val notes = DiffNotesService.getInstance(project).notes
            val key = DiffKey("L", "R")
            notes.add(key, Kind.CHANGE_REQUEST, "fix this", note("R", 2, splitLines(rightText)), RuleInput(false, null))
            waitFor("the card") { UIUtil.dispatchAllInvocationEvents(); inlayCount(right) == 1 }

            // The working-tree side is editable: change the annotated line.
            WriteCommandAction.runWriteCommandAction(project) {
                rightContent.document.replaceString(0, rightContent.document.textLength, "one\nCHANGED\nthree\n")
            }
            waitFor("the card to survive the edit") { UIUtil.dispatchAllInvocationEvents(); inlayCount(right) == 1 }
            assertTrue(
                "the snapshot no longer matches the edited line",
                DiffNotePrompts.isStale(notes.notes(key).single()) { splitLines(rightContent.document.text) },
            )
        } finally {
            Disposer.dispose(disposable)
        }
    }
}