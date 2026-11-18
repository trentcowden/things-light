package com.trentcowden.things.sync

import com.trentcowden.things.api.ChecklistAction
import com.trentcowden.things.api.ChecklistItem
import com.trentcowden.things.api.Heading
import com.trentcowden.things.api.HeadingAction
import com.trentcowden.things.api.Tag
import com.trentcowden.things.api.TagAction
import com.trentcowden.things.cloud.Ids
import com.trentcowden.things.api.OpKind
import com.trentcowden.things.api.MoveTarget
import com.trentcowden.things.api.OpStatus
import com.trentcowden.things.api.Ordering
import com.trentcowden.things.api.RelayState
import com.trentcowden.things.api.Task
import com.trentcowden.things.storage.LocalQueue
import java.time.LocalDate

/** A to-do as the tool shows it: the snapshot with the phone's changes applied. */
data class TodoItem(
    /** Things uuid, or "op:<id>" for one added here that hasn't synced yet. */
    val key: String,
    val task: Task,
    /** Completed here; not yet in a fetched state. */
    val done: Boolean = false,
    /** Added or reopened here, not in a fetched state yet. */
    val waiting: Boolean = false,
)

/** A change Things Cloud refused, shown so nothing vanishes silently. */
data class Failure(val id: String, val description: String, val error: String)

data class Overlaid(
    val items: List<TodoItem>,
    /** Every open project's headings, with the phone's changes. */
    val headings: List<Heading> = emptyList(),
    /** Every tag, in order, with the phone's changes. */
    val tags: List<Tag> = emptyList(),
    /** "op:<add id>" → the Things uuid it became, where known. */
    val aliases: Map<String, String> = emptyMap(),
    val failures: List<Failure>,
    /** Changes not yet applied in Things (unsent or pending). */
    val waiting: Int,
)

/** [key] as the overlay names it: "op:<add id>" becomes the Things uuid once known. */
fun Overlaid.canonical(key: String): String = aliases[key] ?: key

/** Every known "op:<add id>" → Things uuid, from the queue's aliases and any op that reports one. */
fun aliasesOf(state: RelayState?, queue: LocalQueue): Map<String, String> {
    val out = HashMap<String, String>()
    queue.aliases.forEach { (id, uuid) -> out["op:$id"] = uuid }
    state?.ops?.forEach { if (it.kind == OpKind.ADD && it.thingsId != null) out["op:${it.id}"] = it.thingsId }
    queue.ops.forEach { if (it.kind == OpKind.ADD && it.thingsId != null) out["op:${it.id}"] = it.thingsId }
    return out
}

/** Where an op stands, merged from the local queue and the relay. */
internal enum class Stage { UNSENT, PENDING, APPLIED, SKIPPED, FAILED }

/** One op as the overlay sees it, from the phone's queue or (if it isn't there) the relay. */
internal data class EffectiveOp(
    val id: String,
    val kind: String,
    val stage: Stage,
    val title: String? = null,
    val whenValue: String? = null,
    val listId: String? = null,
    val listTitle: String? = null,
    val task: String? = null,
    val taskCopy: Task? = null,
    val notes: String? = null,
    val thingsId: String? = null,
    val error: String? = null,
    val item: String? = null,
    val itemTitle: String? = null,
    val itemIndex: Int? = null,
    val done: Boolean? = null,
    val action: String? = null,
    val deadline: String? = null,
    val tags: List<String>? = null,
    val positions: Map<String, Int>? = null,
    val ordering: String? = null,
    val section: String? = null,
) {
    /** Still changes what's shown: not failed, skipped or undone. */
    val active get() = stage == Stage.UNSENT || stage == Stage.PENDING || stage == Stage.APPLIED
}

private fun stageOf(status: String) = when (status) {
    OpStatus.APPLIED -> Stage.APPLIED
    OpStatus.SKIPPED -> Stage.SKIPPED
    OpStatus.FAILED -> Stage.FAILED
    else -> Stage.PENDING
}

/**
 * Every op that may affect what's shown, oldest first: ops only the relay knows
 * (e.g. made before the phone's queue was cleared), then the phone's own. The
 * phone's copy wins for ops in both, since it knows about undos the relay
 * hasn't heard of yet.
 */
