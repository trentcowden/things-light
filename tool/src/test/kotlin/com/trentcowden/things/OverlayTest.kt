package com.trentcowden.things

import com.trentcowden.things.api.RelayState
import com.trentcowden.things.api.RemoteOp
import com.trentcowden.things.api.Snapshot
import com.trentcowden.things.storage.LocalOp
import com.trentcowden.things.storage.LocalQueue
import com.trentcowden.things.sync.overlay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OverlayTest {
    private val a = task("A", order = 0)
    private val b = task("B", order = 1)
    private fun state(vararg ops: RemoteOp, tasks: List<com.trentcowden.things.api.Task> = listOf(a, b)) =
        RelayState(Snapshot(tasks = tasks), ops = ops.toList())

    private fun local(id: String, kind: String, task: String? = null, title: String? = null, sentAt: Long? = null,
                      status: String = "pending", cancelled: Boolean = false, whenValue: String? = null,
                      taskCopy: com.trentcowden.things.api.Task? = null, thingsId: String? = null) =
        LocalOp(id = id, kind = kind, createdAt = 0, task = task, title = title, sentAt = sentAt, status = status,
            cancelled = cancelled, whenValue = whenValue, taskCopy = taskCopy, thingsId = thingsId)

    @Test
    fun `no ops shows the snapshot`() {
        val o = overlay(state(), LocalQueue())
        assertEquals(listOf("A", "B"), o.items.map { it.key })
        assertTrue(o.items.none { it.done || it.waiting })
        assertEquals(0, o.waiting)
    }

    @Test
    fun `a queued complete marks the to-do done`() {
        val o = overlay(state(), LocalQueue(listOf(local("1", "complete", task = "A"))))
        assertTrue(o.items.first { it.key == "A" }.done)
        assertFalse(o.items.first { it.key == "B" }.done)
        assertEquals(1, o.waiting)
    }

    @Test
    fun `an undone (cancelled) complete has no effect, even if the relay still lists it`() {
        val remote = RemoteOp(id = "1", kind = "complete", task = "A")
        val o = overlay(state(remote), LocalQueue(listOf(local("1", "complete", task = "A", sentAt = 5, cancelled = true))))
        assertFalse(o.items.first { it.key == "A" }.done)
    }

    @Test
    fun `ops only the relay knows are applied`() {
        val o = overlay(state(RemoteOp(id = "x", kind = "complete", task = "B")), LocalQueue())
        assertTrue(o.items.first { it.key == "B" }.done)
    }

    @Test
    fun `ignored relay ops are left out`() {
        val o = overlay(state(RemoteOp(id = "x", kind = "complete", task = "B")), LocalQueue(ignored = mapOf("x" to 1L)))
        assertFalse(o.items.first { it.key == "B" }.done)
    }

    @Test
    fun `reopening a to-do gone from the snapshot shows the copy`() {
        val gone = task("C", title = "Gone", list = "today", order = 3)
        val o = overlay(state(), LocalQueue(listOf(local("2", "uncomplete", task = "C", taskCopy = gone))))
        val c = o.items.first { it.key == "C" }
        assertEquals("Gone", c.task.title)
        assertFalse(c.done)
        assertTrue(c.waiting)
    }

    @Test
    fun `adds appear in the Inbox, or Today, marked waiting`() {
        val q = LocalQueue(
            listOf(
                local("n1", "add", title = "Milk"),
                local("n2", "add", title = "Call", whenValue = "today"),
            ),
        )
        val o = overlay(state(), q)
        val milk = o.items.first { it.key == "op:n1" }
        assertEquals("inbox", milk.task.list)
        assertTrue(milk.waiting)
        assertEquals("today", o.items.first { it.key == "op:n2" }.task.list)
        // Added ones sort after the Mac's.
        assertTrue(o.items.first { it.key == "op:n2" }.task.order > b.order)
    }

    @Test
    fun `adds filed in a project or an area land in the right place`() {
        val snap = Snapshot(
            tasks = listOf(a),
            projects = listOf(com.trentcowden.things.api.Project("P1", "Home")),
            areas = listOf(com.trentcowden.things.api.Area("A1", "Family")),
        )
        val q = LocalQueue(
            listOf(
                LocalOp(id = "p", kind = "add", createdAt = 0, title = "In project", listId = "P1", listTitle = "Home"),
                LocalOp(id = "r", kind = "add", createdAt = 0, title = "In area", listId = "A1", listTitle = "Family"),
            ),
        )
        val o = overlay(RelayState(snap), q)
        val p = o.items.first { it.key == "op:p" }.task
        assertEquals("P1", p.project)
        assertEquals("Home", p.projectTitle)
        assertEquals("anytime", p.list)
        val r = o.items.first { it.key == "op:r" }.task
        assertNull(r.project)
        assertEquals("A1", r.area)
        assertEquals("Family", r.areaTitle)
    }

    @Test
    fun `an add is shown once the snapshot has its Things id`() {
        val created = task("T1", title = "Milk", list = "inbox")
        val q = LocalQueue(listOf(local("n1", "add", title = "Milk", sentAt = 1, status = "applied", thingsId = "T1")))
        val before = overlay(state(), q)
        assertEquals(1, before.items.count { it.task.title == "Milk" })
        assertEquals("T1", before.items.first { it.task.title == "Milk" }.key)
        val after = overlay(state(tasks = listOf(a, b, created)), q)
        assertEquals(1, after.items.count { it.task.title == "Milk" })
        assertFalse(after.items.first { it.key == "T1" }.waiting)
    }

    @Test
    fun `completing a to-do added here refers to the add`() {
        val q = LocalQueue(listOf(local("n1", "add", title = "Milk"), local("c1", "complete", task = "op:n1")))
        assertTrue(overlay(state(), q).items.first { it.key == "op:n1" }.done)

        // After the add applied, the op: reference resolves to the Things id.
        val applied = LocalQueue(
            listOf(
                local("n1", "add", title = "Milk", sentAt = 1, status = "applied", thingsId = "T1"),
                local("c1", "complete", task = "op:n1", sentAt = 1),
            ),
        )
        val o = overlay(state(tasks = listOf(a, b, task("T1", title = "Milk", list = "inbox"))), applied)
        assertTrue(o.items.first { it.key == "T1" }.done)
    }

    @Test
    fun `edits change title, notes and schedule at once`() {
        val today = java.time.LocalDate.of(2026, 11, 14)
        fun edit(id: String, title: String? = null, notes: String? = null, whenValue: String? = null) =
            LocalOp(id = id, kind = "update", createdAt = 0, task = "A", title = title, notes = notes, whenValue = whenValue)
        fun after(vararg ops: LocalOp) = overlay(state(), LocalQueue(ops.toList()), today).items.first { it.key == "A" }.task

        val t = after(edit("1", title = "New"), edit("2", notes = "n"))
        assertEquals("New", t.title)
        assertEquals("n", t.notes)
        assertEquals("someday", after(edit("1", whenValue = "someday")).list)
        val dated = after(edit("1", whenValue = "2026-12-01"))
        assertEquals("upcoming", dated.list)
        assertEquals("2026-12-01", dated.startDate)
        assertEquals("upcoming", after(edit("1", whenValue = "tomorrow")).list)
        val evening = after(edit("1", whenValue = "someday"), edit("2", whenValue = "evening"))
        assertEquals("today", evening.list)
        assertTrue(evening.evening)
        val anytime = after(edit("1", whenValue = "2026-12-01"), edit("2", whenValue = "anytime"))
        assertEquals("anytime", anytime.list)
        assertNull(anytime.startDate)
    }

    @Test
    fun `failed ops are listed, not applied`() {
        val remote = RemoteOp(id = "f", kind = "complete", task = "A", status = "failed", error = "Things didn't mark it completed")
        val o = overlay(state(remote), LocalQueue())
        assertFalse(o.items.first { it.key == "A" }.done)
        assertEquals(1, o.failures.size)
        assertEquals("Complete “A”", o.failures[0].description)
        assertEquals("Things didn't mark it completed", o.failures[0].error)
        assertEquals(0, o.waiting)
    }

    @Test
    fun `ops refused by the relay are failures`() {
        val q = LocalQueue(listOf(local("r", "add", title = "x", status = "failed").copy(error = "title is required")))
        val o = overlay(state(), q)
        assertNull(o.items.firstOrNull { it.key == "op:r" })
        assertEquals("Add “x”", o.failures.single().description)
    }

    @Test
    fun `skipped ops do nothing`() {
        val o = overlay(state(RemoteOp(id = "s", kind = "complete", task = "A", status = "skipped")), LocalQueue())
        assertFalse(o.items.first { it.key == "A" }.done)
        assertTrue(o.failures.isEmpty())
    }

    @Test
    fun `the last op for a to-do wins`() {
        val q = LocalQueue(
            listOf(
                local("1", "complete", task = "A", sentAt = 1, status = "applied"),
                local("2", "uncomplete", task = "A"),
            ),
        )
        assertFalse(overlay(state(), q).items.first { it.key == "A" }.done)
    }

    @Test
    fun `no state yet still shows what was added here`() {
        val o = overlay(null, LocalQueue(listOf(local("n1", "add", title = "Milk"))))
        assertEquals(listOf("op:n1"), o.items.map { it.key })
    }

    private val list = task("L").copy(
        checklist = listOf(
            com.trentcowden.things.api.ChecklistItem("c1", "Boiled crab"),
            com.trentcowden.things.api.ChecklistItem("c2", "Freezing pots"),
        ),
    )

    private fun check(id: String, item: String, title: String, index: Int, done: Boolean) =
        LocalOp(id = id, kind = "check", createdAt = 0, task = "L", item = item, itemTitle = title, itemIndex = index, done = done)

    @Test
    fun `a check ticks the checklist item`() {
        val o = overlay(state(tasks = listOf(list)), LocalQueue(listOf(check("1", "c2", "Freezing pots", 1, true))))
        assertEquals(listOf(false, true), o.items.single().task.checklist.map { it.done })
        assertEquals(1, o.waiting)
    }

    @Test
    fun `a check finds its item by title and position once Things renewed the uuids`() {
        val renewed = list.copy(checklist = list.checklist.mapIndexed { i, c -> c.copy(uuid = "new$i") })
        val o = overlay(state(tasks = listOf(renewed)), LocalQueue(listOf(check("1", "c1", "Boiled crab", 0, true))))
        assertEquals(listOf(true, false), o.items.single().task.checklist.map { it.done })
    }

    @Test
    fun `a failed check names the item`() {
        val failed = check("1", "c1", "Boiled crab", 0, true).copy(sentAt = 1, status = "failed", error = "checklist item no longer exists")
        val o = overlay(state(tasks = listOf(list)), LocalQueue(listOf(failed)))
        assertEquals("Tick “Boiled crab”", o.failures.single().description)
        assertFalse(o.items.single().task.checklist[0].done)
    }

    private fun edit(id: String, action: String, item: String? = null, itemTitle: String? = null, index: Int? = null, title: String? = null) =
        LocalOp(id = id, kind = "checklist", action = action, createdAt = 0, task = "L", item = item, itemTitle = itemTitle, itemIndex = index, title = title)

    @Test
    fun `checklist items are added at the end, renamed and deleted`() {
        val o = overlay(
            state(tasks = listOf(list)),
            LocalQueue(
                listOf(
                    edit("1", "add", title = "Spark aromatic"),
                    edit("2", "rename", "c1", "Boiled crab", 0, title = "Boiled crabs"),
                    edit("3", "delete", "c2", "Freezing pots", 1),
                    check("4", "op:1", "Spark aromatic", 1, true),
                ),
            ),
        )
        assertEquals(
            listOf("Boiled crabs" to false, "Spark aromatic" to true),
            o.items.single().task.checklist.map { it.title to it.done },
        )
        assertEquals("op:1", o.items.single().task.checklist[1].uuid)
    }

    @Test
    fun `a failed checklist edit names the item`() {
        val failed = edit("1", "delete", "c1", "Boiled crab", 0).copy(sentAt = 1, status = "failed", error = "x")
        assertEquals("Delete checklist item “Boiled crab”", overlay(state(tasks = listOf(list)), LocalQueue(listOf(failed))).failures.single().description)
    }
}
