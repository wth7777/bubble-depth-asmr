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
    vec3 dx = dFdx(vWorldPosition);
    vec3 dy = dFdy(vWorldPosition);
    vec3 normal = normalize(cross(dx, dy));
    normal = gl_FrontFacing ? normal : -normal;
    vec3 lightDir = normalize(uLightDirection);
    float diffuse = max(dot(normal, lightDir), 0.0);
    float heightLight = smoothstep(-1.0, 5.0, vWorldPosition.y);
    float illumination = 0.24 + diffuse * 0.55 + heightLight * 0.12;
    vec3 base = tintShift(vColor, uColorShift);
    vec3 lit = base * illumination;
    float heightGlow = smoothstep(0.5, 4.0, vWorldPosition.y);
    lit += base * heightGlow * clamp(uGlow, 0.0, 1.0) * 0.18;
    lit = lit / (1.0 + lit * 0.35);
    fragColor = vec4(lit, 1.0);
}
