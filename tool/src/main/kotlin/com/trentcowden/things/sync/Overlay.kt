package com.trentcowden.things.sync

import com.trentcowden.things.cloud.Ids
import com.trentcowden.things.model.Change
import com.trentcowden.things.model.ChecklistItem
import com.trentcowden.things.model.Heading
import com.trentcowden.things.model.MoveTarget
import com.trentcowden.things.model.Ordering
import com.trentcowden.things.model.Snapshot
import com.trentcowden.things.model.Tag
import com.trentcowden.things.model.Task
import com.trentcowden.things.storage.LocalQueue
import java.time.LocalDate

/** A to-do as the tool shows it: the account's, with the phone's changes applied. */
data class TodoItem(
    /** Its Things id (also for one added here and not sent yet: see [Change]). */
    val key: String,
    val task: Task,
    /** Completed here; not yet in a fetched state. */
    val done: Boolean = false,
    /** Added here and not in a fetched state yet: shown last, and not moved, until Things has it. */
    val added: Boolean = false,
)

/** A change Things refused, shown so nothing vanishes silently. */
data class Failure(val id: String, val description: String, val error: String)

data class Overlaid(
    val items: List<TodoItem>,
    /** Every open project's headings, with the phone's changes. */
    val headings: List<Heading> = emptyList(),
    /** Every tag, in order, with the phone's changes. */
    val tags: List<Tag> = emptyList(),
    val failures: List<Failure> = emptyList(),
    /** Changes not yet sent. */
    val waiting: Int = 0,
)

/**
 * Where checklist item [uuid] is in [list]: by uuid, else (Things gives every item a
 * different one when its checklist is rewritten) the item titled [title] nearest [index].
 */
fun findChecklistItem(list: List<ChecklistItem>, uuid: String?, title: String?, index: Int?): Int {
    list.indexOfFirst { it.uuid == uuid }.takeIf { it >= 0 }?.let { return it }
    return list.indices.filter { list[it].title == title }.minByOrNull { kotlin.math.abs(it - (index ?: 0)) } ?: -1
}

/** Room left after the last heading (or tag) for a new one; Writes uses the same. */
private const val GAP = 512

/** The heading just above [h] in its project (by position), or null if it's the first: where its to-dos go when it's deleted. */
fun headingAbove(headings: Collection<Heading>, h: Heading): Heading? =
    headings.filter { it.project == h.project && it.uuid != h.uuid && compareValuesBy(it, h, { x -> x.index }, { x -> x.uuid }) < 0 }
        .maxWithOrNull(compareBy({ it.index }, { it.uuid }))

/** Sorts after everything Things has ordered, in the order they were added. */
private const val ADDED_ORDER = 1_000_000

/** [t] rescheduled as [whenValue] (today | tomorrow | evening | anytime | someday | YYYY-MM-DD), as Things would. */
internal fun rescheduled(t: Task, whenValue: String, today: LocalDate): Task {
    fun on(date: LocalDate) =
        if (date <= today) t.copy(list = "today", startDate = today.toString(), evening = false)
        else t.copy(list = "upcoming", startDate = date.toString(), evening = false)
    return when (whenValue) {
        "today" -> on(today)
        "evening" -> on(today).copy(evening = true)
        "tomorrow" -> on(today.plusDays(1))
        "anytime" -> t.copy(list = "anytime", startDate = null, evening = false)
        "someday" -> t.copy(list = "someday", startDate = null, evening = false)
        else -> runCatching { on(LocalDate.parse(whenValue)) }.getOrDefault(t)
    }
}

/**
 * [t] moved to project or area [to] (titled [title]), or the Inbox ([Change.INBOX]), as Things
 * does: out from under any heading; from the Inbox, to Anytime; to the Inbox, unscheduled.
 */
internal fun movedTo(t: Task, to: String, title: String?, isArea: Boolean): Task {
    val moved = t.copy(heading = null, headingTitle = null, headingIndex = null, project = null, projectTitle = null, area = null, areaTitle = null)
    return when {
        to == Change.INBOX -> moved.copy(list = "inbox", startDate = null, evening = false)
        isArea -> moved.copy(area = to, areaTitle = title, list = if (t.list == "inbox") "anytime" else t.list)
        else -> moved.copy(project = to, projectTitle = title, list = if (t.list == "inbox") "anytime" else t.list)
    }
}

/**
 * [t] with deadline [deadline] (YYYY-MM-DD or null). Things shows a to-do in Today from its
 * deadline on, so one due by today moves there; removing that deadline moves it back.
 */
