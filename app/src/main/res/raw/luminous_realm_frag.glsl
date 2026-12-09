#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform vec2 uResolution;
uniform float uTime;
uniform float uTravel;
uniform vec2 uCamera;
uniform float uBass;
uniform float uMids;
uniform float uHighs;
uniform float uGlow;
uniform float uColorShift;
uniform int uRealm;
uniform vec4 uTouch[8];

uniform float uFogNear;
uniform float uFogFar;
uniform float uHorizonGlow;
uniform float uAerialPerspective;
uniform vec3 uLightDirection;
uniform float uLightIntensity;
uniform vec3 uAtmosphereColor;
uniform float uAtmosphereDrift;

const float PI = 3.14159265359;

float hash21(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

float noise2(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    float a = hash21(i);
    float b = hash21(i + vec2(1.0, 0.0));
    float c = hash21(i + vec2(0.0, 1.0));
    float d = hash21(i + vec2(1.0, 1.0));
    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);
}

float lineSegment(vec2 p, vec2 a, vec2 b) {
    vec2 pa = p - a;
    vec2 ba = b - a;
    float h = clamp(dot(pa, ba) / max(dot(ba, ba), 0.0001), 0.0, 1.0);
    return length(pa - ba * h);
}

vec3 palette(float t) {
    vec3 deep = vec3(0.012, 0.025, 0.085);
    vec3 teal = vec3(0.025, 0.34, 0.36);
    vec3 violet = vec3(0.24, 0.12, 0.43);
    vec3 gold = vec3(0.68, 0.43, 0.20);
    float v = fract(t);
    vec3 c = mix(deep, teal, smoothstep(0.05, 0.42, v));
    c = mix(c, violet, smoothstep(0.42, 0.76, v));
    c = mix(c, gold, smoothstep(0.82, 0.98, v) * 0.42);
    return c;
}

float ridgeHeight(float x, float layer) {
    float travel = uTravel * (0.10 + layer * 0.035);
    float n = noise2(vec2(x * (2.2 + layer), travel + layer * 7.0));
    float wave = sin(x * (3.0 + layer * 0.7) + travel * 1.7);
    float fine = sin(x * 11.0 - travel * 2.0 + layer);
    return 0.17 + n * 0.22 + wave * 0.055 + fine * 0.012;
}

vec3 renderLandscape(vec2 p) {
    float horizon = 0.39 + uCamera.y * 0.035;
    float skyGlow = exp(-abs(p.y - horizon) * 5.5);
    vec3 col = mix(
        vec3(0.008, 0.016, 0.055),
        vec3(0.045, 0.10, 0.19),
        smoothstep(0.0, 1.0, p.y)
    );
    col += palette(uColorShift + 0.18) * skyGlow * (0.10 + uGlow * 0.15);
    vec2 q = p;
    q.x += uCamera.x * 0.12;
    for (int i = 0; i < 5; i++) {
        float layer = float(i);
        float depth = 0.58 + layer * 0.105;
        float x = q.x * (1.0 + layer * 0.18);
        float h = ridgeHeight(x, layer);
        float edge = horizon + (h - 0.17) * depth;
        float mask = 1.0 - smoothstep(-0.008, 0.012, p.y - edge);
        vec3 rock = palette(uColorShift + layer * 0.105);
        float shade = 0.20 + layer * 0.105;
        float contour = exp(-abs(p.y - edge) * 95.0);
        col = mix(col, rock * shade, mask * 0.88);
        col += rock * contour * (0.10 + uGlow * 0.16);
    }
    float riverX = 0.5
        + sin(p.y * 7.0 + uTravel * 0.16) * 0.10
        + sin(p.y * 17.0 - uTravel * 0.09) * 0.025
        + uCamera.x * 0.04;
    float riverWidth = 0.006 + (1.0 - p.y) * 0.018;
    float river = 1.0 - smoothstep(
        riverWidth,
        riverWidth + 0.012,
        abs(p.x - riverX)
    );
    float riverMask = smoothstep(0.10, 0.30, p.y)
        * (1.0 - smoothstep(0.48, 0.72, p.y));
    col += vec3(0.04, 0.55, 0.58)
        * river * riverMask * (0.25 + uMids * 0.38);
    return col;
}

