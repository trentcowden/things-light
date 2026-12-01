package com.trentcowden.things.cloud

import com.trentcowden.things.model.Change
import com.trentcowden.things.model.ChecklistItem
import com.trentcowden.things.model.MoveTarget
import com.trentcowden.things.model.Ordering
import com.trentcowden.things.model.RejectedException
import com.trentcowden.things.sync.findChecklistItem
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDate
import java.util.zip.CRC32

/**
 * Turning a change made on the phone into Things Cloud history items. Every shape here copies
 * what Things for Mac itself writes for the same change (taken from real history), and each is
 * checked by making the change and seeing Things apply it (RealCloudTest, MacCheckTest).
 */
internal class Writes(
    private val objects: Map<String, CloudObject>,
    private val today: LocalDate,
    /** Seconds since 1970, with a fraction, as Things writes times. */
    private val now: Double,
) {
    /**
     * What to commit for [change], made as op [id] (id → item), or null if there's nothing to
     * send: it's in Things already (sent before), or what it changes is already gone.
     */
    fun itemsFor(id: String, change: Change): Map<String, JsonObject>? = when (change) {
        is Change.Add -> add(id, change)
        is Change.Complete -> mapOf(task(change.task) to modify(TASK, "ss" to 3, "sp" to now))
        is Change.Reopen -> mapOf(task(change.task) to modify(TASK, "ss" to 0, "sp" to null))
        is Change.Edit -> edit(change)
        is Change.Trash -> mapOf(task(change.task) to modify(TASK, "tr" to true))
        is Change.Reorder -> reorder(change)
        is Change.Tick -> mapOf(
            checklistItem(change.task, change.item, change.itemTitle, change.itemIndex) to
                modify(CHECKLIST_ITEM, "ss" to if (change.done) 3 else 0, "sp" to if (change.done) now else null),
        )
        is Change.AddChecklistItem -> addChecklistItem(id, change)
        is Change.RenameChecklistItem ->
            mapOf(checklistItem(change.task, change.item, change.itemTitle, change.itemIndex) to modify(CHECKLIST_ITEM, "tt" to change.title))
        is Change.DeleteChecklistItem ->
            runCatching { checklistItem(change.task, change.item, change.itemTitle, change.itemIndex) }.getOrNull() // null: already gone
                ?.let { mapOf(it to item(2, CHECKLIST_ITEM, emptyMap())) }
        is Change.AddHeading -> addHeading(id, change)
        is Change.RenameHeading -> mapOf(heading(change.heading) to modify(TASK, "tt" to change.title))
        is Change.DeleteHeading -> deleteHeading(change.heading)
        is Change.AddTag -> addTag(id, change)
        // Things writes a tag's rename with no modification date.
        is Change.RenameTag -> mapOf(tag(change.tag) to item(1, TAG, mapOf("tt" to change.title)))
        is Change.DeleteTag -> deleteTag(change.tag)
    }

    private fun add(id: String, c: Change.Add): Map<String, JsonObject>? {
        val thingsId = Ids.forOp(id)
        if (thingsId in objects) return null // sent before; Things has it
        val list = c.list
        val inArea = list != null && objects[list]?.kind == "Area"
        if (list != null && objects[list] == null) throw RejectedException("That project is no longer in Things.")
        val inbox = list == null && !c.today
        // At the bottom of where it goes, as Things does for to-dos added from outside the app.
        val siblings = objects.values.filter { o ->
            o.kind == "Task" && o.int("tp") == TYPE_TODO && when {
                list == null -> o.int("st") == 0
                inArea -> o.first("ar") == list && o.first("pr") == null
                else -> o.first("pr") == list && o.first("agr") == null
            }
        }
        val ix = (siblings.maxOfOrNull { it.int("ix") } ?: -1) + 1
        val p = linkedMapOf<String, Any?>(
            "tp" to 0, "sr" to null, "dds" to null, "rt" to emptyList<String>(), "rmd" to null, "ss" to 0,
            "tr" to false, "dl" to emptyList<String>(), "icp" to false, "st" to if (inbox) 0 else 1,
            "ar" to listOfNotNull(list.takeIf { inArea }), "tt" to c.title, "do" to 0, "lai" to null,
            "tir" to null, "tg" to emptyList<String>(), "agr" to emptyList<String>(), "ix" to ix, "cd" to now,
            // Inbox to-dos are written with lt (in the Inbox) set and no modification date.
            "lt" to inbox, "icc" to 0, "md" to if (inbox) null else now, "ti" to 0, "dd" to null, "ato" to null,
            "nt" to note(""), "icsd" to null, "pr" to listOfNotNull(list.takeUnless { inArea }),
            "rp" to null, "acrd" to null, "sp" to null, "sb" to 0, "rr" to null, "xx" to EXTENSION,
        )
        if (c.today) p.putAll(whenFields("today"))
        return mapOf(thingsId to item(0, TASK, p))
    }

    private fun edit(c: Change.Edit): Map<String, JsonObject>? {
        val id = task(c.task)
        val fields = linkedMapOf<String, Any?>()
        c.title?.let { fields["tt"] = it }
        c.notes?.let { fields["nt"] = note(it) }
        c.whenValue?.let { fields.putAll(whenFields(it)) }
        c.deadline?.let { d ->
            fields["dd"] = d.takeIf { it.isNotEmpty() }?.let {
                dayEpoch(runCatching { LocalDate.parse(it) }.getOrElse { throw RejectedException("Unknown date “$d”.") })
            }
        }
        c.moveTo?.let { fields.putAll(moveTo(id, it)) }
        val undated = if ("sr" in fields) fields["sr"] == null else !objects.getValue(id).has("sr")
        when (val r = c.reminder) {
            // A reminder, as Things writes one: ato, the time on its start date.
            null -> if ("sr" in fields && undated && objects.getValue(id).has("ato")) {
                fields["ato"] = null // losing its date loses its reminder, as in Things
            }
            Change.NO_REMINDER -> fields["ato"] = null
            else -> {
                if (r !in 0 until 86_400) throw RejectedException("Unknown reminder time.")
                if (undated) throw RejectedException("A reminder needs a date: set When first.")
                fields["ato"] = r
            }
        }
        // Its tags, as Things writes them: tg, the ones still in Things.
        c.tags?.let { tags -> fields["tg"] = tags.filter { objects[it]?.kind == "Tag" }.distinct() }
        if (fields.isEmpty()) return null
        if ("sr" in fields || "dd" in fields) {
            // The day it shows in Today: its start date or its deadline, whichever comes first.
            val o = objects.getValue(id)
            val start = if ("sr" in fields) fields["sr"] as Long? else o.day("sr")?.let(::dayEpoch)
            val due = if ("dd" in fields) fields["dd"] as Long? else o.day("dd")?.let(::dayEpoch)
            fields["tir"] = listOfNotNull(start, due).minOrNull()
        }
        return mapOf(id to modify(TASK, *fields.toList().toTypedArray()))
    }

    /**
     * New positions, as Things writes a reorder: just ix (or ti in Today), with no
     * modification date. To-dos (and headings) since deleted in Things are left out.
     */
    private fun reorder(c: Change.Reorder): Map<String, JsonObject>? {
        val field = if (c.ordering == Ordering.TODAY) "ti" else "ix"
        val positions = c.positions.filterKeys { objects[it]?.kind == "Task" }
        val moved = c.section?.let { task(c.task ?: throw RejectedException("No to-do given.")) }
        val items = positions.mapValues { (_, position) -> item(1, TASK, mapOf(field to position)) }.toMutableMap()
        if (moved != null) {
            // Into another section: as Things writes it, with the position and a modification date.
            val fields = linkedMapOf<String, Any?>()
            fields.putAll(if (c.ordering == Ordering.TODAY) intoToday(moved, c.section) else intoHeading(moved, c.section))
            positions[moved]?.let { fields[field] = it }
            items[moved] = modify(TASK, *fields.toList().toTypedArray())
        }
        return items.ifEmpty { null }
    }

    private fun addChecklistItem(id: String, c: Change.AddChecklistItem): Map<String, JsonObject>? {
        val thingsId = Ids.forOp(id)
        if (thingsId in objects) return null
        val task = task(c.task)
        val last = objects.values.filter { it.kind == "ChecklistItem" && it.first("ts") == task }.maxOfOrNull { it.int("ix") }
        return mapOf(
            thingsId to item(
                0, CHECKLIST_ITEM,
                linkedMapOf(
                    "lt" to false, "cd" to now, "ts" to listOf(task), "sp" to null, "ss" to 0,
                    "xx" to EXTENSION, "md" to now, "tt" to c.title, "ix" to (last ?: -1) + 1,
                ),
            ),
        )
    }

    /** At the bottom, below the project's other headings: the full object Things writes for a new one. */
    private fun addHeading(id: String, c: Change.AddHeading): Map<String, JsonObject>? {
        val thingsId = Ids.forOp(id)
        if (thingsId in objects) return null // sent before
        val project = c.project.takeIf { objects[it]?.int("tp") == TYPE_PROJECT } ?: throw RejectedException("That project is no longer in Things.")
        val last = objects.values.filter { it.int("tp") == TYPE_HEADING && it.first("pr") == project }.maxOfOrNull { it.int("ix") }
        val p = linkedMapOf<String, Any?>(
            "tp" to TYPE_HEADING, "sr" to null, "dds" to null, "rt" to emptyList<String>(), "rmd" to null, "ss" to 0,
            "tr" to false, "dl" to emptyList<String>(), "icp" to false, "st" to 1, "ar" to emptyList<String>(),
            "tt" to c.title, "do" to 0, "lai" to null, "tir" to null, "tg" to emptyList<String>(),
            "agr" to emptyList<String>(), "ix" to (last ?: 0) + GAP, "cd" to now, "lt" to false, "icc" to 0, "md" to now,
            "ti" to 0, "dd" to null, "ato" to null, "nt" to note(""), "icsd" to null, "pr" to listOf(project), "rp" to null,
            "acrd" to null, "sp" to null, "sb" to 0, "rr" to null, "xx" to EXTENSION,
        )
        return mapOf(thingsId to item(0, TASK, p))
    }

    /** Deleted, and its to-dos (done ones too) moved to the heading above, or out from under any, as Things does. */
    private fun deleteHeading(heading: String): Map<String, JsonObject>? {
        val id = runCatching { heading(heading) }.getOrNull() ?: return null // already gone
        val h = objects.getValue(id)
        val project = h.first("pr")
        val above = objects.entries
            .filter { (k, o) -> k != id && o.int("tp") == TYPE_HEADING && o.open() && o.first("pr") == project }
            .filter { (k, o) -> compareValuesBy(o to k, h to id, { it.first.int("ix") }, { it.second }) < 0 }
            .maxWithOrNull(compareBy({ it.value.int("ix") }, { it.key }))?.key
        val moved = objects.entries.filter { (_, o) -> o.kind == "Task" && o.first("agr") == id }.associate { (k, _) ->
            k to if (above != null) modify(TASK, "agr" to listOf(above))
            else modify(TASK, "agr" to emptyList<String>(), "pr" to listOfNotNull(project))
        }
        return moved + (id to item(2, TASK, emptyMap()))
    }

    /** At the end of the list, not nested, no shortcut. */
    private fun addTag(id: String, c: Change.AddTag): Map<String, JsonObject>? {
        val thingsId = Ids.forOp(id)
        if (thingsId in objects) return null // sent before
        val last = objects.values.filter { it.kind == "Tag" }.maxOfOrNull { it.int("ix") }
        return mapOf(thingsId to item(0, TAG, linkedMapOf("xx" to EXTENSION, "pn" to emptyList<String>(), "ix" to (last ?: 0) + GAP, "sh" to null, "tt" to c.title)))
    }

    /** Deleted, and off every to-do that has it, in the same commit (tg alone, as Things writes it). */
    private fun deleteTag(tag: String): Map<String, JsonObject>? {
        val id = runCatching { tag(tag) }.getOrNull() ?: return null // already gone
        return objects.entries.filter { (_, o) -> o.kind == "Task" && id in o.ids("tg") }
            .associate { (k, o) -> k to item(1, TASK, mapOf("tg" to o.ids("tg") - id)) } +
            (id to item(2, TAG, emptyMap()))
    }

    /** The to-do [id], which must still be in Things. */
    private fun task(id: String): String {
        if (objects[id]?.kind != "Task") throw RejectedException("That to-do is no longer in Things.")
        return id
    }

    private fun heading(id: String): String {
        if (objects[id]?.kind != "Task" || objects[id]?.int("tp") != TYPE_HEADING) throw RejectedException("That heading is no longer in Things.")
        return id
    }

    private fun tag(id: String): String {
        if (objects[id]?.kind != "Tag") throw RejectedException("That tag is no longer in Things.")
        return id
    }

    /**
     * To a heading of its project (agr, and no project of its own: pr), or out from under one
     * (back to the project). Taken from Things' own writes.
     */
    private fun intoHeading(task: String, heading: String): Map<String, Any?> {
        val o = objects.getValue(task)
        val project = o.first("pr") ?: o.first("agr")?.let { objects[it]?.first("pr") }
            ?: throw RejectedException("That to-do isn't in a project.")
        if (heading == MoveTarget.NO_HEADING) return linkedMapOf("pr" to listOf(project), "agr" to emptyList<String>())
        val h = objects[heading]
        if (h == null || h.int("tp") != TYPE_HEADING || h.first("pr") != project) throw RejectedException("That heading is no longer in the project.")
        return linkedMapOf("pr" to emptyList<String>(), "agr" to listOf(heading))
    }

    /** To This Evening or out of it: as choosing Today or This Evening, keeping its deadline's day in Today. */
    private fun intoToday(task: String, section: String): Map<String, Any?> {
        val fields = whenFields(if (section == MoveTarget.EVENING) "evening" else "today").toMutableMap()
        val due = objects.getValue(task).day("dd")?.let(::dayEpoch)
        fields["tir"] = listOfNotNull(fields["sr"] as Long?, due).minOrNull()
        return fields
    }

    /**
     * To another project or area, or the Inbox ([Change.INBOX]), as Things writes a move: only
     * the fields that change (pr, ar, out from under a heading: agr), and from the Inbox, st.
     * To the Inbox: unscheduled, as a new Inbox to-do is.
     */
    private fun moveTo(task: String, to: String): Map<String, Any?> {
        val o = objects.getValue(task)
        val target = to.takeIf { it != Change.INBOX }
        val kind = target?.let { objects[it] }
        if (target != null && kind?.kind != "Area" && kind?.int("tp") != TYPE_PROJECT) throw RejectedException("That project is no longer in Things.")
        val isArea = kind?.kind == "Area"
        val want = linkedMapOf<String, Any?>(
            "pr" to listOfNotNull(target.takeIf { !isArea }),
            "ar" to listOfNotNull(target.takeIf { isArea }),
            "agr" to emptyList<String>(),
        )
        val fields = linkedMapOf<String, Any?>()
        want.forEach { (k, v) -> if (o.ids(k) != v) fields[k] = v }
        when {
            target == null -> {
                if (o.int("st") != 0) fields["st"] = 0
                if (o.has("sr")) fields["sr"] = null
                if (o.int("sb") != 0) fields["sb"] = 0
                fields["tir"] = o.day("dd")?.let(::dayEpoch)
            }
            o.int("st") == 0 -> fields["st"] = 1
        }
        return fields
    }

    /** The checklist item of [task]: by [uuid], else (Things renews them) by [title] near [index]. */
    private fun checklistItem(task: String, uuid: String, title: String, index: Int): String {
        task(task)
        val items = objects.entries
            .filter { it.value.kind == "ChecklistItem" && it.value.first("ts") == task }
            .sortedWith(compareBy({ it.value.int("ix") }, { it.key }))
            .map { ChecklistItem(it.key, it.value.text("tt"), it.value.int("ss") != 0) }
        val i = findChecklistItem(items, uuid, title, index)
        if (i < 0) throw RejectedException("That checklist item is no longer in Things.")
        return items[i].uuid
    }

    /** start (st), start date (sr), Today date (tir) and evening (sb) for a When choice. */
    private fun whenFields(value: String): Map<String, Any?> {
        fun on(date: LocalDate, evening: Boolean = false): Map<String, Any?> {
            val day = dayEpoch(date)
            return linkedMapOf("st" to if (date <= today) 1 else 2, "sr" to day, "tir" to day, "sb" to if (evening) 1 else 0)
        }
        return when (value) {
            "today" -> on(today)
            "evening" -> on(today, evening = true)
            "tomorrow" -> on(today.plusDays(1))
            "anytime" -> linkedMapOf("st" to 1, "sr" to null, "tir" to null, "sb" to 0)
            "someday" -> linkedMapOf("st" to 2, "sr" to null, "tir" to null, "sb" to 0)
            else -> on(runCatching { LocalDate.parse(value) }.getOrElse { throw RejectedException("Unknown date “$value”.") })
        }
    }

    private fun modify(entity: String, vararg fields: Pair<String, Any?>) =
        item(1, entity, linkedMapOf(*fields).apply { put("md", now) })

    private fun item(action: Int, entity: String, p: Map<String, Any?>) = buildJsonObject {
        put("t", action)
        put("e", entity)
        put("p", JsonObject(p.mapValues { (_, v) -> json(v) }))
    }

    companion object {
        /** The current entity names, as Things for Mac writes them. */
        const val TASK = "Task7"
        const val CHECKLIST_ITEM = "ChecklistItem3"
        const val TAG = "Tag4"

        /** Room left after the last heading or tag for a new one. */
        private const val GAP = 512

        private val EXTENSION = JsonObject(mapOf("sn" to JsonObject(emptyMap()), "_t" to JsonPrimitive("oo")))

        /** Full-text notes, with the CRC32 of their UTF-8 bytes as Things checks. */
        fun note(text: String): JsonObject {
            val crc = CRC32().apply { update(text.toByteArray()) }.value
            return JsonObject(mapOf("_t" to JsonPrimitive("tx"), "t" to JsonPrimitive(1), "ch" to JsonPrimitive(crc), "v" to JsonPrimitive(text)))
        }

        fun json(v: Any?): JsonElement = when (v) {
            null -> JsonNull
            is JsonElement -> v
            is String -> JsonPrimitive(v)
            is Number -> JsonPrimitive(v)
            is Boolean -> JsonPrimitive(v)
            is List<*> -> JsonArray(v.map { json(it) })
            else -> error("can't write $v")
        }
    }
}
