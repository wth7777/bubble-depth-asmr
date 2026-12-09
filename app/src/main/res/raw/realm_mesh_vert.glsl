#version 300 es
precision highp float;

uniform mat4 uMvp;
uniform mat4 uModel;
uniform float uTime;

uniform float uAudioBass;
uniform float uAudioMids;
uniform float uAudioHighs;
uniform float uAudioBeat;

in vec3 aPosition;
in vec3 aColor;

out vec3 vWorldPosition;
out vec3 vColor;
out float vAudioDetail;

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

    vec4 worldPosition = uModel * vec4(localPosition, 1.0);

    vWorldPosition = worldPosition.xyz;
    vColor = aColor;
    vAudioDetail = clamp(
        uAudioHighs * (0.5 + 0.5 * detailWave) +
        uAudioBeat * 0.25,
        0.0,
        1.0
    );

    gl_Position = uMvp * worldPosition;
}
