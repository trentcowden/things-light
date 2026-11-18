package com.trentcowden.things.screens

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import com.trentcowden.things.model.Snapshot
import com.trentcowden.things.storage.ConfigStore
import com.trentcowden.things.sync.Sync
import com.trentcowden.things.sync.homeProject
import com.trentcowden.things.sync.ThingsList
import com.trentcowden.things.sync.sidebarProjects
import com.trentcowden.things.sync.statusLine
import kotlinx.coroutines.launch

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
        val snapshot = view.cached?.snapshot ?: Snapshot()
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
                ProjectTree(view.cached?.snapshot ?: Snapshot(), selected, scrollHere, onPick = { uuid, _ -> goBack(uuid) })
            }
        }
    }
}
