package com.trentcowden.things.sync

import com.trentcowden.things.api.Area
import com.trentcowden.things.api.Heading
import com.trentcowden.things.api.MoveTarget
import com.trentcowden.things.api.Project
import com.trentcowden.things.api.Snapshot
import com.trentcowden.things.api.Task
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

data class Section(
    val title: String?,
    val items: List<TodoItem>,
    /**
     * What moving a to-do into this section means ([OpRequest.section]): a heading's uuid, ""
     * for a project's to-dos under no heading, or Today's day or evening. Null: moves can't
     * come in from another section (Anytime and Someday group by project; changing that by
     * an arrow would be a surprise).
     */
    val target: String? = null,
    /** Shown even with no to-dos (a project's headings, as in Things). */
    val showEmpty: Boolean = false,
)

/** Nothing to show: every section is empty and hidden when empty. */
fun List<Section>.showsNothing() = all { it.items.isEmpty() && !it.showEmpty }

/**
 * Scheduled for later (Upcoming) or Someday. Things hides these in a project
 * until "Show later items"; so does the tool.
 */
fun isLater(t: Task) = t.list == "upcoming" || t.list == "someday"

/** When a to-do comes up, for snapshots without Things' own order: Today first, Someday last. */
private val LIST_RANK = mapOf("today" to 0, "inbox" to 1, "anytime" to 2, "upcoming" to 3, "someday" to 4)

/** A project's open to-dos, later ones included only if [showLater]. */
fun projectItems(projectUuid: String, items: List<TodoItem>, showLater: Boolean): List<TodoItem> =
    items.filter { it.task.project == projectUuid && (showLater || !isLater(it.task)) }

/** How many of a project's open to-dos are hidden as later. */
fun laterCount(projectUuid: String, items: List<TodoItem>): Int =
    items.count { it.task.project == projectUuid && isLater(it.task) && !it.done }

/**
 * A project's to-dos: those not under a heading first, then each of [headings] (the
 * project's, empty ones too), in Things' order ([Task.index], [Heading.index]). Within each,
 * later items (scheduled, Someday) go below the rest, by date, Someday last, as in Things.
 * To-dos added on the phone go last. To-dos under a heading not in [headings] get a section
 * of their own, by title.
 */
fun projectSections(items: List<TodoItem>, headings: List<Heading> = emptyList()): List<Section> {
    val ordered = items.sortedWith(
        compareBy<TodoItem>(
            // As in Things: later items (shown on request) go below the rest, soonest first, Someday last.
            { if (isLater(it.task)) 1 else 0 },
            { if (isLater(it.task)) it.task.startDate ?: "9999-99-99" else "" },
            { if (it.waiting && it.key.startsWith("op:")) 1 else 0 },
            { it.task.index ?: Int.MAX_VALUE },
            { LIST_RANK[it.task.list] ?: 5 },
            { it.task.order },
        ),
    )
    val known = headings.mapTo(HashSet()) { it.uuid }
    val (loose, underHeading) = ordered.partition { it.task.heading == null && it.task.headingTitle == null }
    val (listed, unlisted) = underHeading.partition { it.task.heading in known }
    val byHeading = listed.groupBy { it.task.heading }
    val others = unlisted.groupBy { it.task.headingTitle ?: "Untitled" }.toList()
        .sortedBy { (_, group) -> group.minOf { it.task.headingIndex ?: Int.MAX_VALUE } } // stable: else soonest first
    return listOf(Section(null, loose, target = MoveTarget.NO_HEADING)) +
        headings.sortedBy { it.index }.map { h ->
            Section(h.title.trim().ifEmpty { "Untitled" }, byHeading[h.uuid].orEmpty(), target = h.uuid, showEmpty = true)
        } +
        others.map { (title, group) -> Section(title, group) }
}

/** Things' own lists, shown above the projects. [key] stands in for a project uuid wherever a list is picked. */
enum class ThingsList(val key: String, val title: String) {
    INBOX("list:inbox", "Inbox"),
    TODAY("list:today", "Today"),
    UPCOMING("list:upcoming", "Upcoming"),
    ANYTIME("list:anytime", "Anytime"),
    SOMEDAY("list:someday", "Someday");

