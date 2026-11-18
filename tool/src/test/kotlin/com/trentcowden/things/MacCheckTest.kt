package com.trentcowden.things

import com.trentcowden.things.api.ChecklistAction
import com.trentcowden.things.api.HeadingAction
import com.trentcowden.things.api.TagAction
import com.trentcowden.things.api.MoveTarget
import com.trentcowden.things.api.OpKind
import com.trentcowden.things.api.OpRequest
import com.trentcowden.things.api.Ordering
import com.trentcowden.things.api.Snapshot
import com.trentcowden.things.cloud.CloudAccount
import com.trentcowden.things.cloud.CloudClient
import com.trentcowden.things.cloud.CloudRelay
import com.trentcowden.things.cloud.FileHistoryStore
import com.trentcowden.things.cloud.Ids
import com.trentcowden.things.sync.sidebarProjects
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import org.junit.Assume.assumeTrue
import java.io.File
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.fail

/**
 * The Mac check: makes every kind of change the app makes, through the app's own code, and
 * waits for Things for Mac to show each one as intended. Things Cloud takes almost anything,
 * so this is what shows the Things app itself still reads our writes the way we mean them.
 *
 * Run it by hand now and then (after a Things update, or before relying on a new kind of
 * change): `./gradlew :tool:testDebugUnitTest -PmacCheck`. It needs this Mac's Things signed in
 * to the account in .env, and takes 10-20 minutes (the Mac picks up changes every few minutes).
 * It reads Things' database read-only and changes only "things-light test (safe to delete)"
 * items, in the project THINGS_MAC_CHECK_PROJECT (a title; default: the first in the sidebar),
 * completing or deleting them at the end, even if a step fails.
 */
class MacCheckTest {
    private val email = System.getenv("THINGS_CLOUD_EMAIL")?.takeIf { it.isNotBlank() }
    private val password = System.getenv("THINGS_CLOUD_PASSWORD")?.takeIf { it.isNotBlank() }

    private val database: File? = File(System.getProperty("user.home"), "Library/Group Containers/JLMPQHK86H.com.culturedcode.ThingsMac")
        .listFiles { f -> f.name.startsWith("ThingsData-") }
        ?.map { File(it, "Things Database.thingsdatabase/main.sqlite") }
        ?.firstOrNull { it.isFile }

    /** One to-do (or heading) as Things for Mac has it. */
    private data class MacTask(
        val title: String, val notes: String, val type: Int, val status: Int, val trashed: Boolean,
        /** 0 Inbox, 1 Anytime (or Today), 2 Someday (or a later date). */
        val start: Int, val startDate: LocalDate?, val evening: Boolean, val deadline: LocalDate?,
        val project: String?, val area: String?, val heading: String?, val index: Int,
    )

