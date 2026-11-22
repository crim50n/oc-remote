package dev.minios.ocremote.ui.screens.server

import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.clearAndSetSemantics
import dev.minios.ocremote.data.voice.VoiceAudioLevels
import dev.minios.ocremote.ui.components.rememberActivityPhase
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.*

/** Always-live point field with a circular, opaque backdrop. Only microphone input changes its size. */
@Composable
internal fun VoiceCallOrb(phase: VoicePhase, muted: Boolean, modifier: Modifier = Modifier,
    levels: StateFlow<VoiceAudioLevels>? = null, working: Boolean = false,
    previewLevels: VoiceAudioLevels = VoiceAudioLevels(),
    confirming: Boolean = false,
    standby: Boolean = false,
) {
    var visible by remember { mutableStateOf(false) }
    val measured = levels?.collectAsState()?.value ?: previewLevels
    val active = phase == VoicePhase.ACTIVE
    val mode = voiceOrbMode(phase, muted, measured, working, confirming, standby)
    // Animated envelopes ensure screen changes, interruptions, and muted transitions cannot
    // reset the particle phase or cause a hard flash. The silhouette is audio-owned only.
    val energyMode = animateFloatAsState(mode.energy, tween(280), label = "sphere state energy")
    val tintMode = animateFloatAsState(mode.tint, tween(380), label = "sphere state tint")
    val userTarget = if (active && !muted) voiceOrbVisualLevel(measured.user) else 0f
    val agentTarget = if (active && !standby) voiceOrbVisualLevel(measured.assistant) else 0f
    val user = animateFloatAsState(userTarget, tween(if (userTarget > 0f) 45 else 220), label = "microphone outline")
    val agent = animateFloatAsState(agentTarget, tween(if (agentTarget > 0f) 55 else 260), label = "reply light")
    val work = animateFloatAsState(if (active && working && !standby || phase == VoicePhase.CONNECTING) 1f else mode.activity,
        tween(360), label = "inner activity")
    // IDLE is deliberately animated too; no recorder, call or network operation is involved.
    val clock = rememberActivityPhase(visible, 9000)
    val accent = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.tertiary
    val background = MaterialTheme.colorScheme.background.copy(alpha = 1f)
    val dark = background.luminance() < 0.5f
    val shader = remember { if (Build.VERSION.SDK_INT >= 33) try { createVoicePointShader() }
        catch (e: IllegalArgumentException) { Log.e("VoiceVisual", "Point shader unavailable", e); null } else null }
    val paint = remember(shader) { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { this.shader = shader } }
    Box(modifier.clearAndSetSemantics { }.onGloballyPositioned {
        visible = it.isAttached && !it.boundsInWindow().isEmpty
    }.drawWithCache {
        val radius = voiceOrbBaseRadius(size.minDimension)
        val center = Offset(size.width / 2f, size.height / 2f)
        // Coarse enough to read above the dialogue; detailed but bounded at hero size.
        val pitch = (size.minDimension / 60f).coerceIn(3f * density, 5.2f * density)
        val shell = Brush.radialGradient(listOf(
            accent.copy(alpha = if (dark) 0.25f else 0.16f),
            lerp(accent, secondary, 0.24f).copy(alpha = if (dark) 0.19f else 0.12f),
            lerp(accent, Color.White, if (dark) 0.22f else 0f).copy(alpha = if (dark) 0.35f else 0.24f)),
            center = center, radius = radius)
        val rimBrush = Brush.linearGradient(listOf(
            lerp(accent, Color.White, 0.3f).copy(alpha = if (dark) 0.52f else 0.32f),
            secondary.copy(alpha = 0.10f), accent.copy(alpha = 0.30f)),
            start = center - Offset(radius, radius), end = center + Offset(radius, radius))
        val outline = Path()
        val interior = Path()
        val cells by lazy(LazyThreadSafetyMode.NONE) { buildList {
            if (radius > 0f) {
                val extent = ceil(radius / pitch).toInt()
                for (column in -extent until extent) for (row in -extent until extent) {
                    val point = Offset((column + 0.5f) * pitch / radius, (row + 0.5f) * pitch / radius)
                    if (point.getDistance() < 1f) add(point)
                }
            }
        } }
        if (shader != null && Build.VERSION.SDK_INT >= 33) {
            shader.setFloatUniform("resolution", size.width, size.height)
            shader.setFloatUniform("baseRadius", radius)
            shader.setFloatUniform("pitch", pitch)
            shader.setColorUniform("accent", accent.toArgb())
            shader.setColorUniform("secondary", secondary.toArgb())
            shader.setColorUniform("background", background.toArgb())
            shader.setFloatUniform("dark", if (dark) 1f else 0f)
            shader.setFloatUniform("modeEnergy", energyMode.value)
            shader.setFloatUniform("modeTint", tintMode.value)
        }
        onDrawBehind {
            val t = clock.value
            val u = user.value.coerceIn(0f, 1f)
            val a = agent.value.coerceIn(0f, 1f)
            val w = work.value.coerceIn(0f, 1f)
            val modeLight = energyMode.value.coerceIn(0f, 1f)
            val modeHue = tintMode.value.coerceIn(0f, 1f)
            val userScale = voiceOrbRadius(u)
            if (shader != null && Build.VERSION.SDK_INT >= 33 && drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                shader.setFloatUniform("phase", t)
                shader.setFloatUniform("userScale", userScale)
                shader.setFloatUniform("agent", a)
                shader.setFloatUniform("work", w)
                drawContext.canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, paint)
            } else {
                // Scale an actual circle uniformly; no polygon or angular deformation remains.
                outline.reset(); interior.reset()
                outline.addOval(Rect(center.x - radius, center.y - radius, center.x + radius, center.y + radius))
                // Match AGSL's 0.92 inner cutoff: the outer antialiased rim is immutable.
                val innerRadius = radius * 0.92f
                interior.addOval(Rect(center.x - innerRadius, center.y - innerRadius,
                    center.x + innerRadius, center.y + innerRadius))
                scale(userScale, userScale, center) {
                    clipPath(outline) {
                        // Only the circular clip receives backing; transcript remains visible outside it.
                        drawRect(background)
                        drawRect(shell)
                        val energy = voiceOrbLightEnergy(a, w, modeLight)
                        clipPath(interior) { for (cell in cells) {
                            val depth = sqrt((1f - cell.x * cell.x - cell.y * cell.y).coerceAtLeast(0f))
                            val light = (voiceOrbPointLight(cell.x, cell.y, t, a, w, modeLight) *
                                (0.82f + 0.28f * modeLight)).coerceIn(0f, 1f)
                            val position = center + cell * radius
                            val dotRadius = pitch * (0.16f + 0.18f * light) * (0.80f + 0.20f * depth)
                            val tint = lerp(accent, secondary,
                                (voiceOrbTintMix(cell.x, cell.y, t, a) +
                                    0.22f * modeHue).coerceIn(0f, 1f))
                            val color = if (dark) lerp(tint, Color(0xFFE5F5FF), light * 0.66f) else tint
                            val rim = ((1f - cell.getDistance()) / 0.12f).coerceIn(0f, 1f)
                            val shade = 0.45f + 0.55f * depth
                            val alpha = (0.10f + 0.90f * light) * shade * rim
                            if (light > 0.3f) drawCircle(color.copy(alpha = light * light * (0.07f + 0.07f * energy) * shade * rim),
                                dotRadius * 2.1f, position)
                            drawCircle(color.copy(alpha = alpha), dotRadius, position)
                        } }
                        drawPath(outline, rimBrush, style = Stroke((radius * 0.006f).coerceAtLeast(1f)))
                    }
                }
            }
        }
    })
}
