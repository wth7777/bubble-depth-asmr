#version 300 es
precision highp float;

layout(location = 0) in vec2 aGrid;

uniform float uTime;
uniform vec3 uAudio;
uniform vec2 uCamera;
uniform float uQuality;

out float vWave;
out float vRidge;
out vec2 vUv;

void main() {
    float t = uTime * 0.24;
    float bass = clamp(uAudio.x, 0.0, 1.0);
    float mids = clamp(uAudio.y, 0.0, 1.0);
    float highs = clamp(uAudio.z, 0.0, 1.0);

    float r = length(aGrid);
    float a = atan(aGrid.y, aGrid.x);

    float broad = sin(r * 8.0 - t + bass * 0.7) * (0.035 + bass * 0.045);
    float cymatic = cos(r * 17.0 - t * 0.72 + sin(a * 6.0) * 0.8);
    cymatic *= 0.012 + mids * 0.018;

    float petals = sin(a * 12.0 + r * 5.0 - t * 0.5);
    petals *= (0.004 + highs * 0.008) * clamp(uQuality, 0.55, 1.0);

    float z = broad + cymatic + petals;
    vWave = z * 18.0;
    vRidge = 0.5 + 0.5 * cymatic / 0.03;
    vUv = aGrid * 0.5 + 0.5;

    float x = aGrid.x * 0.98;
    float y = aGrid.y * 0.40 - 0.43 + z * 1.3;
    y += uCamera.y * 0.015;

    gl_Position = vec4(x, y, 0.18, 1.0);
}