vec3 renderForest(vec2 p) {
    vec3 col = mix(
        vec3(0.006, 0.018, 0.035),
        vec3(0.018, 0.085, 0.095),
        p.y
    );
    float canopyGlow = exp(-abs(p.y - 0.76) * 3.0);
    col += vec3(0.035, 0.20, 0.17) * canopyGlow * 0.22;
    for (int tree = 0; tree < 7; tree++) {
        float id = float(tree);
        float spacing = (id - 3.0) * 0.19;
        float sway = sin(uTime * 0.22 + id * 1.7) * 0.018;
        float baseX = 0.5 + spacing + sway + uCamera.x * (0.05 + id * 0.004);
        float scale = 0.65 + hash21(vec2(id, 3.1)) * 0.65;
        vec2 base = vec2(baseX, 0.0);
        vec2 tip = vec2(baseX + sway * 0.5, 0.84 * scale);
        float trunk = lineSegment(p, base, tip);
        float trunkGlow = exp(-trunk * 180.0);
        col += vec3(0.10, 0.34, 0.29)
            * trunkGlow * (0.24 + uGlow * 0.24);
        for (int branch = 0; branch < 5; branch++) {
            float b = float(branch);
            float h = 0.23 + b * 0.125;
            float side = mod(b, 2.0) < 1.0 ? -1.0 : 1.0;
            float reach = (0.12 + b * 0.012) * scale;
            vec2 joint = mix(base, tip, h);
            vec2 end = joint + vec2(side * reach, 0.10 * scale);
            float d = lineSegment(p, joint, end);
            float glow = exp(-d * 220.0);
            col += vec3(0.10, 0.48, 0.39)
                * glow * (0.20 + uMids * 0.32);
            float leafNoise = noise2(p * 42.0 + vec2(id, b));
            float leaf = exp(-length(p - end) * 18.0) * leafNoise;
            col += vec3(0.12, 0.48, 0.34) * leaf * 0.16;
        }
    }
    float moteNoise = hash21(floor(p * vec2(65.0, 38.0)));
    float mote = smoothstep(0.994, 1.0, moteNoise);
    float drift = 0.5 + 0.5 * sin(uTime * 0.45 + moteNoise * 30.0);
    col += vec3(0.16, 0.68, 0.56) * mote * drift * (0.25 + uHighs * 0.35);
    return col;
}

float polygonEdge(vec2 p, float sides, float radius, float rotation) {
    float a = atan(p.y, p.x) + rotation;
    float sector = 2.0 * PI / sides;
    float nearest = abs(mod(a + 0.5 * sector, sector) - 0.5 * sector);
    return length(p) * cos(nearest) - radius * cos(PI / sides);
}

vec3 renderGeometry(vec2 p) {
    vec3 col = mix(
        vec3(0.008, 0.012, 0.045),
        vec3(0.055, 0.025, 0.11),
        p.y
    );
    vec2 center = vec2(0.5 + uCamera.x * 0.045, 0.51 + uCamera.y * 0.025);
    vec2 q = p - center;
    float t = uTime * 0.12 + uTravel * 0.025;
    float unfold = clamp(0.35 + uMids * 0.45, 0.0, 1.0);
    for (int i = 0; i < 6; i++) {
        float id = float(i);
        float radius = 0.10 + id * 0.065 + unfold * 0.025;
        float angle = t * (0.7 + id * 0.08) + id * 0.47;
        float sides = 3.0 + mod(id, 5.0);
        float d = abs(polygonEdge(q, sides, radius, angle));
        float edge = exp(-d * (170.0 + uHighs * 55.0));
        vec3 c = palette(uColorShift + id * 0.12);
        col += c * edge * (0.24 + uGlow * 0.34);
        float orbitRadius = radius * (1.25 + unfold * 0.18);
        vec2 orbit = vec2(cos(angle), sin(angle)) * orbitRadius;
        float node = exp(-length(q - orbit) * 95.0);
        col += vec3(0.18, 0.48, 0.64) * node * 0.42;
    }
    float core = exp(-length(q) * 28.0);
    col += vec3(0.23, 0.32, 0.62) * core * (0.12 + uBass * 0.25);
    return col;
}

