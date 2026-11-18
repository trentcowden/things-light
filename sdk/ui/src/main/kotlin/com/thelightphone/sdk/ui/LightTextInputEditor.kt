package com.thelightphone.sdk.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.thelightphone.lp3Keyboard.ui.*
import com.thelightphone.lp3Keyboard.ui.viewmodel.EnQwertyLp3KeyboardViewModel
import com.thelightphone.lp3Keyboard.ui.viewmodel.Lp3KeyboardViewModel
import com.thelightphone.lp3Keyboard.ui.viewmodel.Lp3RepeatableKeyboardCallback
import com.thelightphone.lp3Keyboard.ui.viewmodel.defaultEmojis
import com.thelightphone.sdk.ContextLightVibrator
import com.thelightphone.sdk.ui.keyboard.LightEmbeddedLp3Keyboard
import com.thelightphone.sdk.ui.keyboard.TextInputKeyboardCallback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private const val INPUT_UNDERLINE_THICKNESS_PX = 3f
private const val INPUT_UNDERLINE_GAP_GRID_UNITS = 0.5f

@Composable
fun LightTextInputEditor(
    title: String,
    state: TextFieldState,
    onSubmit: (CharSequence) -> Unit,
    onBack: () -> Unit,
    keyboardOptionsFlow: StateFlow<KeyboardOptions>,
    modifier: Modifier = Modifier,
    submitLabel: String = "SUBMIT",
    submitIcon: LightIconConfiguration? = null,
    leftBottomBarItem: LightBottomBarItem? = null,
    rightBottomBarItem: LightBottomBarItem? = null,
    showBackButton: Boolean = true,
    singleLine: Boolean = false,
    initialCaps: Boolean = false,
    editorKey: Any = remember { Any() },
    inputVariant: LightTextVariant = LightTextVariant.Heading,
) {
    val currentOnSubmit by rememberUpdatedState(onSubmit)
    val hapticsEnabled = LocalHapticsEnabled.current
    val context = LocalContext.current
    val currentOnHaptic by rememberUpdatedState {
        if (hapticsEnabled) ContextLightVibrator(context).click()
    }
    val keyboardCallback = remember(state, singleLine) {
        TextInputKeyboardCallback(
            state = state,
            singleLine = singleLine,
            onReturn = { currentOnSubmit(state.text) },
            onHaptic = { currentOnHaptic() },
        )
    }

    val keyboardViewModel: Lp3KeyboardViewModel<*> = viewModel<EnQwertyLp3KeyboardViewModel<*>>(
        key = "LightTextInputEditor-$editorKey",
        factory = factory(keyboardCallback, keyboardOptionsFlow, initialCaps),
    )

    LightTextInputEditor(
        title,
        state,
        onSubmit,
        onBack,
        keyboardViewModel,
        modifier,
        submitLabel,
        submitIcon,
        leftBottomBarItem,
        rightBottomBarItem,
        showBackButton,
        singleLine,
        inputVariant,
    )
}

/**
 * Full-screen text entry matching LightOS `DisplayWithKeyboardPortrait`
 *
 * - Top bar with back button + title
 * - Remaining space shows underlined input (top-aligned), heading-style unless [inputVariant] says otherwise
 * - Embedded LP3 keyboard, and [LightBottomBar] below it
 */
@Composable
fun LightTextInputEditor(
    title: String,
    state: TextFieldState,
    onSubmit: (CharSequence) -> Unit,
    onBack: () -> Unit,
    viewModel: Lp3KeyboardViewModel<*>,
    modifier: Modifier = Modifier,
    submitLabel: String = "SUBMIT",
    submitIcon: LightIconConfiguration? = null,
    leftBottomBarItem: LightBottomBarItem? = null,
    rightBottomBarItem: LightBottomBarItem? = null,
    showBackButton: Boolean = true,
    singleLine: Boolean = false,
    inputVariant: LightTextVariant = LightTextVariant.Heading,
) {
    val inputStyle = lightInputTextStyle(inputVariant)

    Surface {
        Column(modifier = modifier.fillMaxSize()) {
            LightTopBar(
                leftButton = if (showBackButton) {
                    LightBarButton.LightIcon(
                        icon = LightIcons.BACK,
                        onClick = onBack,
                    )
                } else {
                    null
                },
                center = LightTopBarCenter.Text(title),
                modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
            )

            if (singleLine) {
                EditorInput(
                    state = state,
                    style = inputStyle,
                    singleLine = true,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 2f.gridUnitsAsDp()),
                )
            } else {
                // Long text scrolls (drag it, or the scroll bar); tap to place the cursor; typing keeps it in view.
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(start = 2f.gridUnitsAsDp()),
                ) {
                    val viewport = maxHeight
                    LightScrollView(modifier = Modifier.fillMaxSize()) {
                        EditorInput(
                            state = state,
                            style = inputStyle,
                            singleLine = false,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = viewport),
                        )
                    }
                }
            }

            LightEmbeddedLp3Keyboard(
                viewModel = viewModel,
                additionalBottomHeight = 5f.gridUnitsAsDp(),
                bottomBar = {
                    val submitItem: LightBottomBarItem = when (submitIcon) {
                        null -> LightBarButton.Text(
                            text = submitLabel,
                            onClick = { onSubmit(state.text) },
                        )
                        else -> LightBarButton.LightIcon(
                            icon = submitIcon,
                            onClick = { onSubmit(state.text) },
                            contentDescription = submitLabel,
                        )
                    }
                    LightBottomBar(
                        items = if (leftBottomBarItem == null && rightBottomBarItem == null) {
                            listOf(submitItem)
                        } else {
                            listOf(leftBottomBarItem, submitItem, rightBottomBarItem)
                        },
                    )
                }
            )
        }
    }
}

