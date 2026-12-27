package com.mejdi14.kmp_ar_playground

/** Direction-space material shared by all quality tiers. Keep constants in sync with Sphere.metal. */
internal object NightShaders {
    private const val HEADER = """#version 300 es
precision highp float;
precision highp sampler2D;
out vec4 outputColor;
uniform bool lowRange;

float saturate(float x) { return clamp(x, 0., 1.); }
vec3 linearRGB(vec3 rgb) {
    return mix(pow((rgb + 0.055) / 1.055, vec3(2.4)), rgb / 12.92, lessThanEqual(rgb, vec3(0.04045)));
}
// RGBA8 fallback preserves the dark end and up to four times reference white.
vec4 packEnergy(vec4 c) {
    if (lowRange) c.rgb = 0.5 * sqrt(max(vec3(0.), c.rgb));
    return c;
}
vec4 energy(sampler2D source, vec2 uv) {
    vec4 c = texture(source, uv);
    if (lowRange) c.rgb = 4.0 * c.rgb * c.rgb;
    return c;
}
"""

    const val SPHERE = HEADER + """
in vec4 surface;
uniform vec4 viewer, material, eyes, palette, layers, motion;
uniform mat3 face;
uniform vec4 seeds[96];
uniform sampler2D roof;
uniform vec2 texel;
uniform bool hasRoof, raw;

// Directions in the original placement basis. No azimuth unwrap or UV pole.
vec3 displayColor(vec3 n, float cut, vec3 palette) {
    float height = saturate((n.y - cut) / (1.0 - cut));
    vec3 crown = vec3(0.009, 0.105, 1.0);
    vec3 waist = vec3(0.025, 0.59, 1.02);
    vec3 edge = vec3(0.65, 1.04, 1.08);
    vec3 mid = mix(waist, crown, smoothstep(0.28, 1.0, height));
    vec3 gradient = mix(mid, edge, pow(1.0 - saturate(height * 2.45), 1.65));
    float sheen = pow(saturate(dot(n, normalize(vec3(-0.25, 0.68, 0.70)))), 14.0);
    // Retain the authored blue gradient. Other palettes modulate its
    // luminance profile without tinting the whites of the eyes.
    vec3 blue = gradient + vec3(0.082, 0.185, 0.035) * sheen;
    float change = smoothstep(0.0, 0.3, distance(palette, vec3(0.025, 0.29, 1.0)));
    vec3 hue = sqrt(palette);
    vec3 color = hue * (0.68 + 0.42 * blue.g) + 0.28 * blue.r + 0.12 * sheen;
    return mix(blue, color, change);
}

vec3 characterColor(vec3 blue, vec3 n) {
    // Two spherical caps centered at +/- 0.34 rad. Project onto each cap's
    // own tangent axes so the farther eye rolls naturally around the limb.
    vec3 p = face * n;
    float side = p.x < 0.0 ? -1.0 : 1.0;
    vec2 axis = vec2(sin(0.34) * side, cos(0.34));
    float x = dot(p.xz, vec2(axis.y, -axis.x));
    float openness = p.x < 0.0 ? eyes.x : eyes.y;
    float smile = eyes.z;
    float y = p.y - max(0.0, material.y + 0.36)
        - smile * (0.058 - 3.8 * x * x);
    vec2 extent = vec2(0.148 + 0.031 * smile, 0.023 + 0.285 * openness + 0.022 * smile);
    float radius = min(extent.x, extent.y);
    vec2 q = abs(vec2(x, y)) - extent + radius;
    float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
    float aa = clamp(0.65 * fwidth(d), 0.002, 0.05);
    float coverage = 1.0 - smoothstep(-aa, aa, d);
    // Cool bevel and a short crescent highlight on the upper-left shoulder.
    vec2 uv = vec2(x, y) / extent;
    float bevel = smoothstep(-0.048, 0.0, d);
    float glint = smoothstep(0.54, 0.97, dot(uv, vec2(-0.65, 0.7))) * openness;
    vec3 porcelain = mix(vec3(0.84, 0.92, 1.0), vec3(1.0, 0.995, 1.0),
                                 smoothstep(-1.0, 0.6, uv.y));
    vec3 light = porcelain - vec3(0.11, 0.065, 0.0) * bevel + glint * 0.14;
    float aura = 1.0 - smoothstep(-0.02, 0.15, d);
    vec3 color = mix(blue + vec3(0.18, 0.16, 0.06) * aura, light, coverage);
    return mix(blue, color, eyes.w * step(0.7, dot(p.xz, axis)));
}

// Rolled, curved opening with a recessed blue lens, mirrored brow, raised gasket
// and brushed pearl housing. Sculpt the shape in direction space, including the
// side hinge. The environment reflection stays high as the face turns underneath.
vec3 visorColor(vec3 n, vec3 p, float aa) {
    float top = smoothstep(-0.45, 0.83, n.y);
    vec3 pearl = mix(vec3(0.41, 0.52, 0.92), vec3(1.02, 1.03, 1.15), top);
    float band = abs(p.y + 0.18 * p.z - 0.66);
    vec3 shell = pearl + 0.15 * pow(saturate(0.78 * n.z - 0.55 * n.x + 0.36 * n.y), 19.0);
    shell *= 1.0 - 0.22 * (1.0 - smoothstep(0.002, 0.006 + aa, abs(band - 0.025)));
    shell = mix(shell, vec3(0.14, 0.46, 1.13), 1.0 - smoothstep(0.013, 0.013 + aa, band));

    // The top and chin sweep back, narrowing into the temple.
    float side = max(0.0, 0.63 - p.z);
    float y = p.y + 0.085 * side - 0.028;
    vec2 edge = vec2(side * 0.77, y * (1.0 + 0.18 * side));
    float d = length(edge) - 0.38;
    float glint = pow(saturate(dot(n, normalize(vec3(0.55, 0.63, 0.52)))), 27.0);
    float strip = pow(saturate(1.0 - abs(n.x + 0.43) * 3.4), 2.0);
    vec3 chrome = vec3(0.032, 0.065, 0.38) +
        vec3(0.085, 0.23, 0.65) * smoothstep(0.012, 0.116, d);
    float ridge = 1.0 - smoothstep(0.0, 0.012 + aa, abs(d - 0.119));
    vec3 bevel = chrome * (0.6 + 0.45 * top) +
        (0.29 * strip + 0.57 * glint + 0.23 * ridge) * vec3(0.76, 0.89, 1.3);
    vec3 gasket = mix(vec3(0.013, 0.016, 0.135), bevel,
                              smoothstep(0.002, 0.028, d) * (1.0 - smoothstep(0.116, 0.143, d)));
    vec3 casing = mix(gasket, shell * (0.66 + 0.34 * smoothstep(0.14, 0.185, d)),
                             smoothstep(0.143 - aa, 0.143 + aa, d));
    vec3 core = mix(vec3(0.065, 0.22, 1.04), vec3(0.035, 0.82, 1.18),
                             smoothstep(-0.22, 0.34, -y + 0.12 * p.z));
    float horizon = smoothstep(0.13, 0.14 + aa, p.y - 0.15 * n.z + 0.07 * n.x);
    vec3 lens = core * (0.49 + 0.5 * smoothstep(0.0, 0.26, -d)) +
        vec3(0.14, 0.25, 0.62) * (horizon * 0.47 + 0.65 * glint + 0.22 * strip);
    vec3 result = mix(lens, casing, smoothstep(-0.022 - aa, aa, d));
    float hub = length(vec2(p.z + 0.395, p.y + 0.067));
    vec3 pin = mix(vec3(0.035, 0.075, 0.35), vec3(0.30, 0.69, 1.13),
        smoothstep(0.051, 0.067, hub) * (1.0 - smoothstep(0.068, 0.083, hub)));
    return mix(result, pin, 1.0 - smoothstep(0.097 - aa, 0.097 + aa, hub));
}

vec2 rotatePair(vec2 p, float angle) {
    float c = cos(angle), s = sin(angle);
    return vec2(c * p.x - s * p.y, s * p.x + c * p.y);
}

// A long exposure around the vertical axis. Azimuth only enters through
// periodic functions with integral frequencies, suppressed at the poles.
vec3 streakColor(vec3 n, float spin, float aa) {
    float v = n.y * 22.0 + 0.24 * sin(3.0 * n.y + spin * 0.38);
    float a = atan(n.x, n.z + 1e-7) - spin;
    float fade = smoothstep(0.04, 0.34, length(n.xz));
    vec3 offset = vec3(0.0, 2.0944, 4.1888);
    // Integrate three longitude samples along the direction of travel.
    vec3 phase = offset + v * 0.49;
    vec3 travel = phase + 2.0 * a + 0.64 * sin(a + 0.41 * v);
    vec3 trail = 0.54 * cos(travel) + 0.31 * cos(travel + 0.53) + 0.15 * cos(travel + 1.16);
    vec3 tint = 0.51 + 0.49 * mix(cos(phase), trail, fade);
    float wave = sin(v + fade * 0.38 * sin(a));
    float width = 0.15 + min(0.64, aa * 17.0);
    float glow = smoothstep(-0.31 - width, -0.31 + width, wave);
    return vec3(0.07, 0.12, 0.62) * (1.0 - glow) +
        (0.11 + 1.02 * tint) * (0.24 + 0.76 * glow) +
        0.13 * smoothstep(0.67, 1.0, wave);
}

// Glossy floating droplets. Each is a spherical cap with its own tangent
// frame and soft shadow. No UV atlas, meridian or flattened pole.
vec3 formColor(vec3 n, float aa) {
    float t = motion.y;
    vec3 tone = pow(palette.rgb, vec3(0.61, 0.54, 0.5));
    vec3 dark = mix(vec3(0.077, 0.016, 0.32), 0.38 * tone, layers.w);
    vec3 result = dark * (0.65 + 0.51 * n.z);
    for (int layer = 0; layer < 3; ++layer) {
        vec3 q = n;
        float k = float(layer);
        float pace = layer == 0 ? -0.16 : (layer == 1 ? 0.31 : 0.19);
        q.xz = rotatePair(q.xz, t * pace + 0.39 * sin(0.47 * t + k));
        q.yz = rotatePair(q.yz, 0.58 * sin(t * 0.54 + 2.1 * k));
        q.xy = rotatePair(q.xy, 0.3 * sin(0.4 * t + k));
        int start = layer == 0 ? 0 : (layer == 1 ? 42 : 78);
        int end = layer == 0 ? 42 : (layer == 1 ? 78 : 96);
        for (int i = start; i < end; i++) {
            vec4 seed = seeds[i];
            if (dot(q, seed.xyz) < 0.82) continue;
            float phase = float(i) * 2.39996323;
            vec3 right = normalize(vec3(seed.z, 0.0, -seed.x));
            vec3 up = cross(seed.xyz, right);
            float scale = seed.w * (0.94 + 0.13 * sin(1.35 * t + phase));
            vec2 local = vec2(dot(q, right), dot(q, up)) / scale;
            vec2 p = rotatePair(local, phase + 0.58 * sin(phase + 1.16 * t));
            // Rounded triangles, scalloped rosettes and plump oblongs.
            float r = length(p);
            vec2 dir = p / max(r, 0.001);
            float c2 = dir.x * dir.x - dir.y * dir.y;
            float c3 = dir.x * (2.0 * c2 - 1.0);
            float c4 = 2.0 * c2 * c2 - 1.0;
            float lobes = i % 3 == 0 ? c3 : (i % 3 == 1 ? c4 : c2);
            float d = r - 0.91 - 0.114 * lobes * smoothstep(0.16, 0.68, r);
            float width = min(0.18, aa / scale);
            float shade = 1.0 - smoothstep(-0.03, 0.31, d + local.y * 0.108);
            result = mix(result, dark * 0.42, 0.81 * shade);
            if (d > width) continue;
            vec3 spectrum = 0.065 + 1.02 *
                pow(0.5 + 0.5 * cos(phase + vec3(0.0, 2.0944, 4.1888)), vec3(2.4));
            vec3 color = mix(spectrum, tone, layers.w);
            float rim = smoothstep(-0.17, 0.0, d);
            float depth = smoothstep(-0.82, 0.88, local.y - local.x * 0.36);
            vec2 spec = rotatePair(local - vec2(-0.31, 0.43), 0.54);
            float gleam = 1.0 - smoothstep(0.39, 1.0, length(spec * vec2(3.5, 7.7)));
            float dotLight = 1.0 - smoothstep(0.046, 0.086, length(local - vec2(0.045, 0.54)));
            vec3 glass = color * (0.69 + 0.38 * depth + rim * 0.27) +
                0.14 * depth * depth + rim * 0.21 + 0.88 * gleam + 0.64 * dotLight;
            result = mix(result, glass * (0.68 + 0.20 * k), 1.0 - smoothstep(-width, width, d));
        }
    }
    return result;
}

vec3 showColor(vec3 n) {
    float aa = clamp(0.64 * length(fwidth(n)), 0.001, 0.04);
    // The forms rise from the base, then drain back down to it.
    float forms = layers.z;
    if (motion.z == 0.0) forms = smoothstep(0.0, 0.42, forms - 0.29 * (1.0 + n.y));
    float streaks = layers.y * (1.0 - forms);
    vec3 color = vec3(0.0);
    if (layers.z < 1.0 && layers.y < 1.0) {
        vec3 blue = displayColor(n, material.y, layers.z > 0.0 || layers.y > 0.0
            ? vec3(0.025, 0.29, 1.0) : palette.rgb);
        vec3 base = layers.x > 0.0 ?
            mix(blue, visorColor(n, face * n, aa), layers.x) : blue;
        color = characterColor(base, n) * (1.0 - forms - streaks);
    }
    if (streaks > 0.0) color += streakColor(n, motion.x, aa) * streaks;
    if (forms > 0.0) color += formColor(n, aa) * forms;
    return color;
}

vec3 plinthColor(vec3 p, vec3 mat, vec3 palette) {
    float down = (mat.y - p.y) / mat.z;
    if (down > 0.9999) return vec3(0.018, 0.024, 0.035);
    // Recessed bays, an overhanging rail and sparse warm service lights.
    // Integer angular frequencies close at the meridian. Filter the fine
    // details by the projected bay width before they can shimmer.
    vec2 radial = normalize(p.xz);
    float bay = atan(radial.x, radial.y) * 96.0;
    float footprint = 96.0 * length(fwidth(radial));
    float detail = 1.0 - smoothstep(0.9, 2.8, footprint);
    float frame = smoothstep(0.50, 0.96, cos(bay)) * detail;
    float glazing = smoothstep(0.30, 0.42, down) * (1.0 - smoothstep(0.71, 0.83, down));
    float fascia = 1.0 - smoothstep(0.04, 0.24, down);
    float rail = 1.0 - smoothstep(0.025, 0.09, abs(down - 0.20));
    float reflection = 0.5 + 0.5 * cos(0.125 * bay + 0.7 * sin(0.0625 * bay));
    float aperture = glazing * (1.0 - frame);
    float door = smoothstep(0.72, 0.98, cos(bay / 8.0)) * aperture * detail;
    vec3 trim = vec3(0.025, 0.032, 0.047) * (0.50 + 0.50 * reflection);
    vec3 lamps = vec3(0.65, 0.44, 0.22) * door *
        (1.0 - smoothstep(0.035, 0.15, abs(down - 0.50)));
    vec3 reflected = sqrt(palette) * mat.x *
        (0.20 * fascia + 0.13 * rail + (0.025 + 0.105 * reflection) * aperture);
    return trim + lamps * (0.17 + 0.83 * mat.x) + reflected;
}

vec4 shadeBuilding() {
    if (surface.w > 0.5) return vec4(plinthColor(surface.xyz, material.xyz, palette.rgb), viewer.w);

    vec3 n = normalize(surface.xyz);
    vec3 eye = normalize(viewer.xyz - surface.xyz);
    float incidence = saturate(dot(n, eye));
    vec3 housing = vec3(0.018, 0.022, 0.035) + vec3(0.034, 0.039, 0.05)
        * saturate(0.48 + 0.42 * n.y - 0.22 * n.x + 0.18 * (1.0 - incidence));
    // The seams stay attached to the structure while content moves over it.
    // Projected derivatives suppress the pattern at grazing angles and at range.
    float latitude = asin(clamp(n.y, -0.99999, 0.99999));
    vec2 radial = n.xz / max(0.001, length(n.xz));
    float span = length(fwidth(radial));
    float longitude = atan(n.x, n.z + 1e-7);
    float vertical = smoothstep(0.84, 1.0, cos(96.0 * longitude))
        * (1.0 - smoothstep(0.008, 0.026, span)) * smoothstep(0.08, 0.32, length(n.xz));
    float rows = 1.0 - smoothstep(0.003, 0.011, fwidth(latitude));
    float horizontal = smoothstep(0.66, 1.0, cos(260.0 * latitude)) * rows;
    float panels = 1.0 - 0.018 * vertical - 0.016 * horizontal;
    float skirt = smoothstep(0.0, 0.045, n.y - material.y);
    float falloff = (0.71 + 0.29 * smoothstep(0.0, 0.82, incidence)) * (0.84 + 0.16 * skirt);
    vec3 lit = showColor(n) * falloff;
    return vec4(mix(housing, lit, material.x) * panels, viewer.w);
}

void main() {
    vec4 color = shadeBuilding();
    if (raw) {
        outputColor = color;
        return;
    }
    vec4 shell = vec4(linearRGB(max(color.rgb, 0.0)), 1.0);
    if (surface.w <= 0.5) {
        vec3 offset = cross(surface.xyz, normalize(viewer.xyz - surface.xyz));
        float inside = 1.0 - dot(offset, offset);
        shell *= smoothstep(0.0, max(1e-6, fwidth(inside)), inside);
    }
    if (hasRoof) shell *= texture(roof, gl_FragCoord.xy * texel).r;
    outputColor = packEnergy(shell);
}
"""

