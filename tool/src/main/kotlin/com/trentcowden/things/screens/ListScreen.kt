package com.trentcowden.things.screens

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.em
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import com.trentcowden.things.api.ListRef
import com.trentcowden.things.api.Ordering
import com.trentcowden.things.api.Snapshot
import com.trentcowden.things.storage.ConfigStore
import com.trentcowden.things.sync.Section
import com.trentcowden.things.sync.Sync
import com.trentcowden.things.sync.SyncProblem
import com.trentcowden.things.sync.TodoItem
import com.trentcowden.things.sync.canonical
import com.trentcowden.things.sync.detailLine
import com.trentcowden.things.sync.homeProject
import com.trentcowden.things.sync.ThingsList
import com.trentcowden.things.sync.listSections
import com.trentcowden.things.sync.movable
import com.trentcowden.things.sync.Move
import com.trentcowden.things.sync.moveIn
import com.trentcowden.things.sync.moveHeading
import com.trentcowden.things.sync.showsNothing
import com.trentcowden.things.sync.laterCount
import com.trentcowden.things.sync.projectItems
import com.trentcowden.things.sync.projectSections
import com.trentcowden.things.sync.sidebarProjects
import com.trentcowden.things.sync.problemLine
import com.trentcowden.things.sync.statusLine
import com.trentcowden.things.sync.visibleItems
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.update

class ProjectViewModel : LightViewModel<Unit>() {
    /** Project picked from the menu; null = the home project. */
    val picked = MutableStateFlow<String?>(null)

    /**
     * To-dos tapped on this screen, as they looked then. Completed ones stay,
     * crossed out (time to undo), until [LINGER_MS] after the last tap, then go
     * together, so rows don't shift while you're still checking things off.
     */
    val kept = MutableStateFlow<Map<String, TodoItem>>(emptyMap())
    private var linger: Job? = null

    /** "Show later items": Upcoming and Someday to-dos. */
    val showLater = MutableStateFlow(false)

    /** Where the list is scrolled to; kept here so it's still there after opening a to-do and coming back. */
    val scroll = ScrollState(0)

    /** Edit mode: tap a to-do to select it, then move it with the bottom bar's arrows. */
    val editing = MutableStateFlow(false)

    /** The to-do selected to move, by key. */
    val selected = MutableStateFlow<String?>(null)
    private var sendMoves: Job? = null

    /** Makes [move] (of to-do [key]). Sent after a pause, so a run of taps goes as one change. */
    fun move(move: Move, key: String, ordering: String) {
        val canonical = Sync.view.value.overlaid::canonical
        Sync.engine.move(move.positions.mapKeys { canonical(it.key) }, ordering, task = canonical(key), section = move.section)
        sendMoves?.cancel()
        sendMoves = viewModelScope.launch {
            delay(MOVE_PAUSE_MS)
            Sync.changed()
        }
    }

    fun stopEditing() {
        editing.value = false
        selected.value = null
        if (sendMoves?.isActive == true) {
            sendMoves?.cancel()
            Sync.changed()
        }
    }

    fun toggle(item: TodoItem) {
        // Name it by its Things id if it has one by now (it may have been added here).
        val current = item.copy(key = Sync.view.value.overlaid.canonical(item.key))
        kept.update { it - item.key + (current.key to current) }
        Sync.engine.toggle(current)
        Sync.changed()
        // Every tap restarts the countdown. Undone rows are open again, so
        // dropping them from [kept] with the rest doesn't hide them.
        linger?.cancel()
        linger = viewModelScope.launch {
            delay(LINGER_MS)
            kept.value = emptyMap()
        }
    }

    fun open(projectUuid: String) {
        if (projectUuid != picked.value) viewModelScope.launch { scroll.scrollTo(0) } // a new list starts at the top
        picked.value = projectUuid
        stopEditing()
        clearKept()
        showLater.value = false
    }

    override fun onScreenHide(screen: SimpleLightScreen<Unit>) {
        super.onScreenHide(screen)
        clearKept()
    }

    private fun clearKept() {
        linger?.cancel()
        linger = null
        kept.value = emptyMap()
    }

    private companion object {
        /** How long completed to-dos stay crossed out after the last tap (Things: a second or two). */
        const val LINGER_MS = 2_000L

        /** How long after the last arrow tap moves are sent. */
        const val MOVE_PAUSE_MS = 1_500L
    }
}