internal fun effectiveOps(state: RelayState?, queue: LocalQueue): List<EffectiveOp> {
    val localIds = queue.ops.mapTo(HashSet()) { it.id }
    val remote = state?.ops.orEmpty()
        .filter { it.id !in localIds && it.id !in queue.ignored }
        .map {
            EffectiveOp(
                id = it.id, kind = it.kind, stage = stageOf(it.status), title = it.title,
                whenValue = it.whenValue, listId = it.listId, task = it.task, notes = it.notes,
                thingsId = it.thingsId, error = it.error,
                item = it.item, itemTitle = it.itemTitle, itemIndex = it.itemIndex, done = it.done, action = it.action,
                deadline = it.deadline,
            )
        }
    val local = queue.ops.filter { !it.cancelled }.map {
        EffectiveOp(
            id = it.id, kind = it.kind,
            stage = if (it.sent) stageOf(it.status) else if (it.rejected) Stage.FAILED else Stage.UNSENT,
            title = it.title, whenValue = it.whenValue, listId = it.listId, listTitle = it.listTitle,
            task = it.task, taskCopy = it.taskCopy, notes = it.notes, thingsId = it.thingsId, error = it.error,
            item = it.item, itemTitle = it.itemTitle, itemIndex = it.itemIndex, done = it.done, action = it.action,
            deadline = it.deadline, tags = it.tags, positions = it.positions, ordering = it.ordering, section = it.section,
        )
    }
    return remote + local
}

/**
 * Where checklist item [uuid] is in [list]: by uuid, else (Things gives every item a
 * different one when its checklist is rewritten) the item titled [title] nearest [index].
 */
fun findChecklistItem(list: List<ChecklistItem>, uuid: String?, title: String?, index: Int?): Int {
    list.indexOfFirst { it.uuid == uuid }.takeIf { it >= 0 }?.let { return it }
    return list.indices.filter { list[it].title == title }.minByOrNull { kotlin.math.abs(it - (index ?: 0)) } ?: -1
}

/** Room left below the last heading for a new one. */
private const val HEADING_GAP = 512

/** The heading just above [h] in its project (by position), or null if it's the first: where its to-dos go when it's deleted. */
fun headingAbove(headings: Collection<Heading>, h: Heading): Heading? =
    headings.filter { it.project == h.project && it.uuid != h.uuid && (it.index to it.uuid) < (h.index to h.uuid) }
        .maxWithOrNull(compareBy({ it.index }, { it.uuid }))

private operator fun Pair<Int, String>.compareTo(other: Pair<Int, String>) = compareValuesBy(this, other, { it.first }, { it.second })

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
 * [t] moved to project or area [to] (titled [title]), or the Inbox ([OpKind.INBOX]), as Things
 * does: out from under any heading; from the Inbox, to Anytime; to the Inbox, unscheduled.
 */