internal fun withDeadline(t: Task, deadline: String?, today: LocalDate): Task {
    val due = deadline?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    return when {
        due != null && due <= today && t.list in setOf("anytime", "someday", "upcoming") -> t.copy(deadline = deadline, list = "today")
        due == null && t.list == "today" && t.startDate == null -> t.copy(deadline = null, list = "anytime")
        else -> t.copy(deadline = deadline)
    }
}

/** The account as fetched ([snapshot]) with every queued change applied, plus refused changes and the waiting count. */
fun overlay(snapshot: Snapshot?, queue: LocalQueue, today: LocalDate = LocalDate.now()): Overlaid {
    val items = LinkedHashMap<String, TodoItem>()
    snapshot?.tasks?.forEach { items[it.uuid] = TodoItem(it.uuid, it) }
    val projectTitles = snapshot?.projects?.associate { it.uuid to it.title }.orEmpty()
    val areaTitles = snapshot?.areas?.associate { it.uuid to it.title }.orEmpty()
    val headings = LinkedHashMap<String, Heading>().apply { snapshot?.headings?.forEach { put(it.uuid, it) } }
    val tags = LinkedHashMap<String, Tag>().apply { snapshot?.tags?.forEach { put(it.uuid, it) } }

    /** Applies [edit] to to-do [key], if it's shown. */
    fun edit(key: String, edit: (TodoItem) -> TodoItem) {
        items[key]?.let { items[key] = edit(it) }
    }

    fun editTask(key: String, edit: (Task) -> Task) = edit(key) { it.copy(task = edit(it.task)) }

    var added = 0
    for (op in queue.ops) {
        if (op.failed) continue
        when (val c = op.change) {
            is Change.Add -> {
                val key = Ids.forOp(op.id)
                if (key in items) continue // the account has it now
                val inArea = c.list != null && c.list in areaTitles
                items[key] = TodoItem(
                    key = key,
                    task = Task(
                        uuid = key,
                        title = c.title,
                        list = when {
                            c.today -> "today"
                            c.list != null -> "anytime"
                            else -> "inbox"
                        },
                        order = ADDED_ORDER + added++,
                        project = c.list.takeIf { !inArea },
                        projectTitle = c.list.takeIf { !inArea }?.let { c.listTitle ?: projectTitles[it] },
                        area = c.list.takeIf { inArea },
                        areaTitle = c.list?.let { areaTitles[it] },
                    ),
                    added = true,
                )
            }
            is Change.Complete -> edit(c.task) { it.copy(done = true) }
            is Change.Reopen -> when {
                c.task in items -> edit(c.task) { it.copy(done = false) }
                // Completed in Things already and gone from the account: show the copy.
                c.copy != null -> items[c.task] = TodoItem(c.task, c.copy)
            }
            is Change.Edit -> editTask(c.task) { t0 ->
                var t = t0
                c.title?.let { t = t.copy(title = it) }
                c.notes?.let { t = t.copy(notes = it) }
                c.whenValue?.let { t = rescheduled(t, it, today) }
                c.deadline?.let { t = withDeadline(t, it.ifEmpty { null }, today) }
                c.tags?.let { ids -> t = t.copy(tagIds = ids.filter { it in tags }) }
                c.moveTo?.let { to -> t = movedTo(t, to, c.moveToTitle ?: projectTitles[to] ?: areaTitles[to], isArea = to in areaTitles) }
                c.reminder?.let { r -> t = t.copy(reminder = r.takeIf { it != Change.NO_REMINDER && t.startDate != null }) }
                // Losing its date loses its reminder, as in Things.
                if (t.startDate == null) t = t.copy(reminder = null)
                t
            }
            is Change.Trash -> items.remove(c.task)
            is Change.Reorder -> {
                if (c.section != null && c.task != null) {
                    editTask(c.task) { t ->
                        if (c.ordering == Ordering.TODAY) {
                            rescheduled(t, if (c.section == MoveTarget.EVENING) "evening" else "today", today)
                        } else {
                            val h = headings[c.section]
                            t.copy(heading = h?.uuid, headingTitle = h?.title, headingIndex = h?.index)
                        }
                    }
                }
                c.positions.forEach { (key, position) ->
                    headings[key]?.let { headings[key] = it.copy(index = position) }
                    editTask(key) { t -> if (c.ordering == Ordering.TODAY) t.copy(order = position) else t.copy(index = position) }
                }
            }
            is Change.Tick -> editTask(c.task) { t ->
                val i = findChecklistItem(t.checklist, c.item, c.itemTitle, c.itemIndex)
                if (i < 0) t else t.copy(checklist = t.checklist.toMutableList().also { it[i] = it[i].copy(done = c.done) })
            }
            // Named by its op's id until a fetched state has it under its Things id.
            is Change.AddChecklistItem -> editTask(c.task) { t -> t.copy(checklist = t.checklist + ChecklistItem(Ids.forOp(op.id), c.title)) }
            is Change.RenameChecklistItem -> editTask(c.task) { t ->
                val i = findChecklistItem(t.checklist, c.item, c.itemTitle, c.itemIndex)
                if (i < 0) t else t.copy(checklist = t.checklist.toMutableList().also { it[i] = it[i].copy(title = c.title) })
            }
            is Change.DeleteChecklistItem -> editTask(c.task) { t ->
                val i = findChecklistItem(t.checklist, c.item, c.itemTitle, c.itemIndex)
                if (i < 0) t else t.copy(checklist = t.checklist.toMutableList().also { it.removeAt(i) })
            }
            is Change.AddHeading -> {
                val id = Ids.forOp(op.id)
                if (id !in headings) {
                    val last = headings.values.filter { it.project == c.project }.maxOfOrNull { it.index }
                    headings[id] = Heading(id, c.title, c.project, (last ?: 0) + GAP)
                }
            }
            is Change.RenameHeading -> headings[c.heading]?.let { headings[c.heading] = it.copy(title = c.title) }
            is Change.DeleteHeading -> {
                val h = headings.remove(c.heading) ?: continue
                // Its to-dos go to the heading above, or out from under any, as Things does.
                val above = headingAbove(headings.values, h)
                items.replaceAll { _, item ->
                    if (item.task.heading != h.uuid) item
                    else item.copy(task = item.task.copy(heading = above?.uuid, headingTitle = above?.title, headingIndex = above?.index))
                }
            }
            is Change.AddTag -> Ids.forOp(op.id).let { id ->
                if (id !in tags) tags[id] = Tag(id, c.title, null, (tags.values.maxOfOrNull { it.index } ?: 0) + GAP)
            }
            is Change.RenameTag -> tags[c.tag]?.let { tags[c.tag] = it.copy(title = c.title) }
            is Change.DeleteTag -> {
                tags.remove(c.tag)
                items.replaceAll { _, item ->
                    if (c.tag !in item.task.tagIds) item else item.copy(task = item.task.copy(tagIds = item.task.tagIds - c.tag))
                }
            }
        }
    }

    // Tag titles as they now stand (renamed, deleted, added).
    items.replaceAll { _, item -> item.copy(task = item.task.copy(tags = item.task.tagIds.mapNotNull { tags[it]?.title })) }

    val failures = queue.ops.filter { it.failed }.map { op ->
        Failure(op.id, describe(op.change, items, headings, tags, snapshot), op.error.orEmpty())
    }
    return Overlaid(
        items = items.values.toList(),
        headings = headings.values.toList(),
        tags = tags.values.toList(),
        failures = failures,
        waiting = queue.ops.count { !it.sent && !it.failed },
    )
}

