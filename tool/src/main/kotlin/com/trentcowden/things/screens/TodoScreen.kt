package com.trentcowden.things.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import com.trentcowden.things.model.ChecklistItem
import com.trentcowden.things.model.Change
import com.trentcowden.things.model.Task
import com.trentcowden.things.sync.Sync
import com.trentcowden.things.sync.TodoItem
import com.trentcowden.things.sync.dayLabel
import java.time.LocalDate
import java.util.Locale
import java.time.format.DateTimeFormatter
import java.time.LocalTime

/** Width of the column holding a checklist item's circle. */
private const val CHECK_GUTTER = 1.9f

/** The snapshot truncates notes at this length; longer ones can't be edited without losing the rest. */
private const val NOTES_LIMIT = 2000

/**
 * One to-do: title, notes and when, each tapped to edit. Edits are queued like
 * any other change and show at once. Repeating templates are read-only.
 */
class TodoScreen(
    sealedActivity: SealedLightActivity,
    private val key: String,
) : ThingsScreen<Unit, PlainViewModel<Unit>>(sealedActivity) {

    @Suppress("UNCHECKED_CAST")
    override val viewModelClass = PlainViewModel::class.java as Class<PlainViewModel<Unit>>
    override fun createViewModel() = PlainViewModel<Unit>()

    @Composable
    override fun Content() {
        val view by Sync.view.collectAsState()
        val overlaid = view.overlaid
        val item = overlaid.items.firstOrNull { it.key == key }
        ScreenScaffold {
            BackTopBar(
                // Where it's filed: its project or area, or the Inbox.
                title = item?.task?.let { it.projectTitle ?: it.areaTitle ?: "Inbox".takeIf { _ -> it.list == "inbox" } }?.trim() ?: "",
                onBack = { goBack() },
                // Delete: to Things' Trash, where it can be put back.
                rightButton = if (item != null && !item.done && !item.task.repeating) {
                    LightBarButton.LightIcon(icon = LightIcons.TRASH, onClick = { trash(item) }, contentDescription = "Delete to-do")
                } else {
                    null
                },
            )
            if (item == null || item.done) {
                CenteredMessage("This to-do was completed or deleted.")
                return@ScreenScaffold
            }
            val t = item.task
            val editable = !t.repeating
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp())) {
                Field(null, t.title.ifBlank { "Untitled" }, LightTextVariant.Copy, onClick = if (editable) ({ editTitle(item) }) else null)
                val longNotes = t.notes.length >= NOTES_LIMIT
                // Like the checklist: no heading until there are notes, just a quiet way to add some.
                if (t.notes.isNotBlank()) {
                    Field("Notes", t.notes, LightTextVariant.Paragraph, onClick = if (editable && !longNotes) ({ editNotes(item) }) else null)
                } else if (editable) {
                    AddLine("Add notes") { editNotes(item) }
                }
                if (longNotes) {
                    LightText(text = "Too long to edit on the phone.", variant = LightTextVariant.Fine, lighten = true)
                }
                if (t.checklist.isNotEmpty()) {
                    LightText(
                        text = "Checklist",
                        variant = LightTextVariant.Detail,
                        lighten = true,
                        modifier = Modifier.padding(top = 0.75f.gridUnitsAsDp()),
                    )
                    t.checklist.forEachIndexed { i, entry ->
                        ChecklistRow(
                            entry,
                            onTick = if (editable) ({ tick(item, i, !entry.done) }) else null,
                            onEdit = if (editable) ({ editChecklistItem(item, i) }) else null,
                        )
                    }
                }
                if (editable) {
                    if (t.checklist.isEmpty()) {
                        AddLine("Add checklist") { addChecklistItem(item) }
                    } else {
                        LightText(
                            text = "Add item",
                            variant = LightTextVariant.Paragraph,
                            lighten = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .lightClickable { addChecklistItem(item) }
                                .padding(start = CHECK_GUTTER.gridUnitsAsDp())
                                .padding(vertical = 0.4f.gridUnitsAsDp()),
                        )
                    }
                }
                // Anytime and the Inbox have no date: like notes, just a quiet way to set one.
                if (t.list != "anytime" && t.list != "inbox") {
                    Field("When", whenLabel(t), LightTextVariant.Copy, onClick = if (editable) ({ pickWhen(item) }) else null)
                } else if (editable) {
                    AddLine("Add when") { pickWhen(item) }
                }
                // Only with a date, as in Things; no heading until it has one.
                if (t.startDate != null && !t.repeating) {
                    if (t.reminder != null) {
                        Field("Reminder", reminderLabel(t.reminder), LightTextVariant.Copy, onClick = if (editable) ({ pickReminder(item) }) else null)
                    } else if (editable) {
                        AddLine("Add reminder") { pickReminder(item) }
                    }
                }
                // Like When: no heading until there's a deadline.
                if (t.deadline != null) {
                    Field("Deadline", deadlineLabel(t.deadline), LightTextVariant.Copy, onClick = if (editable) ({ pickDeadline(item) }) else null)
                } else if (editable) {
                    AddLine("Add deadline") { pickDeadline(item) }
                }
                // Like the deadline: no heading until it has tags.
                if (t.tags.isNotEmpty()) {
                    Field("Tags", t.tags.joinToString(", "), LightTextVariant.Copy, onClick = if (editable) ({ pickTags(item) }) else null)
                } else if (editable) {
                    AddLine("Add tags") { pickTags(item) }
                }
                // Where it's filed is in the header; this moves it to another project, an area or the Inbox.
                if (editable) AddLine("Move…") { pickPlace(item) }
                if (t.repeating) {
                    LightText(
                        text = "Repeats. Edit it in Things.",
                        variant = LightTextVariant.Fine,
                        lighten = true,
                        modifier = Modifier.padding(top = 1f.gridUnitsAsDp()),
                    )
                }
            }
        }
    }

    /** A quiet "Add notes" / "Add checklist" / "Add when" line, standing in for a section that's empty. */
    @Composable
    private fun AddLine(text: String, onClick: () -> Unit) {
        LightText(
            text = text,
            variant = LightTextVariant.Paragraph,
            lighten = true,
            modifier = Modifier
                .fillMaxWidth()
                .lightClickable(onClick = onClick)
                .padding(vertical = 0.75f.gridUnitsAsDp()),
        )
    }

    @Composable
    private fun Field(label: String?, value: String, variant: LightTextVariant, lighten: Boolean = false, onClick: (() -> Unit)?) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (onClick != null) Modifier.lightClickable(onClick = onClick) else Modifier)
                .padding(vertical = 0.75f.gridUnitsAsDp()),
        ) {
            label?.let { LightText(text = it, variant = LightTextVariant.Detail, lighten = true) }
            LightText(text = value, variant = variant, lighten = lighten)
        }
    }

    /** A checklist line: the circle ticks or unticks it; the text opens it to rename or delete. */
    @Composable
    private fun ChecklistRow(entry: ChecklistItem, onTick: (() -> Unit)?, onEdit: (() -> Unit)?) {
        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Box(
                modifier = Modifier
                    .width(CHECK_GUTTER.gridUnitsAsDp())
                    .fillMaxHeight()
                    .then(if (onTick != null) Modifier.lightClickable(onClick = onTick) else Modifier)
                    .padding(top = 0.65f.gridUnitsAsDp()),
                contentAlignment = Alignment.TopStart,
            ) {
                LightIcon(
                    icon = if (entry.done) LightIcons.SELECT_ON else LightIcons.SELECT_OFF,
                    size = 0.9f,
                    contentDescription = if (entry.done) "Ticked" else "Not ticked",
                )
            }
            LightText(
                text = entry.title.ifBlank { "Untitled" },
                variant = LightTextVariant.Paragraph,
                strikethrough = entry.done,
                lighten = entry.done,
                modifier = Modifier
                    .weight(1f)
                    .then(if (onEdit != null) Modifier.lightClickable(onClick = onEdit) else Modifier)
                    .padding(vertical = 0.4f.gridUnitsAsDp()),
            )
        }
    }

    private fun addChecklistItem(item: TodoItem) {
        navigateTo(screenFactory = {
            TextEditorScreen(it, EditorRequest("Checklist item", "", submitLabel = "ADD", variant = LightTextVariant.Paragraph))
        }) { title ->
            if (title.trim().isNotEmpty()) {
                Sync.engine.addChecklistItem(item, title)
                Sync.changed()
            }
        }
    }

    private fun editChecklistItem(item: TodoItem, index: Int) {
        val entry = item.task.checklist[index]
        navigateTo(screenFactory = {
            TextEditorScreen(
                it,
                EditorRequest("Checklist item", entry.title, submitLabel = "SAVE", variant = LightTextVariant.Paragraph, deletable = true, closable = true),
            )
        }) { title ->
            when {
                // Clearing the text deletes it too.
                title == EDITOR_DELETE || title.isBlank() -> Sync.engine.deleteChecklistItem(item, index)
                else -> Sync.engine.renameChecklistItem(item, index, title)
            }
            Sync.changed()
        }
    }

    private fun tick(item: TodoItem, index: Int, done: Boolean) {
        Sync.engine.check(item, index, done)
        Sync.changed()
    }

    private fun editTitle(item: TodoItem) {
        navigateTo(screenFactory = {
            TextEditorScreen(it, EditorRequest("Title", item.task.title, submitLabel = "SAVE", singleLine = false, variant = LightTextVariant.Paragraph))
        }) { typed ->
            val title = oneLine(typed)
            if (title.isNotEmpty() && title != item.task.title) {
                Sync.engine.update(item, title = title)
                Sync.changed()
            }
        }
    }

    private fun editNotes(item: TodoItem) {
        navigateTo(screenFactory = {
            TextEditorScreen(
                it,
                EditorRequest(
                    "Notes", item.task.notes, submitLabel = "SAVE", singleLine = false, variant = LightTextVariant.Paragraph,
                    deletable = item.task.notes.isNotBlank(), closable = true,
                ),
            )
        }) { result ->
            // The trash clears the notes.
            val notes = if (result == EDITOR_DELETE) "" else result
            if (notes != item.task.notes) {
                Sync.engine.update(item, notes = notes)
                Sync.changed()
            }
        }
    }

    private fun trash(item: TodoItem) {
        Sync.engine.trash(item)
        Sync.changed()
        goBack()
    }

    private fun pickTags(item: TodoItem) {
        navigateTo(screenFactory = { TagPickerScreen(it, item.task.tagIds) }) { tags ->
            if (tags != item.task.tagIds) {
                Sync.engine.update(item, tags = tags)
                Sync.changed()
            }
        }
    }

    private fun pickPlace(item: TodoItem) {
        val current = item.task.project ?: item.task.area ?: Change.INBOX.takeIf { item.task.list == "inbox" }
        navigateTo(screenFactory = { MoveScreen(it, current) }) { to ->
            if (to.uuid != current) {
                Sync.engine.update(item, moveTo = to)
                Sync.changed()
            }
        }
    }

    private fun pickDeadline(item: TodoItem) {
        navigateTo(screenFactory = { DeadlineScreen(it, clearable = item.task.deadline != null) }) { deadline ->
            if (deadline != (item.task.deadline ?: "")) {
                Sync.engine.update(item, deadline = deadline)
                Sync.changed()
            }
        }
    }

    private fun pickReminder(item: TodoItem) {
        navigateTo(screenFactory = { ReminderScreen(it, current = item.task.reminder) }) { seconds ->
            if (seconds != (item.task.reminder ?: Change.NO_REMINDER)) {
                Sync.engine.update(item, reminder = seconds)
                Sync.changed()
            }
        }
    }

    private fun pickWhen(item: TodoItem) {
        // Anytime (no date) is the default, so it's not a choice: the trash clears back to it.
        navigateTo(screenFactory = { WhenScreen(it, clearable = item.task.list != "anytime" && item.task.list != "inbox") }) { whenValue ->
            Sync.engine.update(item, whenValue = whenValue)
            Sync.changed()
        }
    }
}

/** How a to-do's schedule reads: "Today", "This Evening", "Fri, Nov 20", "Someday", "Anytime". */
fun whenLabel(t: Task, today: LocalDate = LocalDate.now()): String = when (t.list) {
    "today" -> if (t.evening) "This Evening" else "Today"
    "upcoming" -> t.startDate?.let { dayLabel(it, today) } ?: "Later"
    "someday" -> "Someday"
    else -> "Anytime"
}

/** A reminder's time (seconds after midnight): "4:30 PM". */
fun reminderLabel(seconds: Int): String = LocalTime.ofSecondOfDay(seconds.mod(86_400).toLong()).format(REMINDER_TIME)

private val REMINDER_TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.US)

/** "Due Friday", "Due Mon, Nov 24", "Due today", "Overdue: Mon, Nov 10". */
fun deadlineLabel(deadline: String, today: LocalDate = LocalDate.now()): String {
    val date = runCatching { LocalDate.parse(deadline) }.getOrNull() ?: return deadline
    val day = dayLabel(deadline, today)
    return when {
        date < today -> "Overdue: $day"
        day == "Today" || day == "Tomorrow" -> "Due ${day.lowercase()}"
        else -> "Due $day"
    }
}