vec3 renderSculpture(vec2 p) {
    vec2 q = p - vec2(0.5 + uCamera.x * 0.03, 0.52);
    float angle = atan(q.y, q.x);
    float radius = length(q);
    float lobes = sin(angle * 7.0 + uTime * 0.16)
        * cos(angle * 3.0 - uTravel * 0.05);
    float surface = 0.19 + lobes * 0.035
        + sin(angle * 13.0 + uTime * 0.09) * 0.012;
    float shell = exp(-abs(radius - surface) * 105.0);
    float inner = exp(-radius * 8.0);
    vec3 col = vec3(0.006, 0.009, 0.035);
    col += palette(uColorShift + angle / (2.0 * PI)) * shell
        * (0.35 + uGlow * 0.35);
    col += vec3(0.04, 0.22, 0.40) * inner * 0.15;
    return col;
}

vec3 applyTouch(vec3 color, vec2 p) {
    for (int i = 0; i < 8; i++) {
        vec4 effect = uTouch[i];
        float life = clamp(effect.w, 0.0, 1.0);
        float strength = clamp(effect.z, 0.0, 1.0);
        vec2 delta = p - effect.xy;
        float distanceToTouch = length(delta);
        float wave = sin(distanceToTouch * 72.0 - (1.0 - life) * 15.0);
        float ring = exp(-abs(wave) * 5.0)
            * exp(-distanceToTouch * 3.2);
        float field = exp(-distanceToTouch * 8.0);
        float amount = (ring * 0.16 + field * 0.08)
            * strength * life;
        color += vec3(0.035, 0.30, 0.32) * amount;
    }
    return color;
}

void main() {
    vec2 p = vUv;
    float aspect = uResolution.x / max(uResolution.y, 1.0);
    p.x = (p.x - 0.5) * aspect + 0.5;
    vec3 color;
    if (uRealm == 0) {
        color = renderLandscape(p);
    } else if (uRealm == 1) {
        color = renderForest(p);
    } else if (uRealm == 2) {
        color = renderGeometry(p);
    } else {
        color = renderSculpture(p);
    }
    color = applyTouch(color, p);
    float audioGlow = uBass * 0.035 + uMids * 0.025 + uHighs * 0.012;
    color += palette(uColorShift + 0.2) * audioGlow;

    // Apply realm-specific atmosphere color and horizon glow.
    vec3 skyBase = mix(
        vec3(0.008, 0.016, 0.055),
        uAtmosphereColor,
        uAerialPerspective
    );
    color = mix(color, skyBase, 0.15 * uAerialPerspective);

    // Subtle horizon glow based on realm profile.
    float horizonBand = smoothstep(
        0.45 - uHorizonGlow * 0.15,
        0.55 + uHorizonGlow * 0.15,
        p.y
    );
    color += uAtmosphereColor * uHorizonGlow * horizonBand * 0.25;

    // Very slow drifting haze.
    float driftHaze = 0.5 + 0.5 * sin(uTime * 0.035 + uAtmosphereDrift * 5.0);
    color += uAtmosphereColor * driftHaze * uAerialPerspective * 0.06;

    // Directional lighting on elevated features.
    float lightFactor = max(dot(normalize(vec3(0.0, 1.0, 0.0)), uLightDirection), 0.0);
    color += uLightDirection * 0.0 + vec3(lightFactor * uLightIntensity * 0.12);

    float vignette = smoothstep(1.15, 0.25, length((vUv - 0.5) * vec2(1.0, 1.25)));
    color *= 0.72 + vignette * 0.28;
    color = color / (1.0 + color * 0.55);
    fragColor = vec4(color, 1.0);
}
