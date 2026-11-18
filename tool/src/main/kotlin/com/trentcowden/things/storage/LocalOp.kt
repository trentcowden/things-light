package com.trentcowden.things.storage

import com.trentcowden.things.cloud.Ids
import com.trentcowden.things.model.Change
import com.trentcowden.things.model.Ordering
import com.trentcowden.things.model.Task
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * A change made on the phone, in the queue from the moment it's made until a fetch after
 * it was sent (which then shows it), or, if Things refused it, until it's dismissed.
 */
@Serializable
data class LocalOp(
    /** Chosen here; sending it again with the same id is safe (see Backend.send). */
    val id: String,
    /** Wall-clock millis when made on the phone. */
    val createdAt: Long,
    val change: Change,
    /** A send was started, so it may be in Things even if no reply came. Undo then sends the opposite. */
    val attempted: Boolean = false,
    /** Millis when Things took it; null until then. */
    val sentAt: Long? = null,
    /** Why Things refused it; it's never sent again (shown under Problems until dismissed). */
    val error: String? = null,
) {
    val sent: Boolean get() = sentAt != null
    val failed: Boolean get() = error != null
}

@Serializable
data class LocalQueue(val ops: List<LocalOp> = emptyList()) {
    companion object {
        /** 2: one [Change] per op (1: flat fields, from the relay days). */
        const val VERSION = 2

        /**
         * Version 1 (flat ops, relay-era statuses, "op:<id>" references and aliases) → 2.
         * Changes not yet sent are kept; the rest are dropped (Things has them, or they
         * failed long ago). "op:<id>" becomes the Things id it was always going to be.
         */
        fun migrate(fromVersion: Int, data: JsonElement): JsonElement? {
            if (fromVersion != 1) return null
            val old = runCatching { storageJson.decodeFromJsonElement<LegacyQueue>(data) }.getOrNull() ?: return null
            val ops = old.ops.filter { !it.cancelled && it.sentAt == null && it.status != "failed" }.mapNotNull { it.toLocalOp() }
            return storageJson.encodeToJsonElement(LocalQueue(ops))
        }
    }
}

/** An op as version 1 of the queue stored it. Only read, to migrate. */
@Serializable
private data class LegacyOp(
    val id: String,
    val kind: String,
    val createdAt: Long = 0,
    val title: String? = null,
    @kotlinx.serialization.SerialName("when") val whenValue: String? = null,
    val listId: String? = null,
    val listTitle: String? = null,
    val notes: String? = null,
    val deadline: String? = null,
    val tags: List<String>? = null,
    val item: String? = null,
    val itemTitle: String? = null,
    val itemIndex: Int? = null,
    val done: Boolean? = null,
    val action: String? = null,
    val task: String? = null,
    val taskCopy: Task? = null,
    val positions: Map<String, Int>? = null,
    val ordering: String? = null,
    val section: String? = null,
    val attempted: Boolean = false,
    val sentAt: Long? = null,
    val status: String = "pending",
    val cancelled: Boolean = false,
) {
    /** "op:<id>" (something added here) → its Things id. */
    private fun ref(r: String) = if (r.startsWith("op:")) Ids.forOp(r.removePrefix("op:")) else r

    fun toLocalOp(): LocalOp? {
        val t = task?.let(::ref)
        val change: Change = when (kind) {
            "add" -> Change.Add(title.orEmpty(), today = whenValue == "today", list = listId, listTitle = listTitle)
            "complete" -> Change.Complete(t ?: return null, taskCopy)
            "uncomplete" -> Change.Reopen(t ?: return null, taskCopy)
            "update" -> Change.Edit(t ?: return null, title, notes, whenValue, deadline, listId, listTitle, tags)
            "trash" -> Change.Trash(t ?: return null)
            "check" -> Change.Tick(t ?: return null, item ?: return null, itemTitle.orEmpty(), itemIndex ?: 0, done == true)
            "checklist" -> when (action) {
                "add" -> Change.AddChecklistItem(t ?: return null, title.orEmpty())
                "rename" -> Change.RenameChecklistItem(t ?: return null, item.orEmpty(), itemTitle.orEmpty(), itemIndex ?: 0, title.orEmpty())
                else -> Change.DeleteChecklistItem(t ?: return null, item.orEmpty(), itemTitle.orEmpty(), itemIndex ?: 0)
            }
            "move" -> Change.Reorder(
                positions.orEmpty().mapKeys { ref(it.key) },
                if (ordering == "today") Ordering.TODAY else Ordering.LIST,
                t,
                section,
            )
            "heading" -> when (action) {
                "add" -> Change.AddHeading(listId ?: return null, title.orEmpty())
                "rename" -> Change.RenameHeading(item ?: return null, title.orEmpty())
                else -> Change.DeleteHeading(item ?: return null)
            }
            "tag" -> when (action) {
                "add" -> Change.AddTag(title.orEmpty())
                "rename" -> Change.RenameTag(item ?: return null, title.orEmpty())
                else -> Change.DeleteTag(item ?: return null)
            }
            else -> return null
        }
        return LocalOp(id, createdAt, change, attempted = attempted)
    }
}

@Serializable
private data class LegacyQueue(val ops: List<LegacyOp> = emptyList())
