package com.trentcowden.things.cloud

import com.trentcowden.things.api.ChecklistAction
import com.trentcowden.things.api.ChecklistItem
import com.trentcowden.things.api.OpKind
import com.trentcowden.things.api.HeadingAction
import com.trentcowden.things.api.TagAction
import com.trentcowden.things.api.MoveTarget
import com.trentcowden.things.api.OpRequest
import com.trentcowden.things.api.Ordering
import com.trentcowden.things.api.RejectedException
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
 * Turning a phone op into Things Cloud history items. Every shape here copies what Things
 * for Mac itself writes for the same change (taken from real history), and each was checked
 * by making the change and seeing Things apply it.
 */
internal class Writes(
    private val objects: Map<String, CloudObject>,
    private val today: LocalDate,
    /** Seconds since 1970, with a fraction, as Things writes times. */
    private val now: Double,
) {
    /** What to commit for [op] (id → item), or null if it's already in Things (sent before). */
    fun itemsFor(op: OpRequest): Map<String, JsonObject>? = when (op.kind) {
        OpKind.ADD -> add(op)
        OpKind.COMPLETE -> mapOf(task(op) to modify(TASK, "ss" to 3, "sp" to now))
        OpKind.UNCOMPLETE -> mapOf(task(op) to modify(TASK, "ss" to 0, "sp" to null))
        OpKind.UPDATE -> update(op)
        OpKind.TRASH -> mapOf(task(op) to modify(TASK, "tr" to true))
        OpKind.CHECK -> {
            val item = checklistItem(op)
            mapOf(item to modify(CHECKLIST_ITEM, "ss" to if (op.done == true) 3 else 0, "sp" to if (op.done == true) now else null))
        }
        OpKind.CHECKLIST -> checklist(op)
        OpKind.MOVE -> move(op)
        OpKind.HEADING -> heading(op)
        OpKind.TAG -> tag(op)
        else -> throw RejectedException("This version can't send “${op.kind}” changes.")
    }

    private fun add(op: OpRequest): Map<String, JsonObject>? {
        val id = Ids.forOp(op.id)
        if (id in objects) return null // sent before; Things has it
        val list = op.listId?.let { resolve(it) }
        val inArea = list != null && objects[list]?.kind == "Area"
        if (list != null && objects[list] == null) throw RejectedException("That project is no longer in Things.")
        val inbox = list == null && op.whenValue == null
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
            "ar" to listOfNotNull(list.takeIf { inArea }), "tt" to op.title.orEmpty(), "do" to 0, "lai" to null,
            "tir" to null, "tg" to emptyList<String>(), "agr" to emptyList<String>(), "ix" to ix, "cd" to now,
            // Inbox to-dos are written with lt (in the Inbox) set and no modification date.
            "lt" to inbox, "icc" to 0, "md" to if (inbox) null else now, "ti" to 0, "dd" to null, "ato" to null,
            "nt" to note(op.notes.orEmpty()), "icsd" to null, "pr" to listOfNotNull(list.takeUnless { inArea }),
            "rp" to null, "acrd" to null, "sp" to null, "sb" to 0, "rr" to null, "xx" to EXTENSION,
        )
        op.whenValue?.let { p.putAll(whenFields(it)) }
        return mapOf(id to item(0, TASK, p))
    }

    private fun update(op: OpRequest): Map<String, JsonObject>? {
        val id = task(op)
        val fields = linkedMapOf<String, Any?>()
        op.title?.let { fields["tt"] = it }
        op.notes?.let { fields["nt"] = note(it) }
        op.whenValue?.let { fields.putAll(whenFields(it)) }
        op.deadline?.let { d ->
            fields["dd"] = d.takeIf { it.isNotEmpty() }?.let {
                dayEpoch(runCatching { LocalDate.parse(it) }.getOrElse { throw RejectedException("Unknown date “$d”.") })
            }
        }
        op.listId?.let { fields.putAll(moveTo(id, it)) }
        // Its tags, as Things writes them: tg, the ones still in Things.
        op.tags?.let { tags -> fields["tg"] = tags.map { resolve(it) }.filter { objects[it]?.kind == "Tag" }.distinct() }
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
     * modification date. To-dos since deleted in Things are left out.
     */
    private fun move(op: OpRequest): Map<String, JsonObject>? {
        val field = when (op.ordering) {
            Ordering.LIST -> "ix"
            Ordering.TODAY -> "ti"
            else -> throw RejectedException("Unknown order “${op.ordering}”.")
        }
        val positions = op.positions.orEmpty().mapKeys { resolve(it.key) }.filterKeys { objects[it]?.kind == "Task" }
        val moved = op.section?.let { task(op) }
        val items = positions.mapValues { (_, position) -> item(1, TASK, mapOf(field to position)) }.toMutableMap()
        if (moved != null) {
            // Into another section: as Things writes it, with the position and a modification date.
            val fields = linkedMapOf<String, Any?>()
            fields.putAll(if (op.ordering == Ordering.TODAY) intoToday(moved, op.section!!) else intoHeading(moved, op.section!!))
            positions[moved]?.let { fields[field] = it }
            items[moved] = modify(TASK, *fields.toList().toTypedArray())
        }
        return items.ifEmpty { null }
    }

    /** Add, rename or delete a heading, as Things writes each. */
    private fun heading(op: OpRequest): Map<String, JsonObject>? = when (op.action) {
        HeadingAction.ADD -> {
            val id = Ids.forOp(op.id)
            if (id in objects) {
                null // sent before
            } else {
                val project = op.listId?.let { resolve(it) }?.takeIf { objects[it]?.int("tp") == TYPE_PROJECT }
                    ?: throw RejectedException("That project is no longer in Things.")
                // At the bottom, below the project's other headings.
                val last = objects.values.filter { it.int("tp") == TYPE_HEADING && it.first("pr") == project }.maxOfOrNull { it.int("ix") }
                val p = linkedMapOf<String, Any?>(
                    "tp" to TYPE_HEADING, "sr" to null, "dds" to null, "rt" to emptyList<String>(), "rmd" to null, "ss" to 0,
                    "tr" to false, "dl" to emptyList<String>(), "icp" to false, "st" to 1, "ar" to emptyList<String>(),
                    "tt" to op.title.orEmpty(), "do" to 0, "lai" to null, "tir" to null, "tg" to emptyList<String>(),
                    "agr" to emptyList<String>(), "ix" to (last ?: 0) + 512, "cd" to now, "lt" to false, "icc" to 0, "md" to now,
                    "ti" to 0, "dd" to null, "ato" to null, "nt" to note(""), "icsd" to null, "pr" to listOf(project), "rp" to null,
                    "acrd" to null, "sp" to null, "sb" to 0, "rr" to null, "xx" to EXTENSION,
                )
                mapOf(id to item(0, TASK, p))
            }
        }
        HeadingAction.RENAME -> mapOf(headingId(op) to modify(TASK, "tt" to op.title.orEmpty()))
        HeadingAction.DELETE -> {
            val id = runCatching { headingId(op) }.getOrNull()
            if (id == null) {
                null // already gone
            } else {
                // Its to-dos (done ones too) go to the heading above, or out from under any, as Things does.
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
                moved + (id to item(2, TASK, emptyMap()))
            }
        }
        else -> throw RejectedException("Unknown heading change “${op.action}”.")
    }

    /** Add, rename or delete a tag, as Things writes each. */
    private fun tag(op: OpRequest): Map<String, JsonObject>? = when (op.action) {
        TagAction.ADD -> {
            val id = Ids.forOp(op.id)
            if (id in objects) {
                null // sent before
            } else {
                // At the end of the list, not nested, no shortcut.
                val last = objects.values.filter { it.kind == "Tag" }.maxOfOrNull { it.int("ix") }
                mapOf(id to item(0, TAG, linkedMapOf("xx" to EXTENSION, "pn" to emptyList<String>(), "ix" to (last ?: 0) + 512, "sh" to null, "tt" to op.title.orEmpty())))
            }
        }
        // Things writes a rename with no modification date.
        TagAction.RENAME -> mapOf(tagId(op) to item(1, TAG, mapOf("tt" to op.title.orEmpty())))
        TagAction.DELETE -> {
            val id = runCatching { tagId(op) }.getOrNull()
            if (id == null) {
                null // already gone
            } else {
                // Off every to-do that has it, in the same commit (tg alone, as Things writes it).
                objects.entries.filter { (_, o) -> o.kind == "Task" && id in o.ids("tg") }
                    .associate { (k, o) -> k to item(1, TASK, mapOf("tg" to o.ids("tg") - id)) } +
                    (id to item(2, TAG, emptyMap()))
            }
        }
        else -> throw RejectedException("Unknown tag change “${op.action}”.")
    }

    private fun tagId(op: OpRequest): String {
        val id = resolve(op.item ?: throw RejectedException("No tag given."))
        if (objects[id]?.kind != "Tag") throw RejectedException("That tag is no longer in Things.")
        return id
    }

    private fun headingId(op: OpRequest): String {
        val id = resolve(op.item ?: throw RejectedException("No heading given."))
        if (objects[id]?.int("tp") != TYPE_HEADING || objects[id]?.kind != "Task") throw RejectedException("That heading is no longer in Things.")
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
        if (heading.isEmpty()) return linkedMapOf("pr" to listOf(project), "agr" to emptyList<String>())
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
     * To another project or area, or the Inbox ([OpKind.INBOX]), as Things writes a move: only
     * the fields that change (pr, ar, out from under a heading: agr), and from the Inbox, st.
     * To the Inbox: unscheduled, as a new Inbox to-do is.
     */
    private fun moveTo(task: String, to: String): Map<String, Any?> {
        val o = objects.getValue(task)
        val target = if (to == OpKind.INBOX) null else resolve(to)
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

    private fun checklist(op: OpRequest): Map<String, JsonObject>? {
        val task = task(op)
        return when (op.action) {
            ChecklistAction.ADD -> {
                val id = Ids.forOp(op.id)
                if (id in objects) return null
                val last = objects.values.filter { it.kind == "ChecklistItem" && it.first("ts") == task }.maxOfOrNull { it.int("ix") }
                mapOf(
                    id to item(
                        0, CHECKLIST_ITEM,
                        linkedMapOf(
                            "lt" to false, "cd" to now, "ts" to listOf(task), "sp" to null, "ss" to 0,
                            "xx" to EXTENSION, "md" to now, "tt" to op.title.orEmpty(), "ix" to (last ?: -1) + 1,
                        ),
                    ),
                )
            }
            ChecklistAction.RENAME -> mapOf(checklistItem(op) to modify(CHECKLIST_ITEM, "tt" to op.title.orEmpty()))
            ChecklistAction.DELETE -> {
                val item = runCatching { checklistItem(op) }.getOrNull() ?: return null // already gone
                mapOf(item to item(2, CHECKLIST_ITEM, emptyMap()))
            }
            else -> throw RejectedException("Unknown checklist change “${op.action}”.")
        }
    }

    /** The to-do [op] is about, which must still be in Things. */
    private fun task(op: OpRequest): String {
        val id = resolve(op.task ?: throw RejectedException("No to-do given."))
        if (objects[id]?.kind != "Task") throw RejectedException("That to-do is no longer in Things.")
        return id
    }

    /** The checklist item [op] is about: by id, else (made before the id was known) by title near its position. */
    private fun checklistItem(op: OpRequest): String {
        val task = task(op)
        val items = objects.entries
            .filter { it.value.kind == "ChecklistItem" && it.value.first("ts") == task }
            .sortedWith(compareBy({ it.value.int("ix") }, { it.key }))
            .map { ChecklistItem(it.key, it.value.text("tt"), it.value.int("ss") != 0) }
        val i = findChecklistItem(items, op.item?.let { resolve(it) }, op.itemTitle, op.itemIndex)
        if (i < 0) throw RejectedException("That checklist item is no longer in Things.")
        return items[i].uuid
    }

    /** "op:<id>" (something added on the phone) → the id it was given in Things. */
    private fun resolve(ref: String) = if (ref.startsWith("op:")) Ids.forOp(ref.removePrefix("op:")) else ref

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
