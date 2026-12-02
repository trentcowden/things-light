package com.trentcowden.things

import com.trentcowden.things.cloud.CloudObject
import com.trentcowden.things.cloud.buildSnapshot
import com.trentcowden.things.cloud.dayEpoch
import com.trentcowden.things.cloud.replay
import com.trentcowden.things.cloud.Writes
import com.trentcowden.things.model.Change
import com.trentcowden.things.model.RejectedException
import com.trentcowden.things.model.Snapshot
import com.trentcowden.things.storage.LocalOp
import com.trentcowden.things.storage.LocalQueue
import com.trentcowden.things.sync.overlay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import com.trentcowden.things.model.Task
import com.trentcowden.things.notify.Reminder
import com.trentcowden.things.notify.dueReminders
import com.trentcowden.things.notify.plannedReminders
import com.trentcowden.things.notify.reconcileReminders
import com.trentcowden.things.notify.todayHasTodos
import com.trentcowden.things.notify.todayStarChoices
import com.trentcowden.things.notify.todayStarLabel
import com.trentcowden.things.notify.todayStarLists
import com.trentcowden.things.model.Area
import com.trentcowden.things.model.Project
import com.trentcowden.things.screens.reminderLabel
import com.trentcowden.things.sync.TodoItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
    fun `only picked projects and areas show the star`() {
        fun todo(uuid: String, project: String? = null, area: String? = null, list: String = "today") =
            TodoItem(uuid, Task(uuid = uuid, list = list, project = project, area = area))
        val projectAreas = mapOf("pWork" to "aWork", "pHome" to "aPersonal", "pLoose" to null)
        val work = listOf(todo("1", project = "pWork"), todo("2", area = "aWork"), todo("3"))
        assertTrue(todayHasTodos(work), "nothing picked: everything counts")
        assertFalse(todayHasTodos(work, setOf("aPersonal"), projectAreas), "work and loose to-dos don't count")
        assertTrue(todayHasTodos(work + todo("4", project = "pHome"), setOf("aPersonal"), projectAreas), "a project in a picked area")
        assertTrue(todayHasTodos(work + todo("5", area = "aPersonal"), setOf("aPersonal"), projectAreas), "a to-do right in a picked area")
        assertTrue(todayHasTodos(listOf(todo("6", project = "pLoose")), setOf("pLoose"), projectAreas), "a picked project")
        assertFalse(todayHasTodos(listOf(todo("7", project = "pHome", list = "anytime")), setOf("aPersonal"), projectAreas), "not in Today")
    }

    @Test
    fun `the star's choices follow the sidebar, and the label names what's picked`() {
        val snapshot = Snapshot(
            projects = listOf(Project("pHome", "Home", area = "aPersonal"), Project("pLoose", " Loose "), Project("pWork", "Q4", area = "aWork")),
            areas = listOf(Area("aWork", "Work"), Area("aPersonal", "Personal"), Area("aEmpty", "Empty")),
        )
        assertEquals(
            listOf("Loose", "Work", "Q4", "Personal", "Home", "Empty"),
            todayStarChoices(snapshot).map { it.title },
        )
        assertEquals(listOf(false, true, false, true, false, true), todayStarChoices(snapshot).map { it.isArea })
        assertEquals("All projects and areas", todayStarLabel(snapshot, emptySet()))
        assertEquals("Work, Home", todayStarLabel(snapshot, setOf("pHome", "aWork", "gone")))
        assertEquals("All projects and areas", todayStarLabel(snapshot, setOf("gone")), "nothing picked is left: all count again")
        assertEquals(setOf("aWork"), todayStarLists(snapshot, setOf("aWork", "gone")))
        assertEquals(emptySet(), todayStarLists(snapshot, setOf("gone")))
    }

    @Test
    fun `a reminder's time reads as Things shows it`() {
        assertEquals("4:30 PM", reminderLabel(16 * 3600 + 30 * 60))
        assertEquals("12:05 AM", reminderLabel(5 * 60))
    }

    // ---- Setting one on the phone ----------------------------------------------------------

    private val day = LocalDate.parse("2026-11-17")
    private fun epoch(iso: String) = dayEpoch(LocalDate.parse(iso))
    private val objects = HashMap<String, CloudObject>().also {
        replay(
            it,
            listOf(
                // Scheduled for the 19th, no reminder; scheduled with one at 4:30 PM; Anytime (no date).
                Json.parseToJsonElement("""{"S":{"t":0,"e":"Task7","p":{"tp":0,"tt":"s","ss":0,"st":2,"sr":${epoch("2026-11-19")},"tir":${epoch("2026-11-19")}}}}""").jsonObject,
                Json.parseToJsonElement("""{"R":{"t":0,"e":"Task7","p":{"tp":0,"tt":"r","ss":0,"st":2,"sr":${epoch("2026-11-19")},"tir":${epoch("2026-11-19")},"ato":59400}}}""").jsonObject,
                Json.parseToJsonElement("""{"A":{"t":0,"e":"Task7","p":{"tp":0,"tt":"a","ss":0,"st":1}}}""").jsonObject,
            ),
        )
    }

    private fun write(change: Change.Edit): Map<String, JsonElement> =
        Writes(objects, day, 5.0).itemsFor("2f1c5a8e-1b2c-4d5e-8f90-123456789abc", change)!!.getValue(change.task).getValue("p").jsonObject - "md"

    @Test
    fun `a reminder is written as Things writes one`() {
        assertEquals(mapOf("ato" to JsonPrimitive(9 * 3600)), write(Change.Edit("S", reminder = 9 * 3600)))
        assertEquals(mapOf("ato" to JsonPrimitive(8 * 3600)), write(Change.Edit("R", reminder = 8 * 3600)))
        assertEquals(mapOf("ato" to JsonNull), write(Change.Edit("R", reminder = Change.NO_REMINDER)))
    }

    @Test
    fun `a reminder needs a date`() {
        assertFailsWith<RejectedException> { write(Change.Edit("A", reminder = 9 * 3600)) }
        assertFailsWith<RejectedException> { write(Change.Edit("S", whenValue = "someday", reminder = 9 * 3600)) }
        // Dated in the same change: fine.
        assertEquals(JsonPrimitive(9 * 3600), write(Change.Edit("A", whenValue = "today", reminder = 9 * 3600))["ato"])
    }

    @Test
    fun `losing its date loses its reminder, as in Things`() {
        assertEquals(JsonNull, write(Change.Edit("R", whenValue = "anytime"))["ato"])
        assertEquals(JsonNull, write(Change.Edit("R", whenValue = "someday"))["ato"])
        assertEquals(JsonNull, write(Change.Edit("R", moveTo = Change.INBOX))["ato"])
        // A new date keeps it (Things doesn't write it); without one there's nothing to clear.
        assertFalse("ato" in write(Change.Edit("R", whenValue = "tomorrow")))
        assertFalse("ato" in write(Change.Edit("S", whenValue = "anytime")))
    }

    @Test
    fun `a reminder set on the phone shows at once, and goes with the date`() {
        val t = Task("T", list = "upcoming", startDate = "2026-11-19")
        fun shown(vararg changes: Change) =
            overlay(Snapshot(tasks = listOf(t)), LocalQueue(changes.mapIndexed { i, c -> LocalOp("$i", 0, c) }), day).items.single().task
        assertEquals(9 * 3600, shown(Change.Edit("T", reminder = 9 * 3600)).reminder)
        assertEquals(null, shown(Change.Edit("T", reminder = 9 * 3600), Change.Edit("T", reminder = Change.NO_REMINDER)).reminder)
        assertEquals(null, shown(Change.Edit("T", reminder = 9 * 3600), Change.Edit("T", whenValue = "someday")).reminder)
        assertEquals(9 * 3600, shown(Change.Edit("T", reminder = 9 * 3600), Change.Edit("T", whenValue = "tomorrow")).reminder)
        assertEquals(null, overlay(Snapshot(tasks = listOf(t.copy(startDate = null, list = "anytime"))),
            LocalQueue(listOf(LocalOp("0", 0, Change.Edit("T", reminder = 9 * 3600)))), day).items.single().task.reminder, "no date, no reminder")
    }
}
