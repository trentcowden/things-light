package com.trentcowden.things

import com.trentcowden.things.api.Heading
import com.trentcowden.things.api.MoveTarget
import com.trentcowden.things.api.OpKind
import com.trentcowden.things.api.OpRequest
import com.trentcowden.things.api.Ordering
import com.trentcowden.things.api.RejectedException
import com.trentcowden.things.api.Snapshot
import com.trentcowden.things.api.Task
import com.trentcowden.things.cloud.CloudObject
import com.trentcowden.things.cloud.Writes
import com.trentcowden.things.cloud.buildSnapshot
import com.trentcowden.things.cloud.dayEpoch
import com.trentcowden.things.cloud.replay
import com.trentcowden.things.sync.Move
import com.trentcowden.things.sync.SyncEngine
import com.trentcowden.things.sync.ThingsList
import com.trentcowden.things.sync.TodoItem
import com.trentcowden.things.sync.listSections
import com.trentcowden.things.sync.movable
import com.trentcowden.things.sync.moveIn
import com.trentcowden.things.sync.projectSections
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val TODAY: LocalDate = LocalDate.parse("2026-11-18")

class SectionMoveTest {
    private val headings = listOf(Heading("H2", "Second", "P", index = 20), Heading("H1", "First", "P", index = 10), Heading("H3", "Empty", "P", index = 30))

    private fun todo(key: String, index: Int, heading: Heading? = null, list: String = "anytime") = TodoItem(
        key,
        Task(uuid = key, list = list, project = "P", index = index, heading = heading?.uuid, headingTitle = heading?.title, headingIndex = heading?.index),
    )

    private val items = listOf(todo("a", 0), todo("b", 10), todo("h1a", 0, headings[1]), todo("h2a", 5, headings[0]), todo("h2b", 9, headings[0]))
    private val sections = projectSections(items, headings)
    private val runs = sections.map { movable(it.items, inProject = true) }

    @Test
    fun `a project shows every heading in order, empty ones too`() {
        assertEquals(
            listOf(null to listOf("a", "b"), "First" to listOf("h1a"), "Second" to listOf("h2a", "h2b"), "Empty" to emptyList()),
            sections.map { s -> s.title to s.items.map { it.key } },
        )
        assertEquals(listOf(MoveTarget.NO_HEADING, "H1", "H2", "H3"), sections.map { it.target })
        assertFalse(projectSections(emptyList(), headings).let { s -> s.all { it.items.isEmpty() && !it.showEmpty } }, "headings alone still show")
    }

    @Test
    fun `from the end of a section a to-do goes into the next one, at the near end`() {
        // Within a section: a plain reorder.
        assertEquals(Move(mapOf("a" to 522)), moveIn(sections, runs, "a", up = false, Ordering.LIST))
        // Down from the last loose one: the top of the first heading.
        assertEquals(Move(mapOf("b" to -512), "H1"), moveIn(sections, runs, "b", up = false, Ordering.LIST))
        // Up from the top of a heading: the bottom of the section above.
        assertEquals(Move(mapOf("h2a" to 512), "H1"), moveIn(sections, runs, "h2a", up = true, Ordering.LIST))
        assertEquals(Move(mapOf("h1a" to 522), MoveTarget.NO_HEADING), moveIn(sections, runs, "h1a", up = true, Ordering.LIST))
        // Into an empty heading.
        assertEquals(Move(mapOf("h2b" to 0), "H3"), moveIn(sections, runs, "h2b", up = false, Ordering.LIST))
        // Nowhere further.
        assertNull(moveIn(sections, runs, "a", up = true, Ordering.LIST))
    }

    @Test
    fun `an empty loose section above the headings can be moved back into`() {
        val noLoose = projectSections(listOf(todo("h1a", 0, headings[1])), headings)
        val r = noLoose.map { movable(it.items, inProject = true) }
        assertEquals(Move(mapOf("h1a" to 0), MoveTarget.NO_HEADING), moveIn(noLoose, r, "h1a", up = true, Ordering.LIST))
    }

    @Test
    fun `Today moves into and out of This Evening, but Anytime's projects stay put`() {
        val list = listOf(
            TodoItem("d1", Task("d1", list = "today", order = 1)), TodoItem("d2", Task("d2", list = "today", order = 2)),
            TodoItem("e1", Task("e1", list = "today", order = 1, evening = true)),
        )
        val today = listSections(ThingsList.TODAY, list, Snapshot(), TODAY)
        val r = today.map { movable(it.items, inProject = false) }
        assertEquals(Move(mapOf("d2" to 1 - 512), MoveTarget.EVENING), moveIn(today, r, "d2", up = false, Ordering.TODAY))
        assertEquals(Move(mapOf("e1" to 2 + 512), MoveTarget.DAY), moveIn(today, r, "e1", up = true, Ordering.TODAY))
        // With no evening to-dos the section is kept (hidden), so the last one can still go down into it.
        val dayOnly = listSections(ThingsList.TODAY, list.take(2), Snapshot(), TODAY)
        assertEquals(MoveTarget.EVENING, moveIn(dayOnly, dayOnly.map { movable(it.items, false) }, "d2", up = false, Ordering.TODAY)?.section)

        val anytime = listOf(
            TodoItem("p1", Task("p1", list = "anytime", project = "P1", projectTitle = "One")),
            TodoItem("p2", Task("p2", list = "anytime", project = "P2", projectTitle = "Two")),
        )
        val s = listSections(ThingsList.ANYTIME, anytime, Snapshot(), TODAY)
        assertNull(moveIn(s, s.map { movable(it.items, false) }, "p1", up = false, Ordering.LIST), "not into another project")
    }

