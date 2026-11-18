package com.trentcowden.things

import com.trentcowden.things.api.OpKind
import com.trentcowden.things.api.OpRequest
import com.trentcowden.things.api.Tag
import com.trentcowden.things.api.TagAction
import com.trentcowden.things.cloud.CloudObject
import com.trentcowden.things.cloud.Ids
import com.trentcowden.things.cloud.Writes
import com.trentcowden.things.cloud.buildSnapshot
import com.trentcowden.things.cloud.replay
import com.trentcowden.things.screens.tagTree
import com.trentcowden.things.sync.SyncEngine
import com.trentcowden.things.sync.TodoItem
import com.trentcowden.things.sync.detailLine
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class TagTest {
    private val today = LocalDate.parse("2026-11-18")
    private fun entry(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject
    private val opId = "6f1c5a8e-1b2c-4d5e-8f90-123456789abc"

    /** Tags Errand (ix 5), Home (ix 1) and Garden under Home; to-dos tagged with them. */
    private val objects = HashMap<String, CloudObject>().also {
        replay(
            it,
            listOf(
                entry("""{"E":{"t":0,"e":"Tag4","p":{"tt":"Errand","ix":5,"pn":[],"sh":null}}}"""),
                entry("""{"H":{"t":0,"e":"Tag4","p":{"tt":"Home","ix":1,"pn":[],"sh":null}}}"""),
                entry("""{"G":{"t":0,"e":"Tag4","p":{"tt":"Garden","ix":0,"pn":["H"],"sh":null}}}"""),
                entry("""{"a":{"t":0,"e":"Task7","p":{"tp":0,"tt":"a","ss":0,"st":1,"tg":["E","H"]}}}"""),
                entry("""{"b":{"t":0,"e":"Task7","p":{"tp":0,"tt":"b","ss":3,"st":1,"tg":["E"]}}}"""),
                entry("""{"c":{"t":0,"e":"Task7","p":{"tp":0,"tt":"c","ss":0,"st":1}}}"""),
            ),
        )
    }

    private fun write(op: OpRequest) = Writes(objects, today, 5.0).itemsFor(op)!!.mapValues { it.value.toString() }

    @Test
    fun `the rebuilt account lists tags in order, with each to-do's`() {
        val s = buildSnapshot(objects, today)
        assertEquals(listOf(Tag("G", "Garden", "H", 0), Tag("H", "Home", null, 1), Tag("E", "Errand", null, 5)), s.tagList)
        assertEquals(listOf("E", "H") to listOf("Errand", "Home"), s.tasks.single { it.uuid == "a" }.let { it.tagIds to it.tags })
        assertEquals(listOf("Home" to 0, "Garden" to 1, "Errand" to 0), tagTree(s.tagList).map { (t, depth) -> t.title to depth })
    }

    @Test
    fun `tagging a to-do is written as Things writes it`() {
        assertEquals(
            mapOf("c" to """{"t":1,"e":"Task7","p":{"tg":["H","E"],"md":5.0}}"""),
            write(OpRequest(opId, OpKind.UPDATE, task = "c", tags = listOf("H", "E", "gone", "H"))),
            "tags no longer in Things dropped, no repeats",
        )
        assertEquals("""{"t":1,"e":"Task7","p":{"tg":[],"md":5.0}}""", write(OpRequest(opId, OpKind.UPDATE, task = "a", tags = emptyList())).getValue("a"))
    }

    @Test
    fun `tags are added, renamed and deleted as Things does`() {
        val id = Ids.forOp(opId)
        assertEquals(
            mapOf(id to """{"t":0,"e":"Tag4","p":{"xx":{"sn":{},"_t":"oo"},"pn":[],"ix":517,"sh":null,"tt":"Calls"}}"""),
            write(OpRequest(opId, OpKind.TAG, action = TagAction.ADD, title = "Calls")),
        )
        assertEquals(mapOf("E" to """{"t":1,"e":"Tag4","p":{"tt":"Errands"}}"""), write(OpRequest(opId, OpKind.TAG, action = TagAction.RENAME, item = "E", title = "Errands")))
        // Deleting takes it off every to-do that has it, done ones too, in the same commit.
        assertEquals(
            mapOf(
                "a" to """{"t":1,"e":"Task7","p":{"tg":["H"]}}""",
                "b" to """{"t":1,"e":"Task7","p":{"tg":[]}}""",
                "E" to """{"t":2,"e":"Tag4","p":{}}""",
            ),
            write(OpRequest(opId, OpKind.TAG, action = TagAction.DELETE, item = "E")),
        )
        assertNull(Writes(objects, today, 5.0).itemsFor(OpRequest(opId, OpKind.TAG, action = TagAction.DELETE, item = "gone")), "already gone")
        assertFailsWith<Exception> { write(OpRequest(opId, OpKind.TAG, action = TagAction.RENAME, item = "gone", title = "x")) }
    }

    @Test
    fun `tag changes show at once, on to-dos too`() = runTest {
        val clock = TestClock()
        val relay = FakeRelay(clock)
        relay.snapshot = buildSnapshot(objects, today)
        var ids = 0
        val engine = SyncEngine(relay, MemoryStore(), clock = { clock() }, newId = { "00000000-0000-4000-8000-00000000000${++ids}" })
        engine.sync()
        fun item(key: String): TodoItem = engine.view.value.overlaid.items.first { it.key == key }

        val calls = engine.addTag("Calls")
        engine.update(item("c"), tags = listOf(calls, "H"))
        assertEquals(listOf("Calls", "Home"), item("c").task.tags)
        engine.renameTag("H", "House")
        assertEquals(listOf("Errand", "House"), item("a").task.tags)
        engine.deleteTag("E")
        assertEquals(listOf("House"), item("a").task.tags)
        assertEquals(listOf("Garden", "House", "Calls"), engine.view.value.overlaid.tags.map { it.title })
        assertEquals("Calls · House", detailLine(item("c"), today))
    }
}