internal fun movedTo(t: Task, to: String, title: String?, isArea: Boolean): Task {
    val moved = t.copy(heading = null, headingTitle = null, headingIndex = null, project = null, projectTitle = null, area = null, areaTitle = null)
    return when {
        to == OpKind.INBOX -> moved.copy(list = "inbox", startDate = null, evening = false)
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

/** The snapshot with every active op applied, plus failures and the waiting count. */
fun overlay(state: RelayState?, queue: LocalQueue, today: LocalDate = LocalDate.now()): Overlaid {
    val ops = effectiveOps(state, queue)
    val snapshot = state?.snapshot
    val items = LinkedHashMap<String, TodoItem>()
    snapshot?.tasks?.forEach { items[it.uuid] = TodoItem(it.uuid, it) }
    val projectTitles = snapshot?.projects?.associate { it.uuid to it.title }.orEmpty()
    val areaTitles = snapshot?.areas?.associate { it.uuid to it.title }.orEmpty()
    val headings = LinkedHashMap<String, Heading>().apply { snapshot?.headings?.forEach { put(it.uuid, it) } }
    val tags = LinkedHashMap<String, Tag>().apply { snapshot?.tagList?.forEach { put(it.uuid, it) } }

    // "op:<add id>" → the key that to-do is shown under.
    val aliases = aliasesOf(state, queue)
    fun resolve(task: String?): String? = task?.let { aliases[it] ?: it }

    var added = 0
    for (op in ops) {
        if (!op.active) continue
        when (op.kind) {
            OpKind.ADD -> {
                val key = resolve("op:${op.id}")!!
                if (key in items) continue // the snapshot has it now
                val list = when {
                    op.whenValue == "today" || op.whenValue == "evening" -> "today"
                    op.listId != null -> "anytime"
                    else -> "inbox"
                }
                items[key] = TodoItem(
                    key = key,
                    task = Task(
                        uuid = key,
                        title = op.title.orEmpty(),
                        list = list,
                        order = ADDED_ORDER + added++,
                        evening = op.whenValue == "evening",
                        // list_id is a project or an area.
                        project = op.listId?.takeIf { it !in areaTitles },
                        projectTitle = op.listId?.takeIf { it !in areaTitles }?.let { op.listTitle ?: projectTitles[it] },
                        area = op.listId?.takeIf { it in areaTitles },
                        areaTitle = op.listId?.let { areaTitles[it] },
                    ),
                    waiting = true,
                )
            }
            OpKind.TAG -> when (op.action) {
                TagAction.ADD -> Ids.forOp(op.id).let { id ->
                    if (id !in tags) tags[id] = Tag(id, op.title.orEmpty(), null, (tags.values.maxOfOrNull { it.index } ?: 0) + 512)
                }
                TagAction.RENAME -> op.item?.let { id -> tags[id]?.let { tags[id] = it.copy(title = op.title.orEmpty()) } }
                TagAction.DELETE -> op.item?.let { id ->
                    tags.remove(id)
                    items.replaceAll { _, item ->
                        if (id !in item.task.tagIds) item else item.copy(task = item.task.copy(tagIds = item.task.tagIds - id))
                    }
                }
            }
            OpKind.TRASH -> {
                val key = resolve(op.task) ?: continue
                items.remove(key)
            }
            OpKind.COMPLETE -> {
                val key = resolve(op.task) ?: continue
                items[key]?.let { items[key] = it.copy(done = true) }
            }
            OpKind.UPDATE -> {
                val key = resolve(op.task) ?: continue
                val existing = items[key] ?: continue
                var t = existing.task
                op.title?.let { t = t.copy(title = it) }
                op.notes?.let { t = t.copy(notes = it) }
                op.whenValue?.let { t = rescheduled(t, it, today) }
                op.deadline?.let { t = withDeadline(t, it.ifEmpty { null }, today) }
                op.tags?.let { ids -> t = t.copy(tagIds = ids.filter { it in tags }) }
                op.listId?.let { to ->
                    t = movedTo(t, to, op.listTitle ?: projectTitles[to] ?: areaTitles[to], isArea = to in areaTitles)
                }
                items[key] = existing.copy(task = t)
            }
            OpKind.CHECK -> {
                val key = resolve(op.task) ?: continue
                val existing = items[key] ?: continue
                val list = existing.task.checklist
                val i = findChecklistItem(list, op.item, op.itemTitle, op.itemIndex)
                if (i < 0 || op.done == null) continue
                val ticked = list.toMutableList().also { it[i] = it[i].copy(done = op.done) }
                items[key] = existing.copy(task = existing.task.copy(checklist = ticked))
            }
            OpKind.CHECKLIST -> {
                val key = resolve(op.task) ?: continue
                val existing = items[key] ?: continue
                val list = existing.task.checklist.toMutableList()
                if (op.action == ChecklistAction.ADD) {
                    // Named "op:<id>" until a fetched state has it.
                    list += ChecklistItem("op:${op.id}", op.title.orEmpty())
                } else {
                    val i = findChecklistItem(list, op.item, op.itemTitle, op.itemIndex)
                    if (i < 0) continue
                    when (op.action) {
                        ChecklistAction.RENAME -> list[i] = list[i].copy(title = op.title.orEmpty())
                        ChecklistAction.DELETE -> list.removeAt(i)
                    }
                }
                items[key] = existing.copy(task = existing.task.copy(checklist = list))
            }
            OpKind.MOVE -> {
                val key = resolve(op.task)
                val existing = key?.let { items[it] }
                if (op.section != null && existing != null) {
                    val t = existing.task
                    items[key] = existing.copy(
                        task = if (op.ordering == Ordering.TODAY) {
                            rescheduled(t, if (op.section == MoveTarget.EVENING) "evening" else "today", today)
                        } else {
                            val h = headings[op.section]
                            t.copy(heading = h?.uuid, headingTitle = h?.title, headingIndex = h?.index)
                        },
                    )
                }
                op.positions?.forEach { (ref, position) ->
                val key = resolve(ref) ?: return@forEach
                headings[key]?.let { h -> headings[key] = h.copy(index = position); return@forEach }
                val existing = items[key] ?: return@forEach
                items[key] = existing.copy(
                    task = if (op.ordering == Ordering.TODAY) existing.task.copy(order = position)
                    else existing.task.copy(index = position),
                )
            }
            }
            OpKind.HEADING -> when (op.action) {
                HeadingAction.ADD -> {
                    val id = Ids.forOp(op.id)
                    val project = op.listId ?: continue
                    if (id !in headings) {
                        val last = headings.values.filter { it.project == project }.maxOfOrNull { it.index }
                        headings[id] = Heading(id, op.title.orEmpty(), project, (last ?: 0) + HEADING_GAP)
                    }
                }
                HeadingAction.RENAME -> op.item?.let { h -> headings[h]?.let { headings[h] = it.copy(title = op.title.orEmpty()) } }
                HeadingAction.DELETE -> {
                    val h = op.item?.let { headings.remove(it) } ?: continue
                    // Its to-dos go to the heading above, or out from under any, as Things does.
                    val above = headingAbove(headings.values, h)
                    items.replaceAll { _, item ->
                        if (item.task.heading != h.uuid) item
                        else item.copy(task = item.task.copy(heading = above?.uuid, headingTitle = above?.title, headingIndex = above?.index))
                    }
                }
            }
            OpKind.UNCOMPLETE -> {
                val key = resolve(op.task) ?: continue
                val existing = items[key]
                when {
                    existing != null -> items[key] = existing.copy(done = false)
                    // Completed in Things already and gone from the snapshot: show the copy.
                    op.taskCopy != null -> items[key] = TodoItem(key, op.taskCopy, waiting = true)
                }
            }
        }
    }

    val titles = ops.filter { it.kind == OpKind.ADD }.associate { resolve("op:${it.id}") to it.title }
    fun titleOf(op: EffectiveOp): String? {
        val key = resolve(op.task)
        return op.taskCopy?.title ?: items[key]?.task?.title ?: titles[key]
    }
    val failures = ops.filter { it.stage == Stage.FAILED }.map { op ->
        val what = when (op.kind) {
            OpKind.ADD -> "Add"
            OpKind.COMPLETE -> "Complete"
            OpKind.UNCOMPLETE -> "Reopen"
            OpKind.UPDATE -> "Edit"
            OpKind.MOVE -> "Move"
            OpKind.TRASH -> "Delete"
            OpKind.TAG -> when (op.action) {
                TagAction.ADD -> "Add tag"
                TagAction.RENAME -> "Rename tag"
                else -> "Delete tag"
            }
            OpKind.HEADING -> when (op.action) {
                HeadingAction.ADD -> "Add heading"
                HeadingAction.RENAME -> "Rename heading"
                else -> "Delete heading"
            }
            OpKind.CHECK -> if (op.done == false) "Untick" else "Tick"
            OpKind.CHECKLIST -> when (op.action) {
                ChecklistAction.ADD -> "Add checklist item"
                ChecklistAction.RENAME -> "Rename checklist item"
                else -> "Delete checklist item"
            }
            else -> op.kind
        }
        val title = when (op.kind) {
            OpKind.ADD -> op.title
            OpKind.TAG -> op.title ?: op.item?.let { tags[it]?.title ?: snapshot?.tagList?.firstOrNull { t -> t.uuid == it }?.title }
            OpKind.HEADING -> op.title ?: op.item?.let { headings[it]?.title ?: snapshot?.headings?.firstOrNull { h -> h.uuid == it }?.title }
            OpKind.CHECK -> op.itemTitle
            OpKind.CHECKLIST -> if (op.action == ChecklistAction.ADD) op.title else op.itemTitle
            else -> titleOf(op)
        }
        Failure(op.id, if (title.isNullOrBlank()) "$what a to-do" else "$what “$title”", op.error ?: "Unknown error")
    }

    // Undos not yet sent count too.
    val waiting = ops.count { it.stage == Stage.UNSENT || it.stage == Stage.PENDING } +
        queue.ops.count { it.cancelled }
    // Tag titles as they now stand (renames, deletes, added ones). Snapshots from before tag ids keep their titles.
    items.replaceAll { _, item ->
        val t = item.task
        if (t.tagIds.isEmpty() && t.tags.isNotEmpty() && snapshot?.tagList.isNullOrEmpty()) item
        else item.copy(task = t.copy(tags = t.tagIds.mapNotNull { tags[it]?.title }))
    }
    return Overlaid(items.values.toList(), headings.values.toList(), tags.values.toList(), aliases, failures, waiting)
}
