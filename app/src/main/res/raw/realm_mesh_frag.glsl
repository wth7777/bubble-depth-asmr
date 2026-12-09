#version 300 es
precision highp float;
in vec3 vWorldPosition;
in vec3 vColor;
uniform vec3 uLightDirection;
uniform float uGlow;
uniform float uColorShift;
uniform float uOpacity;
out vec4 fragColor;
vec3 tintShift(vec3 color, float shift) {
    vec3 warm = vec3(0.12, 0.055, 0.015);
    vec3 cool = vec3(0.015, 0.07, 0.13);
    return color + mix(cool, warm, 0.5 + 0.5 * sin(shift));
}
void main() {
    vec3 normal = normalize(cross(dFdx(vWorldPosition), dFdy(vWorldPosition)));
    float diffuse = abs(dot(normal, normalize(uLightDirection)));

    float lighting = 0.62 + diffuse * 0.38;
    vec3 base = max(vColor, vec3(0.0));

    float maxChannel = max(max(base.r, base.g), base.b);
    float minChannel = min(min(base.r, base.g), base.b);
    float saturation = maxChannel - minChannel;

    // Restore visible chromatic separation without clipping the palette.
    vec3 luminous = base * lighting;
    vec3 coolLift = vec3(0.025, 0.055, 0.12) * (1.0 - saturation);
    vec3 color = luminous + coolLift;

    // Retain the existing audio-driven color shift.
    color *= 1.0 + clamp(uColorShift, -0.35, 0.65) * 0.35;

    // Subtle emissive contribution; avoid a white washed-out result.
    color += base * (0.12 + max(uGlow - 1.0, 0.0) * 0.18);

    fragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
}
