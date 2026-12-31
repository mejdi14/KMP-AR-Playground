package com.mejdi14.kmp_ar_playground

/** Island geometry, light paths and animation stay in the source diorama's Y-up units. */
internal object FormaIslandShaders {
    const val LAND = 0
    const val BOAT = 1
    const val WATER = 2
    const val GLASS = 3

    private const val COMMON = """
precision highp float;
precision highp int;
uniform int part;
uniform float time;
const float E = 4.496;
const float BOTTOM = -2.99;
"""

    const val VERTEX = """#version 300 es
$COMMON
layout(location = 0) in vec3 point;
layout(location = 1) in vec3 normal;
layout(location = 2) in vec4 baseRough;
layout(location = 3) in vec4 glowMetal;
uniform mat4 projection;
uniform mat4 modelToCamera;
uniform mat4 boatPose;
out vec3 raw;
out vec3 n;
out vec3 toEye;
out vec3 hull;
out vec4 base;
out vec4 finish;

float wave(vec2 p) {
    // Pin the displacement and its finite-difference normal at the tank boundary.
    float edge = E - max(abs(p.x), abs(p.y));
    float h = 0.0045 * sin(dot(p, vec2(0.83, 0.55)) * 3.1 + time * 1.4 + sin(p.y * 0.9 + time * 0.3))
         + 0.0040 * sin(dot(p, vec2(-0.47, 0.88)) * 4.3 + time * 1.9 + sin(p.x * 1.1 - time * 0.4))
         + 0.0030 * sin(dot(p, vec2(0.62, -0.78)) * 6.7 + time * 2.6)
         + 0.0022 * sin(dot(p, vec2(-0.95, -0.31)) * 9.4 + time * 3.3)
         + 0.0016 * sin(dot(p, vec2(0.21, 0.98)) * 13.1 + time * 4.1);
    return h * smoothstep(0.0, 0.08, edge);
}

void main() {
    raw = point;
    n = normal;
    base = baseRough;
    finish = glowMetal;
    hull = vec3(0.0);
    if (part == $BOAT) {
        raw = (boatPose * vec4(point, 1.0)).xyz;
        n = mat3(boatPose) * normal;
    } else if (part == $WATER) {
        vec2 p = vec2(point.x, -point.z);
        float h = wave(p);
        float hx = wave(p + vec2(0.02, 0.0));
        float hy = wave(p + vec2(0.0, 0.02));
        raw.y = h;
        n = normalize(vec3(h - hx, 0.02, hy - h));
        hull = (raw - boatPose[3].xyz) * mat3(boatPose);
    }

    const float scale = 0.08463884;
    vec3 product = raw * scale + vec3(0.02854079, 0.25307013, 0.00355953);
    vec4 camera = modelToCamera * vec4(product, 1.0);
    gl_Position = projection * camera;
    // Invert the uniform scale as well as rotation so absorption uses actual path lengths.
    vec3 axis = modelToCamera[0].xyz;
    toEye = (-camera.xyz * mat3(modelToCamera)) / (dot(axis, axis) * scale);
}"""