    const val ROOF_VERTEX = """#version 300 es
uniform vec4 corners[32];
uniform mat4 clip;
uniform bool guide;
uniform int selected;
out float highlight;
void main() {
    int i = gl_VertexID;
    if (guide) {
        highlight = i == selected ? 1.0 : 0.0;
        gl_Position = clip * corners[i];
        gl_PointSize = 17.0 + highlight * 10.0;
    } else {
        highlight = -1.;
        vec4 p = clip * (i % 3 == 2 ? vec4(0.,-1.,0.,0.) : corners[i / 3 + i % 3]);
        gl_Position = vec4(p.xy, 0., p.w);
    }
}"""
    const val ROOF = """#version 300 es
precision highp float;
in float highlight;
out vec4 color;
void main() {
    color = highlight < 0. ? vec4(0.) : mix(vec4(.28,1.,1.,1.), vec4(1.,.63,.08,1.), highlight);
}"""

    const val QUAD = """#version 300 es
out vec2 uv;
void main() {
    uv = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
    gl_Position = vec4(2. * uv - 1., 0., 1.);
}"""

    const val REDUCE = HEADER + """
in vec2 uv;
uniform sampler2D source;
uniform bool first;
void main() {
    vec2 d = 1.0 / vec2(textureSize(source, 0));
    vec3 c = (energy(source, uv + d).rgb + energy(source, uv - d).rgb
            + energy(source, uv + vec2(d.x, -d.y)).rgb
            + energy(source, uv + vec2(-d.x, d.y)).rgb) * 0.25;
    if (first) c *= smoothstep(0.055, 0.40, max(max(c.r, c.g), c.b));
    else c = mix(c, energy(source, uv).rgb, 0.35);
    outputColor = packEnergy(vec4(c, 1.));
}
"""

