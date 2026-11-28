package dev.minios.ocremote.ui.screens.chat

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.EmojiSupportMatch
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.PlatformParagraphStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.R
import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.theme.CodeTypography
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun terminalZoomFontSize(startFontSizeSp: Float, scale: Float): Float {
    return (startFontSizeSp * scale).coerceIn(6f, 20f)
}

internal fun terminalGestureIsPinch(pressedPointerCount: Int): Boolean = pressedPointerCount >= 2

@androidx.annotation.StringRes
internal fun terminalTabStateLabel(state: TerminalTabState): Int = when (state) {
    TerminalTabState.Inactive -> R.string.terminal_tab_inactive
    TerminalTabState.Starting -> R.string.chat_terminal_starting
    TerminalTabState.Connecting -> R.string.home_connecting
    TerminalTabState.Connected -> R.string.chat_terminal_connected
    TerminalTabState.Reconnecting -> R.string.chat_terminal_reconnecting
    TerminalTabState.Disconnected -> R.string.chat_terminal_disconnected
    TerminalTabState.Exited -> R.string.chat_terminal_exited
}

@androidx.annotation.StringRes
internal fun terminalRecoveryLabel(action: TerminalRecoveryAction): Int = when (action) {
    TerminalRecoveryAction.Reconnect -> R.string.chat_terminal_reconnect_tab
    TerminalRecoveryAction.Restart -> R.string.chat_terminal_restart_tab
    TerminalRecoveryAction.None -> R.string.chat_terminal_connected
}

internal fun terminalFlingScrollVelocity(pointerVelocityY: Float, minimumFlingVelocity: Float): Float {
    val scrollVelocity = -pointerVelocityY
    return if (abs(scrollVelocity) >= minimumFlingVelocity) scrollVelocity else 0f
}

internal fun terminalInputDelta(previous: String, current: String): String {
    val commonPrefixLength = previous.commonPrefixWith(current).length
    val deleted = previous.length - commonPrefixLength
    return "\u007F".repeat(deleted) + current.drop(commonPrefixLength)
}

internal fun terminalSelectionOverlay(
    rows: List<TerminalSelectionRow>,
    firstVisibleRow: Int,
    viewportHeightPx: Int,
    rowHeightPx: Int,
    charWidthPx: Float,
): AnnotatedString = buildAnnotatedString {
    // Include a partly visible last row, but never lay out offscreen history.
    val visibleRows = if (viewportHeightPx > 0) 1 + (viewportHeightPx - 1) / rowHeightPx else 0
    val endRow = minOf(firstVisibleRow + visibleRows, rows.size)
    for (index in firstVisibleRow until endRow) {
        if (index > firstVisibleRow) append('\n')
        val row = rows[index]
        var offset = 0
        var reservedColumns = 0
        fun appendPlaceholder(start: Int, end: Int, columns: Int) {
            // Android rounds each placeholder to integer pixels; diffuse its rounding error.
            val before = (reservedColumns * charWidthPx).roundToInt()
            reservedColumns += columns
            val width = (reservedColumns * charWidthPx).roundToInt() - before
            appendInlineContent(width.toString(), row.text.substring(start, end))
        }
        fun appendSimpleText(end: Int) {
            var start = offset
            while (offset < end) {
                // Single-cell fallback glyphs (e.g. box drawing) don't need metadata in
                // scrollback. Reserve their physical width only when laying out this window.
                if (row.text[offset].code >= 0x80) {
                    append(row.text, start, offset)
                    appendPlaceholder(offset, offset + 1, columns = 1)
                    start = offset + 1
                }
                offset++
            }
            append(row.text, start, end)
        }
        for (glyph in row.glyphs) {
            appendSimpleText(glyph.textStart)
            appendPlaceholder(glyph.textStart, glyph.textEnd, glyph.columns)
            offset = glyph.textEnd
        }
        appendSimpleText(row.text.length)
    }
}

private data class TerminalMetrics(
    val fontSizePx: Float,
    val charWidthPx: Float,
    val rowHeightPx: Int,
    val baselinePx: Float,
    val columns: Int,
    val rows: Int,
)

