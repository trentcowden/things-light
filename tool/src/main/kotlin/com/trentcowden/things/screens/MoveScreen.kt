package com.trentcowden.things.screens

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
import com.trentcowden.things.model.ListRef
import com.trentcowden.things.model.Change
import com.trentcowden.things.model.Snapshot
import com.trentcowden.things.sync.sidebarProjects
import com.trentcowden.things.sync.Sync

/** Where to move a to-do: the Inbox, an area, or a project, as in Things' sidebar. Returns it. */
class MoveScreen(sealedActivity: SealedLightActivity, private val current: String?) : ThingsScreen<ListRef, PlainViewModel<ListRef>>(sealedActivity) {
    @Suppress("UNCHECKED_CAST")
    override val viewModelClass = PlainViewModel::class.java as Class<PlainViewModel<ListRef>>
    override fun createViewModel() = PlainViewModel<ListRef>()

    @Composable
    override fun Content() {
        val view by Sync.view.collectAsState()
        val snapshot = view.cached?.snapshot ?: Snapshot()
        val (scroll, scrollHere) = rememberScrollToSelected()
        ScreenScaffold {
            BackTopBar(title = "Move to", onBack = { goBack() })
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp()), scrollState = scroll) {
                Place("Inbox", Change.INBOX, scrollHere)
                Box(modifier = Modifier.padding(top = 1f.gridUnitsAsDp()))
                // Projects in no area first, then each area (itself a place) with its projects.
                sidebarProjects(snapshot).forEach { (area, projects) ->
                    if (area != null) {
                        Box(modifier = Modifier.padding(top = 1f.gridUnitsAsDp()))
                        Place(area.title.trim().ifEmpty { "Untitled" }, area.uuid, scrollHere, variant = LightTextVariant.Detail)
                    }
                    projects.forEach { Place(it.title.trim().ifEmpty { "Untitled" }, it.uuid, scrollHere) }
                }
            }
        }
    }

    @Composable
    private fun Place(title: String, uuid: String, scrollHere: Modifier, variant: LightTextVariant = LightTextVariant.Heading) {
        LightText(
            text = title,
            variant = variant,
            underline = uuid == current,
            modifier = Modifier
                .then(if (uuid == current) scrollHere else Modifier)
                .fillMaxWidth()
                .lightClickable { goBack(ListRef(uuid, title)) }
                .padding(vertical = 0.6f.gridUnitsAsDp()),
        )
    }
}
