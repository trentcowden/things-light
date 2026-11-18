package com.trentcowden.things

import com.trentcowden.things.model.Area
import com.trentcowden.things.cloud.CloudAccount
import com.trentcowden.things.model.Project
import com.trentcowden.things.cloud.Ids
import com.trentcowden.things.model.Change
import com.trentcowden.things.model.MoveTarget
import com.trentcowden.things.model.Ordering
import com.trentcowden.things.model.Snapshot
import com.trentcowden.things.storage.CachedState
import com.trentcowden.things.storage.ConfigStore
import com.trentcowden.things.storage.FileSyncStore
import com.trentcowden.things.storage.LocalOp
import com.trentcowden.things.storage.LocalQueue
import com.trentcowden.things.sync.SyncProblem
import com.trentcowden.things.sync.SyncView
import com.trentcowden.things.sync.TodoItem
import com.trentcowden.things.sync.dayLabel
import com.trentcowden.things.sync.detailLine
import com.trentcowden.things.sync.homeProject
import com.trentcowden.things.sync.laterCount
import com.trentcowden.things.sync.projectItems
import com.trentcowden.things.sync.projectSections
import com.trentcowden.things.sync.sidebarProjects
import com.trentcowden.things.sync.problemLine
import com.trentcowden.things.sync.statusLine
import com.trentcowden.things.sync.visibleItems
import java.io.File
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ListsTest {
    private val today = LocalDate.of(2026, 11, 14) // a Saturday

    private fun item(t: com.trentcowden.things.model.Task, done: Boolean = false, waiting: Boolean = false) =
        TodoItem(t.uuid, t, done, waiting)

    private fun inProject(uuid: String, list: String, order: Int, heading: String? = null, index: Int? = null, headingIndex: Int? = null) =
        item(task(uuid, list = list, order = order).copy(project = "P", headingTitle = heading, index = index, headingIndex = headingIndex))

    @Test
    fun `a project without Things' own order puts loose first, then headings, by list and position`() {
        val items = listOf(
            inProject("someday", "someday", 0),
            inProject("h2", "anytime", 1, heading = "Later"),
            inProject("any", "anytime", 5),
            inProject("today", "today", 3),
            inProject("h1", "today", 0, heading = "Now"),
        )
        val s = projectSections(items)
        assertEquals(listOf(null, "Now", "Later"), s.map { it.title }) // headings by their soonest to-do
        assertEquals(listOf("today", "any", "someday"), s[0].items.map { it.key })
    }

    @Test
    fun `a project with Things' own order uses it, with phone adds last`() {
        val added = TodoItem("n", task("n", list = "anytime").copy(project = "P"), added = true)
        val items = listOf(
            added,
            inProject("b", "today", 0, index = 2),
            inProject("a", "someday", 9, index = -5),
            inProject("y", "anytime", 0, heading = "Second", index = 1, headingIndex = 2),
            inProject("x", "anytime", 1, heading = "First", index = 1, headingIndex = -1),
        )
        val s = projectSections(items)
        assertEquals(listOf(null, "First", "Second"), s.map { it.title })
        assertEquals(listOf("b", "n", "a"), s[0].items.map { it.key }) // "a" is Someday: later items go last
    }

    @Test
    fun `later items go below the rest, soonest first, Someday last, whatever Things' index says`() {
        val items = listOf(
            item(task("ridwell", list = "upcoming").copy(project = "P", index = -100, startDate = "2026-11-26")),
            item(task("someday", list = "someday").copy(project = "P", index = -200)),
            item(task("litter", list = "upcoming").copy(project = "P", index = -300, startDate = "2026-12-06")),
            item(task("petersons", list = "anytime").copy(project = "P", index = 50)),
            item(task("first", list = "anytime").copy(project = "P", index = 10)),
            item(task("today", list = "today").copy(project = "P", index = 20)),
        )
        assertEquals(
            listOf("first", "today", "petersons", "ridwell", "litter", "someday"),
            projectSections(items).single().items.map { it.key },
        )
    }

    @Test
    fun `later items (Upcoming, Someday) are hidden unless shown`() {
        val items = listOf(
            inProject("now", "anytime", 0),
            inProject("soon", "upcoming", 0),
            inProject("maybe", "someday", 0),
            item(task("elsewhere", list = "anytime")),
        )
        assertEquals(listOf("now"), projectItems("P", items, showLater = false).map { it.key })
        assertEquals(listOf("now", "soon", "maybe"), projectItems("P", items, showLater = true).map { it.key })
        assertEquals(2, laterCount("P", items))
    }

    private val snapshot = Snapshot(
        projects = listOf(
            Project("w", "Work", area = "t", areaTitle = "Trent"),
            Project("loose", "Loose"),
            Project("p", "Personal", area = "t", areaTitle = "Trent"),
            Project("b", "To do", area = "b", areaTitle = "Bethany"),
        ),
        areas = listOf(Area("t", "Trent"), Area("b", "Bethany"), Area("empty", "Empty")),
    )

    @Test
    fun `projects are laid out like Things' sidebar`() {
        val tree = sidebarProjects(snapshot)
        assertEquals(listOf(null, "Trent", "Bethany"), tree.map { it.first?.title })
        assertEquals(listOf("Work", "Personal"), tree[1].second.map { it.title })
    }

    @Test
    fun `the home project is the chosen one, else the first in the sidebar`() {
        assertEquals("b", homeProject(snapshot, "b")!!.uuid)
        assertEquals("loose", homeProject(snapshot, null)!!.uuid)
        assertEquals("loose", homeProject(snapshot, "deleted")!!.uuid)
        val noLoose = snapshot.copy(projects = snapshot.projects.filter { it.uuid != "loose" })
        assertEquals("w", homeProject(noLoose, null)!!.uuid)
        assertNull(homeProject(null, null))
    }

    @Test
    fun `detail line says when, whether it repeats, and the deadline`() {
        assertEquals("Tomorrow · repeats", detailLine(item(task("r", list = "upcoming").copy(startDate = "2026-11-15", repeating = true)), today))
        assertEquals("Sun, Dec 6", detailLine(item(task("c", list = "upcoming").copy(startDate = "2026-12-06")), today))
        val ticked = listOf(com.trentcowden.things.model.ChecklistItem("1", "a", done = true), com.trentcowden.things.model.ChecklistItem("2", "b"))
        assertEquals("1/2", detailLine(item(task("k", list = "anytime").copy(checklist = ticked)), today))
        assertEquals("This Evening", detailLine(item(task("e", evening = true)), today))
        assertEquals("Someday", detailLine(item(task("s", list = "someday")), today))
        assertEquals("due tomorrow", detailLine(item(task("a", list = "anytime").copy(deadline = "2026-11-15"), waiting = true), today))
        assertNull(detailLine(item(task("n", list = "anytime")), today))
    }

    @Test
    fun `day labels`() {
        assertEquals("Today", dayLabel("2026-11-14", today))
        assertEquals("Tomorrow", dayLabel("2026-11-15", today))
        assertEquals("Wednesday", dayLabel("2026-11-18", today))
        assertEquals("Friday", dayLabel("2026-11-20", today))
        assertEquals("Sat, Nov 21", dayLabel("2026-11-21", today))
        assertEquals("garbage", dayLabel("garbage", today))
    }

    @Test
    fun `completed to-dos stay on the screen they were completed on`() {
        val a = item(task("A"))
        val b = item(task("B"))
        val overlay = listOf(a.copy(done = true), b.copy(done = true))
        // Only A was tapped here; B was completed elsewhere (or before).
        assertEquals(listOf("A"), visibleItems(overlay, mapOf("A" to a)).map { it.key })
        // A's completion reached Things and it left the snapshot: still shown, checked.
        val gone = visibleItems(listOf(b), mapOf("A" to a))
        assertEquals(listOf("B", "A"), gone.map { it.key })
        assertTrue(gone.last().done)
    }

    private fun view(problem: SyncProblem? = null, waiting: Int = 0, message: String? = null) = SyncView(
        cached = CachedState(Snapshot(), 0),
        queue = LocalQueue(List(waiting) { LocalOp(id = "w$it", createdAt = 0, change = Change.Add("x")) }),
        problem = problem,
        problemMessage = message,
    )

    @Test
    fun `status line is quiet unless something's worth saying`() {
        assertNull(statusLine(view()))
        assertEquals("2 changes waiting", statusLine(view(waiting = 2)))
        assertEquals("Offline · 1 change waiting", statusLine(view(SyncProblem.OFFLINE, waiting = 1)))
        assertEquals("Offline", statusLine(view(SyncProblem.OFFLINE)))
        assertEquals("Check Settings.", statusLine(view(SyncProblem.UNAUTHORIZED, message = "Check Settings.")))
    }

    @Test
    fun `the list shows only problems`() {
        assertNull(problemLine(view(waiting = 2)))
        assertEquals("Offline · 1 change waiting", problemLine(view(SyncProblem.OFFLINE, waiting = 1)))
    }
}

