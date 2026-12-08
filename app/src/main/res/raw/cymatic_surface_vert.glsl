#version 300 es
precision highp float;

layout(location = 0) in vec2 aPosition;

uniform float uTime;
uniform vec3 uAudio;
uniform vec2 uCamera;
uniform float uMood;

out vec2 vUv;
out float vHeight;
out float vWave;

void main() {
    vec2 p = aPosition;
    float radius = length(p);
    float angle = atan(p.y, p.x);

    float bass = clamp(uAudio.x, 0.0, 1.0);
    float mids = clamp(uAudio.y, 0.0, 1.0);
    float highs = clamp(uAudio.z, 0.0, 1.0);

    float slowTime = uTime * 0.22;
    float breathing = sin(slowTime) * 0.5 + 0.5;

    float waveA = sin(radius * 15.0 - slowTime * 1.2);
    float waveB = sin(angle * 8.0 + radius * 7.0 + slowTime * 0.55);
    float waveC = cos(p.x * 9.0 - p.y * 6.0 + slowTime * 0.7);

    float audioInfluence =
        bass * 0.16 + mids * 0.07 + highs * 0.025;

    float displacement =
        waveA * (0.018 + audioInfluence) +
        waveB * (0.012 + mids * 0.025) +
        waveC * 0.008;

    displacement *= 0.65 + breathing * 0.35;
    displacement *= 1.0 - smoothstep(0.65, 1.45, radius);

    float height = displacement;

    vec2 cameraShift = vec2(
        uCamera.x * 0.035,
        uCamera.y * 0.025
    );

    vec2 moved = p + cameraShift;
    float perspective = 1.0 + radius * 0.08;

    gl_Position = vec4(
        moved.x / perspective,
        moved.y / perspective + height,
        height * 0.25,
        1.0
    );

    vUv = aPosition * 0.5 + 0.5;
    vHeight = height;
    vWave = waveA * 0.5 + 0.5;
}