    companion object {
        fun of(key: String?): ThingsList? = entries.firstOrNull { it.key == key }
    }
}

/** Phone-added to-dos (not yet in Things' order) go last, in the order they were added. */
private val addedLast = compareBy<TodoItem> { if (it.waiting && it.key.startsWith("op:")) 1 else 0 }

/**
 * One of Things' lists, laid out as Things does: Today in its own order with This Evening
 * below; Upcoming by day; Anytime and Someday by project (and area), loose to-dos first; the
 * Inbox in its order.
 */
fun listSections(list: ThingsList, items: List<TodoItem>, snapshot: Snapshot, today: LocalDate = LocalDate.now()): List<Section> {
    fun inList(vararg names: String) = items.filter { it.task.list in names }
    return when (list) {
        ThingsList.INBOX -> listOf(Section(null, inList("inbox").sortedWith(addedLast.thenBy { it.task.index ?: 0 })))
        ThingsList.TODAY -> {
            val (evening, day) = inList("today").sortedWith(addedLast.thenBy { it.task.order }).partition { it.task.evening }
            listOf(Section(null, day, target = MoveTarget.DAY), Section("This Evening", evening, target = MoveTarget.EVENING))
        }
        ThingsList.UPCOMING -> inList("upcoming")
            .groupBy { it.task.startDate }
            .toSortedMap(nullsLast(naturalOrder()))
            .map { (date, group) -> Section(date?.let { dayLabel(it, today) } ?: "Later", group.sortedBy { it.task.index ?: 0 }) }
        ThingsList.ANYTIME -> byProject(inList("today", "anytime"), snapshot)
        ThingsList.SOMEDAY -> byProject(inList("someday"), snapshot)
    }.filter { it.items.isNotEmpty() || (list == ThingsList.TODAY && it.target != null) } // Today keeps both, to move between
}

/** To-dos in no project or area first, then by area and project in sidebar order, each in Things' order. */
private fun byProject(items: List<TodoItem>, snapshot: Snapshot): List<Section> {
    val order = sidebarProjects(snapshot).flatMap { (area, projects) -> listOfNotNull(area?.uuid) + projects.map { it.uuid } }
        .withIndex().associate { (i, id) -> id to i }
    return items
        .groupBy { it.task.project ?: it.task.area }
        .toList()
        .sortedBy { (key, _) -> if (key == null) -1 else order[key] ?: Int.MAX_VALUE }
        .map { (key, group) ->
            val first = group.first().task
            val title = key?.let { first.projectTitle?.takeIf { first.project != null } ?: first.areaTitle }?.trim()
            Section(title?.ifEmpty { "Untitled" }, group.sortedWith(addedLast.thenBy { it.task.index ?: 0 }))
        }
}

/** Projects as in Things' sidebar: those in no area first, then each area with its projects. */
fun sidebarProjects(snapshot: Snapshot): List<Pair<Area?, List<Project>>> {
    val byArea = snapshot.projects.groupBy { it.area }
    val loose = byArea[null].orEmpty()
    return listOfNotNull(loose.takeIf { it.isNotEmpty() }?.let { null to it }) +
        snapshot.areas.mapNotNull { a -> byArea[a.uuid]?.takeIf { it.isNotEmpty() }?.let { a to it } }
}

/**
 * The project the tool opens to: the one chosen in Settings if it still
 * exists, else "Personal" in the "Trent" area, else the first in the sidebar.
 */
fun homeProject(snapshot: Snapshot?, chosen: String?): Project? {
    val projects = snapshot?.projects.orEmpty()
    projects.firstOrNull { it.uuid == chosen }?.let { return it }
    projects.firstOrNull { it.title.trim() == "Personal" && it.areaTitle?.trim() == "Trent" }?.let { return it }
    return snapshot?.let { sidebarProjects(it).firstOrNull()?.second?.firstOrNull() }
}

