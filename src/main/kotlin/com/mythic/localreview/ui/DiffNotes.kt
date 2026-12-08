package com.mythic.localreview.ui

import com.mythic.localreview.format.Anchor
import com.mythic.localreview.format.Annotation
import com.mythic.localreview.format.AnnotationStatus
import com.mythic.localreview.format.Kind
import com.mythic.localreview.format.RULE_CANDIDATE_TAG
import com.mythic.localreview.format.Reply
import com.mythic.localreview.format.Ulid

/**
 * Identity of one compared pair of a diff, stable while either side is edited: revision ids (or content titles) of the two sides,
 * not their content. Annotations hang off this key and carry their own file path, so one comparison of many files shares a key.
 */
data class DiffKey(val left: String, val right: String)

/**
 * The ephemeral diff annotations of one project session: memory-only, never persisted, gone when the project closes. Deleting
 * removes for good (there is no log to tombstone); the UI's Undo re-adds the removed object. EDT only.
 */
class DiffNotes {
    private val byKey = LinkedHashMap<DiffKey, MutableList<Annotation>>()
    private val listeners = ArrayList<() -> Unit>()

    fun notes(key: DiffKey): List<Annotation> = byKey[key]?.toList() ?: emptyList()

    /** Every annotation of the session, in insertion order of the comparisons. */
    fun all(): List<Annotation> = byKey.values.flatten()

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun fire() = listeners.toList().forEach { it() }

    fun add(key: DiffKey, kind: Kind, body: String, anchor: Anchor.Diff, rule: RuleInput): Annotation {
        val now = System.currentTimeMillis()
        val c = Annotation(
            id = Ulid.next(now), kind = kind, tags = if (rule.candidate) listOf(RULE_CANDIDATE_TAG) else emptyList(),
            body = body, ruleText = rule.text, status = AnnotationStatus.OPEN, statusNote = null, deleted = false,
            createdAt = now, createdBy = "local", updatedAt = now, anchor = anchor, ruleDecision = null, replies = emptyList(),
        )
        byKey.getOrPut(key) { ArrayList() } += c
        fire()
        return c
    }

    fun edit(key: DiffKey, c: Annotation, kind: Kind, body: String, rule: RuleInput): Boolean = replace(key, c.id) {
        it.copy(kind = kind, body = body, tags = if (rule.candidate) listOf(RULE_CANDIDATE_TAG) else emptyList(), ruleText = rule.text, updatedAt = System.currentTimeMillis())
    }

    fun setStatus(key: DiffKey, c: Annotation, status: AnnotationStatus): Boolean = replace(key, c.id) {
        it.copy(status = status, updatedAt = System.currentTimeMillis())
    }

    fun delete(key: DiffKey, c: Annotation): Boolean {
        val list = byKey[key] ?: return false
        val removed = list.removeAll { it.id == c.id }
        if (removed) {
            if (list.isEmpty()) byKey.remove(key)
            fire()
        }
        return removed
    }

    /** Undo of [delete]: the removed object goes back as it was. */
    fun restore(key: DiffKey, c: Annotation) {
        byKey.getOrPut(key) { ArrayList() } += c
        fire()
    }

    fun addReply(key: DiffKey, c: Annotation, body: String): Boolean = replace(key, c.id) { a ->
        val now = System.currentTimeMillis()
        a.copy(replies = a.replies + Reply(Ulid.next(now), body, false, now, "local", now), updatedAt = now)
    }

    fun editReply(key: DiffKey, c: Annotation, replyId: String, body: String): Boolean = replaceReply(key, c.id, replyId) {
        it.copy(body = body, updatedAt = System.currentTimeMillis())
    }

    fun deleteReply(key: DiffKey, c: Annotation, replyId: String): Boolean = replaceReply(key, c.id, replyId) { it.copy(deleted = true) }

    /** Undo of [deleteReply]. */
    fun restoreReply(key: DiffKey, c: Annotation, replyId: String): Boolean = replaceReply(key, c.id, replyId) { it.copy(deleted = false) }

    fun clear(key: DiffKey) {
        if (byKey.remove(key) != null) fire()
    }

    fun clearAll() {
        if (byKey.isNotEmpty()) {
            byKey.clear()
            fire()
        }
    }

    /** Disposal: drop everything without notifying (listeners are going away too). */
    fun forget() {
        byKey.clear()
        listeners.clear()
    }

    private fun replace(key: DiffKey, id: String, f: (Annotation) -> Annotation): Boolean {
        val list = byKey[key] ?: return false
        val i = list.indexOfFirst { it.id == id }
        if (i < 0) return false
        list[i] = f(list[i])
        fire()
        return true
    }

    private fun replaceReply(key: DiffKey, id: String, replyId: String, f: (Reply) -> Reply): Boolean {
        val list = byKey[key] ?: return false
        val i = list.indexOfFirst { it.id == id }
        if (i < 0) return false
        val a = list[i]
        val j = a.replies.indexOfFirst { it.id == replyId }
        if (j < 0) return false
        val replies = a.replies.toMutableList()
        replies[j] = f(replies[j])
        list[i] = a.copy(replies = replies, updatedAt = System.currentTimeMillis())
        fire()
        return true
    }
}