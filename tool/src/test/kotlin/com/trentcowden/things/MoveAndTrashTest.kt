package com.trentcowden.things

import com.trentcowden.things.api.Area
import com.trentcowden.things.api.ListRef
import com.trentcowden.things.api.OpKind
import com.trentcowden.things.api.OpRequest
import com.trentcowden.things.api.Project
import com.trentcowden.things.api.RejectedException
import com.trentcowden.things.api.Task
import com.trentcowden.things.cloud.CloudObject
import com.trentcowden.things.cloud.Writes
import com.trentcowden.things.cloud.buildSnapshot
import com.trentcowden.things.cloud.dayEpoch
import com.trentcowden.things.cloud.replay
import com.trentcowden.things.sync.SyncEngine
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MoveAndTrashTest {
    private val today = LocalDate.parse("2026-11-18")
    private fun entry(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject
    private val day = dayEpoch(today.plusDays(3))

    private val objects = HashMap<String, CloudObject>().also {
        replay(
            it,
            listOf(
                entry("""{"P":{"t":0,"e":"Task7","p":{"tp":1,"tt":"Work","ss":0,"st":1}}}"""),
                entry("""{"Q":{"t":0,"e":"Task7","p":{"tp":1,"tt":"Home","ss":0,"st":1}}}"""),
                entry("""{"A":{"t":0,"e":"Area3","p":{"tt":"Trent"}}}"""),
                entry("""{"H":{"t":0,"e":"Task7","p":{"tp":2,"tt":"Heading","ss":0,"pr":["P"]}}}"""),
                entry("""{"inP":{"t":0,"e":"Task7","p":{"tp":0,"tt":"in P","ss":0,"st":1,"pr":["P"]}}}"""),
                entry("""{"inH":{"t":0,"e":"Task7","p":{"tp":0,"tt":"in H","ss":0,"st":1,"pr":[],"agr":["H"]}}}"""),
                entry("""{"inbox":{"t":0,"e":"Task7","p":{"tp":0,"tt":"inbox","ss":0,"st":0,"pr":[],"lt":true}}}"""),
                entry("""{"sched":{"t":0,"e":"Task7","p":{"tp":0,"tt":"scheduled","ss":0,"st":2,"pr":["P"],"sr":$day,"tir":$day,"dd":$day}}}"""),
            ),
        )
    }

    private fun p(op: OpRequest): String = Writes(objects, today, 5.0).itemsFor(op)!!.getValue(op.task!!)["p"].toString()
    private fun move(task: String, to: String) = p(OpRequest(id = "4f1c5a8e-1b2c-4d5e-8f90-123456789abc", kind = OpKind.UPDATE, task = task, listId = to))

    @Test
    fun `moves are written as Things writes them, only what changes`() {
        assertEquals("""{"pr":["Q"],"md":5.0}""", move("inP", "Q"), "project to project, as Things writes it")
        assertEquals("""{"pr":["Q"],"agr":[],"md":5.0}""", move("inH", "Q"), "out from under its heading")
        assertEquals("""{"pr":["P"],"st":1,"md":5.0}""", move("inbox", "P"), "out of the Inbox, as Things writes it")
        assertEquals("""{"pr":[],"ar":["A"],"md":5.0}""", move("inP", "A"), "to an area, as Things writes it")
        assertEquals("""{"pr":[],"st":0,"sr":null,"tir":$day,"md":5.0}""", move("sched", OpKind.INBOX), "to the Inbox: unscheduled, deadline kept")
        assertFailsWith<RejectedException> { move("inP", "gone") }
    }

    @Test
    fun `deleting puts it in Things' Trash`() {
        assertEquals("""{"tr":true,"md":5.0}""", p(OpRequest(id = "5f1c5a8e-1b2c-4d5e-8f90-123456789abc", kind = OpKind.TRASH, task = "inP")))
        val after = HashMap(objects).also { replay(it, listOf(JsonObject(Writes(objects, today, 5.0).itemsFor(OpRequest(id = "x", kind = OpKind.TRASH, task = "inP"))!!))) }
        assertNull(buildSnapshot(after, today).tasks.firstOrNull { it.uuid == "inP" }, "no longer shown")
    }

    @Test
    fun `moves and deletes show at once`() = runTest {
        val clock = TestClock()
        val relay = FakeRelay(clock)
        relay.push(
            listOf(
                Task("a", list = "anytime", project = "P", projectTitle = "Work", heading = "H", headingTitle = "Heading"),
                Task("b", list = "inbox"),
                Task("c", list = "today", startDate = today.toString(), project = "P", projectTitle = "Work"),
            ),
        )
        relay.snapshot = relay.snapshot!!.copy(projects = listOf(Project("P", "Work"), Project("Q", "Home")), areas = listOf(Area("A", "Trent")))
        var ids = 0
        val engine = SyncEngine(relay, MemoryStore(), clock = { clock() }, newId = { "id${++ids}" })
        engine.sync()
        fun item(key: String) = engine.view.value.overlaid.items.first { it.key == key }

        engine.update(item("a"), moveTo = ListRef("Q", "Home"))
        assertEquals(listOf("Q", "Home", null, null), item("a").task.let { listOf(it.project, it.projectTitle, it.heading, it.area) })
        engine.update(item("b"), moveTo = ListRef("A", "Trent"))
        assertEquals(listOf("A", "anytime", null), item("b").task.let { listOf(it.area, it.list, it.project) })
        engine.update(item("c"), moveTo = ListRef(OpKind.INBOX, "Inbox"))
        assertEquals(listOf("inbox", null, null), item("c").task.let { listOf(it.list, it.startDate, it.project) })

        engine.trash(item("a"))
        assertNull(engine.view.value.overlaid.items.firstOrNull { it.key == "a" })
    }
}
