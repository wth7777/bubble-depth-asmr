#version 300 es
precision highp float;

uniform vec3 uLightDirection;
uniform float uGlow;
uniform float uColorShift;

uniform float uAudioBass;
uniform float uAudioMids;
uniform float uAudioHighs;
uniform float uAudioBeat;

uniform float uWorldMotion;
uniform float uWorldPulse;
uniform float uAmbientGlow;
uniform float uTouchAfterglow;
uniform vec2 uWorldTouchPosition;

uniform float uFogNear;
uniform float uFogFar;

in vec3 vWorldPosition;
in vec3 vColor;
in float vAudioDetail;
in float vTouchInfluence;
in float vDepth;
in float vWorldMotion;
in float vWorldPulse;
in float vAmbientGlow;
in float vTouchAfterglow;

out vec4 fragColor;

void main() {
    vec3 baseColor = vColor;

    float heightFactor = clamp(
        0.5 + vWorldPosition.y * 0.012,
        0.25,
        1.0
    );

    float lighting = 0.68 + 0.32 * heightFactor;
    vec3 color = baseColor * lighting;

    vec3 coolTint = vec3(0.025, 0.075, 0.12);
    vec3 violetTint = vec3(0.09, 0.035, 0.13);

    color += coolTint * uAudioBass * 0.16;
    color += violetTint * uAudioMids * 0.13;

    vec3 highlightColor = vec3(0.30, 0.72, 0.78);
    vec3 warmAccent = vec3(0.85, 0.56, 0.30);

    color += highlightColor * vAudioDetail * 0.30;
    color += warmAccent * uAudioBeat * 0.16;
// Local touch illumination, softened at its edges.
    vec3 touchColor = mix(
        vec3(0.12, 0.58, 0.62),
        vec3(0.48, 0.34, 0.78),
        clamp(uColorShift * 0.5 + 0.5, 0.0, 1.0)
    );

    color += touchColor * vTouchInfluence * 0.42;

    color += color * clamp(uGlow, 0.0, 1.4) * 0.28;

    // Subtle world-response color modulation.
    color += vec3(0.05, 0.08, 0.10) * vWorldMotion * 0.15;
    color += vec3(0.08, 0.06, 0.12) * vWorldPulse * 0.12;
    color += vec3(0.06, 0.04, 0.08) * vTouchAfterglow * 0.10;

    color.r += uColorShift * 0.035;
    color.b += uColorShift * 0.055;

// Atmospheric depth: distant structures blend into the world.
float atmosphericFog = smoothstep(uFogNear, uFogFar, vDepth);

vec3 deepAtmosphere = vec3(0.006, 0.016, 0.042);
vec3 horizonAtmosphere = vec3(0.018, 0.052, 0.075);

float horizonBlend = smoothstep(
    -3.0,
    12.0,
    vWorldPosition.y
);

vec3 fogColor = mix(
    deepAtmosphere,
    horizonAtmosphere,
    horizonBlend * 0.55
);

// Preserve foreground detail while softening distant geometry.
// Fog never completely hides the focal structure: cap fog factor.
color = mix(color, fogColor, atmosphericFog * 0.85);

    fragColor = vec4(max(color, vec3(0.0)), 1.0);
}