/** The underlined text, its cursor, and taps (and, on one line, drags) to place the cursor. */
@Composable
private fun EditorInput(
    state: TextFieldState,
    style: TextStyle,
    singleLine: Boolean,
    modifier: Modifier,
) {
    val colors = LightThemeTokens.colors
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val cursorInView = remember { BringIntoViewRequester() }
    // Also once the first layout places the cursor, so long text opens where typing goes.
    LaunchedEffect(state.text, state.selection, textLayout != null) {
        cursorInView.bringIntoView()
    }
    Box(
        modifier = modifier
            .pointerInput(singleLine) {
                if (singleLine) {
                    // One line: tap or drag to place the cursor.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        textLayout?.let { layout ->
                            state.edit {
                                selection =
                                    TextRange(layout.getOffsetForPosition(down.position))
                            }
                        }
                        drag(down.id) { change ->
                            textLayout?.let { layout ->
                                state.edit {
                                    selection =
                                        TextRange(layout.getOffsetForPosition(change.position))
                                }
                            }
                            change.consume()
                        }
                    }
                } else {
                    // Several lines: tap places the cursor; a drag is left to scroll.
                    detectTapGestures { position ->
                        textLayout?.let { layout ->
                            state.edit { selection = TextRange(layout.getOffsetForPosition(position)) }
                        }
                    }
                }
            },
        contentAlignment = Alignment.TopStart,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            BasicText(
                text = state.text.toString(),
                style = style,
                onTextLayout = { textLayout = it },
                maxLines = if (singleLine) 1 else Int.MAX_VALUE,
                softWrap = !singleLine,
                overflow = if (singleLine) TextOverflow.StartEllipsis else TextOverflow.Clip,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(
                modifier = Modifier.height(
                    INPUT_UNDERLINE_GAP_GRID_UNITS.gridUnitsAsDp(),
                ),
            )
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(INPUT_UNDERLINE_THICKNESS_PX.designVerticalPxToDp())
                    .background(colors.content),
            )
        }
        textLayout?.let { layout ->
            val cursorPos = state.selection.min.coerceIn(0, layout.layoutInput.text.length)
            val rect = layout.getCursorRect(cursorPos)
            Box(
                modifier = Modifier
                    .offset { IntOffset(rect.left.toInt(), rect.top.toInt()) }
                    .width(2.dp)
                    .height(with(LocalDensity.current) { rect.height.toDp() })
                    .bringIntoViewRequester(cursorInView)
                    .background(colors.content),
            )
        }
    }
}

private fun factory(
    callback: Lp3RepeatableKeyboardCallback,
    keyboardOptionsFlow: StateFlow<KeyboardOptions>,
    initialCaps: Boolean,
): ViewModelProvider.Factory =
    object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return EnQwertyLp3KeyboardViewModel<Unit>(
                callback,
                keyboardOptionsFlow = keyboardOptionsFlow,
                optionsForLayout = {
                    val showCloseButton = !it.isRootLayout
                    LayoutOptions(showCloseButton)
                },
            ).apply {
                if (initialCaps) setCapsMode(true)
            } as T
        }

    }

@Composable
private fun lightInputTextStyle(variant: LightTextVariant): TextStyle =
    variantStyle(variant).copy(color = LightThemeTokens.colors.content)

@Preview(widthDp = 1080 / 3, heightDp = 1240 / 3, showBackground = true)
@Composable
private fun PreviewLightTextInputEditorDark() {
    val state = rememberTextFieldState("hi")
    LightTheme(colors = LightThemeColors.Dark) {
        LightTextInputEditor(
            title = "Name",
            state = state,
            keyboardOptionsFlow = MutableStateFlow(defaultKeyboardOptions()),
            onSubmit = {},
            onBack = {},
        )
    }
}

fun defaultKeyboardOptions() = KeyboardOptions(
    defaultEmojis,
    displayReturn = true,
    displayVoice = false, // dictation not available in LP3 keyboard as of 0.0.19
    enableKeyAnimation = true,
    swipeEnabled = false
)
