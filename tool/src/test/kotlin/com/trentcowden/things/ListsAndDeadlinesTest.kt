package com.trentcowden.things

import com.trentcowden.things.api.Area
import com.trentcowden.things.api.OpKind
import com.trentcowden.things.api.OpRequest
import com.trentcowden.things.api.Project
import com.trentcowden.things.api.Snapshot
import com.trentcowden.things.api.Task
import com.trentcowden.things.cloud.CloudObject
import com.trentcowden.things.cloud.Writes
import com.trentcowden.things.cloud.buildSnapshot
import com.trentcowden.things.cloud.dayEpoch
import com.trentcowden.things.cloud.replay
import com.trentcowden.things.sync.ThingsList
import com.trentcowden.things.sync.TodoItem
import com.trentcowden.things.sync.detailLine
import com.trentcowden.things.sync.listSections
import com.trentcowden.things.sync.withDeadline
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

private val DAY: LocalDate = LocalDate.parse("2026-11-17") // a Tuesday
private fun epoch(iso: String) = dayEpoch(LocalDate.parse(iso))

class ThingsListsTest {
    private fun item(uuid: String, list: String, order: Int = 0, index: Int = 0, evening: Boolean = false, start: String? = null,
                     project: String? = null, area: String? = null) = TodoItem(
        uuid,
        Task(
            uuid = uuid, title = uuid, list = list, order = order, index = index, evening = evening, startDate = start,
            project = project, projectTitle = project?.let { "Project $it" }, area = area, areaTitle = area?.let { "Area $it" },
        ),
    )

    private val snapshot = Snapshot(
        projects = listOf(Project("P1", "Project P1"), Project("P2", "Project P2", area = "A1")),
        areas = listOf(Area("A1", "Area A1")),
    )

    @Test
    fun `today is in Things' order, with This Evening below`() {
        val items = listOf(item("b", "today", order = 2), item("eve", "today", evening = true), item("a", "today", order = -5), item("x", "anytime"))
        val sections = listSections(ThingsList.TODAY, items, snapshot, DAY)
        assertEquals(listOf(null to listOf("a", "b"), "This Evening" to listOf("eve")), sections.map { s -> s.title to s.items.map { it.key } })
    }

    @Test
    fun `upcoming is by day`() {
        val items = listOf(item("fri", "upcoming", start = "2026-11-20"), item("wed", "upcoming", start = "2026-11-18"), item("later", "upcoming", start = "2026-12-24"))
        assertEquals(
            listOf("Tomorrow" to listOf("wed"), "Friday" to listOf("fri"), "Thu, Dec 24" to listOf("later")),
            listSections(ThingsList.UPCOMING, items, snapshot, DAY).map { s -> s.title to s.items.map { it.key } },
        )
    }

    @Test
    fun `anytime and someday are by project, loose ones first`() {
        val items = listOf(
            item("p2", "anytime", project = "P2"), item("loose", "anytime"), item("todayToo", "today", project = "P1"),
            item("inArea", "anytime", area = "A1"), item("p1", "anytime", project = "P1", index = 3), item("someday", "someday"),
        )
        assertEquals(
            listOf(null to listOf("loose"), "Project P1" to listOf("todayToo", "p1"), "Area A1" to listOf("inArea"), "Project P2" to listOf("p2")),
            listSections(ThingsList.ANYTIME, items, snapshot, DAY).map { s -> s.title to s.items.map { it.key } },
        )
        assertEquals(listOf("someday"), listSections(ThingsList.SOMEDAY, items, snapshot, DAY).single().items.map { it.key })
        assertEquals(emptyList(), listSections(ThingsList.INBOX, items, snapshot, DAY))
    }

    @Test
    fun `detail lines name the project where lists mix them, and skip what the list already says`() {
        val t = item("a", "today", project = "P1").let { it.copy(task = it.task.copy(deadline = "2026-11-20")) }
        assertEquals("Project P1 · due Friday", detailLine(t, DAY, ThingsList.TODAY))
        assertEquals("Today · due Friday", detailLine(t, DAY))
        assertEquals("Today · due Friday", detailLine(t, DAY, ThingsList.ANYTIME))
    }
}

