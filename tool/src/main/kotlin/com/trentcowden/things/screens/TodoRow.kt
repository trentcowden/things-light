package com.trentcowden.things.screens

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
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.em
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import com.trentcowden.things.sync.TodoItem

/** Width of the left margin that holds the checkbox; section labels indent by it too. */
internal const val GUTTER = 2.6f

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
internal fun arrowIcon(up: Boolean, enabled: Boolean): ImageVector =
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
