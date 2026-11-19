package dev.minios.ocremote.ui.screens.server

import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi

/** A spherical field of luminous dots, matching the dictation ribbon. All light stays inside the user-owned outline. */
@RequiresApi(33)
internal fun createVoicePointShader() = RuntimeShader(VOICE_POINT_SHADER)

internal const val VOICE_POINT_SHADER = """
uniform float2 resolution;
uniform float baseRadius;
uniform float pitch;
uniform float phase;
uniform float userScale;
uniform float agent;
uniform float work;
uniform float dark;
uniform float modeEnergy;
uniform float modeTint;
layout(color) uniform half4 accent;
layout(color) uniform half4 secondary;
layout(color) uniform half4 background;

half4 main(float2 position) {
    float base = max(1.0, baseRadius);
    float2 p = (position - resolution * 0.5) / base;
    // The same user-only scale as the software circle; phase cannot deform this mask.
    float2 uv = p / userScale;
    float distance = length(uv);
    float aa = 1.25 / base;
    float mask = 1.0 - smoothstep(1.0 - aa, 1.0 + aa, distance);
    if (mask <= 0.0) return half4(0.0);

    float2 cell = (floor(uv * base / pitch) + 0.5) * pitch / base;
    float depth = sqrt(max(0.0, 1.0 - dot(cell, cell)));
    float energy = clamp(0.22 + 0.38 * work + 0.62 * agent + 0.16 * modeEnergy, 0.0, 1.0);
    float x = cell.x;
    // Quiet flow is always present. Work/reply only enliven the light field, never its silhouette.
    // Fixed periodic harmonics: changing work/speech envelopes cannot jump the clock's phase.
    float curve = 0.25 * sin(x * 3.3 - phase) + 0.10 * sin(x * 7.5 + phase * 2.0) +
        0.11 * work * sin(x * 4.8 + phase * 3.0) + agent * (0.28 * sin(x * 4.4 - phase * 6.0) + 0.12 * sin(phase * 5.0));
    float second = -0.30 * sin(x * 2.6 + phase) + 0.08 * cos(x * 8.0 - phase * 2.0) +
        0.09 * work * cos(x * 4.1 - phase * 3.0) - agent * (0.22 * cos(x * 6.2 + phase * 7.0) + 0.12 * sin(phase * 5.0));
    float ribbon = exp(-pow((cell.y - curve) / (0.10 + 0.11 * energy), 2.0));
    float echo = exp(-pow((cell.y - second) / (0.08 + 0.07 * energy), 2.0));
    float swell = 0.78 + 0.22 * sin(x * 3.0 + cell.y * 2.5 - phase * 2.0) +
        0.12 * agent * (0.5 + 0.5 * sin(x * 7.0 - cell.y * 5.0 - phase * 6.0));
    float light = clamp((ribbon * (0.58 + 0.62 * energy) + echo * (0.18 + 0.44 * energy)) *
        swell * (0.82 + 0.28 * modeEnergy), 0.0, 1.0);
    float shade = 0.45 + 0.55 * depth;
    float rim = 1.0 - smoothstep(0.88, 1.0, length(cell));
    float radius = pitch * (0.16 + 0.18 * light) * (0.80 + 0.20 * depth);
    float d = length(uv - cell) * base;
    float coverage = 1.0 - smoothstep(radius - 0.65, radius + 0.65, d);
    float halo = exp(-pow(d / max(radius * 2.1, 0.5), 2.0)) * light * light * (0.07 + 0.07 * energy);
    float dots = ((0.10 + 0.90 * light) * coverage + halo) * shade * rim;
    // Fixed spherical shell: depth and an inward rim keep the orb readable at small sizes.
    // Neither the shell nor its boundary reacts to agent activity; only the existing points do.
    float z = sqrt(max(0.0, 1.0 - dot(uv, uv)));
    float rimLight = pow(1.0 - z, 3.0);
    float directional = clamp(0.5 - uv.x * 0.25 - uv.y * 0.35, 0.0, 1.0);
    float body = dark > 0.5 ? 0.13 + 0.12 * z + 0.22 * rimLight : 0.08 + 0.08 * z + 0.16 * rimLight;
    // The optical silhouette is independent of work/reply even at subpixel antialiasing coverage.
    // Keep moving points safely away from the fixed antialiased rim. Hardware compositing
    // must never allow agent brightness to influence even a one-pixel edge alpha.
    float inner = 1.0 - smoothstep(0.87, 0.92, distance);
    float ink = clamp(dots * inner * (dark > 0.5 ? 1.0 : 0.94), 0.0, 1.0);
    float alpha = body + ink * (1.0 - body);
    float tintMix = clamp(0.30 + cell.x * 0.20 + 0.22 * modeTint +
        0.22 * agent * sin(cell.x * 4.0 + cell.y * 3.0 - phase * 5.0), 0.0, 1.0);
    float3 tint = mix(float3(accent.rgb), float3(secondary.rgb), tintMix);
    float3 core = dark > 0.5 ? mix(tint, float3(0.90, 0.96, 1.0), light * 0.66) : tint * (0.88 - 0.12 * light);
    float3 shell = mix(float3(accent.rgb), float3(secondary.rgb), 0.24);
    shell = mix(shell, dark > 0.5 ? float3(0.82, 0.89, 1.0) : shell * 0.66,
        0.16 * directional + 0.24 * rimLight * directional);
    float3 premultiplied = shell * body + core * ink * (1.0 - body);
    // Composite the material onto its own opaque circular backing. On the same theme background
    // this preserves the previous appearance, but underlying transcript cannot bleed through it.
    float3 backed = premultiplied + float3(background.rgb) * (1.0 - alpha);
    return half4(half3(backed * mask), half(mask));
}
"""
