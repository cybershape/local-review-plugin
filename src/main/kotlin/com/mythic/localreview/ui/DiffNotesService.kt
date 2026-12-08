package com.mythic.localreview.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer

/**
 * Project-session holder of the ephemeral diff annotations (see [DiffNotes]). Nothing here is persisted: no review, no store,
 * no files; closing the project forgets everything. The review workflow ([ReviewService]) is untouched by this layer.
 */
@Service(Service.Level.PROJECT)
class DiffNotesService : Disposable {
    val notes = DiffNotes()

    fun addListener(parent: Disposable, l: () -> Unit) {
        notes.addListener(l)
        Disposer.register(parent) { notes.removeListener(l) }
    }

    override fun dispose() = notes.forget()

    companion object {
        fun getInstance(project: Project): DiffNotesService = project.service()
    }
}