    @Test
    fun `a move into another section shows at once, and isn't merged with reorders`() = runTest {
        val clock = TestClock()
        val relay = FakeRelay(clock)
        relay.push(listOf(Task("a", list = "anytime", project = "P", index = 0), Task("b", list = "today", order = 3)))
        relay.snapshot = relay.snapshot!!.copy(headings = headings)
        var ids = 0
        val engine = SyncEngine(relay, MemoryStore(), clock = { clock() }, newId = { "id${++ids}" })
        engine.sync()
        engine.move(mapOf("a" to 7), Ordering.LIST, task = "a", section = "H3")
        engine.move(mapOf("a" to 8), Ordering.LIST)
        engine.move(mapOf("b" to 1), Ordering.TODAY, task = "b", section = MoveTarget.EVENING)
        assertEquals(3, engine.view.value.queue.ops.size)
        val shown = engine.view.value.overlaid.items.associateBy { it.key }
        assertEquals(Triple("H3", "Empty", 8), shown.getValue("a").task.let { Triple(it.heading, it.headingTitle, it.index) })
        assertTrue(shown.getValue("b").task.evening)
        assertEquals("Empty" to listOf("a"), projectSections(listOf(shown.getValue("a")), headings).last().let { it.title to it.items.map { i -> i.key } })
    }

    // ---- Writes ----

    private fun entry(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject
    private val objects = HashMap<String, CloudObject>().also {
        replay(
            it,
            listOf(
                entry("""{"P":{"t":0,"e":"Task7","p":{"tp":1,"tt":"Project","ss":0,"st":1}}}"""),
                entry("""{"Q":{"t":0,"e":"Task7","p":{"tp":1,"tt":"Other","ss":0,"st":1}}}"""),
                entry("""{"H":{"t":0,"e":"Task7","p":{"tp":2,"tt":"Heading","ss":0,"pr":["P"],"ix":3}}}"""),
                entry("""{"HQ":{"t":0,"e":"Task7","p":{"tp":2,"tt":"Elsewhere","ss":0,"pr":["Q"]}}}"""),
                entry("""{"L":{"t":0,"e":"Task7","p":{"tp":0,"tt":"loose","ss":0,"st":1,"pr":["P"]}}}"""),
                entry("""{"U":{"t":0,"e":"Task7","p":{"tp":0,"tt":"under","ss":0,"st":1,"pr":[],"agr":["H"]}}}"""),
                entry("""{"T":{"t":0,"e":"Task7","p":{"tp":0,"tt":"today","ss":0,"st":1,"sr":${dayEpoch(TODAY)},"tir":${dayEpoch(TODAY)},"dd":${dayEpoch(TODAY.minusDays(2))}}}}"""),
            ),
        )
    }

    private fun write(task: String, section: String, position: Int, ordering: String = Ordering.LIST): JsonObject =
        Writes(objects, TODAY, 5.0).itemsFor(
            OpRequest(id = "1f1c5a8e-1b2c-4d5e-8f90-123456789abc", kind = OpKind.MOVE, task = task, positions = mapOf(task to position), ordering = ordering, section = section),
        )!!.getValue(task)

    @Test
    fun `into or out of a heading is written as Things does`() {
        assertEquals("""{"t":1,"e":"Task7","p":{"pr":[],"agr":["H"],"ix":-4,"md":5.0}}""", write("L", "H", -4).toString())
        assertEquals("""{"t":1,"e":"Task7","p":{"pr":["P"],"agr":[],"ix":9,"md":5.0}}""", write("U", MoveTarget.NO_HEADING, 9).toString())
        assertFailsWith<RejectedException> { write("L", "HQ", 0) }
    }

    @Test
    fun `into This Evening keeps the deadline's day in Today`() {
        val p = write("T", MoveTarget.EVENING, 2, Ordering.TODAY)["p"]!!.jsonObject
        assertEquals("1", p["sb"].toString())
        assertEquals(dayEpoch(TODAY.minusDays(2)).toString(), p["tir"].toString(), "the overdue deadline still comes first")
        assertEquals("2", p["ti"].toString())
    }

    @Test
    fun `the rebuilt account lists headings of open projects, not trashed ones`() {
        val withTrashed = HashMap(objects).also {
            replay(it, listOf(entry("""{"HT":{"t":0,"e":"Task7","p":{"tp":2,"tt":"Gone","ss":0,"tr":true,"pr":["P"]}}}""")))
        }
        val snapshot = buildSnapshot(withTrashed, TODAY)
        assertEquals(listOf(Heading("H", "Heading", "P", 3), Heading("HQ", "Elsewhere", "Q", 0)), snapshot.headings.sortedByDescending { it.index })
        assertEquals("H", snapshot.tasks.single { it.uuid == "U" }.heading)
    }
}
