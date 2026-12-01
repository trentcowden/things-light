package com.trentcowden.things.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A change made on the phone, one kind per class. It's queued (and saved) the moment it's
 * made, shown at once, and sent to Things Cloud in order (cloud/Writes.kt turns each into the
 * history items Things itself writes for it).
 *
 * To-dos, headings and tags are named by their Things ids, even ones made here and not sent
 * yet: an add's id is fixed when it's made (cloud/Ids.forOp), so later changes can refer to it.
 */
@Serializable
sealed interface Change {
    /** The to-do it's about, if it's about one. */
    val task: String? get() = null

    /** A new to-do: in Today if [today], in [list] (a project or area, titled [listTitle]) if given, else the Inbox. */
    @Serializable @SerialName("add")
    data class Add(val title: String, val today: Boolean = false, val list: String? = null, val listTitle: String? = null) : Change

    /** [copy]: the to-do as it was shown, to show it again if it's reopened after Things dropped it. */
    @Serializable @SerialName("complete")
    data class Complete(override val task: String, val copy: Task? = null) : Change

    @Serializable @SerialName("reopen")
    data class Reopen(override val task: String, val copy: Task? = null) : Change

    /**
     * Any of: [title]; [notes] ("" clears them); [whenValue] (today | tomorrow | evening |
     * anytime | someday | YYYY-MM-DD); [deadline] (YYYY-MM-DD, "" removes it); [moveTo] (a
     * project or area, or [INBOX]), titled [moveToTitle]; [tags] (uuids, replacing its tags);
     * [reminder] (seconds after midnight on its start date, or [NO_REMINDER] to remove it).
     * Null leaves that unchanged.
     */
    @Serializable @SerialName("edit")
    data class Edit(
        override val task: String,
        val title: String? = null,
        val notes: String? = null,
        val whenValue: String? = null,
        val deadline: String? = null,
        val moveTo: String? = null,
        val moveToTitle: String? = null,
        val tags: List<String>? = null,
        val reminder: Int? = null,
    ) : Change

    /** To Things' Trash. */
    @Serializable @SerialName("trash")
    data class Trash(override val task: String) : Change

    /**
     * New positions ([positions], to-do or heading → position, in [ordering]), and, if
     * [section] is given, [task] moved into another section: a heading's uuid, or
     * [MoveTarget.NO_HEADING] in a project; [MoveTarget.DAY] or [MoveTarget.EVENING] in Today.
     */
    @Serializable @SerialName("reorder")
    data class Reorder(
        val positions: Map<String, Int>,
        val ordering: Ordering,
        override val task: String? = null,
        val section: String? = null,
    ) : Change

    /** Ticks (or unticks) checklist item [item]: found by uuid, else (Things renews them) by [itemTitle] near [itemIndex]. */
    @Serializable @SerialName("tick")
    data class Tick(override val task: String, val item: String, val itemTitle: String, val itemIndex: Int, val done: Boolean) : Change

    @Serializable @SerialName("add_checklist_item")
    data class AddChecklistItem(override val task: String, val title: String) : Change

    @Serializable @SerialName("rename_checklist_item")
    data class RenameChecklistItem(override val task: String, val item: String, val itemTitle: String, val itemIndex: Int, val title: String) : Change

    @Serializable @SerialName("delete_checklist_item")
    data class DeleteChecklistItem(override val task: String, val item: String, val itemTitle: String, val itemIndex: Int) : Change

    /** At the bottom of [project]. */
    @Serializable @SerialName("add_heading")
    data class AddHeading(val project: String, val title: String) : Change

    @Serializable @SerialName("rename_heading")
    data class RenameHeading(val heading: String, val title: String) : Change

    /** Its to-dos go to the heading above, or out from under any, as in Things. */
    @Serializable @SerialName("delete_heading")
    data class DeleteHeading(val heading: String) : Change

    /** At the end of the list. */
    @Serializable @SerialName("add_tag")
    data class AddTag(val title: String) : Change

    @Serializable @SerialName("rename_tag")
    data class RenameTag(val tag: String, val title: String) : Change

    /** It comes off every to-do that has it, as in Things. */
    @Serializable @SerialName("delete_tag")
    data class DeleteTag(val tag: String) : Change

    companion object {
        /** [Edit.moveTo] for the Inbox. */
        const val INBOX = "inbox"

        /** [Edit.reminder] that removes it. */
        const val NO_REMINDER = -1
    }
}

/** The two orders Things keeps for to-dos. */
@Serializable
enum class Ordering {
    /** Within its project, heading, area or list (Inbox, Anytime, Someday): Things' ix. Headings too. */
    LIST,

    /** Within Today (and This Evening): Things' ti. */
    TODAY,
}

/** Sections a to-do can be moved into, besides headings ([Change.Reorder.section]). */
object MoveTarget {
    const val NO_HEADING = ""
    const val DAY = "day"
    const val EVENING = "evening"
}