@Composable
internal fun SessionTerminalInline(
    emulator: TerminalEmulator,
    terminalVersion: Long,
    connected: Boolean,
    focusRequester: FocusRequester,
    onSendInput: (String) -> Unit,
    onPaste: () -> Unit,
    onSendRawInput: (String) -> Unit = onSendInput,
    desktopInput: Boolean = false,
    onInputFocusChange: (Boolean) -> Unit = {},
    viewport: TerminalViewportState? = null,
    onResize: (cols: Int, rows: Int) -> Unit,
    fontSizeSp: Float,
    onFontSizeChange: (Float) -> Unit,
    contentBottomPadding: Dp = 0.dp,
    modifier: Modifier = Modifier,
) {
    val isAmoled = isAmoledTheme()
    val selectionAccent = terminalChromeAccent(Color.Black)
    val selectionColors = TextSelectionColors(
        handleColor = selectionAccent,
        backgroundColor = selectionAccent.copy(alpha = 0.4f),
    )
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val baseTextToolbar = LocalTextToolbar.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val minimumTerminalFlingVelocity = remember(context) {
        android.view.ViewConfiguration.get(context).scaledMinimumFlingVelocity.toFloat()
    }
    val coroutineScope = rememberCoroutineScope()
    val terminalClipboard = LocalClipboardManager.current
    val viewportState = viewport ?: remember(emulator) { TerminalViewportState() }
    val desktopInputState = viewportState.input
    val terminalHasFocus = desktopInputState.focused && LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(terminalHasFocus, connected) { onInputFocusChange(terminalHasFocus && connected) }
    var nativeSelectionCopy by remember { mutableStateOf<(() -> Unit)?>(null) }
    var selectionEpoch by remember { mutableIntStateOf(0) }
    var pasteMenuVisible by remember { mutableStateOf(false) }
    var viewportOrigin by remember { mutableStateOf(Offset.Zero) }
    val currentTerminalConnected by rememberUpdatedState(connected)
    val currentTerminalPaste by rememberUpdatedState(onPaste)
    fun dismissTerminalSelection() {
        baseTextToolbar.hide()
        nativeSelectionCopy = null
        desktopInputState.start = null
        desktopInputState.end = null
        pasteMenuVisible = false
        selectionEpoch++
    }
    BackHandler(enabled = pasteMenuVisible) { dismissTerminalSelection() }
    var inputCapture by remember { mutableStateOf(TextFieldValue("")) }
    var sentInputCapture by remember { mutableStateOf("") }
    val terminalScrollState = viewportState.scroll
    var terminalFollowMode by viewportState.follow
    var terminalFlingJob by remember { mutableStateOf<Job?>(null) }
    var terminalLifecycleActive by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { source, _ ->
            terminalLifecycleActive = source.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            if (!terminalLifecycleActive) {
                terminalFlingJob?.cancel()
                terminalFlingJob = null
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val terminalTextToolbar = remember(baseTextToolbar) {
        object : TextToolbar {
            override val status: TextToolbarStatus
                get() = baseTextToolbar.status

            override fun hide() {
                baseTextToolbar.hide()
                nativeSelectionCopy = null
                pasteMenuVisible = false
            }

            override fun showMenu(
                rect: Rect,
                onCopyRequested: (() -> Unit)?,
                onPasteRequested: (() -> Unit)?,
                onCutRequested: (() -> Unit)?,
                onSelectAllRequested: (() -> Unit)?
            ) {
                nativeSelectionCopy = onCopyRequested
                pasteMenuVisible = true
                baseTextToolbar.showMenu(
                    rect = rect,
                    onCopyRequested = onCopyRequested?.let { copy -> { copy(); dismissTerminalSelection() } },
                    onPasteRequested = if (currentTerminalConnected && terminalClipboard.hasText()) ({
                        if (currentTerminalConnected) currentTerminalPaste()
                        dismissTerminalSelection()
                    }) else null,
                    onCutRequested = null,
                    onSelectAllRequested = onSelectAllRequested
                )
            }
        }
    }

    var pinchActive by remember { mutableStateOf(false) }
    var pinchStartFontSizeSp by remember { mutableFloatStateOf(fontSizeSp) }
    var pinchPreviewFontSizeSp by remember { mutableFloatStateOf(fontSizeSp) }
    val latestFontSizeSp by rememberUpdatedState(fontSizeSp)

    LaunchedEffect(fontSizeSp, pinchActive) {
        if (!pinchActive) pinchPreviewFontSizeSp = fontSizeSp
    }
    val effectiveFontSizeSp = if (pinchActive) pinchPreviewFontSizeSp else fontSizeSp
    val terminalStyle = remember(effectiveFontSizeSp) {
        CodeTypography.copy(
            fontSize = effectiveFontSizeSp.sp,
            // Tight line spacing is required for continuous box-drawing in TUIs (mc, htop).
            lineHeight = effectiveFontSizeSp.sp,
            platformStyle = PlatformTextStyle(includeFontPadding = false)
        )
    }

    fun copyTerminalSelection() {
        val text = desktopInputState.selectedText()
        if (text.isNotEmpty()) terminalClipboard.setText(AnnotatedString(text)) else nativeSelectionCopy?.invoke()
    }
    fun scrollTerminal(delta: Float) {
        terminalFlingJob?.cancel()
        terminalScrollState.dispatchRawDelta(delta)
        terminalFollowMode = terminalScrollState.value >= terminalScrollState.maxValue - 2
    }
    DisposableEffect(Unit) { onDispose { onInputFocusChange(false) } }
    Column(
        modifier = modifier
            .background(Color.Black)
            .onFocusChanged { desktopInputState.focused = it.hasFocus }
            .onPreviewKeyEvent { event ->
                desktopInputState.key(event.nativeKeyEvent, connected, emulator.cursorKeysApplicationMode,
                    onSendInput, ::copyTerminalSelection, onPaste,
                    onZoom = { onFontSizeChange(terminalZoomFontSize(latestFontSizeSp, it)) },
                    onResetZoom = { onFontSizeChange(DEFAULT_TERMINAL_FONT_SIZE_SP) }, onScroll = ::scrollTerminal)
            }
            .focusGroup()
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        TerminalKeyboardInput {
        BasicTextField(
            value = inputCapture,
            onValueChange = { next ->
                if (!connected) {
                    inputCapture = TextFieldValue("")
                    sentInputCapture = ""
                    return@BasicTextField
                }
                val delta = terminalInputDelta(sentInputCapture, next.text)
                if (delta.isNotEmpty()) {
                    if (BuildConfig.DEBUG && delta.contains('~')) {
                        Log.d(
                            "TerminalInput",
                            "IME delta='$delta' old='$sentInputCapture' now='${next.text}' " +
                                "composition=${next.composition}",
                        )
                    }
                    val mapped = delta
                        .replace("\r\n", "\r")
                        .replace('\n', '\r')
                    onSendInput(mapped)
                }
                sentInputCapture = next.text
                // Keep IME context (caps/symbol lock, composing state) stable by
                // preserving TextFieldValue instead of clearing it after each key.
                inputCapture = next.copy(selection = TextRange(next.text.length))
            },
            modifier = Modifier
                .size(1.dp)
                .focusRequester(focusRequester),
            singleLine = false,
            textStyle = terminalStyle,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                showKeyboardOnFocus = false,
                imeAction = ImeAction.Send
            ),
            keyboardActions = KeyboardActions(
                onSend = { onSendInput("\r") },
                onDone = { onSendInput("\r") },
                onGo = { onSendInput("\r") }
            )
        )
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = contentBottomPadding)
                .onGloballyPositioned { coordinates -> viewportOrigin = coordinates.localToRoot(Offset.Zero) }
                .pointerInput(terminalTextToolbar, connected) {
                    detectTapGestures(
                        onTap = {
                            if (pasteMenuVisible) dismissTerminalSelection()
                            else if (currentTerminalConnected) {
                                focusRequester.requestFocus()
                                keyboard?.show()
                            }
                        },
                    )
                }
        ) {
            val density = LocalDensity.current
            val viewportWidthPx = constraints.maxWidth
            val viewportHeightPx = constraints.maxHeight
            val terminalMetrics = remember(
                effectiveFontSizeSp,
                density.density,
                density.fontScale,
                viewportWidthPx,
                viewportHeightPx,
            ) {
                // One native Paint supplies every grid and drawing metric so resize and Canvas stay aligned.
                val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    typeface = android.graphics.Typeface.MONOSPACE
                    textSize = with(density) { effectiveFontSizeSp.sp.toPx() }
                }
                val fm = paint.fontMetrics
                val charWidthPx = paint.measureText("X")
                val rowHeightPx = kotlin.math.ceil((fm.descent - fm.ascent).toDouble()).toInt()
                TerminalMetrics(
                    fontSizePx = paint.textSize,
                    charWidthPx = charWidthPx,
                    rowHeightPx = rowHeightPx,
                    baselinePx = -fm.ascent,
                    columns = if (viewportWidthPx > 0) {
                        (viewportWidthPx / charWidthPx).toInt().coerceAtLeast(2)
                    } else 80,
                    rows = if (viewportHeightPx > 0) {
                        (viewportHeightPx / rowHeightPx).coerceAtLeast(1)
                    } else 24,
                )
            }
            val charWidthPx = terminalMetrics.charWidthPx
            val rowHeightPx = terminalMetrics.rowHeightPx
            val monospaceTypefaces = remember {
                Array(4) { android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, it) }
            }
            val termCols = terminalMetrics.columns
            val termRows = terminalMetrics.rows
            val maxScrollbackOffsetRows = remember(terminalVersion, termRows) {
                emulator.maxScrollbackOffset(termRows)
            }
            val totalRows = remember(terminalVersion) {
                emulator.totalRowsWithScrollback().coerceAtLeast(1)
            }
            val renderedRuns = remember(terminalVersion, totalRows) {
                emulator.renderRuns(
                    scrollbackOffsetRows = 0,
                    windowRows = totalRows,
                )
            }
            val selectionRows = remember(terminalVersion, totalRows) {
                emulator.renderSelectionRows(windowRows = totalRows)
            }
            val maxScrollPx = maxScrollbackOffsetRows * rowHeightPx
            val followThresholdPx = (rowHeightPx * 2).coerceAtLeast(1)
            val isNearBottom = terminalScrollState.value >= (maxScrollPx - followThresholdPx).coerceAtLeast(0)
            LaunchedEffect(isNearBottom) {
                if (isNearBottom) {
                    terminalFollowMode = true
                }
            }
            LaunchedEffect(maxScrollPx, terminalVersion, terminalFollowMode) {
                when {
                    terminalFollowMode -> {
                        if (terminalScrollState.value != maxScrollPx) {
                            terminalScrollState.scrollTo(maxScrollPx)
                        }
                    }
                    terminalScrollState.value > maxScrollPx -> {
                        terminalScrollState.scrollTo(maxScrollPx)
                    }
                }
            }
            val firstVisibleRow = (terminalScrollState.value / rowHeightPx)
                .coerceIn(0, maxScrollbackOffsetRows)
            val scrollbackOffsetRows = (maxScrollbackOffsetRows - firstVisibleRow).coerceAtLeast(0)
            val verticalOffsetPx = firstVisibleRow * rowHeightPx
            LaunchedEffect(termCols, termRows, connected, pinchActive) {
                if (!pinchActive && connected && viewportWidthPx > 0 && viewportHeightPx > 0) {
                    onResize(termCols, termRows)
                }
            }

            val cursorPos = remember(terminalVersion, scrollbackOffsetRows, termRows) {
                emulator.getCursorPositionInWindow(
                    scrollbackOffsetRows = scrollbackOffsetRows,
                    windowRows = termRows,
                )
            }
            var cursorBlinkOn by remember { mutableStateOf(true) }
            LaunchedEffect(terminalLifecycleActive, emulator.cursorBlinkEnabled, terminalVersion) {
                cursorBlinkOn = true
                if (terminalLifecycleActive && emulator.cursorBlinkEnabled) {
                    while (true) {
                        delay(500)
                        cursorBlinkOn = !cursorBlinkOn
                    }
                }
            }

            val accessibilityOutput = remember(terminalVersion, firstVisibleRow, termRows) {
                AnnotatedString(selectionRows.asSequence().drop(firstVisibleRow).take(termRows).joinToString("\n") { it.text })
            }

            val terminalBgColor = Color.Black
            SideEffect { desktopInputState.pageHeight = viewportHeightPx.toFloat() }
            val mouseInput = terminalMouseInput(desktopInputState, emulator,
                TerminalMouseGrid(charWidthPx, rowHeightPx, termCols, termRows, firstVisibleRow), connected, selectionRows,
                onFocus = { focusRequester.requestFocus(); keyboard?.hide() }, onSend = onSendRawInput,
                onScroll = ::scrollTerminal, onZoom = { onFontSizeChange(terminalZoomFontSize(latestFontSizeSp, it)) })
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("terminalViewport")
                    .semantics { text = accessibilityOutput }
                    .then(mouseInput)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val firstDown = awaitFirstDown(requireUnconsumed = false)
                            if (firstDown.type == PointerType.Mouse) return@awaitEachGesture
                            terminalFlingJob?.cancel()
                            terminalFlingJob = null
                            val velocityTracker = VelocityTracker().apply {
                                addPosition(firstDown.uptimeMillis, firstDown.position)
                            }
                            var gestureIsPinch = false
                            var gestureScale = 1f
                            var previewFontSizeSp = latestFontSizeSp
                            var gestureContinues: Boolean
                            do {
                                val event = awaitPointerEvent()
                                event.changes.firstOrNull { it.id == firstDown.id }?.let {
                                    velocityTracker.addPosition(it.uptimeMillis, it.position)
                                }
                                val pressedPointers = event.changes.count { it.pressed }
                                if (terminalGestureIsPinch(pressedPointers)) {
                                    if (!gestureIsPinch) {
                                        gestureIsPinch = true
                                        pinchActive = true
                                        pinchStartFontSizeSp = latestFontSizeSp
                                        gestureScale = 1f
                                        previewFontSizeSp = pinchStartFontSizeSp
                                        keyboard?.hide()
                                        if (BuildConfig.DEBUG) Log.d("TerminalGesture", "Pinch started")
                                    }
                                    val zoom = event.calculateZoom()
                                    if (zoom.isFinite() && zoom > 0f) {
                                        gestureScale *= zoom
                                        previewFontSizeSp = terminalZoomFontSize(pinchStartFontSizeSp, gestureScale)
                                        pinchPreviewFontSizeSp = previewFontSizeSp
                                    }
                                    event.changes.forEach { it.consume() }
                                } else if (!gestureIsPinch && maxScrollbackOffsetRows > 0) {
                                    val pan = event.calculatePan()
                                    if (pan.y != 0f) {
                                        terminalScrollState.dispatchRawDelta(-pan.y)
                                        val nearBottomAfterPan = terminalScrollState.value >=
                                            (maxScrollPx - followThresholdPx).coerceAtLeast(0)
                                        terminalFollowMode = nearBottomAfterPan
                                        event.changes.forEach { it.consume() }
                                    }
                                }
                                gestureContinues = event.changes.any { it.pressed }
                            } while (gestureContinues)
                            if (gestureIsPinch) {
                                onFontSizeChange(previewFontSizeSp)
                                pinchActive = false
                                if (BuildConfig.DEBUG) {
                                    Log.d("TerminalGesture", "Pinch committed: ${previewFontSizeSp}sp")
                                }
                            } else if (maxScrollbackOffsetRows > 0) {
                                val flingVelocity = terminalFlingScrollVelocity(
                                    pointerVelocityY = velocityTracker.calculateVelocity().y,
                                    minimumFlingVelocity = minimumTerminalFlingVelocity,
                                )
                                if (flingVelocity != 0f) {
                                    terminalFlingJob = coroutineScope.launch {
                                        var previousValue = 0f
                                        AnimationState(
                                            initialValue = 0f,
                                            initialVelocity = flingVelocity,
                                        ).animateDecay(exponentialDecay()) {
                                            val requestedDelta = value - previousValue
                                            val consumedDelta = terminalScrollState.dispatchRawDelta(requestedDelta)
                                            previousValue = value
                                            terminalFollowMode = terminalScrollState.value >=
                                                (maxScrollPx - followThresholdPx).coerceAtLeast(0)
                                            if (abs(consumedDelta - requestedDelta) > 0.5f) {
                                                cancelAnimation()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
            ) {
                // Canvas layer: draw each glyph at its exact grid position to
                // guarantee monospaced alignment for box-drawing characters.
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val nativeCanvas = drawContext.canvas.nativeCanvas

                    // Paint for background fills — no anti-aliasing for pixel-perfect
                    // row tiling (matches Termux approach).
                    val bgPaint = android.graphics.Paint().apply {
                        isAntiAlias = false
                        style = android.graphics.Paint.Style.FILL
                    }

                    // Fill the entire terminal area with the default background.
                    bgPaint.color = terminalBgColor.toArgb()
                    nativeCanvas.drawRect(0f, 0f, size.width, size.height, bgPaint)

                    val textPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                        textSize = terminalMetrics.fontSizePx
                        typeface = android.graphics.Typeface.MONOSPACE
                    }
                    val baseline = terminalMetrics.baselinePx
                    val rowH = rowHeightPx.toFloat()

                    for ((rowIdx, runs) in renderedRuns.withIndex()) {
                        val y = ((rowIdx * rowHeightPx) - verticalOffsetPx).toFloat()
                        if (y + rowH <= 0f || y >= size.height) continue
                        for (run in runs) {
                            val x = run.col * charWidthPx
                            // Draw background rectangle for the whole run.
                            // Integer row height with integer y-positions tiles exactly —
                            // no overlap needed (matches Termux).
                            if (run.bg != Color.Unspecified && run.bg != terminalBgColor) {
                                bgPaint.color = run.bg.toArgb()
                                nativeCanvas.drawRect(
                                    x, y,
                                    x + run.columns * charWidthPx, y + rowH,
                                    bgPaint
                                )
                            }
                            // Configure paint for this run's style.
                            textPaint.color = run.fg.toArgb()
                            val typefaceStyle = when {
                                run.bold && run.italic -> android.graphics.Typeface.BOLD_ITALIC
                                run.bold -> android.graphics.Typeface.BOLD
                                run.italic -> android.graphics.Typeface.ITALIC
                                else -> android.graphics.Typeface.NORMAL
                            }
                            textPaint.typeface = monospaceTypefaces[typefaceStyle]
                            textPaint.isUnderlineText = run.underline
                            val textY = y + baseline
                            if (run.singleGlyph) {
                                // Let Android shape the entire cluster. A fallback font can have
                                // a larger advance than the cell budget of the terminal grid.
                                val advance = textPaint.measureText(run.text)
                                val gridWidth = run.columns * charWidthPx
                                if (advance > gridWidth) textPaint.textScaleX = gridWidth / advance
                                nativeCanvas.drawText(run.text, x, textY, textPaint)
                                textPaint.textScaleX = 1f
                            } else {
                                for (i in run.text.indices) {
                                    if (run.text[i] != ' ') {
                                        nativeCanvas.drawText(run.text, i, i + 1, x + i * charWidthPx, textY, textPaint)
                                    }
                                }
                            }
                        }
                    }
                }

                val selectionStart = desktopInputState.start
                val selectionEnd = desktopInputState.end
                if (selectionStart != null && selectionEnd != null && selectionStart != selectionEnd) {
                    Canvas(Modifier.fillMaxSize()) {
                        val start = minOf(selectionStart, selectionEnd)
                        val end = maxOf(selectionStart, selectionEnd)
                        val firstRow = maxOf(start.row, firstVisibleRow)
                        val lastRow = minOf(end.row, firstVisibleRow + termRows - 1)
                        for (row in firstRow..lastRow) {
                            val line = desktopInputState.selectionRows.getOrNull(row)
                            val from = if (row == start.row) {
                                line?.expandBoundary(start.column, end = false) ?: start.column
                            } else 0
                            val to = if (row == end.row) {
                                line?.expandBoundary(end.column, end = true) ?: end.column
                            } else termCols
                            drawRect(selectionColors.backgroundColor,
                                topLeft = Offset(from * charWidthPx, ((row - firstVisibleRow) * rowHeightPx).toFloat()),
                                size = androidx.compose.ui.geometry.Size((to - from).coerceAtLeast(0) * charWidthPx, rowHeightPx.toFloat()))
                        }
                    }
                }

                // The mouse reports physical coordinates even when the surrounding UI is RTL.
                Box(Modifier.align(AbsoluteAlignment.TopLeft).absoluteOffset {
                    androidx.compose.ui.unit.IntOffset(
                        desktopInputState.menuPosition.x.toInt(),
                        desktopInputState.menuPosition.y.toInt(),
                    )
                }) {
                    AppDropdownMenu(desktopInputState.menu, { desktopInputState.menu = false }) {
                        AppDropdownMenuItem(text = { Text(stringResource(R.string.chat_copy)) },
                            enabled = desktopInputState.selectedText().isNotEmpty() || nativeSelectionCopy != null,
                            onClick = ::copyTerminalSelection)
                        AppDropdownMenuItem(text = { Text(stringResource(R.string.terminal_paste)) }, enabled = connected,
                            onClick = {
                                onPaste()
                                focusRequester.requestFocus()
                            })
                        // Bypass close-then-dispatch so selection and repeated zoom stay in the menu.
                        DropdownMenuItem(text = { Text(stringResource(R.string.terminal_select_all)) },
                            onClick = { desktopInputState.selectAll(selectionRows) })
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text(stringResource(R.string.terminal_zoom_in)) },
                            onClick = { onFontSizeChange(terminalZoomFontSize(fontSizeSp, 1.1f)) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.terminal_zoom_out)) },
                            onClick = { onFontSizeChange(terminalZoomFontSize(fontSizeSp, 1f / 1.1f)) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.terminal_zoom_reset)) },
                            onClick = { onFontSizeChange(DEFAULT_TERMINAL_FONT_SIZE_SP) })
                    }
                }

                // Native selection uses only the visible window. Desktop selection still uses
                // the entire column-addressable snapshot, including offscreen history.
                val selectionOutput = remember(terminalVersion, firstVisibleRow, viewportHeightPx, rowHeightPx, charWidthPx) {
                    terminalSelectionOverlay(selectionRows, firstVisibleRow, viewportHeightPx, rowHeightPx, charWidthPx)
                }
                val selectionInlineContent = remember(charWidthPx, density) {
                    with(density) {
                        (1..2).flatMap { columns ->
                            val width = columns * charWidthPx
                            listOf(floor(width).toInt(), ceil(width).toInt())
                        }.filter { it > 0 }.associate { width ->
                            width.toString() to InlineTextContent(
                                Placeholder(
                                    width = (width - 0.01f).toSp(),
                                    height = 1.sp,
                                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                                ),
                            ) {}
                        }
                    }
                }
                // Match the selection overlay line height to the canvas row height
                // so selection handles align with the rendered text.
                val selectionLineHeight = with(LocalDensity.current) { rowHeightPx.toSp() }
                val selectionStyle = remember(terminalStyle, selectionLineHeight) {
                    terminalStyle.copy(
                        color = Color.Transparent,
                        lineHeight = selectionLineHeight,
                        lineHeightStyle = LineHeightStyle(
                            alignment = LineHeightStyle.Alignment.Proportional,
                            trim = LineHeightStyle.Trim.None,
                        ),
                        textDirection = TextDirection.Ltr,
                        platformStyle = PlatformTextStyle(
                            spanStyle = null,
                            paragraphStyle = PlatformParagraphStyle(
                                emojiSupportMatch = EmojiSupportMatch.None,
                                includeFontPadding = false,
                            ),
                        ),
                    )
                }
                CompositionLocalProvider(
                    LocalTextToolbar provides terminalTextToolbar,
                    LocalTextSelectionColors provides selectionColors
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(terminalTextToolbar, firstVisibleRow, charWidthPx, rowHeightPx, selectionRows) {
                                // Observe blank-cell gestures before the selection layer, which otherwise
                                // consumes them without offering an action mode. Never intercept text,
                                // scrolling, pinching, or mouse input.
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false,
                                        pass = androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                                    if (down.type != PointerType.Touch) return@awaitEachGesture
                                    val row = firstVisibleRow + (down.position.y / rowHeightPx.coerceAtLeast(1)).toInt()
                                    val column = (down.position.x / charWidthPx.coerceAtLeast(1f)).toInt()
                                    if (selectionRows.getOrNull(row)?.isTextAt(column) == true) return@awaitEachGesture
                                    val released = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                        while (true) {
                                            val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                                            val change = event.changes.firstOrNull { it.id == down.id }
                                            if (change == null || !change.pressed || event.changes.size != 1 ||
                                                (change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                                                return@withTimeoutOrNull true
                                            }
                                        }
                                    }
                                    if (released == null) {
                                        val position = viewportOrigin + down.position
                                        do {
                                            val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                                            event.changes.forEach { it.consume() }
                                        } while (event.changes.any { it.pressed })
                                        // Finish the selection layer's release processing before opening
                                        // the blank-cell action mode, otherwise it immediately hides it.
                                        awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Final)
                                        terminalTextToolbar.showMenu(Rect(position.x, position.y, position.x + 1f, position.y + 1f),
                                            null, null, null, null)
                                    }
                                }
                            }
                            .verticalScroll(terminalScrollState)
                    ) {
                        // Keep a full-height scroll extent without composing the offscreen rows.
                        // Cancel the scroll translation for the window so it stays aligned with the
                        // Canvas, which draws the first visible row at y=0, even mid-cell scroll.
                        Box(Modifier.fillMaxWidth().height(with(density) { (viewportHeightPx + maxScrollPx).toDp() })) {
                            key(selectionEpoch, firstVisibleRow) {
                                DisposableEffect(terminalTextToolbar) {
                                    onDispose { terminalTextToolbar.hide() }
                                }
                                SelectionContainer(
                                    modifier = Modifier.align(AbsoluteAlignment.TopLeft).absoluteOffset {
                                        androidx.compose.ui.unit.IntOffset(0, terminalScrollState.value.coerceAtMost(maxScrollPx))
                                    },
                                ) {
                                    Text(
                                        text = selectionOutput,
                                        style = selectionStyle,
                                        inlineContent = selectionInlineContent,
                                        softWrap = false,
                                        maxLines = Int.MAX_VALUE,
                                        modifier = Modifier.fillMaxWidth().clearAndSetSemantics { },
                                    )
                                }
                            }
                        }
                    }
                }

                if (
                    connected &&
                    terminalLifecycleActive &&
                    emulator.cursorVisible &&
                    (!emulator.cursorBlinkEnabled || !terminalHasFocus || cursorBlinkOn) &&
                    cursorPos != null
                ) {
                    val physicalCol = cursorPos.second.coerceIn(0, (termCols - 1).coerceAtLeast(0))
                    val cursorRow = cursorPos.first.coerceIn(0, (termRows - 1).coerceAtLeast(0))
                    val cursorGlyph = if (emulator.cursorStyle != TerminalCursorStyle.BAR) {
                        renderedRuns.getOrNull(firstVisibleRow + cursorRow)?.firstOrNull {
                            it.singleGlyph && physicalCol in it.col until it.col + it.columns
                        }
                    } else null
                    val cursorCol = cursorGlyph?.col ?: physicalCol
                    val cursorCols = (cursorGlyph?.columns ?: 1).coerceAtMost(termCols - cursorCol)
                    val cursorX = with(LocalDensity.current) { (cursorCol * charWidthPx).toDp() }
                    val cursorY = with(LocalDensity.current) { (cursorRow * rowHeightPx).toDp() }
                    val cursorW = with(LocalDensity.current) { (cursorCols * charWidthPx).toDp() }
                    val cursorH = with(LocalDensity.current) { rowHeightPx.toDp() }

                    val cursorModifier = Modifier.align(AbsoluteAlignment.TopLeft).absoluteOffset(x = cursorX, y = cursorY).then(
                        when (emulator.cursorStyle) {
                            TerminalCursorStyle.BLOCK -> Modifier
                                .size(width = cursorW, height = cursorH)
                            TerminalCursorStyle.UNDERLINE -> Modifier
                                .offset(y = cursorH - 2.dp)
                                .size(width = cursorW, height = 2.dp)
                            TerminalCursorStyle.BAR -> Modifier
                                .size(width = 2.dp, height = cursorH)
                        },
                    )
                    Box(modifier = if (terminalHasFocus) cursorModifier.background(Color(0xFFD3D7CF))
                        else cursorModifier.border(1.dp, Color(0xFF888A85)))
                }
            }
        }
    }
}

