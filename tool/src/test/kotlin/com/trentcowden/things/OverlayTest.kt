package com.trentcowden.things

import com.trentcowden.things.cloud.Ids
import com.trentcowden.things.model.Area
import com.trentcowden.things.model.Change
import com.trentcowden.things.model.ChecklistItem
import com.trentcowden.things.model.Project
import com.trentcowden.things.model.Snapshot
import com.trentcowden.things.storage.LocalOp
import com.trentcowden.things.storage.LocalQueue
import com.trentcowden.things.sync.overlay
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OverlayTest {
    private val today = LocalDate.parse("2026-11-18")
    private val a = task("A", title = "Water plants")
    private val b = task("B", title = "Email Sam", list = "anytime")
    private val snapshot = Snapshot(
        tasks = listOf(a, b),
        projects = listOf(Project("P", "Work")),
        areas = listOf(Area("R", "Home")),
    )

    private fun op(id: String, change: Change, error: String? = null) = LocalOp(id, 0, change, error = error)
    private fun shown(vararg ops: LocalOp, base: Snapshot? = snapshot) = overlay(base, LocalQueue(ops.toList()), today)

    @Test
    fun `nothing queued shows the account`() {
        val o = shown()
        assertEquals(listOf("A", "B"), o.items.map { it.key })
        assertEquals(0, o.waiting)
    }

    @Test
    fun `a queued completion marks the to-do done, and counts as waiting`() {
        val o = shown(op("1", Change.Complete("A")))
        assertTrue(o.items.first { it.key == "A" }.done)
        assertEquals(1, o.waiting)
        assertEquals(0, shown(op("1", Change.Complete("A")).copy(sentAt = 5)).waiting, "sent: no longer waiting")
    }

    @Test
    fun `reopening a to-do gone from the account shows its copy`() {
        val o = shown(op("1", Change.Reopen("Z", task("Z", title = "Gone"))))
        assertEquals("Gone", o.items.first { it.key == "Z" }.task.title)
        assertNull(shown(op("1", Change.Reopen("Z"))).items.firstOrNull { it.key == "Z" }, "no copy: nothing to show")
    }

    @Test
    fun `adds appear in the Inbox, Today, a project or an area, marked added`() {
        val o = shown(
            op("1", Change.Add("Inbox one")),
            op("2", Change.Add("Today one", today = true)),
            op("3", Change.Add("Work one", list = "P")),
            op("4", Change.Add("Home one", list = "R")),
        )
        val added = o.items.filter { it.added }.associate { it.task.title to it.task }
        assertEquals("inbox", added.getValue("Inbox one").list)
        assertEquals("today", added.getValue("Today one").list)
        assertEquals(listOf("anytime", "P", "Work"), added.getValue("Work one").let { listOf(it.list, it.project, it.projectTitle) })
        assertEquals(listOf("R", "Home", null), added.getValue("Home one").let { listOf(it.area, it.areaTitle, it.project) })
        assertEquals(Ids.forOp("1"), o.items.first { it.task.title == "Inbox one" }.key, "under the Things id it will have")
    }

    @Test
    fun `an add the account has already isn't shown twice`() {
        val key = Ids.forOp("1")
        val o = shown(op("1", Change.Add("Buy milk")), base = snapshot.copy(tasks = snapshot.tasks + task(key, title = "Buy milk", list = "inbox")))
        assertEquals(1, o.items.count { it.key == key })
        assertFalse(o.items.first { it.key == key }.added)
    }

    @Test
    fun `changes to a to-do added here apply to it`() {
        val key = Ids.forOp("1")
        val o = shown(op("1", Change.Add("Buy milk")), op("2", Change.Edit(key, title = "Buy oat milk")), op("3", Change.Complete(key)))
        assertEquals("Buy oat milk" to true, o.items.first { it.key == key }.let { it.task.title to it.done })
    }

    @Test
    fun `edits change title, notes, schedule and deadline at once`() {
        val o = shown(op("1", Change.Edit("B", title = "Email Samuel", notes = "about lunch", whenValue = "tomorrow", deadline = "2026-11-25")))
        val t = o.items.first { it.key == "B" }.task
        assertEquals(listOf("Email Samuel", "about lunch", "upcoming", "2026-11-19", "2026-11-25"), listOf(t.title, t.notes, t.list, t.startDate, t.deadline))
    }

    @Test
    fun `the last change to a to-do wins`() {
        val o = shown(op("1", Change.Edit("A", title = "One")), op("2", Change.Edit("A", title = "Two")))
        assertEquals("Two", o.items.first { it.key == "A" }.task.title)
    }

    @Test
    fun `refused changes are listed, not applied, and don't count as waiting`() {
        val o = shown(op("1", Change.Complete("A"), error = "That to-do is no longer in Things."))
        assertFalse(o.items.first { it.key == "A" }.done)
        assertEquals("Complete “Water plants”", o.failures.single().description)
        assertEquals(0, o.waiting)
    }

    @Test
    fun `with no account fetched yet, adds still show`() {
        val o = shown(op("1", Change.Add("First")), base = null)
        assertEquals(listOf("First"), o.items.map { it.task.title })
    }

    private val withChecklist = snapshot.copy(tasks = listOf(task("L").copy(checklist = listOf(ChecklistItem("c1", "Boiled crab"), ChecklistItem("c2", "Corn")))))
    private fun checklist(vararg ops: LocalOp) = shown(*ops, base = withChecklist).items.single().task.checklist.map { it.title to it.done }

    @Test
    fun `a tick finds its item by uuid, else by title near its position (Things renews the uuids)`() {
        assertEquals(listOf("Boiled crab" to false, "Corn" to true), checklist(op("1", Change.Tick("L", "c2", "Corn", 1, true))))
        assertEquals(listOf("Boiled crab" to true, "Corn" to false), checklist(op("1", Change.Tick("L", "renewed", "Boiled crab", 0, true))))
    }

    @Test
    fun `checklist items are added at the end, renamed and deleted`() {
        assertEquals(
            listOf("Crab" to false, "Potatoes" to false),
            checklist(
                op("1", Change.AddChecklistItem("L", "Potatoes")),
                op("2", Change.RenameChecklistItem("L", "c1", "Boiled crab", 0, "Crab")),
                op("3", Change.DeleteChecklistItem("L", "c2", "Corn", 1)),
            ),
        )
    }

    @Test
    fun `refused checklist changes name the item`() {
        val o = shown(
            op("1", Change.Tick("L", "c1", "Boiled crab", 0, true), error = "gone"),
            op("2", Change.RenameChecklistItem("L", "c2", "Corn", 1, "Maize"), error = "gone"),
            base = withChecklist,
        )
        assertEquals(listOf("Tick “Boiled crab”", "Rename checklist item “Corn”"), o.failures.map { it.description })
    }
}
