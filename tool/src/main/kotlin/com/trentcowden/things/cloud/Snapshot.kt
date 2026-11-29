package com.trentcowden.things.cloud

import com.trentcowden.things.model.Area
import com.trentcowden.things.model.ChecklistItem
import com.trentcowden.things.model.Heading
import com.trentcowden.things.model.Tag
import com.trentcowden.things.model.Project
import com.trentcowden.things.model.Snapshot
import com.trentcowden.things.model.Task
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

// Reading fields as Things Cloud writes them.
internal fun CloudObject.int(key: String): Int = (fields[key] as? JsonPrimitive)?.intOrNull
    ?: (fields[key] as? JsonPrimitive)?.doubleOrNull?.toInt() ?: 0
internal fun CloudObject.bool(key: String): Boolean = (fields[key] as? JsonPrimitive)?.let { it.booleanOrNull ?: (it.intOrNull == 1) } ?: false
internal fun CloudObject.text(key: String): String = (fields[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun CloudObject.ids(key: String): List<String> =
    (fields[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
internal fun CloudObject.first(key: String): String? = ids(key).firstOrNull()
internal fun CloudObject.has(key: String): Boolean = fields[key].let { it != null && it !is kotlinx.serialization.json.JsonNull }

/** A day field (seconds since 1970 at 00:00 UTC on that date) as a date, or null. */
internal fun CloudObject.day(key: String): LocalDate? = (fields[key] as? JsonPrimitive)?.doubleOrNull
    ?.let { Instant.ofEpochSecond(it.toLong()).atOffset(ZoneOffset.UTC).toLocalDate() }

/** Things stores a day as that calendar date at 00:00 UTC. */
fun dayEpoch(date: LocalDate): Long = date.atStartOfDay().toEpochSecond(ZoneOffset.UTC)

internal const val TYPE_TODO = 0
internal const val TYPE_PROJECT = 1
internal const val TYPE_HEADING = 2

/** Open: not done, cancelled or trashed. */
internal fun CloudObject.open() = int("ss") == 0 && !bool("tr")

/** Which list a to-do is in, its start date and whether it's in This Evening, as Things decides. */
internal data class Schedule(val list: String, val startDate: LocalDate?, val evening: Boolean)

internal fun schedule(o: CloudObject, today: LocalDate): Schedule {
    if (o.has("rr")) {
        // A repeating to-do's template: shown under Upcoming on the next date it's due.
        return Schedule("upcoming", o.day("tir"), false)
    }
    val start = o.day("sr")
    // The day it shows in Today: its start date, or its deadline if that comes first.
    val inToday = o.day("tir")?.let { it <= today } == true
    val list = when {
        o.int("st") == 0 -> "inbox"
        start != null && start <= today || inToday -> "today"
        start != null -> "upcoming"
        o.int("st") == 1 -> "anytime"
        else -> "someday"
    }
    return Schedule(list, start, o.int("sb") == 1)
}

/** What the screens show, from the account's objects: open to-dos, projects, headings, areas and tags. */
fun buildSnapshot(objects: Map<String, CloudObject>, today: LocalDate, generatedAt: Instant = Instant.now()): Snapshot {
    val tasks = objects.filterValues { it.kind == "Task" }
    val headings = tasks.filterValues { it.int("tp") == TYPE_HEADING }
    val areaTitles = objects.filterValues { it.kind == "Area" }.mapValues { it.value.text("tt") }
    val tagTitles = objects.filterValues { it.kind == "Tag" }.mapValues { it.value.text("tt") }
    fun live(id: String?) = id != null && tasks[id]?.open() == true

    // Checklists, in order, by to-do.
    val checklists = objects.entries
        .filter { it.value.kind == "ChecklistItem" }
        .sortedWith(compareBy({ it.value.int("ix") }, { it.key }))
        .groupBy({ it.value.first("ts") }, { ChecklistItem(it.key, it.value.text("tt"), it.value.int("ss") != 0) })

    val todos = tasks.mapNotNull { (id, o) ->
        if (o.int("tp") != TYPE_TODO || !o.open()) return@mapNotNull null
        val heading = o.first("agr")?.let { h -> headings[h]?.let { h to it } }
        val project = o.first("pr") ?: heading?.second?.first("pr")
        if (project != null && !live(project)) return@mapNotNull null // in a done or trashed project
        if (heading != null && heading.second.bool("tr")) return@mapNotNull null
        val s = schedule(o, today)
        Task(
            uuid = id,
            title = o.text("tt"),
            notes = o.note,
            list = s.list,
            order = if (s.list == "today") o.int("ti") else o.int("ix"),
            evening = s.evening,
            startDate = s.startDate?.toString(),
            deadline = o.day("dd")?.toString(),
            reminder = if (o.has("ato")) o.int("ato") else null,
            project = project,
            projectTitle = project?.let { tasks[it]?.text("tt") },
            area = o.first("ar"),
            areaTitle = o.first("ar")?.let { areaTitles[it] },
            heading = heading?.first,
            headingTitle = heading?.second?.text("tt"),
            tags = o.ids("tg").mapNotNull { tagTitles[it] },
            tagIds = o.ids("tg").filter { it in tagTitles },
            index = o.int("ix"),
            headingIndex = heading?.second?.int("ix"),
            repeating = o.has("rr"),
            checklist = checklists[id].orEmpty(),
        )
    }
    val projects = tasks.entries
        .filter { (_, o) -> o.int("tp") == TYPE_PROJECT && o.open() }
        .sortedWith(compareBy({ it.value.int("ix") }, { it.key }))
        .map { (id, o) ->
            Project(
                uuid = id,
                title = o.text("tt"),
                area = o.first("ar"),
                areaTitle = o.first("ar")?.let { areaTitles[it] },
                start = schedule(o, today).list,
            )
        }
    val headingList = headings.entries
        .filter { (_, o) -> o.open() && live(o.first("pr")) }
        .sortedWith(compareBy({ it.value.int("ix") }, { it.key }))
        .map { (id, o) -> Heading(id, o.text("tt"), o.first("pr")!!, o.int("ix")) }
    val areas = objects.entries
        .filter { it.value.kind == "Area" }
        .sortedWith(compareBy({ it.value.int("ix") }, { it.key }))
        .map { Area(it.key, it.value.text("tt")) }
    return Snapshot(
        generatedAt = generatedAt.toString(),
        tasks = todos,
        projects = projects,
        areas = areas,
        headings = headingList,
        tags = objects.entries
            .filter { it.value.kind == "Tag" }
            .sortedWith(compareBy({ it.value.int("ix") }, { it.key }))
            .map { (id, o) -> Tag(id, o.text("tt"), o.first("pn"), o.int("ix")) },
    )
}

internal fun JsonElement?.isNullOrJsonNull() = this == null || this is kotlinx.serialization.json.JsonNull
