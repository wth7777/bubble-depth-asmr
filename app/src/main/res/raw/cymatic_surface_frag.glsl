#version 300 es
precision highp float;

in vec2 vUv;
in float vHeight;
in float vWave;

uniform float uTime;
uniform vec3 uAudio;
uniform float uMood;

out vec4 fragColor;

void main() {
    vec2 p = vUv * 2.0 - 1.0;
    float radius = length(p);

    float bass = clamp(uAudio.x, 0.0, 1.0);
    float mids = clamp(uAudio.y, 0.0, 1.0);
    float highs = clamp(uAudio.z, 0.0, 1.0);

    float breath = 0.5 + 0.5 * sin(uTime * 0.22);
    float wave = 0.5 + 0.5 * sin(
        radius * 24.0 - uTime * 0.55 + vHeight * 18.0
    );

    vec3 deep = vec3(0.012, 0.055, 0.095);
    vec3 teal = vec3(0.035, 0.34, 0.38);
    vec3 violet = vec3(0.24, 0.16, 0.42);
    vec3 gold = vec3(0.48, 0.34, 0.16);

    float mood = clamp(uMood / 3.0, 0.0, 1.0);
    vec3 color = mix(deep, teal, wave * 0.62);
    color = mix(color, violet, mood * 0.24);
    color = mix(color, gold, smoothstep(0.78, 1.0, wave) * 0.20);

    float contour = abs(fract(
        (vHeight + 0.035) * 42.0
    ) - 0.5);
    float contourLine = 1.0 - smoothstep(0.43, 0.49, contour);

    float radialLine = abs(sin(radius * 30.0 - uTime * 0.25));
    radialLine = 1.0 - smoothstep(0.94, 1.0, radialLine);

    float edgeFade = 1.0 - smoothstep(0.72, 1.0, radius);
    float audioGlow = bass * 0.12 + mids * 0.07 + highs * 0.035;

    color += vec3(0.10, 0.34, 0.36) *
             contourLine * 0.18;
    color += vec3(0.24, 0.18, 0.10) *
             radialLine * 0.07;
    color += vec3(0.04, 0.20, 0.23) *
             audioGlow;

    color *= 0.82 + breath * 0.18;
    color *= edgeFade;

    float alpha = edgeFade * (0.34 + wave * 0.22);
    alpha += audioGlow * 0.08;
    alpha = clamp(alpha, 0.0, 0.62);

    color = color / (1.0 + color * 0.35);
    fragColor = vec4(color, alpha);
}
