package dev.minios.ocremote.ui.screens.server

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect

/** One modal's return to the actual activity orb; never saved with the route or call. */
internal class VoiceOrbReturn(
    val placement: VoiceOrbPlacement,
    val finish: () -> Unit,
) {
    var sampleDestination by mutableStateOf<(() -> VoiceOrbEntrance?)?>(null)
    var landing by mutableStateOf<VoiceOrbEntrance?>(null)
    val showDestination get() = landing != null
    var destinationCommitted by mutableStateOf(false)
    var committedDialogVisual by mutableStateOf<VoiceOrbEntrance?>(null)
}

internal fun voiceReturnCardFraction(start: Float, progress: Float): Float = start * (1f - progress)

/** Keep both windows in physical screen coordinates. Allow only rounding-sized edge overlap. */
internal fun voiceOrbFitsStage(orb: Rect, stage: Rect): Boolean =
    !orb.isEmpty && orb.left >= stage.left - 1f && orb.top >= stage.top - 1f &&
        orb.right <= stage.right + 1f && orb.bottom <= stage.bottom + 1f