/** Where the menu leads. */
sealed interface Destination {
    data class Project(val uuid: String) : Destination
    data object Problems : Destination
    data object Settings : Destination
}

/**
 * The tool's one list screen: a project's open to-dos. Opens to the home
 * project; the menu switches project in place. Tap a to-do to complete it,
 * tap again to undo.
 */
@InitialScreen
class ProjectScreen(sealedActivity: SealedLightActivity) : ThingsScreen<Unit, ProjectViewModel>(sealedActivity) {

    override val viewModelClass = ProjectViewModel::class.java
    override fun createViewModel() = ProjectViewModel()

    @Composable
    override fun Content() {
        val view by Sync.view.collectAsState()
        val download by Sync.download.collectAsState()
        @Suppress("UNUSED_VARIABLE") // read so a sign-in redraws this screen
        val accountVersion by ConfigStore.accountVersion.collectAsState()
        val picked by viewModel.picked.collectAsState()
        val kept by viewModel.kept.collectAsState()
        val showLater by viewModel.showLater.collectAsState()
        val editing by viewModel.editing.collectAsState()
        val selected by viewModel.selected.collectAsState()
        val snapshot = view.cached?.state?.snapshot
        // One of Things' lists (Inbox, Today…), or else a project.
        val thingsList = ThingsList.of(picked ?: ConfigStore.homeProject)
        val project = if (thingsList != null) {
            null
        } else {
            snapshot?.projects?.firstOrNull { it.uuid == picked } ?: homeProject(snapshot, ConfigStore.homeProject)
        }
        val title = thingsList?.title ?: project?.title?.trim()?.ifEmpty { "Untitled" } ?: "Things"
        val all = visibleItems(view.overlaid.items, kept, view.overlaid::canonical)
        val projectHeadings = project?.let { p -> view.overlaid.headings.filter { it.project == p.uuid } }.orEmpty()
        val shown = when {
            snapshot == null -> emptyList()
            thingsList != null -> listSections(thingsList, all, snapshot)
            project != null -> projectSections(projectItems(project.uuid, all, showLater), projectHeadings)
            else -> emptyList()
        }
        // What can move, by section (moves stay within one: a heading, This Evening, a project in Anytime).
        val runs = shown.map { movable(it.items, inProject = thingsList == null) }
        val ordering = if (thingsList == ThingsList.TODAY) Ordering.TODAY else Ordering.LIST
        // Where the selected to-do (or heading) would go, each way (null: it can't).
        val headingSelected = projectHeadings.any { it.uuid == selected }
        val moveUp = selected?.let { if (headingSelected) moveHeading(projectHeadings, it, up = true) else moveIn(shown, runs, it, up = true, ordering) }
        val moveDown = selected?.let { if (headingSelected) moveHeading(projectHeadings, it, up = false) else moveIn(shown, runs, it, up = false, ordering) }
        val hasSelection = headingSelected || (selected != null && runs.any { r -> r.any { it.key == selected } })
        ScreenScaffold {
            LightTopBar(
                center = LightTopBarCenter.Text(title, onClick = ::openMenu),
                // Reorder: everywhere but Upcoming, which is in date order.
                rightButton = when {
                    editing -> LightBarButton.Text(text = "DONE", onClick = viewModel::stopEditing)
                    ConfigStore.hasAccount && snapshot != null && thingsList != ThingsList.UPCOMING &&
                        (thingsList != null || project != null) ->
                        LightBarButton.Text(text = "EDIT", onClick = { viewModel.editing.value = true })
                    else -> null
                },
                modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
            )
            when {
                !ConfigStore.hasAccount -> CenteredMessage("Sign in to Things Cloud in Settings to see your to-dos.")
                view.cached == null && view.problem != null -> CenteredMessage(statusLine(view) ?: "Couldn't load your to-dos.")
                view.cached == null || snapshot == null -> CenteredMessage(
                    when {
                        download != null -> "Downloading your Things… ${download!!.percent}%"
                        view.syncing -> "Signing in to Things Cloud…"
                        else -> "Loading…"
                    },
                )
                thingsList != null ->
                    if (shown.showsNothing()) CenteredMessage("Nothing in ${thingsList.title}.")
                    else TodoSections(shown, runs, 0, false, editing, selected, thingsList)
                project == null -> CenteredMessage("No projects in Things yet.")
                else -> {
                    val later = laterCount(project.uuid, view.overlaid.items)
                    if (shown.showsNothing() && later == 0) CenteredMessage("No open to-dos.")
                    else TodoSections(shown, runs, later, showLater, editing, selected)
                }
            }
            Footer(if (editing && !hasSelection) (if (project != null) "Tap a to-do or heading to move it." else "Tap a to-do to move it.") else problemLine(view), view.overlaid.failures.size)
            LightBottomBar(
                items = if (editing) {
                    listOf(
                        LightBarButton.Icon(
                            painter = rememberVectorPainter(arrowIcon(up = true, enabled = moveUp != null)),
                            onClick = { moveUp?.let { viewModel.move(it, selected!!, ordering) } },
                            contentDescription = "Move up",
                            enabled = moveUp != null,
                        ),
                        // Headings are made here, in a project (Things has them nowhere else).
                        project?.let { p -> LightBarButton.Text(text = "NEW HEADING", onClick = { newHeading(p.uuid) }) },
                        LightBarButton.Icon(
                            painter = rememberVectorPainter(arrowIcon(up = false, enabled = moveDown != null)),
                            onClick = { moveDown?.let { viewModel.move(it, selected!!, ordering) } },
                            contentDescription = "Move down",
                            enabled = moveDown != null,
                        ),
                    )
                } else listOf(
                    LightBarButton.LightIcon(icon = LightIcons.LIST, onClick = ::openMenu, contentDescription = "Projects"),
                    if (!ConfigStore.hasAccount || view.problem == SyncProblem.UNAUTHORIZED) {
                        LightBarButton.Text(text = "SETTINGS", onClick = { open(Destination.Settings) })
                    } else {
                        null
                    },
                    if (ConfigStore.hasAccount && (project != null || thingsList != null) && view.cached != null && !editing) {
                        LightBarButton.LightIcon(
                            icon = LightIcons.ADD,
                            // Into the project on screen; from Today, into Today; from the other lists, the Inbox.
                            onClick = { openAdd(project?.let { ListRef(it.uuid, it.title.trim()) }, today = thingsList == ThingsList.TODAY) },
                            contentDescription = "Add to-do",
                        )
                    } else {
                        null
                    },
                ),
            )
        }
    }