class DeadlinesTest {
    @Test
    fun `a deadline due by today shows in Today, until it's removed`() {
        val t = Task("a", list = "anytime")
        assertEquals("anytime", withDeadline(t, "2026-11-20", DAY).list)
        val due = withDeadline(t, "2026-11-17", DAY)
        assertEquals("today" to "2026-11-17", due.list to due.deadline)
        assertEquals("anytime" to null, withDeadline(due, null, DAY).let { it.list to it.deadline })
        val scheduled = Task("b", list = "today", startDate = "2026-11-17", deadline = "2026-11-17")
        assertEquals("today", withDeadline(scheduled, null, DAY).list, "still scheduled for today")
    }

    private val objects = HashMap<String, CloudObject>().also {
        replay(
            it,
            listOf(
                Json.parseToJsonElement("""{"T":{"t":0,"e":"Task7","p":{"tp":0,"tt":"t","ss":0,"st":1}}}""").jsonObject,
                Json.parseToJsonElement("""{"S":{"t":0,"e":"Task7","p":{"tp":0,"tt":"s","ss":0,"st":2,"sr":${epoch("2026-11-19")},"tir":${epoch("2026-11-19")}}}}""").jsonObject,
                Json.parseToJsonElement("""{"D":{"t":0,"e":"Task7","p":{"tp":0,"tt":"d","ss":0,"st":1,"dd":${epoch("2026-11-25")},"tir":${epoch("2026-11-25")}}}}""").jsonObject,
            ),
        )
    }

    private fun write(task: String, deadline: String? = null, whenValue: String? = null): JsonObject {
        val op = OpRequest(id = "2f1c5a8e-1b2c-4d5e-8f90-123456789abc", kind = OpKind.UPDATE, task = task, whenValue = whenValue, deadline = deadline)
        return Writes(objects, DAY, 5.0).itemsFor(op)!!.getValue(task).getValue("p").jsonObject
    }

    @Test
    fun `deadlines are written as Things does, with the day it shows in Today`() {
        // No start date: it shows in Today on its deadline.
        assertEquals(mapOf("dd" to JsonPrimitive(epoch("2026-11-20")), "tir" to JsonPrimitive(epoch("2026-11-20"))), write("T", deadline = "2026-11-20") - "md")
        // Scheduled before the deadline: Today on the start date.
        assertEquals(JsonPrimitive(epoch("2026-11-19")), write("S", deadline = "2026-11-30")["tir"])
        // Deadline before the start date: Today on the deadline.
        assertEquals(JsonPrimitive(epoch("2026-11-18")), write("S", deadline = "2026-11-18")["tir"])
        // Removed: back to the start date, or none.
        assertEquals(mapOf("dd" to JsonNull, "tir" to JsonNull), write("D", deadline = "") - "md")
        assertEquals(JsonPrimitive(epoch("2026-11-19")), write("S", deadline = "")["tir"])
    }

    @Test
    fun `rescheduling keeps the deadline's day in Today`() {
        assertEquals(JsonPrimitive(epoch("2026-11-25")), write("D", whenValue = "someday")["tir"])
        assertEquals(JsonPrimitive(epoch("2026-11-18")), write("D", whenValue = "tomorrow")["tir"])
    }

    @Test
    fun `a to-do shows in Today on its deadline`() {
        val tasks = buildSnapshot(objects, LocalDate.parse("2026-11-25")).tasks.associateBy { it.uuid }
        assertEquals("today", tasks.getValue("D").list)
        assertEquals("2026-11-25", tasks.getValue("D").deadline)
        assertEquals("anytime", buildSnapshot(objects, DAY).tasks.single { it.uuid == "D" }.list)
    }
}
