package com.trentcowden.things

import com.trentcowden.things.model.Change
import com.trentcowden.things.model.Ordering
import com.trentcowden.things.model.Snapshot
import com.trentcowden.things.model.Task
import com.trentcowden.things.cloud.CloudObject
import com.trentcowden.things.cloud.Ids
import com.trentcowden.things.cloud.Writes
import com.trentcowden.things.cloud.replay
import com.trentcowden.things.sync.SyncEngine
import com.trentcowden.things.sync.ThingsList
import com.trentcowden.things.sync.TodoItem
import com.trentcowden.things.sync.listSections
import com.trentcowden.things.sync.movable
import com.trentcowden.things.sync.moveOne
import com.trentcowden.things.sync.projectSections
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReorderTest {
    private fun item(key: String, index: Int, order: Int = 0, list: String = "anytime", done: Boolean = false, added: Boolean = false) =
        TodoItem(key, Task(uuid = key, list = list, index = index, order = order), done = done, added = added)

    /** The run after applying [positions], in the order it would show. */
    private fun after(run: List<TodoItem>, positions: Map<String, Int>) =
        run.sortedBy { positions[it.key] ?: it.task.index!! }.map { it.key }

    @Test
    fun `a move goes halfway between its new neighbours, as Things does`() {
        val run = listOf(item("a", -454), item("b", -169), item("c", 0))
        assertEquals(mapOf("c" to -312), moveOne(run, 2, up = true, Ordering.LIST))
        assertEquals(listOf("a", "c", "b"), after(run, moveOne(run, 2, up = true, Ordering.LIST)!!))
        assertEquals(mapOf("a" to -85), moveOne(run, 0, up = false, Ordering.LIST))
    }

    @Test
    fun `moving to an end goes past it`() {
        val run = listOf(item("a", 10), item("b", 20))
        assertEquals(mapOf("b" to 10 - 512), moveOne(run, 1, up = true, Ordering.LIST))
        assertEquals(mapOf("a" to 20 + 512), moveOne(run, 0, up = false, Ordering.LIST))
        assertNull(moveOne(run, 0, up = true, Ordering.LIST), "already first")
        assertNull(moveOne(run, 1, up = false, Ordering.LIST), "already last")
    }

    @Test
    fun `with no room between neighbours, the run is renumbered and only changes are sent`() {
        // Things often leaves several at the same position (new to-dos are all 0).
        val run = listOf(item("a", 0), item("b", 0), item("c", 0), item("d", 5000))
        val positions = moveOne(run, 2, up = true, Ordering.LIST)!!
        assertEquals(mapOf("b" to 1024, "c" to 512, "d" to 1536), positions)
        assertEquals(listOf("a", "c", "b", "d"), after(run, positions))
        // Adjacent positions leave no room either.
        val tight = listOf(item("a", 1), item("b", 2), item("c", 3))
        assertEquals(listOf("a", "c", "b"), after(tight, moveOne(tight, 2, up = true, Ordering.LIST)!!))
    }

    @Test
    fun `Today moves use Today's order`() {
        val run = listOf(item("a", index = 900, order = 1, list = "today"), item("b", index = 100, order = 9, list = "today"))
        assertEquals(mapOf("b" to 1 - 512), moveOne(run, 1, up = true, Ordering.TODAY))
    }

    @Test
    fun `only to-dos Things has numbered, still open, and (in a project) not later can move`() {
        val items = listOf(
            item("a", 0), item("done", 1, done = true), item("new", 2, added = true),
            item("later", 3, list = "someday"), item("b", 4),
        )
        assertEquals(listOf("a", "later", "b"), movable(items, inProject = false).map { it.key })
        assertEquals(listOf("a", "b"), movable(items, inProject = true).map { it.key })
    }

    @Test
    fun `moves show at once, and taps in a row are sent as one change`() = runTest {
        val clock = TestClock()
        val backend = FakeBackend()
        backend.push(
            Task("a", list = "inbox", index = 0), Task("b", list = "inbox", index = 10), Task("c", list = "inbox", index = 20),
            Task("t1", list = "today", order = 0, index = 0), Task("t2", list = "today", order = 5, index = 0),
        )
        var ids = 0
        val engine = SyncEngine(backend, MemoryStore(), clock = { clock() }, newId = { "id${++ids}" })
        engine.sync()
        fun inbox() = listSections(ThingsList.INBOX, engine.view.value.overlaid.items, Snapshot()).single().items
        fun moveInInbox(key: String, up: Boolean) {
            val run = movable(inbox(), inProject = false)
            engine.move(moveOne(run, run.indexOfFirst { it.key == key }, up, Ordering.LIST)!!, Ordering.LIST)
        }
        moveInInbox("c", up = true)
        moveInInbox("c", up = true)
        assertEquals(listOf("c", "a", "b"), inbox().map { it.key })
        assertEquals(1, engine.view.value.queue.ops.size, "merged")

        // A different order is a separate change.
        val today = listSections(ThingsList.TODAY, engine.view.value.overlaid.items, Snapshot()).first().items
        engine.move(moveOne(today, 1, up = true, Ordering.TODAY)!!, Ordering.TODAY)
        assertEquals(listOf("t2", "t1"), listSections(ThingsList.TODAY, engine.view.value.overlaid.items, Snapshot()).first().items.map { it.key })
        assertEquals(2, engine.view.value.queue.ops.size)

        // Sent: the account shows the moves, and they leave the queue. The next tap starts a new change.
        engine.sync()
        assertEquals(2, backend.sent.size)
        backend.push(
            Task("a", list = "inbox", index = 0), Task("b", list = "inbox", index = 10), Task("c", list = "inbox", index = -512),
            Task("t1", list = "today", order = 0, index = 0), Task("t2", list = "today", order = -512, index = 0),
        )
        engine.sync()
        assertTrue(engine.view.value.queue.ops.isEmpty())
        moveInInbox("a", up = true)
        assertEquals(1, engine.view.value.queue.ops.size)
        assertEquals(listOf("a", "c", "b"), inbox().map { it.key })
    }

    @Test
    fun `a project's order follows its positions`() {
        val items = listOf(item("a", 0), item("b", 10), item("c", 20))
        val moved = items.map { if (it.key == "c") it.copy(task = it.task.copy(index = 5)) else it }
        assertEquals(listOf("a", "c", "b"), projectSections(moved).single().items.map { it.key })
    }

    private val objects = HashMap<String, CloudObject>().also {
        replay(
            it,
            listOf(
                Json.parseToJsonElement("""{"A":{"t":0,"e":"Task7","p":{"tp":0,"tt":"a","ss":0,"st":0,"ix":0}}}""").jsonObject,
                Json.parseToJsonElement("""{"${Ids.forOp("2f1c5a8e-1b2c-4d5e-8f90-123456789abc")}":{"t":0,"e":"Task7","p":{"tp":0,"tt":"new","ss":0,"st":0,"ix":1}}}""").jsonObject,
            ),
        )
    }

    private fun write(positions: Map<String, Int>, ordering: Ordering): Map<String, JsonObject>? =
        Writes(objects, LocalDate.parse("2026-11-17"), 5.0).itemsFor("9f1c5a8e-1b2c-4d5e-8f90-123456789abc", Change.Reorder(positions, ordering))

    @Test
    fun `moves are written as Things writes them, the position alone`() {
        val items = write(mapOf("A" to -312, Ids.forOp("2f1c5a8e-1b2c-4d5e-8f90-123456789abc") to 7, "gone" to 3), Ordering.LIST)!!
        assertEquals(
            mapOf(
                "A" to """{"t":1,"e":"Task7","p":{"ix":-312}}""",
                Ids.forOp("2f1c5a8e-1b2c-4d5e-8f90-123456789abc") to """{"t":1,"e":"Task7","p":{"ix":7}}""",
            ),
            items.mapValues { it.value.toString() },
            "no md; to-dos added here by their Things id; ones deleted in Things left out",
        )
        assertEquals(JsonPrimitive(4), write(mapOf("A" to 4), Ordering.TODAY)!!.getValue("A")["p"]!!.jsonObject["ti"])
        assertNull(write(mapOf("gone" to 1), Ordering.LIST), "nothing left to move")
    }
}
