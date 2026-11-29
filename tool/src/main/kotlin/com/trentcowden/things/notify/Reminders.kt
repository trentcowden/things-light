package com.trentcowden.things.notify

import com.trentcowden.things.sync.TodoItem
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** A to-do's Things reminder, as a Light alert: [id] is the to-do's, [at] when it goes off (epoch millis), [text] its project or area ("" if neither). */
@Serializable
data class Reminder(val id: String, val at: Long, val title: String, val text: String)

/** Reminders further off than this wait for a later sync to be scheduled. */
const val REMINDER_HORIZON_DAYS = 60L

/** At most this many are scheduled at once (the soonest). */
const val MAX_REMINDERS = 50

/**
 * The reminders the open to-dos ask for that are still to come: on the to-do's start date at its
 * reminder time, local time, as Things does. Repeating templates are left out: Things makes each
 * repeat as a to-do of its own, with its own reminder.
 */
fun plannedReminders(items: List<TodoItem>, now: Long, zone: ZoneId): List<Reminder> {
    val until = Instant.ofEpochMilli(now).atZone(zone).plusDays(REMINDER_HORIZON_DAYS).toInstant().toEpochMilli()
    return items.mapNotNull { item ->
        val t = item.task
        if (item.done || t.repeating) return@mapNotNull null
        val seconds = t.reminder ?: return@mapNotNull null
        val date = t.startDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return@mapNotNull null
        val at = date.atTime(LocalTime.ofSecondOfDay(seconds.mod(86_400).toLong())).atZone(zone).toInstant().toEpochMilli()
        if (at <= now || at > until) return@mapNotNull null
        Reminder(
            id = item.key,
            at = at,
            title = t.title.ifBlank { "New To-Do" },
            text = t.projectTitle ?: t.areaTitle.orEmpty(),
        )
    }.sortedBy { it.at }.take(MAX_REMINDERS)
}

/** What to do to the scheduled alerts: [cancel] first, then [schedule]; [record] is what's scheduled afterwards. */
data class ReminderPlan(val cancel: Set<String>, val schedule: List<Reminder>, val record: Map<String, Reminder>)

/**
 * Brings the scheduled alerts in line with [wanted] (from [plannedReminders]). [recorded]: what
 * was scheduled last time; [armed]: the alerts the SDK still holds (a delivered one stays until
 * it's dismissed); [open]: ids of the open to-dos.
 *
 * One that has gone off and isn't dismissed yet stays (it's being shown) unless its to-do is no
 * longer open, or its reminder moved to a time still to come.
 */
fun reconcileReminders(
    wanted: List<Reminder>,
    recorded: Map<String, Reminder>,
    armed: Set<String>,
    open: Set<String>,
    now: Long,
): ReminderPlan {
    val wantedById = wanted.associateBy { it.id }
    val cancel = mutableSetOf<String>()
    val record = mutableMapOf<String, Reminder>()
    for (r in recorded.values) {
        val goneOff = r.at <= now
        when {
            r.id !in armed -> Unit // dismissed (or never armed): forget it
            goneOff && r.id in open && r.id !in wantedById -> record[r.id] = r
            r.id in wantedById && !goneOff -> Unit // rescheduled below if it changed
            else -> cancel += r.id
        }
    }
    // Alerts the SDK holds that this doesn't know of (e.g. its record was lost).
    cancel += armed.filter { it !in recorded && it !in wantedById }
    val schedule = wanted.filter { recorded[it.id] != it || it.id !in armed || it.id in cancel }
    wanted.forEach { record[it.id] = it }
    return ReminderPlan(cancel, schedule, record)
}

/** Reminders that have gone off and haven't been dismissed: what the tool shows, oldest first. */
fun dueReminders(recorded: Map<String, Reminder>, armed: Set<String>, now: Long): List<Reminder> =
    recorded.values.filter { it.at <= now && it.id in armed }.sortedBy { it.at }

/** Whether Today has a to-do to show (one completed here doesn't count): when the home screen shows the tool's *. */
fun todayHasTodos(items: List<TodoItem>): Boolean = items.any { !it.done && it.task.list == "today" }
