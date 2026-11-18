package com.trentcowden.things.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import com.trentcowden.things.model.Tag
import com.trentcowden.things.sync.Sync
import kotlinx.coroutines.flow.MutableStateFlow

/** Tags in Things' order, each nested one right under its parent; with how deep each is. */
fun tagTree(tags: List<Tag>): List<Pair<Tag, Int>> {
    val ids = tags.mapTo(HashSet()) { it.uuid }
    val children = tags.groupBy { it.parent?.takeIf { p -> p in ids } }
        .mapValues { (_, list) -> list.sortedWith(compareBy({ it.index }, { it.uuid })) }
    val out = ArrayList<Pair<Tag, Int>>()
    fun add(parent: String?, depth: Int) {
        children[parent].orEmpty().forEach { t ->
            out += t to depth
            if (depth < 8) add(t.uuid, depth + 1)
        }
    }
    add(null, 0)
    return out
}

/** The editor for a new tag's name. */
private val NEW_TAG = EditorRequest("New tag", "", initialCaps = true, submitLabel = "ADD", variant = LightTextVariant.Paragraph)

/** Adds tag [typed] (if not blank); its id, or null. */
private fun addTag(typed: String): String? = oneLine(typed).takeIf { it.isNotEmpty() }?.let { title ->
    Sync.engine.addTag(title).also { Sync.changed() }
}

class TagPickerViewModel : LightViewModel<List<String>>() {
    /** The tags ticked so far (null until the screen first sets it from the to-do). */
    val picked = MutableStateFlow<List<String>?>(null)
}

/**
 * A to-do's tags: tap one to add or remove it, then DONE (back cancels). "New tag…" adds one to
 * Things and ticks it. Returns the tags picked, in Things' order.
 */
class TagPickerScreen(
    sealedActivity: SealedLightActivity,
    private val initial: List<String>,
) : ThingsScreen<List<String>, TagPickerViewModel>(sealedActivity) {
    override val viewModelClass = TagPickerViewModel::class.java
    override fun createViewModel() = TagPickerViewModel().also { it.picked.value = initial }

    @Composable
    override fun Content() {
        val view by Sync.view.collectAsState()
        val picked by viewModel.picked.collectAsState()
        val chosen = picked.orEmpty()
        val tree = tagTree(view.overlaid.tags)
        ScreenScaffold {
            BackTopBar(
                title = "Tags",
                onBack = { goBack() },
                rightButton = LightBarButton.Text(text = "DONE", onClick = {
                    // In Things' order; tags deleted meanwhile dropped.
                    goBack(tree.map { it.first.uuid }.filter { it in chosen })
                }),
            )
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp())) {
                tree.forEach { (tag, depth) ->
                    val on = tag.uuid in chosen
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                            .lightClickable { viewModel.picked.value = if (on) chosen - tag.uuid else chosen + tag.uuid },
                    ) {
                        Box(
                            modifier = Modifier.width((CHECK + depth * INDENT).gridUnitsAsDp()).fillMaxHeight().padding(start = (depth * INDENT).gridUnitsAsDp(), top = 0.95f.gridUnitsAsDp()),
                            contentAlignment = Alignment.TopStart,
                        ) {
                            LightIcon(icon = if (on) LightIcons.SELECT_ON else LightIcons.SELECT_OFF, size = 1f, contentDescription = if (on) "Tagged" else "Not tagged")
                        }
                        LightText(
                            text = tag.title.trim().ifEmpty { "Untitled" },
                            variant = LightTextVariant.Copy,
                            modifier = Modifier.weight(1f).padding(vertical = 0.6f.gridUnitsAsDp()),
                        )
                    }
                }
                LightText(
                    text = "New tag…",
                    variant = LightTextVariant.Copy,
                    lighten = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .lightClickable {
                            navigateTo(screenFactory = { TextEditorScreen(it, NEW_TAG) }) { typed ->
                                addTag(typed)?.let { id -> viewModel.picked.value = viewModel.picked.value.orEmpty() + id }
                            }
                        }
                        .padding(vertical = 0.6f.gridUnitsAsDp()),
                )
            }
        }
    }

    private companion object {
        const val CHECK = 2.2f
        const val INDENT = 1.5f
    }
}

/** Settings → Tags: every tag; tap one to rename or delete it (it comes off its to-dos); "New tag" adds one. */
class TagsScreen(sealedActivity: SealedLightActivity) : ThingsScreen<Unit, PlainViewModel<Unit>>(sealedActivity) {
    @Suppress("UNCHECKED_CAST")
    override val viewModelClass = PlainViewModel::class.java as Class<PlainViewModel<Unit>>
    override fun createViewModel() = PlainViewModel<Unit>()

    @Composable
    override fun Content() {
        val view by Sync.view.collectAsState()
        val tree = tagTree(view.overlaid.tags)
        ScreenScaffold {
            BackTopBar(title = "Tags", onBack = { goBack() })
            LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth().padding(start = 2f.gridUnitsAsDp())) {
                if (tree.isEmpty()) {
                    LightText(text = "No tags yet.", variant = LightTextVariant.Copy, lighten = true, modifier = Modifier.padding(vertical = 0.6f.gridUnitsAsDp()))
                }
                tree.forEach { (tag, depth) ->
                    LightText(
                        text = tag.title.trim().ifEmpty { "Untitled" },
                        variant = LightTextVariant.Copy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .lightClickable { edit(tag) }
                            .padding(start = (depth * 1.5f).gridUnitsAsDp())
                            .padding(vertical = 0.6f.gridUnitsAsDp()),
                    )
                }
                LightText(
                    text = "New tag",
                    variant = LightTextVariant.Copy,
                    lighten = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .lightClickable { navigateTo(screenFactory = { TextEditorScreen(it, NEW_TAG) }) { addTag(it) } }
                        .padding(vertical = 0.6f.gridUnitsAsDp()),
                )
            }
        }
    }

    /** Rename [tag], or delete it with the trash (it comes off every to-do that has it). */
    private fun edit(tag: Tag) {
        navigateTo(screenFactory = {
            TextEditorScreen(it, EditorRequest("Tag", tag.title, submitLabel = "SAVE", variant = LightTextVariant.Paragraph, deletable = true, closable = true))
        }) { typed ->
            when {
                typed == EDITOR_DELETE -> Sync.engine.deleteTag(tag.uuid)
                oneLine(typed).let { it.isNotEmpty() && it != tag.title } -> Sync.engine.renameTag(tag.uuid, oneLine(typed))
                else -> return@navigateTo
            }
            Sync.changed()
        }
    }
}
