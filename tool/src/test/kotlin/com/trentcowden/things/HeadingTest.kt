package com.trentcowden.things

import com.trentcowden.things.api.Heading
import com.trentcowden.things.api.HeadingAction
import com.trentcowden.things.api.OpKind
import com.trentcowden.things.api.OpRequest
import com.trentcowden.things.api.Ordering
import com.trentcowden.things.api.RejectedException
import com.trentcowden.things.cloud.CloudObject
import com.trentcowden.things.cloud.Ids
import com.trentcowden.things.cloud.Writes
import com.trentcowden.things.cloud.buildSnapshot
import com.trentcowden.things.cloud.replay
import com.trentcowden.things.sync.Move
import com.trentcowden.things.sync.SyncEngine
import com.trentcowden.things.sync.moveHeading
import com.trentcowden.things.sync.projectSections
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class HeadingTest {
    private val today = LocalDate.parse("2026-11-18")
    private fun entry(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    /** Work: loose L; heading A (ix 0) with a1 and done a2; heading B (ix 10) with b1. */
    private val objects = HashMap<String, CloudObject>().also {
        replay(
            it,
            listOf(
                entry("""{"W":{"t":0,"e":"Task7","p":{"tp":1,"tt":"Work","ss":0,"st":1}}}"""),
                entry("""{"A":{"t":0,"e":"Task7","p":{"tp":2,"tt":"Alpha","ss":0,"pr":["W"],"ix":0}}}"""),
                entry("""{"B":{"t":0,"e":"Task7","p":{"tp":2,"tt":"Beta","ss":0,"pr":["W"],"ix":10}}}"""),
                entry("""{"L":{"t":0,"e":"Task7","p":{"tp":0,"tt":"loose","ss":0,"st":1,"pr":["W"]}}}"""),
                entry("""{"a1":{"t":0,"e":"Task7","p":{"tp":0,"tt":"a1","ss":0,"st":1,"pr":[],"agr":["A"]}}}"""),
                entry("""{"a2":{"t":0,"e":"Task7","p":{"tp":0,"tt":"a2","ss":3,"st":1,"pr":[],"agr":["A"]}}}"""),
                entry("""{"b1":{"t":0,"e":"Task7","p":{"tp":0,"tt":"b1","ss":0,"st":1,"pr":[],"agr":["B"]}}}"""),
            ),
        )
    }

    private fun write(action: String, item: String? = null, title: String? = null, listId: String? = null) =
        Writes(objects, today, 5.0).itemsFor(
            OpRequest(id = "3f1c5a8e-1b2c-4d5e-8f90-123456789abc", kind = OpKind.HEADING, action = action, item = item, title = title, listId = listId),
        )

    @Test
    fun `a new heading is written as Things writes one, below the others`() {
        val id = Ids.forOp("3f1c5a8e-1b2c-4d5e-8f90-123456789abc")
        val p = write(HeadingAction.ADD, title = "Gamma", listId = "W")!!.getValue(id)
        assertEquals("0", p["t"].toString())
        val fields = p["p"]!!.jsonObject
        assertEquals(34, fields.size, "every field Things writes for a new one")
        assertEquals(listOf("2", "\"Gamma\"", "[\"W\"]", "522", "1"), listOf("tp", "tt", "pr", "ix", "st").map { fields[it].toString() })
        assertFailsWith<RejectedException> { write(HeadingAction.ADD, title = "x", listId = "nope") }
    }

    @Test
    fun `renaming writes the title`() {
        assertEquals("""{"t":1,"e":"Task7","p":{"tt":"Alpha 2","md":5.0}}""", write(HeadingAction.RENAME, item = "A", title = "Alpha 2")!!.getValue("A").toString())
    }

    @Test
    fun `deleting a heading moves its to-dos, done ones too, into the heading above, as Things does`() {
        val items = write(HeadingAction.DELETE, item = "B")!!
        assertEquals("""{"t":2,"e":"Task7","p":{}}""", items.getValue("B").toString())
        assertEquals("""{"t":1,"e":"Task7","p":{"agr":["A"],"md":5.0}}""", items.getValue("b1").toString())
        assertEquals(setOf("B", "b1"), items.keys)
    }

    @Test
    fun `deleting the first heading moves its to-dos out from under any, back into the project`() {
        val items = write(HeadingAction.DELETE, item = "A")!!
        assertEquals(setOf("A", "a1", "a2"), items.keys)
        assertEquals("""{"t":1,"e":"Task7","p":{"agr":[],"pr":["W"],"md":5.0}}""", items.getValue("a2").toString())
        assertNull(write(HeadingAction.DELETE, item = "gone"), "already gone: nothing to send")
    }

    @Test
    fun `headings move past their neighbours`() {
        val hs = listOf(Heading("A", "Alpha", "W", 0), Heading("B", "Beta", "W", 10), Heading("C", "Gamma", "W", 11))
        assertEquals(Move(mapOf("B" to -512)), moveHeading(hs, "B", up = true))
        assertEquals(Move(mapOf("C" to 5)), moveHeading(hs, "C", up = true))
        assertNull(moveHeading(hs, "C", up = false))
        // No room between neighbours: renumbered, only changes sent.
        val tight = listOf(Heading("A", "Alpha", "W", 0), Heading("B", "Beta", "W", 1), Heading("C", "Gamma", "W", 2))
        assertEquals(Move(mapOf("C" to 512, "B" to 1024)), moveHeading(tight, "C", up = true))
    }

    @Test
    fun `heading changes show at once`() = runTest {
        val clock = TestClock()
        val relay = FakeRelay(clock)
        val snapshot = buildSnapshot(objects, today)
        relay.snapshot = snapshot
        var ids = 0
        val engine = SyncEngine(relay, MemoryStore(), clock = { clock() }, newId = { "00000000-0000-4000-8000-00000000000${++ids}" })
        engine.sync()
        fun view() = engine.view.value.overlaid
        fun sections() = projectSections(view().items.filter { it.task.project == "W" }, view().headings.filter { it.project == "W" })
            .map { s -> s.title to s.items.map { it.key } }

        val gamma = engine.addHeading("W", "Gamma")
        engine.renameHeading("A", "Alpha 2")
        engine.move(mapOf(gamma to -100), Ordering.LIST)
        assertEquals(listOf(null to listOf("L"), "Gamma" to emptyList(), "Alpha 2" to listOf("a1"), "Beta" to listOf("b1")), sections())

        engine.deleteHeading("B")
        assertEquals(listOf(null to listOf("L"), "Gamma" to emptyList(), "Alpha 2" to listOf("a1", "b1")), sections())
        engine.deleteHeading(gamma)
        engine.deleteHeading("A")
        assertEquals(setOf("L", "a1", "b1"), sections().single().second.toSet())
        assertNull(sections().single().first)
    }

    @Test
    fun `the to-dos' project is still known after their heading is deleted`() {
        val after = HashMap(objects).also { replay(it, listOf(JsonObject(write(HeadingAction.DELETE, item = "A")!!))) }
        val tasks = buildSnapshot(after, today).tasks.associateBy { it.uuid }
        assertEquals("W" to null, tasks.getValue("a1").let { it.project to it.heading })
        assertEquals(listOf("Beta"), buildSnapshot(after, today).headings.map { it.title })
    }
}