    @Composable
    private fun ColumnScope.TodoSections(
        shown: List<Section>,
        runs: List<List<TodoItem>>,
        later: Int,
        showLater: Boolean,
        editing: Boolean,
        selected: String?,
        list: ThingsList? = null,
    ) {
        LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth(), scrollState = viewModel.scroll) {
            shown.forEachIndexed { index, section ->
                // Empty sections are hidden, except a project's headings (as in Things).
                val above = shown.take(index).any { it.items.isNotEmpty() || it.showEmpty }
                if (section.items.isNotEmpty() || section.showEmpty) {
                    // A project's heading: tap to rename or delete it; in edit mode, to select it to move.
                    val heading = section.target?.takeIf { list == null && section.showEmpty }
                    section.title?.let {
                        SectionLabel(
                            it,
                            top = if (above) 1f else 0f,
                            underline = heading != null && heading == selected,
                            onClick = heading?.let { h ->
                                if (editing) ({ viewModel.selected.value = h.takeIf { it != selected } }) else ({ editHeading(h, it) })
                            },
                        )
                    }
                }
                section.items.forEach { item ->
                    val canMove = runs[index].any { it.key == item.key }
                    TodoRow(
                        item,
                        detailLine(item, list = list),
                        onToggle = if (item.task.repeating) null else ({ viewModel.toggle(item) }),
                        onOpen = { openTodo(item) },
                        edit = if (!editing) null else EditState(
                            selected = item.key == selected,
                            onSelect = if (canMove) ({ viewModel.selected.value = item.key.takeIf { it != selected } }) else null,
                        ),
                    )
                }
            }
            if (later > 0) {
                // Quiet, like Things' own "Show later items".
                LightText(
                    text = if (showLater) "Hide later items" else if (later == 1) "Show 1 later item" else "Show $later later items",
                    variant = LightTextVariant.Fine,
                    lighten = true,
                    modifier = Modifier
                        .padding(start = GUTTER.gridUnitsAsDp(), top = 0.5f.gridUnitsAsDp(), bottom = 1f.gridUnitsAsDp())
                        .lightClickable { viewModel.showLater.value = !showLater }
                        .padding(vertical = 0.5f.gridUnitsAsDp()),
                )
            }
        }
    }

    @Composable
    private fun Footer(status: String?, failures: Int) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp())) {
            if (failures > 0) {
                LightText(
                    text = if (failures == 1) "1 change failed" else "$failures changes failed",
                    variant = LightTextVariant.Fine,
                    underline = true,
                    align = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .lightClickable { open(Destination.Problems) }
                        .padding(vertical = 0.5f.gridUnitsAsDp()),
                )
            }
            if (status != null && ConfigStore.hasAccount) {
                LightText(
                    text = status,
                    variant = LightTextVariant.Fine,
                    lighten = true,
                    align = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 0.5f.gridUnitsAsDp()),
                )
            }
        }
    }

    private fun openMenu() {
        navigateTo(screenFactory = { MenuScreen(it, viewModel.picked.value) }) { destination -> open(destination) }
    }

    private fun open(destination: Destination) {
        when (destination) {
            is Destination.Project -> viewModel.open(destination.uuid)
            Destination.Problems -> navigateTo(screenFactory = { ProblemsScreen(it) })
            Destination.Settings -> navigateTo(screenFactory = { SettingsScreen(it) })
        }
    }

    private fun openTodo(item: TodoItem) {
        navigateTo(screenFactory = { TodoScreen(it, Sync.view.value.overlaid.canonical(item.key)) })
    }

    /** A new heading, at the bottom of [project]; selected, so the arrows can move it into place. */
    private fun newHeading(project: String) {
        navigateTo(screenFactory = { TextEditorScreen(it, EditorRequest("New heading", "", initialCaps = true, submitLabel = "ADD", variant = LightTextVariant.Paragraph, singleLine = false)) }) { typed ->
            val title = oneLine(typed)
            if (title.isNotEmpty()) {
                viewModel.selected.value = Sync.engine.addHeading(project, title)
                Sync.changed()
            }
        }
    }

    /** Rename heading [uuid] (now [title]), or delete it with the trash: its to-dos move up into the section above. */
    private fun editHeading(uuid: String, title: String) {
        navigateTo(screenFactory = {
            TextEditorScreen(
                it,
                EditorRequest("Heading", title, submitLabel = "SAVE", variant = LightTextVariant.Paragraph, singleLine = false, deletable = true, closable = true),
            )
        }) { typed ->
            when {
                typed == EDITOR_DELETE -> Sync.engine.deleteHeading(uuid)
                oneLine(typed).let { it.isNotEmpty() && it != title } -> Sync.engine.renameHeading(uuid, oneLine(typed))
                else -> return@navigateTo
            }
            Sync.changed()
        }
    }

    /** A new to-do starts out filed in the project on screen (or Today, from Today). */
    private fun openAdd(initial: ListRef?, today: Boolean = false) {
        navigateTo(screenFactory = { AddScreen(it, initial, today) })
    }
}