    fun composite(scanSource: String) = HEADER + scanSource + """
uniform vec4 scan[15];
in vec2 uv;
uniform sampler2D camera, building, tight, wide, roof;
uniform bool hasRoof;
uniform vec4 optics, tint;
uniform mat3 wall, road, footprint;
uniform vec4 wallResponse, roadResponse;

vec3 response(vec3 ndc, mat3 projection, vec4 gain) {
    if (gain.z == 0.) return vec3(0.);
    vec3 local = projection * ndc;
    if (local.z <= 0.) return vec3(0.);
    vec2 p = local.xy / local.z;
    vec2 q = p * p;
    float radius4 = dot(q, q);
    float weight = 1. - smoothstep(0.015, 1., radius4);
    float facing = clamp(0.76 + 0.32 * dot(p, gain.xy), 0.35, 1.);
    float guide = gain.w * (1. - smoothstep(0.02, 0.12, abs(radius4 - 1.)));
    return vec3(weight * facing * gain.z, guide, weight);
}

vec3 composite(vec3 rgb) {
    float visibility = hasRoof ? texelFetch(roof, ivec2(gl_FragCoord.xy), 0).r : 1.;
    if (visibility == 0.) return rgb;
    vec4 shell = energy(building, uv);
    vec3 glow = vec3(0.);
    if (optics.x > 0.) {
        // The soft outer lobe comes from the low-resolution shell only.
        // Leave the camera out of the scatter and avoid a hard bloom boundary.
        vec3 scatter = energy(wide, uv).rgb;
        if (optics.w > 0.0) {
            vec2 d = 0.78 / vec2(textureSize(wide, 0));
            vec3 halo = energy(wide, uv + d).rgb + energy(wide, uv - d).rgb
                + energy(wide, uv + vec2(d.x, -d.y)).rgb + energy(wide, uv + vec2(-d.x, d.y)).rgb;
            scatter = mix(scatter, halo * 0.25, 0.58);
        }
        glow = mix(energy(tight, uv).rgb, scatter, 0.63) * (0.25 * optics.x);
    }
    float contact = 0.0;
    vec2 spill = vec2(0.0);
    vec4 marked = vec4(0.0);
    if (tint.w > 0.0 && shell.a == 0.0) {
        vec3 ndc = vec3(uv * 2.0 - 1.0, 1.0);
        vec3 wallLight = response(ndc, wall, wallResponse);
        vec3 ground = response(ndc, road, roadResponse);
        // Weighted diffuse responses in xy, raw mirror feathers in zw.
        marked = vec4(wallLight.x, ground.x, wallLight.z, ground.z);
        // Keep deep gaps and luminous windows intact. Only the user's
        // pavement region can receive a contact shadow or grazing reflection.
        float value = max(max(rgb.r, rgb.g), rgb.b);
        float receiver = smoothstep(0.026, 0.11, value) * (1.0 - smoothstep(0.38, 0.77, value));
        if (ground.x > 0.0) {
            vec3 foot = footprint * ndc;
            if (foot.z > 0.000001) {
                vec2 local = foot.xy / foot.z;
                float radius = length(local);
                float penumbra = 1.0 - smoothstep(0.91, 1.34, radius);
                contact = penumbra * receiver * saturate(ground.x * 2.5) * (tint.w - 1.0);
                float streak = 1.0 / (1.0 + 2.8 * local.x * local.x);
                ground.x *= (1.0 - 0.90 * penumbra) * (0.9 + 1.12 * streak);
            }
        }
        spill.y = max(wallLight.y, ground.y);
        spill.x = max(1.18 * marked.x, ground.x) * receiver;
    }
    if (shell.a == 0. && !any(greaterThan(glow, vec3(0.))) && spill == vec2(0.)) return rgb;

    if (shell.a > 0.) {
        shell.rgb /= shell.a;
        shell.a = saturate(shell.a / visibility);
        if (optics.w > 0.) {
            vec2 d = 0.75 / vec2(textureSize(building, 0));
            vec4 soft = energy(building, uv + d) + energy(building, uv - d)
                      + energy(building, uv + vec2(-d.x, d.y)) + energy(building, uv + vec2(d.x, -d.y));
            shell.rgb = mix(shell.rgb, soft.rgb / max(0.001, soft.a), 0.55);
        }
        vec3 radiance = shell.rgb * 1.30 + vec3(0.014, 0.017, 0.026) * optics.z;
        vec3 excess = max(radiance - 0.68, 0.);
        shell.rgb = min(radiance, 0.68) + excess / (1. + excess / 0.32);
    }

    vec3 scene = linearRGB(rgb);
    vec3 lit = scene * (1.0 - 0.78 * contact);
    if (spill.x > 0.) {
        float gray = dot(scene, vec3(0.2126, 0.7152, 0.0722));
        vec3 bounce = tint.rgb * spill.x * 8.0 * mix(scene, vec3(gray), 0.62);
        lit += (1. - scene) * bounce / (1. + bounce);
    }
    lit = mix(lit, vec3(0.50, 0.86, 1.), 0.77 * spill.y);
    vec3 result = mix(lit, shell.rgb, shell.a);
    result += glow * (1. - result) * (1.0 - 0.85 * contact);
    vec3 v = mix(scene, result, optics.y * visibility);
    // Fixed, zero-mean sub-code dither on the synthetic display only. No
    // temporal seed or sampled camera details can swim through the shell.
    vec2 pixel = vec2(gl_FragCoord.x, float(textureSize(camera, 0).y) - gl_FragCoord.y);
    float grain = fract(52.982 * fract(dot(pixel, vec2(0.06711056, 0.00583715)))) - 0.5;
    float amount = shell.a * visibility * optics.y * (1.0 / 255.0);
    vec3 encoded = mix(1.055 * pow(v, vec3(1.0 / 2.4)) - 0.055, 12.92 * v, lessThanEqual(v, vec3(0.0031308)));
    return clamp(encoded + grain * amount, 0.0, 1.0);
}
void main() {
    vec3 rgb = texelFetch(camera, ivec2(gl_FragCoord.xy), 0).rgb;
    if (scan[0].x <= 0.) {
        outputColor = vec4(composite(rgb), 1.);
        return;
    }
    vec2 p = vec2(gl_FragCoord.x, scan[0].y - gl_FragCoord.y);
    float contrast = 0.;
    if (scan[1].x > 0.) {
        vec2 delta = 2.5 / scan[0].xy;
        for (int i = 0; i < 4; i++) {
            vec2 d = i < 2 ? vec2(delta.x, 0.) : vec2(0., delta.y);
            vec3 diff = rgb - textureLod(camera, uv + (i % 2 == 1 ? d : -d), 0.).rgb;
            contrast = max(contrast, abs(dot(diff, vec3(.299,.587,.114))));
        }
    }
    float reveal = revealMask(p, scan);
    vec3 wire = scanColor(rgb, p, contrast, scan);
    outputColor = vec4(reveal > 0. ? mix(wire, composite(rgb), reveal) : wire, 1.);
}
"""
}