    /**
     * Rows from Things for Mac's database, read-only, through macOS's own sqlite3 (the Light SDK
     * build allows no extra dependencies, even for tests). [args] fill the query's ?s, quoted.
     */
    private fun query(sql: String, vararg args: String): List<JsonObject> {
        val filled = args.fold(sql) { q, a -> q.replaceFirst("?", "'" + a.replace("'", "''") + "'") }
        val process = ProcessBuilder("/usr/bin/sqlite3", "-readonly", "-json", "file:${database!!.path}?mode=ro", filled)
            .redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "sqlite3 failed: $out" }
        return if (out.isBlank()) emptyList() else Json.parseToJsonElement(out).jsonArray.map { it.jsonObject }
    }

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.num(key: String) = (this[key] as? JsonPrimitive)?.longOrNull

    private fun mac(uuid: String): MacTask? = query(
        "select title, notes, type, status, trashed, start, startDate, startBucket, deadline, project, area, heading, \"index\" as ix from TMTask where uuid = ?",
        uuid,
    ).firstOrNull()?.let { r ->
        MacTask(
            r.str("title").orEmpty(), r.str("notes").orEmpty(), r.num("type")!!.toInt(), r.num("status")!!.toInt(), r.num("trashed") == 1L,
            r.num("start")!!.toInt(), day(r.num("startDate")), r.num("startBucket") == 1L, day(r.num("deadline")),
            r.str("project"), r.str("area"), r.str("heading"), (r.num("ix") ?: 0).toInt(),
        )
    }

    /** Checklist items of [task] in Things for Mac: title → ticked. */
    private fun macChecklist(task: String): List<Pair<String, Boolean>> =
        query("select title, status from TMChecklistItem where task = ? order by \"index\"", task).map { it.str("title").orEmpty() to (it.num("status") != 0L) }

    /** Titles of [task]'s tags in Things for Mac. */
    private fun macTags(task: String): Set<String> =
        query("select TMTag.title as title from TMTaskTag join TMTag on TMTag.uuid = TMTaskTag.tags where TMTaskTag.tasks = ?", task).mapNotNull { it.str("title") }.toSet()

    private fun macTagExists(tag: String) = query("select uuid from TMTag where uuid = ?", tag).isNotEmpty()

    /** Things for Mac packs a day as year << 16 | month << 12 | day << 7. */
    private fun day(v: Number?): LocalDate? = v?.toInt()?.takeIf { it != 0 }?.let { LocalDate.of(it shr 16, (it shr 12) and 0xF, (it shr 7) and 0x1F) }

    /** Waits (up to 15 minutes) until every check passes, printing which are still waiting. */
    private fun awaitMac(step: String, checks: Map<String, () -> Boolean>) {
        val started = System.currentTimeMillis()
        println("[$step] waiting for Things for Mac: ${checks.keys.joinToString()}")
        var failing: List<String>
        while (true) {
            failing = checks.filter { (_, ok) -> !runCatching(ok).getOrDefault(false) }.keys.toList()
            if (failing.isEmpty()) break
            if (System.currentTimeMillis() - started > 15 * 60_000) fail("[$step] Things for Mac never showed: $failing")
            Thread.sleep(3_000)
        }
        println("[$step] ok after ${(System.currentTimeMillis() - started) / 1000}s")
    }

    @Test
    fun `Things for Mac reads every change the app makes as intended`() {
        assumeTrue("Mac check off (run it with -PmacCheck)", System.getenv("THINGS_MAC_CHECK") == "true")
        assumeTrue("No Things Cloud account in .env", email != null && password != null)
        assumeTrue("No Things for Mac database on this machine", database != null)

        var account = CloudAccount(email!!, password!!, null)
        val relay = CloudRelay(CloudClient(), FileHistoryStore(tempDir()), { account }, { account = account.copy(historyKey = it) })
        fun snapshot(): Snapshot = slowly { runBlocking { relay.state() } }.snapshot!!
        fun post(op: OpRequest) = slowly { runBlocking { relay.post(op) } }
        fun id() = UUID.randomUUID().toString()
        val today = LocalDate.now()

        val start = snapshot()
        val projectTitle = System.getenv("THINGS_MAC_CHECK_PROJECT")?.trim()?.takeIf { it.isNotEmpty() }
        val project = (if (projectTitle != null) start.projects.firstOrNull { it.title.trim() == projectTitle } else sidebarProjects(start).firstOrNull()?.second?.firstOrNull())
            ?: fail("No project ${projectTitle ?: "in Things"} to check in")
        val area = start.areas.firstOrNull() ?: fail("No area in Things to check moving to")
        println("Checking in project “${project.title}” (and area “${area.title}”)")

        val a = post(OpRequest(id(), OpKind.ADD, title = "things-light test (safe to delete) A")).thingsId!!
        // Left to clean up if a step fails.
        var leftB: String? = null
        var leftHeading: String? = null
        var leftTag: String? = null
        try {
            // 1. Add: a to-do in the Inbox, one in the project for Today, a heading, a checklist.
            val b = post(OpRequest(id(), OpKind.ADD, title = "things-light test (safe to delete) B", listId = project.uuid, whenValue = "today")).thingsId!!
            leftB = b
            val heading = OpRequest(id(), OpKind.HEADING, action = HeadingAction.ADD, listId = project.uuid, title = "things-light test heading (safe to delete)")
                .also { post(it) }.let { Ids.forOp(it.id) }
            leftHeading = heading
            post(OpRequest(id(), OpKind.CHECKLIST, task = a, action = ChecklistAction.ADD, title = "one"))
            post(OpRequest(id(), OpKind.CHECKLIST, task = a, action = ChecklistAction.ADD, title = "two"))
            awaitMac(
                "add",
                mapOf(
                    "A in the Inbox" to { mac(a)?.start == 0 },
                    "B in the project, today" to { mac(b)?.let { it.project == project.uuid && it.startDate == today } == true },
                    "the heading, in the project" to { mac(heading)?.let { it.type == 2 && it.project == project.uuid } == true },
                    "A's checklist" to { macChecklist(a) == listOf("one" to false, "two" to false) },
                ),
            )

            // 2. Edit: title, notes, This Evening, a deadline, a tick; B under the heading; the heading renamed and moved to the top.
            val due = today.plusDays(3)
            post(OpRequest(id(), OpKind.UPDATE, task = a, title = "things-light test (safe to delete) A edited", notes = "notes ✓ ünïcode", whenValue = "evening", deadline = due.toString()))
            val one = snapshot().tasks.first { it.uuid == a }.checklist.first()
            post(OpRequest(id(), OpKind.CHECK, task = a, item = one.uuid, itemTitle = one.title, itemIndex = 0, done = true))
            post(OpRequest(id(), OpKind.MOVE, task = b, positions = mapOf(b to 0), ordering = Ordering.LIST, section = heading))
            post(OpRequest(id(), OpKind.HEADING, action = HeadingAction.RENAME, item = heading, title = "things-light test heading renamed (safe to delete)"))
            val tag = OpRequest(id(), OpKind.TAG, action = TagAction.ADD, title = "things-light test tag").also { post(it) }.let { Ids.forOp(it.id) }
            leftTag = tag
            post(OpRequest(id(), OpKind.UPDATE, task = a, tags = listOf(tag)))
            val top = snapshot().headings.filter { it.project == project.uuid }.minOf { it.index } - 512
            post(OpRequest(id(), OpKind.MOVE, positions = mapOf(heading to top), ordering = Ordering.LIST))
            awaitMac(
                "edit",
                mapOf(
                    "A's title and notes" to { mac(a)?.let { it.title.endsWith("A edited") && it.notes.contains("notes ✓ ünïcode") } == true },
                    "A in This Evening" to { mac(a)?.let { it.evening && it.startDate == today } == true },
                    "A's deadline" to { mac(a)?.deadline == due },
                    "A's tick" to { macChecklist(a).firstOrNull() == ("one" to true) },
                    "B under the heading" to { mac(b)?.heading == heading },
                    "the heading renamed" to { mac(heading)?.title == "things-light test heading renamed (safe to delete)" },
                    "the heading moved to the top" to { mac(heading)?.index == top },
                    "A tagged with the new tag" to { macTags(a) == setOf("things-light test tag") },
                ),
            )

            // 3. Move and reschedule: A to the project, months out, no deadline; B into This Evening; reorder A.
            val later = today.plusDays(45)
            post(OpRequest(id(), OpKind.UPDATE, task = a, listId = project.uuid, whenValue = later.toString(), deadline = ""))
            post(OpRequest(id(), OpKind.MOVE, task = b, positions = mapOf(b to -100_000), ordering = Ordering.TODAY, section = MoveTarget.EVENING))
            post(OpRequest(id(), OpKind.MOVE, positions = mapOf(a to 123_457), ordering = Ordering.LIST))
            post(OpRequest(id(), OpKind.TAG, action = TagAction.RENAME, item = tag, title = "things-light test tag renamed"))
            awaitMac(
                "move",
                mapOf(
                    "A in the project, months out" to { mac(a)?.let { it.project == project.uuid && it.startDate == later && it.start == 2 } == true },
                    "A's deadline removed" to { mac(a)?.deadline == null },
                    "A reordered" to { mac(a)?.index == 123_457 },
                    "B in This Evening" to { mac(b)?.evening == true },
                    "the tag renamed" to { macTags(a) == setOf("things-light test tag renamed") },
                ),
            )

            // 4. Delete the heading (B goes to the heading above, or out from under any); A to the area, then the Inbox.
            val above = snapshot().headings.filter { it.project == project.uuid && it.uuid != heading && it.index < top }.maxByOrNull { it.index }
            post(OpRequest(id(), OpKind.HEADING, action = HeadingAction.DELETE, item = heading))
            post(OpRequest(id(), OpKind.UPDATE, task = a, listId = area.uuid))
            post(OpRequest(id(), OpKind.TAG, action = TagAction.DELETE, item = tag))
            awaitMac(
                "delete heading, to an area",
                mapOf(
                    "the heading gone" to { mac(heading) == null },
                    "B moved up" to { mac(b)?.let { if (above != null) it.heading == above.uuid else it.heading == null && it.project == project.uuid } == true },
                    "A in the area" to { mac(a)?.let { it.area == area.uuid && it.project == null } == true },
                    "the tag gone, and off A" to { !macTagExists(tag) && macTags(a).isEmpty() },
                ),
            )
            leftTag = null
            leftHeading = null
            post(OpRequest(id(), OpKind.UPDATE, task = a, listId = OpKind.INBOX))
            awaitMac("to the Inbox", mapOf("A in the Inbox, unscheduled" to { mac(a)?.let { it.start == 0 && it.startDate == null && it.area == null } == true }))

            // 5. Delete A (to the Trash); complete B.
            post(OpRequest(id(), OpKind.TRASH, task = a))
            post(OpRequest(id(), OpKind.COMPLETE, task = b))
            awaitMac("delete, complete", mapOf("A in the Trash" to { mac(a)?.trashed == true }, "B completed" to { mac(b)?.status == 3 }))
            leftB = null
        } finally {
            // Leave nothing behind, whatever failed.
            runCatching { if (mac(a)?.trashed != true) post(OpRequest(id(), OpKind.TRASH, task = a)) }
            leftB?.let { runCatching { post(OpRequest(id(), OpKind.COMPLETE, task = it)) } }
            leftHeading?.let { runCatching { post(OpRequest(id(), OpKind.HEADING, action = HeadingAction.DELETE, item = it)) } }
            leftTag?.let { runCatching { post(OpRequest(id(), OpKind.TAG, action = TagAction.DELETE, item = it)) } }
        }
    }
}
