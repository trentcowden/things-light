package com.trentcowden.things

import com.trentcowden.things.cloud.CloudObject
import com.trentcowden.things.cloud.buildSnapshot
import com.trentcowden.things.cloud.dayEpoch
import com.trentcowden.things.cloud.replay
import com.trentcowden.things.model.Task
import com.trentcowden.things.notify.Reminder
import com.trentcowden.things.notify.dueReminders
import com.trentcowden.things.notify.plannedReminders
import com.trentcowden.things.notify.reconcileReminders
import com.trentcowden.things.notify.todayHasTodos
import com.trentcowden.things.screens.whenLabel
import com.trentcowden.things.sync.TodoItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val ZONE: ZoneId = ZoneId.of("America/Chicago")
private fun millis(local: String) = LocalDateTime.parse(local).atZone(ZONE).toInstant().toEpochMilli()
private val NOW = millis("2026-11-17T12:00")

class RemindersTest {
    private fun item(
        uuid: String, start: String? = "2026-11-17", reminder: Int? = 16 * 3600 + 30 * 60, done: Boolean = false,
        repeating: Boolean = false, list: String = "today", project: String? = null,
    ) = TodoItem(
        uuid,
        Task(uuid = uuid, title = "Title $uuid", list = list, startDate = start, reminder = reminder, repeating = repeating, projectTitle = project),
        done = done,
    )

    @Test
    fun `Things' reminder time is read from history`() {
        val objects = HashMap<String, CloudObject>().also {
            replay(
                it,
                listOf(
                    Json.parseToJsonElement(
                        """{"R":{"t":0,"e":"Task7","p":{"tp":0,"tt":"r","ss":0,"st":1,"sr":${dayEpoch(LocalDate.parse("2026-11-17"))},"ato":59400}}}""",
                    ).jsonObject,
                    Json.parseToJsonElement("""{"N":{"t":0,"e":"Task7","p":{"tp":0,"tt":"n","ss":0,"st":1,"ato":null}}}""").jsonObject,
                ),
            )
        }
        val tasks = buildSnapshot(objects, LocalDate.parse("2026-11-17")).tasks.associateBy { it.uuid }
        assertEquals(59400, tasks.getValue("R").reminder)
        assertEquals(null, tasks.getValue("N").reminder)
    }

    @Test
    fun `a reminder goes off on the start date at its time, local time`() {
        val planned = plannedReminders(listOf(item("a", project = "Home")), NOW, ZONE)
        assertEquals(listOf(Reminder("a", millis("2026-11-17T16:30"), "Title a", "Home")), planned)
        // Across a clock change: still 4:30 PM on the day.
        val spring = plannedReminders(listOf(item("b", start = "2027-03-14")), millis("2027-03-13T12:00"), ZONE)
        assertEquals(millis("2027-03-14T16:30"), spring.single().at)
    }

    @Test
    fun `only open, dated, upcoming reminders are planned`() {
        val items = listOf(
            item("past", reminder = 9 * 3600), // 9 AM today: already gone
            item("done", done = true),
            item("template", repeating = true),
            item("undated", start = null),
            item("none", reminder = null),
            item("far", start = "2027-03-01"),
            item("later", start = "2026-11-20", list = "upcoming"),
            item("soon"),
        )
        assertEquals(listOf("soon", "later"), plannedReminders(items, NOW, ZONE).map { it.id })
    }

    private val soon = Reminder("a", NOW + 60_000, "A", "Things")

    @Test
    fun `new reminders are scheduled, and ones already scheduled are left alone`() {
        val first = reconcileReminders(listOf(soon), emptyMap(), emptySet(), setOf("a"), NOW)
        assertEquals(listOf(soon), first.schedule)
        assertEquals(mapOf("a" to soon), first.record)

        val again = reconcileReminders(listOf(soon), first.record, setOf("a"), setOf("a"), NOW)
        assertTrue(again.schedule.isEmpty() && again.cancel.isEmpty())
    }

    @Test
    fun `a changed reminder is rescheduled, and one no longer wanted is cancelled`() {
        val moved = soon.copy(at = NOW + 120_000)
        val plan = reconcileReminders(listOf(moved), mapOf("a" to soon), setOf("a"), setOf("a"), NOW)
        assertEquals(listOf(moved), plan.schedule)
        assertTrue(plan.cancel.isEmpty())

        val gone = reconcileReminders(emptyList(), mapOf("a" to soon), setOf("a"), setOf("a"), NOW)
        assertEquals(setOf("a"), gone.cancel)
        assertTrue(gone.record.isEmpty())
    }

    @Test
    fun `one that has gone off stays until it's dismissed, or its to-do is closed`() {
        val wentOff = soon.copy(at = NOW - 60_000)
        val showing = reconcileReminders(emptyList(), mapOf("a" to wentOff), setOf("a"), setOf("a"), NOW)
        assertTrue(showing.cancel.isEmpty())
        assertEquals(mapOf("a" to wentOff), showing.record)
        assertEquals(listOf(wentOff), dueReminders(showing.record, setOf("a"), NOW))

        val completedElsewhere = reconcileReminders(emptyList(), mapOf("a" to wentOff), setOf("a"), emptySet(), NOW)
        assertEquals(setOf("a"), completedElsewhere.cancel)

        val dismissed = reconcileReminders(emptyList(), mapOf("a" to wentOff), emptySet(), setOf("a"), NOW)
        assertTrue(dismissed.record.isEmpty() && dismissed.cancel.isEmpty())
    }

    @Test
    fun `one that has gone off and is moved to later is cleared and scheduled again`() {
        val wentOff = soon.copy(at = NOW - 60_000)
        val plan = reconcileReminders(listOf(soon), mapOf("a" to wentOff), setOf("a"), setOf("a"), NOW)
        assertEquals(setOf("a"), plan.cancel)
        assertEquals(listOf(soon), plan.schedule)
        assertEquals(mapOf("a" to soon), plan.record)
    }

    @Test
    fun `alerts it has no record of are cancelled`() {
        val plan = reconcileReminders(emptyList(), emptyMap(), setOf("stray"), emptySet(), NOW)
        assertEquals(setOf("stray"), plan.cancel)
    }

    @Test
    fun `the home screen's star shows while Today has an open to-do`() {
        assertTrue(todayHasTodos(listOf(item("a"))))
        assertFalse(todayHasTodos(listOf(item("a", done = true), item("b", list = "upcoming"))))
        assertFalse(todayHasTodos(emptyList()))
    }

    @Test
    fun `the When field shows the reminder's time`() {
        val today = LocalDate.parse("2026-11-17")
        assertEquals("Today · 4:30 PM", whenLabel(item("a").task, today))
        assertEquals("Today", whenLabel(item("a", reminder = null).task, today))
    }
}