/** Width of the left margin that holds the checkbox; section labels indent by it too. */
private const val GUTTER = 2.6f

@Composable
fun SectionLabel(text: String, top: Float = 0f, underline: Boolean = false, onClick: (() -> Unit)? = null) {
    LightText(
        text = text,
        variant = LightTextVariant.Detail,
        lighten = true,
        underline = underline,
        modifier = Modifier
            .padding(top = top.gridUnitsAsDp())
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.lightClickable(onClick = onClick) else Modifier)
            .padding(start = GUTTER.gridUnitsAsDp(), bottom = 0.5f.gridUnitsAsDp()),
    )
}

/** A row in edit mode: whether it's the one selected to move, and how to select it (null: it can't move). */
class EditState(val selected: Boolean, val onSelect: (() -> Unit)?)

/**
 * A to-do: checkbox, title, and a detail line. The checkbox completes it (repeating
 * templates have none: completing one would end the repeat); the rest opens it.
 * In edit mode ([edit]) there's no checkbox and tapping selects it to move; the selected
 * one is underlined, and kept on screen as it moves.
 */
@Composable
fun TodoRow(item: TodoItem, detail: String?, onToggle: (() -> Unit)?, onOpen: () -> Unit, edit: EditState? = null) {
    val bringIntoView = remember { BringIntoViewRequester() }
    if (edit?.selected == true) {
        LaunchedEffect(item.task.index, item.task.order) { bringIntoView.bringIntoView() }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .bringIntoViewRequester(bringIntoView),
    ) {
        Box(
            modifier = Modifier
                .width(GUTTER.gridUnitsAsDp())
                .fillMaxHeight()
                .then(if (onToggle != null && edit == null) Modifier.lightClickable(onClick = onToggle) else Modifier)
                .padding(top = 0.3f.gridUnitsAsDp()),
            contentAlignment = Alignment.TopCenter,
        ) {
            if (edit == null) {
                LightIcon(
                    icon = when {
                        item.task.repeating -> LightIcons.LOOP
                        item.done -> LightIcons.SELECT_ON
                        else -> LightIcons.SELECT_OFF
                    },
                    size = 1.2f,
                    contentDescription = when {
                        item.task.repeating -> "Repeating"
                        item.done -> "Done"
                        else -> "Not done"
                    },
                )
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .then(
                    when {
                        edit == null -> Modifier.lightClickable(onClick = onOpen)
                        edit.onSelect != null -> Modifier.lightClickable(onClick = edit.onSelect)
                        else -> Modifier
                    },
                )
                .padding(bottom = 1f.gridUnitsAsDp(), end = 1f.gridUnitsAsDp()),
        ) {
            LightText(
                text = item.task.title.ifBlank { "Untitled" },
                variant = LightTextVariant.Copy,
                strikethrough = item.done,
                underline = edit?.selected == true,
                // In edit mode, ones that can't move are greyed out.
                lighten = item.done || item.task.repeating || (edit != null && edit.onSelect == null),
                lineHeight = 1.15.em,
            )
            detail?.let {
                LightText(
                    text = it,
                    variant = LightTextVariant.Detail,
                    lighten = true,
                    modifier = Modifier.padding(top = 0.2f.gridUnitsAsDp()),
                )
            }
        }
    }
}

/** An up or down arrow for the bottom bar (the SDK's down arrow, and the same turned round), faded when [enabled] is false. */
private fun arrowIcon(up: Boolean, enabled: Boolean): ImageVector =
    ImageVector.Builder(
        name = if (up) "arrow up" else "arrow down",
        defaultWidth = 60.dp, defaultHeight = 60.dp, viewportWidth = 60f, viewportHeight = 60f,
    ).apply {
        group(rotate = if (up) 0f else 180f, pivotX = 30f, pivotY = 30f) {
            fun stroke(build: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit) = path(
                stroke = SolidColor(Color.White),
                strokeAlpha = if (enabled) 1f else 0.3f,
                strokeLineWidth = 4f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathBuilder = build,
            )
            stroke { moveTo(38f, 21.21f); lineTo(30.25f, 13.46f); lineTo(22f, 21.71f) }
            stroke { moveTo(30.25f, 13.46f); lineTo(30.25f, 46.54f) }
        }
    }.build()

/** Inbox, Today, Upcoming, Anytime and Someday, as at the top of Things' sidebar. */
@Composable
fun ThingsLists(selected: String?, selectedModifier: Modifier = Modifier, onPick: (key: String) -> Unit) {
    ThingsList.entries.forEach { list ->
        LightText(
            text = list.title,
            variant = LightTextVariant.Heading,
            underline = selected == list.key,
            modifier = Modifier
                .then(if (selected == list.key) selectedModifier else Modifier)
                .fillMaxWidth()
                .lightClickable { onPick(list.key) }
                .padding(vertical = 0.6f.gridUnitsAsDp()),
        )
    }
    Box(modifier = Modifier.padding(top = 1.5f.gridUnitsAsDp()))
}

/**
 * A scroll state, and a modifier for the selected row that scrolls it into view (a third of
 * the way down) the first time it's laid out, so a long menu opens where you are.
 */
@Composable
fun rememberScrollToSelected(): Pair<ScrollState, Modifier> {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var done by remember { mutableStateOf(false) }
    val modifier = Modifier.onGloballyPositioned { coords ->
        if (done) return@onGloballyPositioned
        done = true
        val target = coords.positionInParent().y - scroll.viewportSize / 3f
        scope.launch { scroll.scrollTo(target.toInt().coerceAtLeast(0)) }
    }
    return scroll to modifier
}

/** Projects grouped by area (areas as quiet labels), as in Things' sidebar. */
@Composable
fun ProjectTree(
    snapshot: Snapshot,
    selected: String?,
    selectedModifier: Modifier = Modifier,
    onPick: (uuid: String, title: String) -> Unit,
) {
    sidebarProjects(snapshot).forEachIndexed { i, (area, projects) ->
        if (area != null) {
            LightText(
                text = area.title.trim().ifEmpty { "Untitled" },
                variant = LightTextVariant.Detail,
                lighten = true,
                modifier = Modifier.padding(top = if (i == 0) 0f.gridUnitsAsDp() else 1.5f.gridUnitsAsDp(), bottom = 0.25f.gridUnitsAsDp()),
            )
        }
        projects.forEach { p ->
            val title = p.title.trim().ifEmpty { "Untitled" }
            LightText(
                text = title,
                variant = LightTextVariant.Heading,
                underline = selected == p.uuid,
                modifier = Modifier
                    .then(if (selected == p.uuid) selectedModifier else Modifier)
                    .fillMaxWidth()
                    .lightClickable { onPick(p.uuid, title) }
                    .padding(vertical = 0.6f.gridUnitsAsDp()),
            )
        }
    }
}

/** Projects, then Problems (if any) and Settings. Returns where to go. */
class MenuScreen(
    sealedActivity: SealedLightActivity,
    private val current: String?,
) : ThingsScreen<Destination, PlainViewModel<Destination>>(sealedActivity) {

    @Suppress("UNCHECKED_CAST")
    override val viewModelClass = PlainViewModel::class.java as Class<PlainViewModel<Destination>>
    override fun createViewModel() = PlainViewModel<Destination>()

    @Composable
    override fun Content() {
        val view by Sync.view.collectAsState()
        val snapshot = view.cached?.state?.snapshot ?: Snapshot()
        val selected = current ?: ConfigStore.homeProject?.takeIf { ThingsList.of(it) != null } ?: homeProject(snapshot, ConfigStore.homeProject)?.uuid
        val (scroll, scrollHere) = rememberScrollToSelected()
        ScreenScaffold {
            BackTopBar(title = "", onBack = { goBack() })
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp()), scrollState = scroll) {
                // Sync status (changes waiting, problems): worth knowing, not worth room on the list.
                if (ConfigStore.hasAccount) {
                    statusLine(view)?.let {
                        LightText(
                            text = it,
                            variant = LightTextVariant.Superfine,
                            lighten = true,
                            modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                        )
                    }
                }
                ThingsLists(selected, scrollHere) { key -> goBack(Destination.Project(key)) }
                ProjectTree(snapshot, selected, scrollHere, onPick = { uuid, _ -> goBack(Destination.Project(uuid)) })
                Box(modifier = Modifier.padding(top = 1.5f.gridUnitsAsDp()))
                if (view.overlaid.failures.isNotEmpty()) {
                    MenuItem("Problems (${view.overlaid.failures.size})") { goBack(Destination.Problems) }
                }
                MenuItem("Settings") { goBack(Destination.Settings) }
            }
        }
    }

    @Composable
    private fun MenuItem(label: String, onClick: () -> Unit) {
        LightText(
            text = label,
            variant = LightTextVariant.Copy,
            lighten = true,
            modifier = Modifier
                .fillMaxWidth()
                .lightClickable(onClick = onClick)
                .padding(vertical = 0.6f.gridUnitsAsDp()),
        )
    }
}

/** Picks a project or one of Things' lists; returns its uuid (or [ThingsList.key]). */
class ProjectPickerScreen(
    sealedActivity: SealedLightActivity,
    private val title: String,
    private val selected: String?,
) : ThingsScreen<String, PlainViewModel<String>>(sealedActivity) {

    @Suppress("UNCHECKED_CAST")
    override val viewModelClass = PlainViewModel::class.java as Class<PlainViewModel<String>>
    override fun createViewModel() = PlainViewModel<String>()

    @Composable
    override fun Content() {
        val view by Sync.view.collectAsState()
        val (scroll, scrollHere) = rememberScrollToSelected()
        ScreenScaffold {
            BackTopBar(title = title, onBack = { goBack() })
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp()), scrollState = scroll) {
                ThingsLists(selected, scrollHere) { key -> goBack(key) }
                ProjectTree(view.cached?.state?.snapshot ?: Snapshot(), selected, scrollHere, onPick = { uuid, _ -> goBack(uuid) })
            }
        }
    }
}
