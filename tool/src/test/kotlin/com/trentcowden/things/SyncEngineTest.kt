package com.trentcowden.things

import com.trentcowden.things.api.OpStatus
import com.trentcowden.things.sync.SyncEngine
import com.trentcowden.things.sync.SyncProblem
import com.trentcowden.things.sync.TodoItem
import com.trentcowden.things.sync.canonical
import com.trentcowden.things.sync.visibleItems
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncEngineTest {
    private val clock = TestClock()
    private val relay = FakeRelay(clock)
    private val store = MemoryStore()
    private var ids = 0
    private lateinit var engine: SyncEngine

    private val a = task("A", title = "Water plants")
    private val b = task("B", title = "Email Sam", order = 1)

    @BeforeTest
    fun setUp() {
        relay.push(listOf(a, b))
        engine = newEngine()
    }

    private fun newEngine() = SyncEngine(relay, store, clock = { clock() }, newId = { "id${++ids}" })

    private fun items() = engine.view.value.overlaid.items
    private fun item(key: String): TodoItem = items().first { it.key == key }
    private fun queue() = engine.view.value.queue.ops

    /** The Mac's run: apply every pending op (completes remove the to-do), then push a snapshot. */
    private fun macRun(created: Map<String, String> = emptyMap()) {
        val tasks = relay.snapshot!!.tasks.toMutableList()
        for (id in relay.pendingIds()) {
            val op = relay.op(id)!!
            when (op.kind) {
                "add" -> {
                    val uuid = created.getValue(id)
                    tasks += task(uuid, title = op.title!!, list = if (op.whenValue == "today") "today" else "inbox", order = 50)
                    relay.settle(id, thingsId = uuid)
                }
                "complete" -> {
                    tasks.removeAll { it.uuid == op.task }
                    relay.settle(id)
                }
                "uncomplete" -> relay.settle(id)
            }
        }
        relay.push(tasks)
    }

    @Test
    fun `completing works offline and syncs later`() = runTest {
        engine.sync()
        relay.offline = true
        engine.toggle(item("A"))
        assertTrue(item("A").done) // instant
        engine.sync()
        assertEquals(SyncProblem.OFFLINE, engine.view.value.problem)
        assertFalse(queue().single().sent)
        assertEquals(1, engine.view.value.overlaid.waiting)

        relay.offline = false
        engine.sync()
        assertNull(engine.view.value.problem)
        assertTrue(queue().single().sent)
        assertEquals(listOf("id1"), relay.pendingIds())
        assertTrue(item("A").done) // still pending on the relay

        macRun()
        engine.sync()
        assertTrue(queue().isEmpty(), "reflected in the snapshot, so it leaves the queue")
        assertTrue(items().none { it.key == "A" })
        assertEquals(0, engine.view.value.overlaid.waiting)
    }

    @Test
    fun `undo before sending never touches the relay`() = runTest {
        engine.sync()
        relay.offline = true
        engine.toggle(item("A"))
        engine.toggle(item("A"))
        assertFalse(item("A").done)
        assertTrue(queue().isEmpty())
        relay.offline = false
        engine.sync()
        assertTrue(relay.posted.isEmpty())
    }

    @Test
    fun `undo while pending deletes it from the relay`() = runTest {
        engine.sync()
        engine.toggle(item("A"))
        engine.sync()
        assertEquals(listOf("id1"), relay.pendingIds())

        engine.toggle(item("A"))
        assertFalse(item("A").done, "undo shows at once")
        engine.sync()
        assertEquals(listOf("id1"), relay.deleted)
        assertTrue(relay.pendingIds().isEmpty())
        assertTrue(queue().isEmpty())
        assertFalse(item("A").done)
    }

    @Test
    fun `undo after the Mac applied it sends uncomplete`() = runTest {
        engine.sync()
        engine.toggle(item("A"))
        engine.sync()
        val copy = item("A")
        relay.settle("id1") // applied, but no new snapshot yet
        engine.sync()
        assertEquals(OpStatus.APPLIED, queue().single().status)
        assertTrue(item("A").done)

        engine.toggle(copy.copy(done = true))
        assertFalse(item("A").done)
        engine.sync()
        assertEquals("uncomplete", relay.op("id2")!!.kind)
        assertEquals(listOf("id2"), relay.pendingIds())
    }

    @Test
    fun `undo that loses the race to the Mac (409) sends the opposite`() = runTest {
        engine.sync()
        engine.toggle(item("A"))
        engine.sync()
        // The phone still thinks it's pending; the Mac applies it before the undo arrives.
        relay.settle("id1")
        engine.toggle(item("A"))
        engine.sync()
        assertTrue(relay.deleted.isEmpty())
        assertEquals("uncomplete", relay.op("id2")!!.kind)
        assertFalse(item("A").done)
    }

    @Test
    fun `reopening a to-do that's gone from the snapshot shows it again`() = runTest {
        engine.sync()
        val shown = item("A")
        engine.toggle(shown)
        engine.sync()
        macRun()
        engine.sync()
        assertTrue(items().none { it.key == "A" })

        // The list screen still shows it checked; tapping it reopens it.
        engine.toggle(shown.copy(done = true))
        assertEquals("Water plants", item("A").task.title)
        assertFalse(item("A").done)
        engine.sync()
        assertEquals("uncomplete", relay.op("id2")!!.kind)
        assertEquals("A", relay.op("id2")!!.task)
    }

    @Test
    fun `a post whose reply was lost is deleted on undo`() = runTest {
        engine.sync()
        engine.toggle(item("A"))
        relay.dropNextReply = true
        engine.sync()
        assertEquals(SyncProblem.OFFLINE, engine.view.value.problem)
        assertFalse(queue().single().sent)
        assertEquals(listOf("id1"), relay.pendingIds(), "the relay got it")

        engine.toggle(item("A"))
        engine.sync()
        // The cancelled op had been attempted, so the relay is asked to drop it.
        assertTrue(relay.pendingIds().isEmpty())
        assertTrue(queue().isEmpty())
        assertFalse(item("A").done)
    }

    @Test
    fun `resending after a lost reply is safe`() = runTest {
        engine.sync()
        engine.toggle(item("A"))
        relay.dropNextReply = true
        engine.sync()
        engine.sync()
        assertEquals(listOf("id1", "id1"), relay.posted)
        assertEquals(listOf("id1"), relay.pendingIds())
        assertTrue(queue().single().sent)
    }

    @Test
    fun `add, then complete it before the Mac creates it`() = runTest {
        engine.sync()
        relay.offline = true
        val key = engine.add("things-light test (safe to delete)", today = true, list = null)
        assertEquals("op:id1", key)
        assertTrue(item(key).waiting)
        assertEquals("today", item(key).task.list)
        engine.toggle(item(key))
        assertTrue(item(key).done)

        relay.offline = false
        engine.sync()
        assertEquals(listOf("id1", "id2"), relay.posted, "in order")
        assertEquals("op:id1", relay.op("id2")!!.task)
        assertEquals("today", relay.op("id1")!!.whenValue)

        // The Mac creates it, then completes it.
        relay.settle("id1", thingsId = "T1")
        relay.settle("id2")
        relay.push(listOf(a, b))
        engine.sync()
        assertTrue(queue().isEmpty())
        assertTrue(items().none { it.task.title.startsWith("things-light test") })
    }

    @Test
    fun `completing a just-added to-do doesn't duplicate it when the Mac catches up`() = runTest {
        // The bug: add, tap it right away, then the Mac creates it and pushes a snapshot before
        // the phone ever saw its Things id. The completion (for "op:id1") must still find it.
        engine.sync()
        val key = engine.add("Plan petersons meal", today = false, list = null)
        engine.sync()
        val shown = item(key)
        engine.toggle(shown) // complete "op:id1"
        val kept = mapOf(shown.key to shown) // what the screen keeps

        relay.settle("id1", thingsId = "T1")
        relay.push(relay.snapshot!!.tasks + task("T1", title = "Plan petersons meal", list = "anytime"))
        engine.sync() // the add is no longer listed: its Things id is looked up

        val overlaid = engine.view.value.overlaid
        assertEquals("T1", overlaid.canonical("op:id1"))
        val plan = overlaid.items.filter { it.task.title == "Plan petersons meal" }
        assertEquals(listOf("T1"), plan.map { it.key })
        assertTrue(plan.single().done)
        val visible = visibleItems(overlaid.items, kept, overlaid::canonical).filter { it.task.title == "Plan petersons meal" }
        assertEquals(1, visible.size, "one row, not the phone's copy plus the real one")
        assertTrue(visible.single().done)
        assertEquals(1, relay.pendingIds().size) // the completion, waiting for the Mac

        // Undo from the kept row: it cancels the completion, still one row.
        engine.toggle(visible.single())
        engine.sync()
        assertTrue(relay.pendingIds().isEmpty())
        val after = engine.view.value.overlaid
        val again = visibleItems(after.items, kept, after::canonical).filter { it.task.title == "Plan petersons meal" }
        assertEquals(1, again.size)
        assertFalse(again.single().done)
    }

    @Test
    fun `the alias outlives the add, so later references still resolve`() = runTest {
        engine.sync()
        engine.add("Milk", today = false, list = null)
        engine.sync()
        relay.settle("id1", thingsId = "T1")
        relay.push(relay.snapshot!!.tasks + task("T1", title = "Milk", list = "inbox"))
        engine.sync()
        assertTrue(queue().isEmpty())
        assertEquals("T1", engine.view.value.queue.aliases["id1"])
        // An op made earlier against "op:id1" that's still around resolves to T1.
        engine.toggle(TodoItem("op:id1", task("op:id1", title = "Milk", list = "inbox")))
        assertTrue(item("T1").done)
    }

    @Test
    fun `edits show at once, are sent, and settle into the snapshot`() = runTest {
        engine.sync()
        relay.offline = true
        engine.update(item("A"), title = "Water the plants", notes = "the big ones", whenValue = "someday")
        engine.update(item("B"), title = "   ") // blank title: nothing to send
        assertEquals("Water the plants", item("A").task.title)
        assertEquals("someday", item("A").task.list)
        assertEquals(1, queue().size)

        relay.offline = false
        engine.sync()
        val sent = relay.op("id1")!!
        assertEquals("update", sent.kind)
        assertEquals("A", sent.task)
        assertEquals("Water the plants", sent.title)
        assertEquals("the big ones", sent.notes)
        assertEquals("someday", sent.whenValue)

        relay.settle("id1")
        relay.push(listOf(a.copy(title = "Water the plants", notes = "the big ones", list = "someday"), b))
        engine.sync()
        assertTrue(queue().isEmpty())
        assertEquals("Water the plants", item("A").task.title)
    }

    @Test
    fun `editing a to-do added here refers to the add, and repeating templates can't be edited`() = runTest {
        engine.sync()
        val key = engine.add("Milk", today = false, list = null)
        engine.update(item(key), notes = "oat")
        assertEquals("oat", item(key).task.notes)
        engine.sync()
        assertEquals("op:id1", relay.op("id2")!!.task)

        engine.update(TodoItem("R", task("R").copy(repeating = true)), title = "nope")
        assertEquals(2, queue().size)
    }

    @Test
    fun `an add stays visible until the snapshot has it`() = runTest {
        engine.sync()
        engine.add("Milk", today = false, list = null)
        engine.sync()
        relay.settle("id1", thingsId = "T1")
        engine.sync()
        assertEquals("T1", items().single { it.task.title == "Milk" }.key)
        macRun()
        relay.push(relay.snapshot!!.tasks + task("T1", title = "Milk", list = "inbox"))
        engine.sync()
        assertTrue(queue().isEmpty())
        val milk = items().single { it.task.title == "Milk" }
        assertEquals("T1", milk.key)
        assertFalse(milk.waiting)
    }

    @Test
    fun `refused ops become failures, and dismissing clears them`() = runTest {
        engine.sync()
        engine.add("   ", today = false, list = null) // the fake relay refuses blank titles
        engine.sync()
        assertNull(engine.view.value.problem, "a refusal isn't a sync problem")
        val failure = engine.view.value.overlaid.failures.single()
        assertEquals("title is required (max 500 chars)", failure.error)
        engine.dismiss(failure.id)
        assertTrue(engine.view.value.overlaid.failures.isEmpty())
        assertTrue(queue().isEmpty())
    }

    @Test
    fun `failures from the Mac show until dismissed, then stay hidden`() = runTest {
        engine.sync()
        engine.toggle(item("A"))
        engine.sync()
        relay.settle("id1", status = OpStatus.FAILED, error = "Things didn't mark it completed")
        engine.sync()
        val failure = engine.view.value.overlaid.failures.single()
        assertFalse(item("A").done)
        engine.dismiss(failure.id)
        engine.sync() // the relay still lists it for 7 days
        assertTrue(engine.view.value.overlaid.failures.isEmpty())
    }

    @Test
    fun `the queue and last state survive a restart`() = runTest {
        engine.sync()
        relay.offline = true
        engine.toggle(item("B"))
        engine = newEngine()
        assertTrue(item("B").done)
        assertEquals(2, items().size)
        relay.offline = false
        engine.sync()
        assertEquals(listOf("id1"), relay.pendingIds())
    }

    @Test
    fun `complete, undo, complete again ends up completed once`() = runTest {
        engine.sync()
        engine.toggle(item("A"))
        engine.sync()
        engine.toggle(item("A")) // undo: marks id1 cancelled
        engine.toggle(item("A")) // and complete again: a new op
        engine.sync()
        assertTrue(item("A").done)
        assertEquals(listOf("id2"), relay.pendingIds())
    }

    private val withList = task("L", title = "Elden Ring").copy(
        checklist = listOf(
            com.trentcowden.things.api.ChecklistItem("c1", "Boiled crab"),
            com.trentcowden.things.api.ChecklistItem("c2", "Freezing pots"),
        ),
    )

    @Test
    fun `ticking a checklist item and unticking it before it's sent leaves nothing to send`() = runTest {
        relay.push(listOf(withList))
        engine.sync()
        engine.check(item("L"), 1, true)
        assertTrue(item("L").task.checklist[1].done)
        engine.check(item("L"), 1, false)
        assertFalse(item("L").task.checklist[1].done)
        assertTrue(queue().isEmpty())
        engine.sync()
        assertTrue(relay.posted.isEmpty())
    }

    @Test
    fun `a tick is sent with the item's uuid, title and position`() = runTest {
        relay.push(listOf(withList))
        engine.sync()
        engine.check(item("L"), 0, true)
        engine.sync()
        val op = relay.op("id1")!!
        assertEquals(listOf("check", "L", "c1", "Boiled crab", "0", "true"), listOf(op.kind, op.task, op.item, op.itemTitle, op.itemIndex.toString(), op.done.toString()))
    }

    @Test
    fun `unticking after the Mac applied the tick sends an untick`() = runTest {
        relay.push(listOf(withList))
        engine.sync()
        engine.check(item("L"), 0, true)
        engine.sync()
        relay.settle("id1")
        engine.sync()
        engine.check(item("L"), 0, false)
        assertFalse(item("L").task.checklist[0].done)
        engine.sync()
        assertEquals(false, relay.op("id2")!!.done)
    }

    @Test
    fun `unticking while the tick is pending on the relay deletes it there`() = runTest {
        relay.push(listOf(withList))
        engine.sync()
        engine.check(item("L"), 0, true)
        engine.sync()
        engine.check(item("L"), 0, false)
        engine.sync()
        assertEquals(listOf("id1"), relay.deleted)
        assertFalse(item("L").task.checklist[0].done)
        assertTrue(queue().isEmpty())
    }

    @Test
    fun `checklist edits are sent in order and an item added here can be ticked at once`() = runTest {
        relay.push(listOf(withList))
        engine.sync()
        engine.addChecklistItem(item("L"), "  Spark aromatic ")
        engine.check(item("L"), 2, true)
        engine.renameChecklistItem(item("L"), 0, "Boiled crabs")
        engine.renameChecklistItem(item("L"), 0, "Boiled crabs") // unchanged: nothing sent
        engine.deleteChecklistItem(item("L"), 1)
        assertEquals(listOf("Boiled crabs" to false, "Spark aromatic" to true), item("L").task.checklist.map { it.title to it.done })
        engine.sync()
        val sent = relay.pendingIds().map { relay.op(it)!! }
        assertEquals(listOf("add", null, "rename", "delete"), sent.map { it.action })
        assertEquals("Spark aromatic", sent[0].title)
        assertEquals(listOf("op:id1", "Spark aromatic", "2"), listOf(sent[1].item, sent[1].itemTitle, sent[1].itemIndex.toString()))
        assertEquals(listOf("c2", "1"), listOf(sent[3].item, sent[3].itemIndex.toString()))
    }

    @Test
    fun `repeating to-dos' checklists can't be changed here`() = runTest {
        relay.push(listOf(withList.copy(repeating = true)))
        engine.sync()
        engine.addChecklistItem(item("L"), "x")
        engine.check(item("L"), 0, true)
        engine.deleteChecklistItem(item("L"), 0)
        assertTrue(queue().isEmpty())
    }
}
