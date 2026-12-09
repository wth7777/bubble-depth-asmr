#version 300 es
layout(location = 0) in vec3 aPosition;
layout(location = 1) in vec3 aColor;
uniform mat4 uMvp;
uniform mat4 uModel;
out vec3 vWorldPosition;
out vec3 vColor;
void main() {
    vec4 world = uModel * vec4(aPosition, 1.0);
    vWorldPosition = world.xyz;
    vColor = aColor;
    gl_Position = uMvp * vec4(aPosition, 1.0);
}
