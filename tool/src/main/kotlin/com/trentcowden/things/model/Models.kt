package com.trentcowden.things.model

import kotlinx.serialization.Serializable

/** One open to-do, as rebuilt from the account's Things Cloud history (see cloud/Snapshot.kt). */
@Serializable
data class Task(
    val uuid: String,
    val title: String = "",
    val notes: String = "",
    /** inbox | today | upcoming | anytime | someday */
    val list: String = "anytime",
    /** Position within its list, as Things shows it: in Today, Today's own order; else [index]. */
    val order: Int = 0,
    /** In Today's "This Evening" section. */
    val evening: Boolean = false,
    /** YYYY-MM-DD, if scheduled. */
    val startDate: String? = null,
    /** YYYY-MM-DD, if it has one. */
    val deadline: String? = null,
    /** When its reminder goes off on [startDate]: seconds after local midnight. Null if it has none. */
    val reminder: Int? = null,
    val project: String? = null,
    val projectTitle: String? = null,
    val area: String? = null,
    val areaTitle: String? = null,
    /** The heading it's under (uuid), if any. */
    val heading: String? = null,
    val headingTitle: String? = null,
    /** Its tags' titles, in Things' order. */
    val tags: List<String> = emptyList(),
    /** Its tags' uuids, in [tags]' order. */
    val tagIds: List<String> = emptyList(),
    /** Position within its project, heading or list (Things' manual order). */
    val index: Int? = null,
    /** Position of its heading within the project. */
    val headingIndex: Int? = null,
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
    val areaTitle: String? = null,
    /** Which list it's in (anytime, someday, upcoming…), as for to-dos. */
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

/** Where a to-do can be filed: a project or an area. */
data class ListRef(val uuid: String, val title: String)

/** Everything the screens show, rebuilt from the account: open to-dos, open projects and their headings, areas, tags. */
@Serializable
data class Snapshot(
    val generatedAt: String = "",
    val tasks: List<Task> = emptyList(),
    val projects: List<Project> = emptyList(),
    val areas: List<Area> = emptyList(),
    val headings: List<Heading> = emptyList(),
    /** In Things' order. */
    val tags: List<Tag> = emptyList(),
)
