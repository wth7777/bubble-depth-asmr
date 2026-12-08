#version 300 es
precision highp float;

in float vWave;
in float vRidge;
in vec2 vUv;

uniform float uTime;
uniform vec3 uAudio;
uniform float uMood;

out vec4 fragColor;

void main() {
    float bass = clamp(uAudio.x, 0.0, 1.0);
    float mids = clamp(uAudio.y, 0.0, 1.0);

    float ridge = smoothstep(0.12, 0.88, vRidge);
    float waveLight = 0.5 + 0.5 * sin(vWave * 2.4 + uTime * 0.12);

    vec3 teal = vec3(0.035, 0.34, 0.38);
    vec3 violet = vec3(0.22, 0.13, 0.42);
    vec3 gold = vec3(0.52, 0.34, 0.16);

    vec3 color = mix(teal, violet, ridge * 0.62);
    color = mix(color, gold, smoothstep(0.78, 1.0, waveLight) * 0.22);

    float edge = smoothstep(0.0, 0.20, vUv.y) *
                 smoothstep(0.0, 0.20, 1.0 - vUv.y);
    float alpha = (0.15 + 0.16 * waveLight + bass * 0.07) * edge;
    alpha *= 0.82 + 0.18 * smoothstep(0.0, 1.0, vUv.x);

    color *= 0.82 + mids * 0.22;
    color *= 0.92 + 0.08 * sin(uTime * 0.16 + vUv.x * 4.0);

    fragColor = vec4(color, clamp(alpha, 0.0, 0.48));
}