/** "Tomorrow", "Friday" (within a week), else "Mon, Nov 24". */
fun dayLabel(isoDate: String, today: LocalDate): String {
    val date = try {
        LocalDate.parse(isoDate)
    } catch (e: DateTimeParseException) {
        return isoDate
    }
    val days = Duration.between(today.atStartOfDay(), date.atStartOfDay()).toDays()
    return when {
        days == 0L -> "Today"
        days == 1L -> "Tomorrow"
        days in 2..6 -> date.format(DateTimeFormatter.ofPattern("EEEE", Locale.US))
        else -> date.format(DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US))
    }
}

/**
 * Small text under a to-do's title: its project (in lists that mix projects), when it's
 * scheduled (unless [list] already says), whether it repeats, its checklist and deadline.
 */
fun detailLine(item: TodoItem, today: LocalDate = LocalDate.now(), list: ThingsList? = null): String? {
    val t = item.task
    val parts = mutableListOf<String>()
    if (list == ThingsList.TODAY || list == ThingsList.UPCOMING || list == ThingsList.INBOX) {
        (t.projectTitle ?: t.areaTitle)?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += it }
    }
    when (t.list) {
        "today" -> if (list != ThingsList.TODAY) parts += if (t.evening) "This Evening" else "Today"
        "upcoming" -> if (list != ThingsList.UPCOMING) t.startDate?.let { parts += dayLabel(it, today) }
        "someday" -> if (list != ThingsList.SOMEDAY) parts += "Someday"
    }
    parts += t.tags.map { it.trim() }.filter { it.isNotEmpty() }
    if (t.repeating) parts += "repeats"
    if (t.checklist.isNotEmpty()) parts += "${t.checklist.count { it.done }}/${t.checklist.size}"
    t.deadline?.let { d ->
        val day = dayLabel(d, today)
        parts += "due " + if (day == "Today" || day == "Tomorrow") day.lowercase() else day
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/**
 * What a list screen shows: open to-dos, plus ones completed on this screen
 * ([kept], by key, as they looked when tapped), which stay in place, checked,
 * until the screen is left. Kept ones the overlay no longer has (the Mac
 * applied the completion) still show, as done.
 */
fun visibleItems(
    items: List<TodoItem>,
    kept: Map<String, TodoItem>,
    canonical: (String) -> String = { it },
): List<TodoItem> {
    // A to-do tapped while it was "op:<id>" may since have its Things id.
    val kept = kept.values.associate { canonical(it.key) to it.copy(key = canonical(it.key)) }
    val present = items.mapTo(HashSet()) { it.key }
    val shown = items.filter { !it.done || it.key in kept }
    val gone = kept.values.filter { it.key !in present }.map { it.copy(done = true) }
    return shown + gone
}

/** Quiet status for the bottom of a list, or null when everything is fine. */
fun statusLine(view: SyncView): String? {
    val waiting = view.overlaid.waiting
    val changes = if (waiting == 1) "1 change waiting" else "$waiting changes waiting"
    return when (view.problem) {
        SyncProblem.OFFLINE -> if (waiting > 0) "Offline · $changes" else "Offline"
        SyncProblem.UNAUTHORIZED, SyncProblem.OTHER, SyncProblem.NOT_CONFIGURED -> view.problemMessage ?: "Couldn't sync."
        null -> if (waiting > 0) changes else null
    }
}

/** What Settings shows: what sync is doing now, or how it last went. */
fun settingsStatus(view: SyncView, download: com.trentcowden.things.cloud.Download?): String? = when {
    download != null -> "Downloading your Things… ${download.percent}%"
    view.syncing -> "Syncing…"
    view.problem == SyncProblem.NOT_CONFIGURED -> null
    else -> statusLine(view) ?: "Up to date"
}

/** [statusLine], only when sync is failing: the list screen shows this; the menu shows the rest. */
fun problemLine(view: SyncView): String? = if (view.problem == null) null else statusLine(view)

fun formatAge(age: Duration): String = when {
    age < Duration.ofHours(1) -> "${age.toMinutes().coerceAtLeast(1)} min"
    age < Duration.ofHours(48) -> "${age.toHours()} h"
    else -> "${age.toDays()} days"
}