    const val FRAGMENT = """#version 300 es
$COMMON
in vec3 raw;
in vec3 n;
in vec3 toEye;
in vec3 hull;
in vec4 base;
in vec4 finish;
out vec4 color;
${FormaShaders.LIGHTING}
const vec3 SUN = vec3(0.17724483, 0.81915212, 0.54550350);
const float EXPOSURE = 1.35;

// Boat_Hull gunwale half-widths in static.bin, ordered stern to bow as in Forma.metal.
const float hullWidths[24] = float[24](
    0.0, 0.255, 0.333, 0.382, 0.415, 0.438, 0.455, 0.467, 0.477, 0.485, 0.493, 0.500,
    0.460, 0.457, 0.451, 0.441, 0.427, 0.408, 0.382, 0.350, 0.309, 0.255, 0.180, 0.0
);

bool insideBoat(vec3 p) {
    if (abs(p.x) >= 1.25 || abs(p.z) > 0.5) return false;
    float x = p.x / 1.25;
    float section = (x + 1.0) * 11.5;
    int i = min(int(section), 22);
    float width = mix(hullWidths[i], hullWidths[i + 1], section - float(i));
    // Interpolate between the ribs at the moving waterline, inside the hull thickness.
    float bow = max(x, 0.0);
    float low = 0.035 + 0.024 * x * x + 0.038 * bow * bow;
    float mid = 0.098 + 0.035 * x * x + 0.032 * bow * bow;
    float high = 0.199 + 0.0525 * x * x + 0.0225 * bow * bow;
    float y = p.y - 0.015;
    float taper = y < mid ? mix(0.50, 0.766, clamp((y - low) / (mid - low), 0.0, 1.0))
                          : mix(0.766, 0.94, clamp((y - mid) / (high - mid), 0.0, 1.0));
    return abs(p.z) < (width - 0.015) * taper;
}

float rim(vec2 distances) {
    vec2 pixels = distances / max(fwidth(distances), vec2(0.00001));
    return 1.0 - smoothstep(0.0, 1.35, min(pixels.x, pixels.y));
}

vec4 withRim(vec3 tint, float alpha, float border) {
    float edge = 0.55 * border;
    float opacity = mix(alpha, 1.0, edge);
    vec3 light = mix(tint * alpha, vec3(216.0, 251.0, 243.0) / 255.0, edge);
    return vec4(light / opacity, opacity);
}

vec4 surface(vec3 N, vec3 V) {
    float border = rim(E - abs(raw.xz));
    if (insideBoat(hull)) discard;

    float fresnel = 0.02 + 0.98 * pow(1.0 - clamp(dot(N, V), 0.0, 1.0), 5.0);
    vec3 R = reflect(-V, N);
    vec3 sky = mix(vec3(0.62, 0.74, 0.82), vec3(0.20, 0.38, 0.64), smoothstep(0.0, 0.75, R.y));
    float sd = clamp(dot(R, SUN), 0.0, 1.0);
    float glint = pow(sd, 900.0) * 6.0 + pow(sd, 70.0) * 0.12;
    vec3 light = 1.1 * sky * fresnel + vec3(1.0, 0.94, 0.82) * glint + vec3(0.02, 0.2, 0.18) * 0.06;
    float alpha = min(fresnel + glint + 0.06, 1.0);
    return withRim(displayColor(EXPOSURE * light / alpha), alpha, border);
}

vec4 glass() {
    // Each face has one fixed horizontal coordinate. Use the other to find the side edges.
    float side = E - min(abs(raw.x), abs(raw.z));
    float border = rim(vec2(side, min(-raw.y, raw.y - BOTTOM)));
    return withRim(vec3(191.0, 240.0, 230.0) / 255.0, 0.06, border);
}

float caustic(vec2 uv) {
    vec2 p = mod(uv * 1.9, 6.28318530718) - 250.0;
    vec2 i = p;
    float c = 1.0;
    for (int k = 1; k <= 4; ++k) {
        float t = time * 0.55 * (1.0 - 3.5 / float(k));
        i = p + vec2(cos(t - i.x) + sin(t + i.y), sin(t - i.y) + cos(t + i.x));
        vec2 s = abs(vec2(sin(i.x + t), cos(i.y + t)));
        c += 1.0 / length(0.005 * p / max(s, vec2(0.00001)));
    }
    return min(pow(abs(1.17 - pow(c * 0.25, 1.4)), 8.0), 1.5);
}

vec3 attenuate(vec3 lit, float depth) {
    // From a submerged fragment, intersect the ray toward the eye with the nearest exit.
    vec3 distanceToFace = mix(raw - vec3(-E, BOTTOM, -E), vec3(E, 0.0, E) - raw,
                              greaterThan(toEye, vec3(0.0)));
    vec3 epsilon = vec3(0.000001);
    vec3 fraction = mix(vec3(1.0), distanceToFace / max(abs(toEye), epsilon),
                        greaterThan(abs(toEye), epsilon));
    float path = length(toEye) * clamp(min(fraction.x, min(fraction.y, fraction.z)), 0.0, 1.0);
    vec3 transmission = exp(-vec3(0.62, 0.105, 0.15) * (depth * 0.9 + path));
    vec3 scatter = vec3(0.006, 0.17, 0.145) * (1.0 - exp(-path * 0.3));
    return lit * transmission + scatter;
}

void main() {
    if (part == $GLASS) {
        color = glass();
        return;
    }
    vec3 N = normalize(n);
    vec3 V = normalize(toEye);
    if (part == $WATER) {
        color = surface(N, V);
        return;
    }

    vec3 albedo = linearize(base.rgb);
    float depth = max(-raw.y, 0.0);
    float under = 0.0;
    if (part == $LAND && max(abs(raw.x), abs(raw.z)) <= E + 0.02) {
        under = 1.0 - smoothstep(-0.1, 0.015, raw.y);
        if (under > 0.0) {
            float facing = 0.25 + 0.75 * smoothstep(-0.2, 0.9, N.y);
            albedo *= 1.0 + 1.7 * caustic(raw.xz) * under * facing * exp(-depth * 0.22);
        }
        float band = 1.0 - smoothstep(0.0, 0.05, abs(raw.y + 0.004));
        if (band > 0.0) {
            float foam = 0.5 + 0.5 * sin(raw.x * 17.0 + time * 1.3) * sin(raw.z * 15.0 - time * 1.1);
            albedo = mix(albedo, vec3(0.9, 0.94, 0.92), band * smoothstep(0.3, 0.9, foam) * 0.6);
        }
    }

    vec3 ambient = mix(vec3(0.102, 0.133, 0.061), vec3(0.584, 0.738, 0.815), N.y * 0.5 + 0.5);
    vec3 lit = albedo * ambient * (1.5 / PI) + finish.rgb;
    lit += 3.8 * vec3(1.0, 0.799, 0.578) * illuminate(N, V, SUN, albedo, base.a, finish.a);
    if (under > 0.0) lit = mix(lit, attenuate(lit, depth), under);
    color = vec4(displayColor(lit * EXPOSURE), 1.0);
}"""
}
