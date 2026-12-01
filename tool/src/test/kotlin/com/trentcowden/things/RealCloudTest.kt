package com.trentcowden.things

import com.trentcowden.things.model.Change
import com.trentcowden.things.model.MoveTarget
import com.trentcowden.things.model.Ordering
import com.trentcowden.things.model.Snapshot
import com.trentcowden.things.model.Task
import com.trentcowden.things.cloud.CloudAccount
import com.trentcowden.things.cloud.CloudClient
import com.trentcowden.things.cloud.CloudObject
import com.trentcowden.things.cloud.ThingsCloud
import com.trentcowden.things.cloud.FileHistoryStore
import com.trentcowden.things.cloud.Ids
import com.trentcowden.things.cloud.applyNote
import com.trentcowden.things.cloud.buildSnapshot
import com.trentcowden.things.cloud.replay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import org.junit.Assume.assumeTrue
import java.time.LocalDate
import java.util.UUID
import java.util.zip.CRC32
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Tests against the real Things Cloud, to notice when Cultured Code changes the (unofficial)
 * protocol. They need an account in .env at the repo root (see .env.example); without one
 * they're skipped. The read checks change nothing. The write round trip
 * (THINGS_CLOUD_WRITE_TESTS=true) adds one test to-do through the app's own code path, edits,
 * moves and reschedules it, tags it (with a test tag, renamed then deleted), adds and deletes a test heading, then deletes the to-do (to the
 * Trash). MacCheckTest goes further: it checks Things for Mac reads each change as meant.
 */
class RealCloudTest {
    companion object {
        private val email = System.getenv("THINGS_CLOUD_EMAIL")?.takeIf { it.isNotBlank() }
        private val password = System.getenv("THINGS_CLOUD_PASSWORD")?.takeIf { it.isNotBlank() }
        private val writeTests = System.getenv("THINGS_CLOUD_WRITE_TESTS") == "true"

        /** The format Things Cloud reported when this tool was written; the writes copy it. */
        const val SCHEMA = 301

        /** Entity names (with version) Things wrote when this tool was written. A new one means a new format. */
        val KNOWN_ENTITIES = setOf(
            "Task6", "Task7", "ChecklistItem3", "Area3", "Tag4", "Tombstone2", "Settings5", "Command", "Command3",
            // Older ones, from before Things Cloud's id migration (handled by Ids.fromLegacy).
            "Task", "Task3", "Task4", "ChecklistItem", "ChecklistItem2", "Area", "Area2", "Tag", "Tag3", "Tombstone",
        )

        private val TASK_FIELDS = setOf(
            "acrd", "agr", "ar", "ato", "cd", "dd", "dds", "dl", "do", "icc", "icp", "icsd", "ix", "lai", "lt", "md",
            "nt", "pr", "rmd", "rp", "rr", "rt", "sb", "sp", "sr", "ss", "st", "tg", "ti", "tir", "tp", "tr", "tt", "xx",
        )

        /** Fields each current entity used when this tool was written. A new one may change what they mean. */
        val KNOWN_FIELDS = mapOf(
            "Task6" to TASK_FIELDS,
            "Task7" to TASK_FIELDS,
            "ChecklistItem3" to setOf("cd", "ix", "lt", "md", "sp", "ss", "ts", "tt", "xx"),
            "Area3" to setOf("ix", "tg", "tt", "xx"),
            "Tag4" to setOf("ix", "pn", "sh", "tt", "xx"),
            "Tombstone2" to setOf("dld", "dloid"),
        )

        /** The whole history, read once for all the read checks. */
        private val history: Pair<List<JsonObject>, Int?> by lazy {
            runBlocking {
                val client = CloudClient()
                val key = client.historyKey(email!!, password!!)
                val entries = ArrayList<JsonObject>()
                var schema: Int? = null
                while (true) {
                    val page = client.items(key, entries.size)
                    schema = page.schema ?: schema
                    if (page.items.isEmpty()) break
                    entries += page.items
                    if (entries.size >= page.total) break
                }
                entries to schema
            }
        }
        private val entries get() = history.first
    }

    private fun needAccount() = assumeTrue("No Things Cloud account in .env: skipped (see .env.example)", email != null && password != null)

    private val allItems: List<Pair<String, JsonObject>> by lazy { entries.flatMap { e -> e.map { (id, v) -> id to v as JsonObject } } }
    private fun JsonObject.entity() = (get("e") as JsonPrimitive).content
    private fun JsonObject.payload() = get("p") as? JsonObject ?: JsonObject(emptyMap())

    @Test
    fun `signs in and reads the whole history in the known format`() {
        needAccount()
        assertTrue(entries.isNotEmpty(), "the account has history")
        assertEquals(SCHEMA, history.second, "Things Cloud's format version changed: check the writes still match what Things writes")
    }