class StorageTest {
    @Test
    fun `the password and history key are sealed on disk and read back`() {
        val dir = tempDir()
        ConfigStore.resetForTest()
        ConfigStore.init(dir, FakeCipher)
        assertFalse(ConfigStore.hasAccount)
        assertNull(ConfigStore.account)

        ConfigStore.setEmail("  me@example.com ")
        assertFalse(ConfigStore.hasAccount, "no password yet")
        ConfigStore.setPassword("hunter2 with spaces ")
        ConfigStore.setHistoryKey("history-key-123")
        val onDisk = File(dir, "config.json").readText()
        assertFalse("hunter2" in onDisk, "password never in plain text")
        assertFalse("history-key-123" in onDisk, "history key never in plain text")

        ConfigStore.resetForTest()
        ConfigStore.init(dir, FakeCipher)
        assertEquals(CloudAccount("me@example.com", "hunter2 with spaces ", "history-key-123"), ConfigStore.account)

        ConfigStore.setHomeProject("P1")
        ConfigStore.resetForTest()
        ConfigStore.init(dir, FakeCipher)
        assertEquals("P1", ConfigStore.homeProject)
        assertEquals("history-key-123", ConfigStore.account!!.historyKey, "setting the home project keeps the account")

        ConfigStore.setPassword("new")
        assertNull(ConfigStore.account!!.historyKey, "a new password signs in again")
        ConfigStore.setHistoryKey("k2")
        ConfigStore.setEmail("other@example.com")
        assertNull(ConfigStore.account!!.historyKey, "another account signs in again")
        ConfigStore.resetForTest()
    }

