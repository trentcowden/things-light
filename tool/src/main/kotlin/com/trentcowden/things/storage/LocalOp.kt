package com.trentcowden.things.storage

import com.trentcowden.things.api.OpRequest
import com.trentcowden.things.api.Task
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A change made on the phone. It lives in the local queue from the moment it's
 * made until the relay's snapshot reflects it (or it failed and was dismissed).
 */
@Serializable
data class LocalOp(
    /** Chosen here; the relay treats a resend with the same id as the same op. */
    val id: String,
    /** add | complete | uncomplete | update | check | checklist | move | heading */
    val kind: String,
    /** Wall-clock millis when made on the phone. */
    val createdAt: Long,
    // --- add ---
    val title: String? = null,
    /** "today", or null for the Inbox (or the project's list when [listId] is set). */
    @SerialName("when") val whenValue: String? = null,
    val listId: String? = null,
    /** Project title for [listId], so the overlay can label it before it syncs. */
    val listTitle: String? = null,
    // --- update (title above, and when; "" notes clears them) ---
    val notes: String? = null,
    /** Deadline: YYYY-MM-DD, or "" to remove it. */
    val deadline: String? = null,
    /** Its tags (uuids), replacing the ones it has. */
    val tags: List<String>? = null,
    // --- check: which checklist item (its uuid; title and position in case Things renewed the uuid) ---
    val item: String? = null,
    val itemTitle: String? = null,
    val itemIndex: Int? = null,
    /** Ticked (true) or unticked. */
    val done: Boolean? = null,
    // --- checklist: add | rename | delete (the item above; the new title in [title]) ---
    val action: String? = null,
    // --- complete / uncomplete / update / check ---
    /** A Things uuid, or "op:<id of an add>" for a to-do added here that hasn't synced. */
    val task: String? = null,
    /** The to-do as it was shown when tapped, to show it again on undo after it's gone from the snapshot. */
    val taskCopy: Task? = null,
    // --- move: to-do → new position, in [ordering] (Ordering) ---
    val positions: Map<String, Int>? = null,
    val ordering: String? = null,
    /** The section [task] moves to, if it changes (see OpRequest.section). */
    val section: String? = null,
    // --- sync ---
    /** A post was started, so the relay may have it even if no reply arrived. */
    val attempted: Boolean = false,
    /** Millis when the relay acknowledged it; null until then. */
    val sentAt: Long? = null,
    /** Last status seen from the relay: pending | applied | skipped | failed. */
    val status: String = "pending",
    val thingsId: String? = null,
    val error: String? = null,
    /**
     * Undone on the phone. The sync engine drops it if it was never sent, or
     * asks the relay to delete it (sending the opposite op if it already applied).
     */
    val cancelled: Boolean = false,
) {
    val sent: Boolean get() = sentAt != null

    /** The relay refused it (400): it will never be sent. */
    val rejected: Boolean get() = !sent && status == "failed"

    fun toRequest() = OpRequest(
        id = id, kind = kind, title = title, whenValue = whenValue, listId = listId, task = task, notes = notes,
        item = item, itemTitle = itemTitle, itemIndex = itemIndex, done = done, action = action, deadline = deadline, tags = tags,
        positions = positions, ordering = ordering, section = section,
    )
}

@Serializable
data class LocalQueue(
    val ops: List<LocalOp> = emptyList(),
    /**
     * Relay op ids to leave out of the overlay (id → millis when added): failures
     * the user dismissed, and ops deleted from the relay that an older cached
     * state still lists. Dropped once a later fetch no longer lists them.
     */
    val ignored: Map<String, Long> = emptyMap(),
    /**
     * Add op id → the Things uuid it became. Kept after the add leaves the
     * queue, so "op:<id>" references (later ops, the screen) still find it.
     */
    val aliases: Map<String, String> = emptyMap(),
)
