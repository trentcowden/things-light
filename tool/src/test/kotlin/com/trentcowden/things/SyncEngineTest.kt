package com.trentcowden.things

import com.trentcowden.things.cloud.Ids
import com.trentcowden.things.model.ChecklistItem
import com.trentcowden.things.model.Change
import com.trentcowden.things.model.ListRef
import com.trentcowden.things.model.Task
import com.trentcowden.things.sync.SyncEngine
import com.trentcowden.things.sync.SyncProblem
import com.trentcowden.things.sync.TodoItem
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
    private val backend = FakeBackend()
    private val store = MemoryStore()
    private var ids = 0
    private lateinit var engine: SyncEngine

    private val a = task("A", title = "Water plants")
    private val b = task("B", title = "Email Sam", order = 1)

    @BeforeTest
    fun setUp() {
        backend.push(a, b)
        engine = newEngine()
    }

    private fun newEngine() = SyncEngine(backend, store, clock = { clock() }, newId = { "id${++ids}" })

    private fun items() = engine.view.value.overlaid.items
    private fun item(key: String): TodoItem = items().first { it.key == key }
    private fun queue() = engine.view.value.queue.ops
    private fun sentChanges() = backend.sent.map { it.second }

    @Test
    fun `completing works offline and goes once back online`() = runTest {
        engine.sync()
        backend.offline = true
        engine.toggle(item("A"))
        assertTrue(item("A").done, "instant")
        engine.sync()
        assertEquals(SyncProblem.OFFLINE, engine.view.value.problem)
        assertFalse(queue().single().sent)
        assertEquals(1, engine.view.value.overlaid.waiting)

        backend.offline = false
        backend.push(b) // Things has it now: A is no longer open
        engine.sync()
        assertNull(engine.view.value.problem)
        assertEquals(listOf<Change>(Change.Complete("A", a)), sentChanges())
        assertTrue(queue().isEmpty(), "the fetch after sending shows it, so it leaves the queue")
        assertEquals(listOf("B"), items().map { it.key })
    }

    @Test
    fun `undo before sending sends nothing`() = runTest {
        engine.sync()
        engine.toggle(item("A"))
        engine.toggle(item("A"))
        assertTrue(queue().isEmpty())
        engine.sync()
        assertTrue(backend.sent.isEmpty())
        assertFalse(item("A").done)
    }

    @Test
    fun `undo after it was sent reopens it`() = runTest {
        engine.sync()
        engine.toggle(item("A"))
        backend.push(b)
        engine.sync()
        // Still shown, crossed out, on the screen it was completed on; tapping it again reopens it.
        engine.toggle(TodoItem("A", a, done = true))
        engine.sync()
        assertEquals(listOf(Change.Complete("A", a), Change.Reopen("A", a)), sentChanges())
    }

    @Test
    fun `reopening a to-do gone from the account shows it again until the account has it`() = runTest {
        engine.sync()
        engine.toggle(item("A"))
        engine.sync()
        backend.push(b)
        engine.sync()
        assertNull(items().firstOrNull { it.key == "A" })
        engine.toggle(TodoItem("A", a, done = true))
        assertEquals("Water plants", item("A").task.title, "shown again from the copy")
        assertFalse(item("A").done)
    }

    @Test
    fun `a change whose reply was lost is resent with the same id, undoing it then sends the opposite`() = runTest {
        engine.sync()
        engine.toggle(item("A"))
        backend.dropNextReply = true
        engine.sync()
        assertEquals(SyncProblem.OFFLINE, engine.view.value.problem)
        assertTrue(queue().single().attempted, "it may be in Things")
        assertFalse(queue().single().sent)

        // Undone after it was tried: it can't just be dropped, so the opposite goes too.
        engine.toggle(item("A"))
        assertTrue(queue().last().change is Change.Reopen)
        engine.sync()
        assertEquals(listOf("id1", "id1", "id2"), backend.sent.map { it.first }, "resent as the same change (Things takes it once), then the reopen")
    }

    @Test
    fun `an add is shown at once, last, under the Things id it will have, changes to it refer to that`() = runTest {
        engine.sync()
        val key = engine.add("Buy milk", today = true, list = null)
        assertEquals(Ids.forOp("id1"), key)
        val added = item(key)
        assertTrue(added.added)
        assertEquals("today", added.task.list)
        engine.toggle(added)
        engine.sync()
        assertEquals(listOf(Change.Add("Buy milk", today = true), Change.Complete(key, added.task)), sentChanges())
    }

    @Test
    fun `an add stays visible until the account has it, and isn't shown twice after`() = runTest {
        engine.sync()
        val key = engine.add("Buy milk", today = false, list = ListRef("P", "Work"))
        backend.offline = true
        engine.sync()
        assertEquals("Buy milk", item(key).task.title)
        backend.offline = false
        backend.push(a, b, Task(key, "Buy milk", list = "anytime", project = "P"))
        engine.sync()
        assertEquals(1, items().count { it.key == key })
        assertFalse(item(key).added, "the account's own copy now")
    }

    @Test
    fun `edits show at once, are sent, and settle into the account`() = runTest {
        engine.sync()
        engine.update(item("A"), title = "Water the plants", notes = "the ferns", whenValue = "someday")
        item("A").task.let {
            assertEquals("Water the plants", it.title)
            assertEquals("the ferns", it.notes)
            assertEquals("someday", it.list)
        }
        engine.sync()
        assertEquals(listOf<Change>(Change.Edit("A", "Water the plants", "the ferns", "someday")), sentChanges())
        assertTrue(queue().isEmpty())
    }

    @Test
    fun `an edit that changes nothing isn't queued, and repeating templates can't be changed`() = runTest {
        engine.sync()
        engine.update(item("A"), title = "  ")
        assertTrue(queue().isEmpty())
        backend.push(a, task("R").copy(repeating = true))
        engine.sync()
        engine.update(item("R"), title = "New")
        engine.toggle(item("R"))
        assertTrue(queue().isEmpty())
    }

    @Test
    fun `refused changes become failures, and dismissing clears them`() = runTest {
        engine.sync()
        backend.refuse = { "That to-do is no longer in Things." }
        engine.toggle(item("A"))
        engine.sync()
        val failure = engine.view.value.overlaid.failures.single()
        assertEquals("Complete “Water plants”" to "That to-do is no longer in Things.", failure.description to failure.error)
        assertFalse(item("A").done, "not applied")
        backend.refuse = { null }
        engine.sync()
        assertTrue(backend.sent.isEmpty(), "never sent again")
        engine.dismiss(failure.id)
        assertTrue(engine.view.value.overlaid.failures.isEmpty())
    }

    @Test
    fun `the queue and last fetched account survive a restart`() = runTest {
        engine.sync()
        backend.offline = true
        engine.toggle(item("A"))
        val restarted = newEngine()
        assertTrue(restarted.view.value.overlaid.items.first { it.key == "A" }.done)
        assertEquals(listOf("A", "B"), restarted.view.value.overlaid.items.map { it.key })
    }

    @Test
    fun `complete, undo, complete again sends one completion`() = runTest {
        engine.sync()
        engine.toggle(item("A"))
        engine.toggle(item("A"))
        engine.toggle(item("A"))
        engine.sync()
        assertEquals(listOf<Change>(Change.Complete("A", a)), sentChanges())
    }

    private val withChecklist = task("L").copy(checklist = listOf(ChecklistItem("c1", "Boiled crab"), ChecklistItem("c2", "Corn")))

    @Test
    fun `ticking and unticking before it's sent leaves nothing to send`() = runTest {
        backend.push(withChecklist)
        engine.sync()
        engine.check(item("L"), 0, true)
        assertTrue(item("L").task.checklist[0].done)
        engine.check(item("L"), 0, false)
        assertTrue(queue().isEmpty())
    }

    @Test
    fun `a tick is sent with the item's uuid, title and position, unticking after sends an untick`() = runTest {
        backend.push(withChecklist)
        engine.sync()
        engine.check(item("L"), 1, true)
        engine.sync()
        engine.check(item("L"), 1, false)
        engine.sync()
        assertEquals(listOf<Change>(Change.Tick("L", "c2", "Corn", 1, true), Change.Tick("L", "c2", "Corn", 1, false)), sentChanges())
    }

    @Test
    fun `checklist edits go in order, and an item added here can be ticked at once`() = runTest {
        backend.push(withChecklist)
        engine.sync()
        engine.addChecklistItem(item("L"), "Potatoes")
        val added = item("L").task.checklist.last()
        assertEquals(Ids.forOp("id1") to "Potatoes", added.uuid to added.title)
        engine.check(item("L"), 2, true)
        engine.renameChecklistItem(item("L"), 0, "Crab")
        engine.deleteChecklistItem(item("L"), 1)
        assertEquals(listOf("Crab" to false, "Potatoes" to true), item("L").task.checklist.map { it.title to it.done })
        engine.sync()
        assertEquals(
            listOf(
                Change.AddChecklistItem("L", "Potatoes"),
                Change.Tick("L", added.uuid, "Potatoes", 2, true),
                Change.RenameChecklistItem("L", "c1", "Boiled crab", 0, "Crab"),
                Change.DeleteChecklistItem("L", "c2", "Corn", 1),
            ),
            sentChanges(),
        )
    }

    @Test
    fun `repeating to-dos' checklists can't be changed here`() = runTest {
        backend.push(withChecklist.copy(repeating = true))
        engine.sync()
        engine.check(item("L"), 0, true)
        engine.addChecklistItem(item("L"), "x")
        engine.deleteChecklistItem(item("L"), 0)
        assertTrue(queue().isEmpty())
    }
}
