package com.mejdi14.kmp_ar_playground

internal object FormaShaders {
    // Undo the display rotation after taking a centered aspect-fill crop. Raw YUV row 0 is at the top.
    const val PREVIEW_VERTEX = """#version 300 es
uniform vec2 crop;
uniform int turns;
out vec2 uv;
void main() {
    vec2 p = vec2(gl_VertexID == 1 ? 3.0 : -1.0, gl_VertexID == 2 ? 3.0 : -1.0);
    gl_Position = vec4(p, 0.0, 1.0);
    vec2 d = p * vec2(0.5, -0.5) * crop;
    if (turns == 1) d = vec2(d.y, -d.x);
    if (turns == 2) d = -d;
    if (turns == 3) d = vec2(-d.y, d.x);
    uv = d + 0.5;
}"""

    const val PREVIEW_FRAGMENT = """#version 300 es
precision highp float;
uniform sampler2D luma;
uniform sampler2D cb;
uniform sampler2D cr;
uniform int stride;
in vec2 uv;
out vec4 color;
void main() {
    ivec2 c = ivec2(uv * vec2(textureSize(luma, 0))) / 2;
    c.x *= stride;
    float y = texture(luma, uv).r;
    float u = texelFetch(cb, c, 0).r - 128.0 / 255.0;
    float v = texelFetch(cr, c, 0).r - 128.0 / 255.0;
    color = vec4(y + 1.402*v, y - 0.344136*u - 0.714136*v, y + 1.772*u, 1.0);
}"""

    const val SHADOW_VERTEX = """#version 300 es
uniform mat4 clip;
uniform float radius;
out vec2 local;
void main() {
    local = vec2(gl_VertexID % 2, gl_VertexID / 2) * 2.0 - 1.0;
    gl_Position = clip * vec4(local.x * radius, 0.0, local.y * radius, 1.0);
}"""

    const val SHADOW_FRAGMENT = """#version 300 es
precision highp float;
in vec2 local;
out vec4 color;
void main() {
    float r2 = dot(local, local);
    float opacity = 0.52 * exp(-3.4 * r2) * (1.0 - smoothstep(0.6, 1.0, r2));
    color = vec4(0.105, 0.063, 0.028, opacity);
}"""

    const val MODEL_VERTEX = """#version 300 es
layout(location = 0) in vec3 point;
layout(location = 1) in vec3 normal;
layout(location = 2) in vec4 baseRough;
layout(location = 3) in vec4 glowMetal;
uniform mat4 projection;
uniform mat4 modelToCamera;
out vec3 n;
out vec3 toEye;
out vec4 base;
out vec4 finish;
void main() {
    vec4 pos = modelToCamera * vec4(point, 1.0);
    gl_Position = projection * pos;
    // The model scale is uniform. Bring the view vector back to board-local studio lights.
    toEye = -pos.xyz * mat3(modelToCamera);
    n = normal;
    base = baseRough;
    finish = glowMetal;
}"""

    const val LIGHTING = """
const float PI = 3.14159265;

vec3 linearize(vec3 c) {
    return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), c));
}

vec3 displayColor(vec3 lit) {
    // Roll off bright lacquer reflections while retaining saturated midtones.
    lit = min(lit, vec3(0.76)) + 0.24 * (1.0 - exp(-max(lit - 0.76, 0.0) / 0.24));
    return mix(lit * 12.92, 1.055 * pow(lit, vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), lit));
}

vec3 illuminate(vec3 N, vec3 V, vec3 L, vec3 albedo, float rough, float metal) {
    vec3 H = normalize(L + V);
    float nl = max(dot(N, L), 0.0);
    float nv = max(dot(N, V), 0.001);
    float nh = max(dot(N, H), 0.0);
    vec3 f0 = mix(vec3(0.04), albedo, metal);
    vec3 F = f0 + (1.0 - f0) * pow(1.0 - clamp(dot(H, V), 0.0, 1.0), 5.0);
    // GGX with a finite-width softbox highlight and Schlick masking.
    float a = rough * rough + 0.064;
    float d = nh * nh * (a*a - 1.0) + 1.0;
    float D = a*a / (PI * d*d);
    float k = (rough + 1.0) * (rough + 1.0) * 0.125;
    float vis = 0.25 / (mix(nl, 1.0, k) * mix(nv, 1.0, k));
    return nl * ((1.0 - F) * (1.0 - metal) * albedo / PI + F * D * vis);
}
"""

    const val MODEL_FRAGMENT = """#version 300 es
precision highp float;
in vec3 n;
in vec3 toEye;
in vec4 base;
in vec4 finish;
out vec4 color;
$LIGHTING
void main() {
    vec3 N = normalize(n);
    vec3 V = normalize(toEye);
    vec3 c = linearize(base.rgb);
    float r = base.a;
    float m = finish.a;
    vec3 sky = mix(vec3(0.24, 0.17, 0.15), vec3(0.52, 0.50, 0.47), N.y * 0.5 + 0.5);
    vec3 lit = c * sky * (1.0 - 0.75 * m);
    lit += vec3(2.45, 2.20, 1.95) * illuminate(N, V, normalize(vec3(3.6, 4.5, 1.8)), c, r, m);
    lit += vec3(1.65, 1.38, 1.18) * illuminate(N, V, normalize(vec3(-2, 2, -3)), c, r, m);
    lit += finish.rgb;
    color = vec4(displayColor(lit), 1.0);
}"""
}
