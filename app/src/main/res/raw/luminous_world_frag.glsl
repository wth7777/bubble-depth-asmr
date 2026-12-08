#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform float uTime;
uniform vec2 uResolution;
uniform vec3 uAudio;
uniform vec2 uCamera;
uniform float uMood;
uniform float uQuality;
uniform vec3 uTouch;

const float PI = 3.14159265359;
const float TAU = 6.28318530718;

float hash21(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

float lineGlow(float d, float width) {
    return exp(-abs(d) / max(width, 0.0005));
}

vec3 palette(float t) {
    vec3 deep = vec3(0.012, 0.035, 0.085);
    vec3 teal = vec3(0.035, 0.34, 0.39);
    vec3 violet = vec3(0.25, 0.15, 0.48);
    vec3 gold = vec3(0.62, 0.43, 0.20);

    float a = smoothstep(0.05, 0.55, t);
    float b = smoothstep(0.42, 0.90, t);
    vec3 c = mix(deep, teal, a);
    c = mix(c, violet, b * 0.58);
    c = mix(c, gold, smoothstep(0.82, 1.0, t) * 0.42);
    return c;
}

void main() {
    vec2 p = (gl_FragCoord.xy * 2.0 - uResolution) / max(uResolution.y, 1.0);

    float t = uTime * 0.035;
    float bass = clamp(uAudio.x, 0.0, 1.0);
    float mids = clamp(uAudio.y, 0.0, 1.0);
    float highs = clamp(uAudio.z, 0.0, 1.0);

    float ca = uCamera.x * 0.12;
    float cs = cos(ca);
    float sn = sin(ca);
    p = mat2(cs, -sn, sn, cs) * p;
    p.y += uCamera.y * 0.08;

    float radius = max(length(p), 0.001);
    float angle = atan(p.y, p.x);

    // Large, slowly breathing atmospheric layers.
    float cloudA = sin(p.x * 2.1 + t + sin(p.y * 1.7 - t));
    float cloudB = cos(p.y * 2.7 - t * 0.73 + sin(p.x * 1.4));
    float cloud = 0.5 + 0.25 * cloudA + 0.25 * cloudB;
    cloud += bass * 0.055 * sin(t * 2.0 + radius * 3.0);

    vec3 color = palette(clamp(cloud * 0.72 + 0.12, 0.0, 1.0));
    color *= 0.68 + 0.32 * exp(-radius * 0.48);

    // Golden-ratio logarithmic spiral. Fixed-cost analytic evaluation.
    const float GOLDEN_ANGLE = 2.39996323;
    float spiralAngle = angle - log(radius + 0.18) * 2.35 + t * 0.20;
    float spiral = abs(sin(spiralAngle * 2.0));
    float spiralGlow = lineGlow(spiral - 0.10, 0.035);
    spiralGlow *= exp(-radius * 0.38);
    color += vec3(0.16, 0.34, 0.36) * spiralGlow * 0.28;

    float spiral2 = abs(sin(angle - log(radius + 0.22) * 1.45 - t * 0.12 + GOLDEN_ANGLE));
    color += vec3(0.42, 0.27, 0.12) *
             lineGlow(spiral2 - 0.12, 0.025) *
             exp(-radius * 0.50) * 0.13;

    // Radial sacred-geometry petals.
    float petals = 0.5 + 0.5 * cos(angle * 12.0 + sin(radius * 4.0 - t) * 0.7);
    float petalRadius = radius - (0.42 + 0.10 * petals);
    float flower = lineGlow(petalRadius, 0.012);
    flower += lineGlow(radius - 0.78, 0.009) * 0.55;
    flower += lineGlow(radius - 1.08, 0.008) * 0.35;
    color += vec3(0.08, 0.28, 0.30) * flower * 0.30;
    color += vec3(0.34, 0.23, 0.12) * flower * 0.09;

    // Subtle radial light wells.
    float wellA = exp(-length(p - vec2(0.46 * sin(t), 0.25 * cos(t * 0.8))) * 5.0);
    float wellB = exp(-length(p - vec2(-0.62 * cos(t * 0.7), 0.32 * sin(t))) * 4.0);
    color += vec3(0.035, 0.19, 0.22) * wellA * (0.22 + mids * 0.10);
    color += vec3(0.12, 0.07, 0.23) * wellB * 0.34;

    // Four fixed layers of fine dust. No dynamic loop bounds.
    for (int i = 0; i < 4; ++i) {
        float fi = float(i);
        vec2 cell = floor((p + vec2(fi * 3.7, fi * 1.9)) * (13.0 + fi * 5.0));
        float h = hash21(cell);
        vec2 local = fract((p + vec2(fi * 3.7, fi * 1.9)) * (13.0 + fi * 5.0)) - 0.5;
        float twinkle = 0.65 + 0.35 * sin(uTime * (0.35 + h * 0.45) + h * TAU);
        float dust = smoothstep(0.035, 0.0, length(local)) *
                     step(0.992 - highs * 0.002, h) * twinkle;
        color += vec3(0.24, 0.42, 0.48) * dust * 0.22;
    }

    // One touch ring with a bounded lifetime.
    if (uTouch.z >= 0.0 && uTouch.z < 3.5) {
        vec2 touchP = vec2(uTouch.x * 2.0 - 1.0,
                           (1.0 - uTouch.y) * 2.0 - 1.0);
        touchP.x *= uResolution.x / max(uResolution.y, 1.0);
        float ringRadius = 0.10 + uTouch.z * 0.24;
        float ring = lineGlow(length(p - touchP) - ringRadius, 0.018);
        float fade = 1.0 - smoothstep(1.8, 3.5, uTouch.z);
        color += vec3(0.12, 0.48, 0.52) * ring * fade * 0.42;
        color += vec3(0.35, 0.22, 0.10) * ring * fade * 0.12;
    }

    float vignette = 1.0 - smoothstep(0.18, 1.65, radius);
    color *= 0.72 + 0.28 * vignette;

    float moodTint = clamp(uMood / 3.0, 0.0, 1.0);
    color = mix(color, color * vec3(0.90, 1.02, 1.08), moodTint * 0.18);

    // Quality only controls restrained finishing detail.
    color *= mix(0.96, 1.0, clamp(uQuality, 0.0, 1.0));
    color = color / (1.0 + color * 0.42);
    color = pow(max(color, 0.0), vec3(0.92));

    fragColor = vec4(color, 1.0);
}
