package com.mythic.localreview.ui

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.mythic.localreview.export.DiffNotePrompts
import com.mythic.localreview.format.AnnotationStatus
import java.awt.datatransfer.StringSelection

/**
 * The exit of the ephemeral diff annotations to the agent: one prompt with every open annotation of the project session.
 * The state is EDT-only (see [DiffNotes]), so the update runs on the EDT.
 */
class CopyDiffNotesAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val n = if (project == null) 0 else DiffNotesService.getInstance(project).notes.all().count { !it.deleted && it.status == AnnotationStatus.OPEN }
        e.presentation.isEnabledAndVisible = n > 0
        e.presentation.text = "Copy All Diff Annotations ($n)"
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val prompt = DiffNotePrompts.forNotes(DiffNotesService.getInstance(project).notes.all())
        if (prompt.isEmpty()) return
        CopyPasteManager.getInstance().setContents(StringSelection(prompt))
        notify(project, "Diff annotations copied to the clipboard as an agent prompt.")
    }
}

/** Forgets every ephemeral diff annotation of the project session (they are not saved anywhere). */
class ClearDiffNotesAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible = project != null && DiffNotesService.getInstance(project).notes.all().isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        DiffNotesService.getInstance(project).notes.clearAll()
        notify(project, "Diff annotations cleared.")
    }
}

private fun notify(project: com.intellij.openapi.project.Project, message: String) {
    NotificationGroupManager.getInstance().getNotificationGroup("Local Diff Review")
        .createNotification(message, NotificationType.INFORMATION)
        .notify(project)
}