    @Test
    fun `a password that can't be opened counts as unset`() {
        val dir = tempDir()
        ConfigStore.resetForTest()
        ConfigStore.init(dir, FakeCipher)
        ConfigStore.setEmail("me@example.com")
        ConfigStore.setPassword("secret")
        ConfigStore.resetForTest()
        ConfigStore.init(dir, object : com.trentcowden.things.storage.TokenCipher {
            override fun seal(plain: String) = plain
            override fun open(sealed: String): String? = null // e.g. the Keystore key is gone
        })
        assertFalse(ConfigStore.hasAccount)
        ConfigStore.resetForTest()
    }

    @Test
    fun `settings from the relay days give way to the home project only`() {
        val dir = tempDir()
        File(dir, "config.json").writeText(
            """{"version":1,"data":{"serverUrl":"https://todos.example.com","sealedToken":"x","homeProject":"P9"}}""",
        )
        ConfigStore.resetForTest()
        ConfigStore.init(dir, FakeCipher)
        assertEquals("P9", ConfigStore.homeProject)
        assertFalse(ConfigStore.hasAccount)
        ConfigStore.resetForTest()
    }

    @Test
    fun `queue and state round-trip through files`() {
        val dir = tempDir()
        val store = FileSyncStore(dir)
        assertEquals(LocalQueue(), store.loadQueue())
        assertNull(store.loadState())
        val q = LocalQueue(
            listOf(
                LocalOp(id = "1", createdAt = 5, change = Change.Complete("A", task("A")), attempted = true, sentAt = 6),
                LocalOp(id = "2", createdAt = 6, change = Change.Reorder(mapOf("A" to 3), Ordering.TODAY, "A", MoveTarget.EVENING), error = "refused"),
            ),
        )
        store.saveQueue(q)
        val s = CachedState(Snapshot(tasks = listOf(task("A"))), 7)
        store.saveState(s)
        val again = FileSyncStore(dir)
        assertEquals(q, again.loadQueue())
        assertEquals(s, again.loadState())
    }

    @Test
    fun `a queue from the relay days keeps its unsent changes, with real ids`() {
        val dir = tempDir()
        File(dir, "queue.json").writeText(
            """{"version":1,"data":{"ops":[
              {"id":"add1","kind":"add","createdAt":1,"title":"Milk","when":"today"},
              {"id":"c1","kind":"complete","createdAt":2,"task":"op:add1","sentAt":3,"status":"applied"},
              {"id":"u1","kind":"update","createdAt":4,"task":"op:add1","notes":"2%","attempted":true},
              {"id":"x1","kind":"complete","createdAt":5,"task":"A","cancelled":true},
              {"id":"f1","kind":"complete","createdAt":6,"task":"A","status":"failed","error":"gone"},
              {"id":"m1","kind":"move","createdAt":7,"positions":{"op:add1":5,"B":6},"ordering":"today","task":"B","section":"evening"},
              {"id":"t1","kind":"tag","action":"rename","createdAt":8,"item":"T","title":"Errands"}
            ],"ignored":{"z":1},"aliases":{"add1":"X"}}}""",
        )
        val milk = Ids.forOp("add1")
        assertEquals(
            listOf(
                LocalOp("add1", 1, Change.Add("Milk", today = true)),
                LocalOp("u1", 4, Change.Edit(milk, notes = "2%"), attempted = true),
                LocalOp("m1", 7, Change.Reorder(mapOf(milk to 5, "B" to 6), Ordering.TODAY, "B", MoveTarget.EVENING)),
                LocalOp("t1", 8, Change.RenameTag("T", "Errands")),
            ),
            FileSyncStore(dir).loadQueue().ops,
            "sent, undone and refused ones dropped",
        )
    }
}