@Composable
internal fun TerminalPanelEdgeHighlight(
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.primary
    val clock = dev.minios.ocremote.ui.components.rememberActivityPhase(durationMillis = 2200)
    val progress = (1f - kotlin.math.cos(clock.value)) / 2f

    Box(
        modifier = modifier
            .graphicsLayer { alpha = 0.5f + progress * 0.5f }
            .background(accent.copy(alpha = 0.2f)),
    )
}

@Composable
internal fun TerminalPanelCoachmark(
    usesGestureNavigation: Boolean,
    modifier: Modifier = Modifier,
) {
    val isAmoled = isAmoledTheme()
    val accent = MaterialTheme.colorScheme.primary
    val coachmarkColor = if (isAmoled) Color(0xFF242429) else MaterialTheme.colorScheme.surfaceContainerHigh
    val clock = dev.minios.ocremote.ui.components.rememberActivityPhase(durationMillis = 1800)
    val swipeProgress = clock.value / (2f * kotlin.math.PI.toFloat())
    Row(
        modifier = modifier.offset(x = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(
            modifier = Modifier
                .width(8.dp)
                .height(18.dp),
        ) {
            val path = Path().apply {
                moveTo(size.width, 0f)
                lineTo(0f, size.height / 2f)
                lineTo(size.width, size.height)
                close()
            }
            drawPath(path = path, color = coachmarkColor)
        }
        Surface(
            modifier = Modifier
                .padding(end = 28.dp)
                .widthIn(max = 260.dp),
            shape = RoundedCornerShape(12.dp),
            color = coachmarkColor,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shadowElevation = if (isAmoled) 0.dp else 5.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!usesGestureNavigation) {
                    Canvas(
                        modifier = Modifier
                            .width(34.dp)
                            .height(24.dp),
                    ) {
                        val centerY = size.height / 2f
                        val startX = 3.dp.toPx()
                        val endX = 31.dp.toPx()
                        val movingX = startX + (endX - startX) * swipeProgress
                        drawLine(
                            color = accent.copy(alpha = 0.45f),
                            start = Offset(startX, centerY),
                            end = Offset(endX, centerY),
                            strokeWidth = 2.dp.toPx(),
                        )
                        drawLine(
                            color = accent,
                            start = Offset(endX - 6.dp.toPx(), centerY - 5.dp.toPx()),
                            end = Offset(endX, centerY),
                            strokeWidth = 2.dp.toPx(),
                        )
                        drawLine(
                            color = accent,
                            start = Offset(endX - 6.dp.toPx(), centerY + 5.dp.toPx()),
                            end = Offset(endX, centerY),
                            strokeWidth = 2.dp.toPx(),
                        )
                        drawCircle(accent, radius = 3.dp.toPx(), center = Offset(movingX, centerY))
                    }
                }
                Text(
                    text = stringResource(
                        if (usesGestureNavigation) {
                            R.string.chat_terminal_panel_hint_gestures
                        } else {
                            R.string.chat_terminal_panel_hint_swipe
                        },
                    ),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
