package com.trentcowden.things.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One open to-do, as the Mac reports it (see phone_sync.py build_snapshot). */
@Serializable
data class Task(
    val uuid: String,
    val title: String = "",
    val notes: String = "",
    /** inbox | today | upcoming | anytime | someday */
    val list: String = "anytime",
    /** Position within its list, as Things shows it. */
    val order: Int = 0,
    /** In Today's "This Evening" section. */
    val evening: Boolean = false,
    @SerialName("start_date") val startDate: String? = null,
    val deadline: String? = null,
    val project: String? = null,
    @SerialName("project_title") val projectTitle: String? = null,
    val area: String? = null,
    @SerialName("area_title") val areaTitle: String? = null,
    /** The heading it's under (uuid), if any. */
    val heading: String? = null,
    @SerialName("heading_title") val headingTitle: String? = null,
    val tags: List<String> = emptyList(),
    /** Its tags' uuids, in [tags]' order. */
    @SerialName("tag_ids") val tagIds: List<String> = emptyList(),
    /** Position within its project or heading (Things' manual order). Optional: older snapshots lack it. */
    val index: Int? = null,
    /** Position of its heading within the project. Optional, as [index]. */
    @SerialName("heading_index") val headingIndex: Int? = null,
    /** The template of a repeating to-do. Completing it would end the repeat, so the tool doesn't. */
    val repeating: Boolean = false,
    /** Its checklist, in order. Empty when it has none. */
    val checklist: List<ChecklistItem> = emptyList(),
)

/** One line of a to-do's checklist. [done] covers ticked and cancelled. */
@Serializable
data class ChecklistItem(val uuid: String, val title: String = "", val done: Boolean = false)

@Serializable
data class Project(
    val uuid: String,
    val title: String = "",
    val area: String? = null,
    @SerialName("area_title") val areaTitle: String? = null,
    val start: String? = null,
)

/** A tag. [parent]: the tag it's nested under, if any. */
@Serializable
data class Tag(val uuid: String, val title: String = "", val parent: String? = null, val index: Int = 0)

/** A heading in a project, shown even with no to-dos under it. */
@Serializable
data class Heading(val uuid: String, val title: String = "", val project: String, val index: Int = 0)

@Serializable
data class Area(val uuid: String, val title: String = "")

/** Where a new to-do can be filed: a project or an area (Things' list_id takes either). */
data class ListRef(val uuid: String, val title: String)

@Serializable
data class Snapshot(
    @SerialName("generated_at") val generatedAt: String = "",
    val tasks: List<Task> = emptyList(),
    val projects: List<Project> = emptyList(),
    val areas: List<Area> = emptyList(),
    val tags: List<String> = emptyList(),
    /** Open projects' headings. */
    val headings: List<Heading> = emptyList(),
    /** Every tag, in Things' order ([tags] is just their titles). */
    @SerialName("tag_list") val tagList: List<Tag> = emptyList(),
)

/** An op as the relay reports it: the request's fields plus where it stands. */
@Serializable
data class RemoteOp(
    val id: String,
    val kind: String,
    val title: String? = null,
    @SerialName("when") val whenValue: String? = null,
    val deadline: String? = null,
    val notes: String? = null,
    @SerialName("list_id") val listId: String? = null,
    val tags: List<String>? = null,
    val task: String? = null,
    val item: String? = null,
    @SerialName("item_title") val itemTitle: String? = null,
    @SerialName("item_index") val itemIndex: Int? = null,
    val done: Boolean? = null,
    val action: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    /** pending | applied | skipped | failed */
    val status: String = "pending",
    @SerialName("things_id") val thingsId: String? = null,
    val error: String? = null,
    @SerialName("settled_at") val settledAt: String? = null,
)

/** GET /api/state. */
@Serializable
data class RelayState(
    val snapshot: Snapshot? = null,
    @SerialName("snapshot_received_at") val snapshotReceivedAt: String? = null,
    @SerialName("mac_last_seen") val macLastSeen: String? = null,
    val ops: List<RemoteOp> = emptyList(),
)

/** Body of POST /api/ops. Null fields are left out. */
@Serializable
data class OpRequest(
    val id: String,
    val kind: String,
    val title: String? = null,
    @SerialName("when") val whenValue: String? = null,
    @SerialName("list_id") val listId: String? = null,
    val task: String? = null,
    val notes: String? = null,
    val item: String? = null,
    @SerialName("item_title") val itemTitle: String? = null,
    @SerialName("item_index") val itemIndex: Int? = null,
    val done: Boolean? = null,
    val action: String? = null,
    /** Deadline: YYYY-MM-DD, or "" to remove it. */
    val deadline: String? = null,
    /** update: its tags (uuids), replacing the ones it has. */
    val tags: List<String>? = null,
    /** move: to-do (uuid or "op:<id>") → its new position. */
    val positions: Map<String, Int>? = null,
    /** move: which order [positions] are in ([Ordering]). */
    val ordering: String? = null,
    /**
     * move: [task] also goes to another section. In a project ([Ordering.LIST]): a heading's
     * uuid, or "" for none. In Today ([Ordering.TODAY]): [MoveTarget.EVENING] or [MoveTarget.DAY].
     */
    val section: String? = null,
)

object OpKind {
    const val ADD = "add"
    const val COMPLETE = "complete"
    const val UNCOMPLETE = "uncomplete"

    /** Edit title, notes, when and/or deadline, or move it ([OpRequest.listId]: a project, an area or [INBOX]). */
    const val UPDATE = "update"

    /** Add ([OpRequest.title]), rename ([OpRequest.item] to [OpRequest.title]) or delete ([OpRequest.item]) a tag; [TagAction]. */
    const val TAG = "tag"

    /** Delete a to-do: to Things' Trash. */
    const val TRASH = "trash"

    /** [OpRequest.listId] for moving a to-do to the Inbox. */
    const val INBOX = "inbox"

    /** Tick or untick one checklist item. */
    const val CHECK = "check"

    /** Add, rename or delete one checklist item ([ChecklistAction]). */
    const val CHECKLIST = "checklist"

    /** Reorder to-dos (or headings): new positions for one or more ([OpRequest.positions]). */
    const val MOVE = "move"

    /**
     * Add ([HeadingAction.ADD]: [OpRequest.title] in project [OpRequest.listId]), rename
     * ([OpRequest.item], to [OpRequest.title]) or delete ([OpRequest.item]) a heading.
     */
    const val HEADING = "heading"
}

object TagAction {
    const val ADD = "add"
    const val RENAME = "rename"
    const val DELETE = "delete"
}

object HeadingAction {
    const val ADD = "add"
    const val RENAME = "rename"
    const val DELETE = "delete"
}

/** Sections a move can take a to-do to, besides headings. */
object MoveTarget {
    const val NO_HEADING = ""
    const val DAY = "day"
    const val EVENING = "evening"
}

/** The two orders Things keeps for to-dos. */
object Ordering {
    /** Within its project, heading, area or list (Inbox, Anytime, Someday): Things' ix. */
    const val LIST = "list"

    /** Within Today (and This Evening): Things' ti. */
    const val TODAY = "today"
}

object ChecklistAction {
    const val ADD = "add"
    const val RENAME = "rename"
    const val DELETE = "delete"
}

object OpStatus {
    const val PENDING = "pending"
    const val APPLIED = "applied"
    const val SKIPPED = "skipped"
    const val FAILED = "failed"
}