/** What a refused change was, for Problems: "Complete “Buy milk”". */
private fun describe(c: Change, items: Map<String, TodoItem>, headings: Map<String, Heading>, tags: Map<String, Tag>, snapshot: Snapshot?): String {
    fun todo(key: String?) = key?.let { k -> (items[k]?.task ?: snapshot?.tasks?.firstOrNull { it.uuid == k })?.title }
    fun heading(id: String) = headings[id]?.title ?: snapshot?.headings?.firstOrNull { it.uuid == id }?.title
    fun tag(id: String) = tags[id]?.title ?: snapshot?.tags?.firstOrNull { it.uuid == id }?.title
    val (what, title) = when (c) {
        is Change.Add -> "Add" to c.title
        is Change.Complete -> "Complete" to (c.copy?.title ?: todo(c.task))
        is Change.Reopen -> "Reopen" to (c.copy?.title ?: todo(c.task))
        is Change.Edit -> "Edit" to todo(c.task)
        is Change.Trash -> "Delete" to todo(c.task)
        is Change.Reorder -> "Move" to todo(c.task ?: c.positions.keys.firstOrNull())
        is Change.Tick -> (if (c.done) "Tick" else "Untick") to c.itemTitle
        is Change.AddChecklistItem -> "Add checklist item" to c.title
        is Change.RenameChecklistItem -> "Rename checklist item" to c.itemTitle
        is Change.DeleteChecklistItem -> "Delete checklist item" to c.itemTitle
        is Change.AddHeading -> "Add heading" to c.title
        is Change.RenameHeading -> "Rename heading" to heading(c.heading)
        is Change.DeleteHeading -> "Delete heading" to heading(c.heading)
        is Change.AddTag -> "Add tag" to c.title
        is Change.RenameTag -> "Rename tag" to tag(c.tag)
        is Change.DeleteTag -> "Delete tag" to tag(c.tag)
    }
    return if (title.isNullOrBlank()) "$what a to-do" else "$what “$title”"
}
