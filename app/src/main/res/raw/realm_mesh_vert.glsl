#version 300 es
precision highp float;

uniform mat4 uMvp;
uniform mat4 uModel;
uniform float uTime;

uniform float uAudioBass;
uniform float uAudioMids;
uniform float uAudioHighs;
uniform float uAudioBeat;

uniform vec2 uTouchPosition;
uniform float uTouchStrength;
uniform float uTouchAge;
uniform float uTouchMode;

uniform float uWorldMotion;
uniform float uWorldPulse;
uniform float uAmbientGlow;
uniform float uTouchAfterglow;
uniform vec2 uWorldTouchPosition;

in vec3 aPosition;
in vec3 aColor;

out vec3 vWorldPosition;
out vec3 vColor;
out float vAudioDetail;
out float vTouchInfluence;
out float vDepth;
out float vWorldMotion;
out float vWorldPulse;
out float vAmbientGlow;
out float vTouchAfterglow;

void main() {
    vec3 localPosition = aPosition;

    float radialDistance = length(aPosition.xz);

    float bassWave = sin(radialDistance * 0.34 - uTime * 1.10);
    float midWave = sin(aPosition.y * 0.75 + radialDistance * 0.19 + uTime * 1.65);
    float detailWave = sin(aPosition.x * 1.8 + aPosition.z * 1.6 + uTime * 2.2);

    float bassMotion = uAudioBass * bassWave * 0.018;
    float beatMotion = uAudioBeat * 0.012;

    localPosition.xz *= 1.0 + bassMotion + beatMotion;

    localPosition.y +=
        uAudioMids * midWave * 0.025 +
        uAudioHighs * detailWave * 0.004;

    // Project the undeformed vertex to locate its screen position.
    vec4 initialWorld = uModel * vec4(localPosition, 1.0);
    vec4 initialClip = uMvp * initialWorld;

    vec2 screenPosition = initialClip.xy /
        max(abs(initialClip.w), 0.0001);

    float touchDistance = distance(screenPosition, uTouchPosition);

    // A soft local influence zone, not a full-screen effect.
    float touchRadius = 0.30;
    float touchInfluence = 1.0 - smoothstep(
        0.015,
        touchRadius,
        touchDistance
    );

    touchInfluence *= clamp(uTouchStrength, 0.0, 1.0);

    float ripple = sin(
        touchDistance * 34.0 - uTouchAge * 5.0
    );

    // Mode 0: terrain ripple and gentle local displacement.
    if (uTouchMode < 0.5) {
        localPosition.y +=
            ripple * touchInfluence * 0.035;
    }
    // Mode 1: forest branches respond with a subtle upward lift.
    else if (uTouchMode < 1.5) {
        float branchWave = sin(
            aPosition.y * 1.2 - uTouchAge * 3.0
        );

        localPosition.y +=
            branchWave * touchInfluence * 0.025;
    }
    // Mode 2: geometry gently unfolds around the touch.
    else {
        float unfold = touchInfluence * 0.035;
        localPosition.xz *= 1.0 + unfold;
    }

    vec4 worldPosition = uModel * vec4(localPosition, 1.0);

    vWorldPosition = worldPosition.xyz;
    vColor = aColor;

    vAudioDetail = clamp(
        uAudioHighs * (0.5 + 0.5 * detailWave) +
        uAudioBeat * 0.25,
        0.0,
        1.0
    );

    vTouchInfluence = touchInfluence;

    vWorldMotion = uWorldMotion;
    vWorldPulse = uWorldPulse;
    vAmbientGlow = uAmbientGlow;
    vTouchAfterglow = uTouchAfterglow;

    vec4 finalClipPosition = uMvp * worldPosition;

    vDepth = max(abs(finalClipPosition.w), 0.0);

    gl_Position = finalClipPosition;
}