    @Test
    fun `history uses only entities this tool knows`() {
        needAccount()
        val unknown = allItems.map { it.second.entity() }.filter { it !in KNOWN_ENTITIES }.groupingBy { it }.eachCount()
        assertTrue(unknown.isEmpty(), "new entity versions in history (Things changed its format?): $unknown")
    }

    @Test
    fun `history uses only fields this tool knows`() {
        needAccount()
        val unknown = allItems
            .flatMap { (_, item) -> KNOWN_FIELDS[item.entity()]?.let { known -> item.payload().keys.filter { it !in known }.map { "${item.entity()}.$it" } }.orEmpty() }
            .groupingBy { it }.eachCount()
        assertTrue(unknown.isEmpty(), "new fields in history (Things changed its format?): $unknown")
    }

    @Test
    fun `recent note changes check out`() {
        needAccount()
        // Each patch carries the CRC32 of the notes after it: replaying all notes and checking the
        // recent ones shows the patch format (positions, lengths) is still read correctly. (Some
        // very old patches don't match; recent ones all did when this was written.)
        val notes = HashMap<String, String>()
        val recentFrom = (entries.size - 2000).coerceAtLeast(0)
        val bad = ArrayList<Int>()
        entries.forEachIndexed { index, entry ->
            for ((id, v) in entry) {
                val item = v as JsonObject
                if (!item.entity().startsWith("Task")) continue
                if ((item["t"] as? JsonPrimitive)?.intOrNull == 0) notes[id] = ""
                val nt = item.payload()["nt"] ?: continue
                // Only patch notes (t 2). Full-text notes (t 1) can carry stale patches too (seen on
                // duplicated to-dos); their text is v, which their own checksum matches.
                val patches = (nt as? JsonObject)?.takeIf { (it["t"] as? JsonPrimitive)?.intOrNull == 2 }
                    ?.get("ps") as? kotlinx.serialization.json.JsonArray
                if (patches != null) {
                    var text = notes[id].orEmpty()
                    for (patch in patches) {
                        text = applyNote(text, JsonObject(mapOf("t" to JsonPrimitive(2), "ps" to kotlinx.serialization.json.JsonArray(listOf(patch)))))
                        val ch = ((patch as JsonObject)["ch"] as? JsonPrimitive)?.longOrNull ?: continue
                        if (index >= recentFrom && crc(text) != ch) bad += index
                    }
                    notes[id] = text
                } else {
                    notes[id] = applyNote(notes[id].orEmpty(), nt)
                }
            }
        }
        assertTrue(bad.isEmpty(), "note patches whose checksum doesn't match, at history entries ${bad.take(10)}")
    }

    @Test
    fun `the rebuilt account holds together`() {
        needAccount()
        val objects = HashMap<String, CloudObject>().also { replay(it, entries) }
        val snapshot = buildSnapshot(objects, LocalDate.now())
        assertTrue(snapshot.projects.isNotEmpty(), "projects")
        assertTrue(snapshot.tasks.isNotEmpty(), "open to-dos")
        val projects = snapshot.projects.map { it.uuid }.toSet()
        val orphans = snapshot.tasks.filter { it.project != null && it.project !in projects }
        assertTrue(orphans.isEmpty(), "to-dos whose project isn't open: ${orphans.map { it.title }.take(5)}")
        assertTrue(snapshot.tasks.all { it.list in setOf("inbox", "today", "upcoming", "anytime", "someday") })
        assertTrue(snapshot.tasks.filter { it.list == "upcoming" }.all { it.startDate != null }, "upcoming to-dos have a date")
        assertTrue(objects.keys.all { Ids.isValid(it) }, "every object id is one Things can read")
    }

