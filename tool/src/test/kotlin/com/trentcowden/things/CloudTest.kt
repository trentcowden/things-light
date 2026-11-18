package com.trentcowden.things

import com.trentcowden.things.model.Change
import com.trentcowden.things.model.RejectedException
import com.trentcowden.things.model.SlowDownException
import com.trentcowden.things.model.SyncException
import com.trentcowden.things.model.UnauthorizedException
import com.trentcowden.things.cloud.CloudAccount
import com.trentcowden.things.cloud.CloudClient
import com.trentcowden.things.cloud.CloudObject
import com.trentcowden.things.cloud.ThingsCloud
import com.trentcowden.things.cloud.HistoryStore
import com.trentcowden.things.cloud.Ids
import com.trentcowden.things.cloud.StoredHistory
import com.trentcowden.things.cloud.Writes
import com.trentcowden.things.cloud.applyNote
import com.trentcowden.things.cloud.buildSnapshot
import com.trentcowden.things.cloud.dayEpoch
import com.trentcowden.things.cloud.replay
import com.trentcowden.things.sync.SyncEngine
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun obj(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

/** A history entry: one item, as Things Cloud sends it. */
private fun entry(id: String, action: Int, entity: String, p: String) = obj("""{"$id":{"t":$action,"e":"$entity","p":$p}}""")

private val TODAY: LocalDate = LocalDate.parse("2026-11-17")
private fun day(iso: String) = dayEpoch(LocalDate.parse(iso))

/** Ids made with [Ids.random] look like Things' own. */
private val P = "CVfcoa9hh6pFMJeniMRUas"
private val H = "SeWxLdSCUfgRq1iwTqxkH5"

class IdsTest {
    // Expected values from the Python reference (things-sync/cloud_readtest.py), checked against Things.
    @Test
    fun `identifiers encode as Things does`() {
        assertEquals("1111111111111111", Ids.encode(ByteArray(16)))
        assertEquals("11jeScHwzWnNz3fb1M6n", Ids.encode(byteArrayOf(0, 0, 1) + ByteArray(13) { -1 }))
        assertEquals("12drXXUifSrRnXLGbXg8E", Ids.encode(ByteArray(16) { it.toByte() }))
        assertTrue(Ids.isValid(Ids.random()))
        assertTrue(Ids.isValid(P))
        assertFalse(Ids.isValid("4F6B5C1E-0000-4000-8000-000000000000"))
        assertFalse(Ids.isValid("ABC"))
    }

    @Test
    fun `old identifiers map to their current ones`() {
        assertEquals("5RFzhUh6xLjeF51mPCX9qF", Ids.fromLegacy("4F6B5C1E-0000-4000-8000-000000000000"))
        assertEquals("MdQ9PHawKD4zmWSNRKYuXy", Ids.fromLegacy("4F6B5C1E-0000-4000-8000-000000000000-20241105"))
        assertEquals(P, Ids.fromLegacy(P), "current ids are left alone")
    }

    @Test
    fun `an op always gets the same valid identifier`() {
        val op = "2f1c5a8e-1b2c-4d5e-8f90-123456789abc"
        assertEquals(Ids.forOp(op), Ids.forOp(op))
        assertTrue(Ids.isValid(Ids.forOp(op)))
        assertTrue(Ids.forOp(op) != Ids.forOp("2f1c5a8e-1b2c-4d5e-8f90-123456789abd"))
    }
}

class ReplayTest {
    @Test
    fun `notes come as text or as patches counted in characters`() {
        assertEquals("héllo 🎉 there", applyNote("héllo 🎉 world", obj("""{"t":2,"_t":"tx","ps":[{"p":8,"l":5,"r":"there","ch":0}]}""")))
        assertEquals("test", applyNote("", obj("""{"t":2,"ps":[{"r":"test","p":0,"l":0}]}""")))
        assertEquals("full", applyNote("old", obj("""{"t":1,"_t":"tx","ch":0,"v":"full"}""")))
        // Full text with leftover patches (Things writes this for duplicated to-dos): the text wins.
        assertEquals("Lake 22\n", applyNote("", obj("""{"t":1,"_t":"tx","v":"Lake 22\n","ps":[{"r":"Skipleys farm \n","p":8,"l":0,"ch":1}]}""")))
        assertEquals("old style", applyNote("", JsonPrimitive("""<note xml:space="preserve">old style</note>""")))
        assertEquals("", applyNote("gone", JsonNull))
    }

    @Test
    fun `history replays creates, changes, deletes and old ids`() {
        val legacyTask = "4F6B5C1E-0000-4000-8000-000000000000"
        val legacyProject = "11111111-2222-4333-8444-555555555555"
        val objects = HashMap<String, CloudObject>()
        replay(
            objects,
            listOf(
                entry(legacyProject, 0, "Task4", """{"tp":1,"tt":"Old project","ss":0,"tr":false,"st":1}"""),
                entry(legacyTask, 0, "Task4", """{"tp":0,"tt":"Old task","ss":0,"tr":false,"st":1,"pr":["$legacyProject"],"nt":"<note>hi</note>","cd":1}"""),
                // A current-kind change names the same to-do by its derived id.
                entry(Ids.fromLegacy(legacyTask), 1, "Task6", """{"tt":"Renamed","md":2}"""),
                entry("X", 0, "Task7", """{"tp":0,"tt":"Doomed"}"""),
                entry("X", 2, "Task7", "{}"),
                entry("Y", 0, "Task7", """{"tp":0,"tt":"Tombstoned"}"""),
                entry("Z", 0, "Tombstone2", """{"dloid":"Y","dld":3}"""),
                entry("S", 0, "Settings5", """{"tt":"ignored"}"""),
            ),
        )
        val task = objects.getValue(Ids.fromLegacy(legacyTask))
        assertEquals(JsonPrimitive("Renamed"), task.fields["tt"])
        assertEquals("hi", task.note)
        assertEquals(listOf(JsonPrimitive(Ids.fromLegacy(legacyProject))), (task.fields["pr"] as kotlinx.serialization.json.JsonArray).toList())
        assertFalse("cd" in task.fields, "fields the tool doesn't use aren't kept")
        assertEquals(setOf(Ids.fromLegacy(legacyTask), Ids.fromLegacy(legacyProject)), objects.keys)
    }
}

class SnapshotBuildTest {
    private fun task(id: String, p: String) = entry(id, 0, "Task7", """{"tp":0,"ss":0,"tr":false,"st":1,"ix":0,$p}""")

    private val history = listOf(
        entry("A1", 0, "Area3", """{"tt":"Trent","ix":0}"""),
        entry(P, 0, "Task7", """{"tp":1,"tt":"Personal","ss":0,"tr":false,"st":1,"ar":["A1"],"ix":2}"""),
        entry("P2", 0, "Task7", """{"tp":1,"tt":"Work","ss":0,"tr":false,"st":1,"ix":1}"""),
        entry("Done", 0, "Task7", """{"tp":1,"tt":"Finished project","ss":3,"tr":false,"st":1}"""),
        entry(H, 0, "Task7", """{"tp":2,"tt":"Heading","ss":0,"tr":false,"pr":["$P"],"ix":5}"""),
        entry("G1", 0, "Tag4", """{"tt":"errand"}"""),
        task("inbox", """"tt":"In inbox","st":0"""),
        task("anytime", """"tt":"Anytime","pr":["$P"],"ix":3,"tg":["G1"]"""),
        task("someday", """"tt":"Someday","st":2,"pr":["$P"]"""),
        task("today", """"tt":"Today","st":2,"sr":${day("2026-11-17")},"tir":${day("2026-11-17")},"pr":["$P"]"""),
        task("overdue", """"tt":"Was due","st":1,"sr":${day("2026-11-10")},"pr":["$P"]"""),
        task("evening", """"tt":"Tonight","sr":${day("2026-11-17")},"sb":1,"pr":["$P"]"""),
        task("upcoming", """"tt":"Later","st":2,"sr":${day("2026-11-20")},"dd":${day("2026-11-21")},"pr":["$P"]"""),
        task("repeat", """"tt":"Repeats","rr":{"fu":256},"tir":${day("2026-11-20")},"pr":["$P"]"""),
        task("headed", """"tt":"Under heading","agr":["$H"],"ix":1"""),
        task("inDone", """"tt":"In done project","pr":["Done"]"""),
        task("closed", """"tt":"Completed","ss":3,"pr":["$P"]"""),
        task("trashed", """"tt":"Trashed","tr":true,"pr":["$P"]"""),
        entry("c2", 0, "ChecklistItem3", """{"tt":"second","ss":3,"ix":2,"ts":["anytime"]}"""),
        entry("c1", 0, "ChecklistItem3", """{"tt":"first","ss":0,"ix":1,"ts":["anytime"]}"""),
    )

    private val snapshot = buildSnapshot(HashMap<String, CloudObject>().also { replay(it, history) }, TODAY)
    private fun t(id: String) = snapshot.tasks.single { it.uuid == id }

    @Test
    fun `lists and dates follow Things`() {
        assertEquals("inbox", t("inbox").list)
        assertEquals("anytime", t("anytime").list)
        assertEquals("someday", t("someday").list)
        assertEquals("today", t("today").list)
        assertEquals("today", t("overdue").list)
        assertEquals("today", t("evening").list)
        assertTrue(t("evening").evening)
        assertEquals("upcoming", t("upcoming").list)
        assertEquals("2026-11-20", t("upcoming").startDate)
        assertEquals("2026-11-21", t("upcoming").deadline)
        assertEquals("upcoming", t("repeat").list)
        assertTrue(t("repeat").repeating)
        assertEquals("2026-11-20", t("repeat").startDate)
    }

    @Test
    fun `only open to-dos in open projects`() {
        val ids = snapshot.tasks.map { it.uuid }.toSet()
        assertFalse("inDone" in ids)
        assertFalse("closed" in ids)
        assertFalse("trashed" in ids)
        assertFalse(H in ids, "headings aren't to-dos")
    }

    @Test
    fun `projects, headings, areas, tags and checklists`() {
        assertEquals(listOf("P2", P), snapshot.projects.map { it.uuid }, "projects in Things' order; done ones left out")
        assertEquals("Trent", snapshot.projects.single { it.uuid == P }.areaTitle)
        assertEquals(P, t("headed").project, "a to-do under a heading is in the heading's project")
        assertEquals("Heading", t("headed").headingTitle)
        assertEquals(5, t("headed").headingIndex)
        assertEquals("Personal", t("anytime").projectTitle)
        assertEquals(listOf("errand"), t("anytime").tags)
        assertEquals(listOf("first" to false, "second" to true), t("anytime").checklist.map { it.title to it.done })
        assertEquals(listOf("Trent"), snapshot.areas.map { it.title })
    }
}

class WritesTest {
    private val objects = HashMap<String, CloudObject>().also {
        replay(
            it,
            listOf(
                entry(P, 0, "Task7", """{"tp":1,"tt":"Personal","ss":0,"st":1}"""),
                entry("A1", 0, "Area3", """{"tt":"Trent"}"""),
                entry("T", 0, "Task7", """{"tp":0,"tt":"Task","ss":0,"st":1,"pr":["$P"],"ix":4}"""),
                entry("c1", 0, "ChecklistItem3", """{"tt":"one","ss":0,"ix":0,"ts":["T"]}"""),
                entry("c2", 0, "ChecklistItem3", """{"tt":"two","ss":0,"ix":7,"ts":["T"]}"""),
            ),
        )
    }
    private val writes = Writes(objects, TODAY, 1000.5)
    private val opId = "2f1c5a8e-1b2c-4d5e-8f90-123456789abc"
    private fun Writes.of(change: Change) = itemsFor(opId, change)
    private fun only(items: Map<String, JsonObject>?): Pair<String, JsonObject> = items!!.entries.single().toPair()
    private fun JsonObject.p() = getValue("p").jsonObject
    private fun JsonObject.str(k: String) = getValue(k).jsonPrimitive.content

    @Test
    fun `adds copy Things' own create`() {
        val (id, item) = only(writes.of(Change.Add("New", list = P)))
        assertEquals(Ids.forOp("2f1c5a8e-1b2c-4d5e-8f90-123456789abc"), id)
        assertEquals(0, item.getValue("t").jsonPrimitive.int)
        assertEquals("Task7", item.str("e"))
        val p = item.p()
        assertEquals(34, p.size, "every field, as Things writes a create")
        assertEquals("New", p.str("tt"))
        assertEquals(listOf(JsonPrimitive(P)), p.getValue("pr").let { it as kotlinx.serialization.json.JsonArray }.toList())
        assertEquals(1, p.getValue("st").jsonPrimitive.int)
        assertEquals(5, p.getValue("ix").jsonPrimitive.int, "at the bottom of the project")
        assertEquals(JsonPrimitive(false), p["lt"])
        assertEquals(obj("""{"_t":"tx","t":1,"ch":0,"v":""}"""), p["nt"])

        val inbox = only(writes.of(Change.Add("Inbox"))).second.p()
        assertEquals(0, inbox.getValue("st").jsonPrimitive.int)
        assertEquals(JsonPrimitive(true), inbox["lt"])
        assertEquals(JsonNull, inbox["md"])

        val today = only(writes.of(Change.Add("Today", today = true, list = "A1"))).second.p()
        assertEquals(listOf(JsonPrimitive("A1")), (today.getValue("ar") as kotlinx.serialization.json.JsonArray).toList())
        assertEquals(day("2026-11-17"), today.getValue("sr").jsonPrimitive.content.toLong())
        assertEquals(today["sr"], today["tir"])
    }

    @Test
    fun `an add Things already has isn't sent again`() {
        val again = HashMap(objects).apply { put(Ids.forOp("2f1c5a8e-1b2c-4d5e-8f90-123456789abc"), CloudObject("Task")) }
        assertNull(Writes(again, TODAY, 1.0).of(Change.Add("New")))
    }

    @Test
    fun `complete, reopen and edit`() {
        val (_, done) = only(writes.of(Change.Complete("T")))
        assertEquals(obj("""{"ss":3,"sp":1000.5,"md":1000.5}"""), done.p())
        assertEquals("Task7", done.str("e"))
        assertEquals(obj("""{"ss":0,"sp":null,"md":1000.5}"""), only(writes.of(Change.Reopen("T"))).second.p())

        val edit = only(writes.of(Change.Edit("T", title = "Renamed", notes = "line one ✓ 🎉", whenValue = "evening"))).second.p()
        assertEquals("Renamed", edit.str("tt"))
        // CRC32 of the UTF-8 text, as computed by Python's zlib.crc32.
        assertEquals(obj("""{"_t":"tx","t":1,"ch":3235752922,"v":"line one ✓ 🎉"}"""), edit["nt"])
        assertEquals(1, edit.getValue("sb").jsonPrimitive.int)
        assertEquals(1, edit.getValue("st").jsonPrimitive.int)

        fun whenOf(w: String) = only(writes.of(Change.Edit("T", whenValue = w))).second.p()
        assertEquals(obj("""{"st":2,"sr":${day("2026-11-18")},"tir":${day("2026-11-18")},"sb":0,"md":1000.5}"""), whenOf("tomorrow"))
        assertEquals(obj("""{"st":2,"sr":null,"tir":null,"sb":0,"md":1000.5}"""), whenOf("someday"))
        assertEquals(obj("""{"st":1,"sr":null,"tir":null,"sb":0,"md":1000.5}"""), whenOf("anytime"))
        assertEquals(2, whenOf("2026-12-01").getValue("st").jsonPrimitive.int)
    }

    @Test
    fun `checklist changes`() {
        val (tick, t) = only(writes.of(Change.Tick("T", "c2", "two", 1, true)))
        assertEquals("c2", tick)
        assertEquals("ChecklistItem3", t.str("e"))
        assertEquals(obj("""{"ss":3,"sp":1000.5,"md":1000.5}"""), t.p())
        // An id that's gone falls back to the title nearest the position.
        val (byTitle, _) = only(writes.of(Change.Tick("T", "old", "one", 0, false)))
        assertEquals("c1", byTitle)

        val (newId, add) = only(writes.of(Change.AddChecklistItem("T", "three")))
        assertEquals(Ids.forOp("2f1c5a8e-1b2c-4d5e-8f90-123456789abc"), newId)
        assertEquals(8, add.p().getValue("ix").jsonPrimitive.int, "after the last item")
        assertEquals(listOf(JsonPrimitive("T")), (add.p().getValue("ts") as kotlinx.serialization.json.JsonArray).toList())

        val rename = only(writes.of(Change.RenameChecklistItem("T", "c1", "one", 0, "uno"))).second
        assertEquals(obj("""{"tt":"uno","md":1000.5}"""), rename.p())
        val (gone, delete) = only(writes.of(Change.DeleteChecklistItem("T", "c1", "one", 0)))
        assertEquals("c1", gone)
        assertEquals(obj("""{"t":2,"e":"ChecklistItem3","p":{}}"""), delete)
        assertNull(writes.of(Change.DeleteChecklistItem("T", "x", "nope", 0)), "already deleted")
    }

    @Test
    fun `changes to to-dos added on the phone, or gone`() {
        // A to-do added on the phone has its Things id from the start.
        val added = Ids.forOp("11111111-1b2c-4d5e-8f90-123456789abc")
        val withAdded = HashMap(objects).apply { put(added, CloudObject("Task")) }
        val (id, _) = only(Writes(withAdded, TODAY, 1.0).of(Change.Complete(added)))
        assertEquals(added, id)
        assertFailsWith<RejectedException> { writes.of(Change.Complete("deleted-elsewhere")) }
    }
}

/** A fake Things Cloud: a history (list of entries) and a record of what was asked. */
private class FakeCloud {
    val entries = mutableListOf<JsonObject>()
    val requests = mutableListOf<String>()
    var pageSize = 2
    var password = "pw"
    var key = "KEY1"
    var conflictNext = false
    var throttleNext = false

    val engine = MockEngine { request ->
        val path = request.url.encodedPath
        requests += "${request.method.value} $path${request.url.encodedQuery.takeIf { it.isNotEmpty() }?.let { "?$it" } ?: ""}"
        fun json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        when {
            path.startsWith("/version/1/account/") ->
                if (request.headers["Authorization"] == "Password $password") json("""{"history-key":"$key","status":"SYAccountStatusActive"}""")
                else json("{}", HttpStatusCode.Unauthorized)
            !path.startsWith("/version/1/history/$key/") -> json("{}", HttpStatusCode.NotFound)
            path.endsWith("/items") -> {
                val start = request.url.parameters["start-index"]!!.toInt()
                val page = entries.drop(start).take(pageSize)
                json("""{"items":${kotlinx.serialization.json.JsonArray(page)},"current-item-index":${entries.size},"schema":301}""")
            }
            path.endsWith("/commit") -> {
                val ancestor = request.url.parameters["ancestor-index"]!!.toInt()
                when {
                    throttleNext -> { throttleNext = false; json("{}", HttpStatusCode.TooManyRequests) }
                    conflictNext || ancestor != entries.size -> { conflictNext = false; json("{}", HttpStatusCode.Conflict) }
                    else -> {
                        entries += Json.parseToJsonElement(String((request.body as OutgoingContent.ByteArrayContent).bytes())).jsonObject
                        json("""{"server-head-index":${entries.size}}""")
                    }
                }
            }
            else -> json("{}", HttpStatusCode.NotFound)
        }
    }
}

private class MemoryHistory : HistoryStore {
    var saved: StoredHistory? = null
    override fun load() = saved
    override fun save(history: StoredHistory) {
        saved = history
    }
}

class ThingsCloudTest {
    private val cloud = FakeCloud().apply {
        entries += entry(P, 0, "Task7", """{"tp":1,"tt":"Personal","ss":0,"st":1}""")
        entries += entry("T", 0, "Task7", """{"tp":0,"tt":"Task","ss":0,"st":1,"pr":["$P"]}""")
        entries += entry("T", 1, "Task7", """{"tt":"Task renamed"}""")
    }
    private val store = MemoryHistory()
    private var account: CloudAccount? = CloudAccount("me@example.com", "pw", null)
    private val cloudAccount = ThingsCloud(
        CloudClient(cloud.engine), store, { account }, { k -> account = account?.copy(historyKey = k) },
        today = { TODAY }, nowSeconds = { 1000.5 },
    )

    @Test
    fun `signs in once, reads history in pages, then only what's new`() = runTest {
        val snapshot = cloudAccount.snapshot()
        assertEquals("KEY1", account!!.historyKey)
        assertEquals(listOf("Task renamed"), snapshot.tasks.map { it.title })
        assertEquals(3, store.saved!!.history.index)
        assertEquals(1, cloud.requests.count { it.contains("/account/") })

        cloud.entries += entry("T", 1, "Task7", """{"ss":3}""")
        cloud.requests.clear()
        assertEquals(emptyList(), cloudAccount.snapshot().tasks)
        assertEquals(listOf("GET /version/1/history/KEY1/items?start-index=3"), cloud.requests)
    }

    @Test
    fun `a change is committed on top of the latest history`() = runTest {
        cloudAccount.snapshot()
        cloudAccount.send("2f1c5a8e-1b2c-4d5e-8f90-123456789abc", Change.Complete("T"))
        assertTrue(cloud.requests.any { it == "POST /version/1/history/KEY1/commit?ancestor-index=3&_cnt=1" })
        assertEquals(obj("""{"T":{"t":1,"e":"Task7","p":{"ss":3,"sp":1000.5,"md":1000.5}}}"""), cloud.entries.last())
        assertTrue(cloudAccount.snapshot().tasks.isEmpty())
    }

    @Test
    fun `someone else committing first means catching up and trying again`() = runTest {
        cloudAccount.snapshot()
        cloud.entries += entry("T", 1, "Task7", """{"tt":"Changed on the Mac"}""")
        cloudAccount.send("2f1c5a8e-1b2c-4d5e-8f90-123456789abc", Change.Complete("T"))
        assertEquals(5, cloud.entries.size)
        cloud.conflictNext = true
        cloudAccount.send("3f1c5a8e-1b2c-4d5e-8f90-123456789abc", Change.Reopen("T"))
        assertEquals(6, cloud.entries.size)
    }

    @Test
    fun `an add is sent once, even if sent again`() = runTest {
        val add = Change.Add("From the phone", list = P)
        cloudAccount.send("2f1c5a8e-1b2c-4d5e-8f90-123456789abc", add)
        cloudAccount.send("2f1c5a8e-1b2c-4d5e-8f90-123456789abc", add) // e.g. the reply was lost
        assertEquals(4, cloud.entries.size)
        assertEquals(listOf("Task renamed", "From the phone"), cloudAccount.snapshot().tasks.map { it.title }.sorted().reversed())
    }

    @Test
    fun `a wrong password, a stale key, and being asked to slow down`() = runTest {
        account = CloudAccount("me@example.com", "wrong", null)
        assertFailsWith<UnauthorizedException> { cloudAccount.snapshot() }

        account = CloudAccount("me@example.com", "pw", "OLDKEY")
        cloudAccount.snapshot() // the old key is refused: sign in again
        assertEquals("KEY1", account!!.historyKey)

        cloud.throttleNext = true
        val e = assertFailsWith<SyncException> { cloudAccount.send("2f1c5a8e-1b2c-4d5e-8f90-123456789abc", Change.Complete("T")) }
        assertTrue(e is SlowDownException, "429 is retried later, not a failed change")
    }

    @Test
    fun `another account starts from scratch`() = runTest {
        cloudAccount.snapshot()
        account = CloudAccount("other@example.com", "pw", null)
        cloud.requests.clear()
        cloudAccount.snapshot()
        assertEquals("GET /version/1/history/KEY1/items?start-index=0", cloud.requests[1])
        assertEquals("other@example.com", store.saved!!.account)
    }

    @Test
    fun `the sync engine adds, completes and undoes through Things Cloud`() = runTest {
        val clock = TestClock()
        val engine = SyncEngine(cloudAccount, MemoryStore(), clock::invoke)
        engine.sync()
        val key = engine.add("Phone to-do", today = false, list = com.trentcowden.things.model.ListRef(P, "Personal"))
        assertEquals(1, engine.view.value.overlaid.waiting)
        engine.sync()
        val added = engine.view.value.overlaid.items.single { it.task.title == "Phone to-do" }
        assertEquals(key, added.key)
        assertTrue(engine.view.value.queue.ops.isEmpty(), "sent and in the fetched state: done with it")

        engine.toggle(added)
        engine.sync()
        assertTrue(engine.view.value.overlaid.items.none { it.task.title == "Phone to-do" }, "completed in Things")
        assertEquals(0, engine.view.value.overlaid.waiting)
        val last = cloud.entries.last().jsonObject.values.single().jsonObject
        assertEquals(3, last.getValue("p").jsonObject.getValue("ss").jsonPrimitive.int)
    }
}