    @Test
    fun `a to-do can be added, edited and completed, as the app does it`() {
        needAccount()
        assumeTrue("Write round trip off (THINGS_CLOUD_WRITE_TESTS=true in .env to run it)", writeTests)
        var account = CloudAccount(email!!, password!!, null)
        val cloud = ThingsCloud(CloudClient(), FileHistoryStore(tempDir()), { account }, { account = account.copy(historyKey = it) })
        fun snapshot(): Snapshot = slowly { runBlocking { cloud.snapshot() } }

        /** Sends [change] as the app does; returns its op id (the Things id of anything it adds). */
        fun send(change: Change): String = UUID.randomUUID().toString().also { id -> slowly { runBlocking { cloud.send(id, change) } } }

        val id = Ids.forOp(send(Change.Add("things-light test (safe to delete)")))
        try {
            fun task(): Task = snapshot().tasks.singleOrNull { it.uuid == id } ?: fail("the test to-do isn't in the rebuilt account")
            assertEquals("inbox", task().list)

            val notes = "line one\nline two — ünïcode ✓ and emoji 🎉"
            send(Change.Edit(id, title = "things-light test, edited (safe to delete)", notes = notes, whenValue = "evening"))
            task().let {
                assertEquals("things-light test, edited (safe to delete)", it.title)
                assertEquals(notes, it.notes)
                assertEquals("today", it.list)
                assertTrue(it.evening)
            }

            send(Change.AddChecklistItem(id, "a"))
            send(Change.AddChecklistItem(id, "b"))
            val (a, b) = task().checklist.also { assertEquals(listOf("a", "b"), it.map { i -> i.title }) }
            send(Change.Tick(id, a.uuid, "a", 0, true))
            send(Change.RenameChecklistItem(id, b.uuid, "b", 1, "b2"))
            assertEquals(listOf("a" to true, "b2" to false), task().checklist.map { it.title to it.done })
            send(Change.DeleteChecklistItem(id, a.uuid, "a", 0))
            assertEquals(listOf("b2"), task().checklist.map { it.title })

            send(Change.Edit(id, whenValue = LocalDate.now().plusDays(9).toString()))
            task().let {
                assertEquals("upcoming", it.list)
                assertEquals(LocalDate.now().plusDays(9).toString(), it.startDate)
            }
            // A reminder (days out, so it can't go off), then none: removed before it's rescheduled to today below.
            send(Change.Edit(id, reminder = 9 * 3600 + 5 * 60))
            assertEquals(9 * 3600 + 5 * 60, task().reminder)
            send(Change.Edit(id, reminder = Change.NO_REMINDER))
            assertNull(task().reminder)
            val due = LocalDate.now().plusDays(12).toString()
            send(Change.Edit(id, deadline = due))
            assertEquals(due, task().deadline)
            send(Change.Edit(id, deadline = ""))
            assertNull(task().deadline)
            send(Change.Reorder(mapOf(id to 987_654), Ordering.LIST))
            assertEquals(987_654, task().index)
            send(Change.Edit(id, notes = ""))
            assertEquals("", task().notes)

            // A test tag: added, put on the to-do, renamed, deleted (and so off the to-do).
            val tag = Ids.forOp(send(Change.AddTag("things-light test tag")))
            try {
                send(Change.Edit(id, tags = listOf(tag)))
                assertEquals(listOf("things-light test tag"), task().tags)
                send(Change.RenameTag(tag, "things-light test tag renamed"))
                assertEquals(listOf("things-light test tag renamed"), task().tags)
            } finally {
                send(Change.DeleteTag(tag))
            }
            assertEquals(emptyList(), task().tags, "deleted: off the to-do")
            assertNull(snapshot().tags.firstOrNull { it.uuid == tag })

            // Into a project, then a test heading there (renamed), then This Evening; the heading deleted.
            val project = snapshot().projects.first()
            send(Change.Edit(id, moveTo = project.uuid))
            assertEquals(project.uuid, task().project)
            val heading = Ids.forOp(send(Change.AddHeading(project.uuid, "things-light test heading (safe to delete)")))
            try {
                assertEquals(project.uuid, snapshot().headings.single { it.uuid == heading }.project)
                send(Change.Reorder(mapOf(id to 0), Ordering.LIST, id, heading))
                assertEquals(heading, task().heading)
                send(Change.RenameHeading(heading, "things-light test heading renamed (safe to delete)"))
                assertEquals("things-light test heading renamed (safe to delete)", task().headingTitle)
                send(Change.Edit(id, whenValue = "today"))
                send(Change.Reorder(mapOf(id to 5), Ordering.TODAY, id, MoveTarget.EVENING))
                assertTrue(task().evening)
            } finally {
                send(Change.DeleteHeading(heading))
            }
            assertNull(snapshot().headings.firstOrNull { it.uuid == heading }, "heading deleted")
            assertEquals(project.uuid to null, task().let { it.project to it.heading }, "out from under the deleted heading, still in the project")

            // To an area, then the Inbox (unscheduled).
            snapshot().areas.firstOrNull()?.let { area ->
                send(Change.Edit(id, moveTo = area.uuid))
                assertEquals(area.uuid to null, task().let { it.area to it.project })
            }
            send(Change.Edit(id, moveTo = Change.INBOX))
            assertEquals("inbox" to null, task().let { it.list to it.startDate })

            // Delete: to the Trash.
            send(Change.Trash(id))
            assertNull(snapshot().tasks.singleOrNull { it.uuid == id }, "deleted: no longer shown")
        } finally {
            send(Change.Complete(id))
        }
        assertNull(snapshot().tasks.singleOrNull { it.uuid == id }, "completed: no longer open")
    }

    private fun crc(text: String) = CRC32().apply { update(text.toByteArray()) }.value
}
