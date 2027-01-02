#include <metal_stdlib>
using namespace metal;

struct SphereVertex {
    float4 position [[position]];
    float3 local;
    float base [[flat]];
};

struct SphereUniforms {
    float4 viewer; // object-space eye position and tracking visibility
    float4 material; // attenuated emission, cut height, plinth height, effect ID
    float3x3 face; // building-local direction to animated face basis
    float4 eyes; // left and right openness, arch, opacity
    float4 palette; // linear RGB spill cue, effect phase in radians
    float4 layers; // visor, streaks, forms, monochrome
    float4 motion; // spin angle, drift phase, reduced motion, yaw speed in rad/s
};

vertex SphereVertex sphereVertex(uint index [[vertex_id]],
                                const device float4 *vertices [[buffer(0)]],
                                constant float4x4 &clip [[buffer(1)]]) {
    const float4 point = vertices[index];
    return { clip * float4(point.xyz, 1), point.xyz, point.w };
}

// Directions in the original placement basis. No azimuth unwrap or UV pole.
static float3 displayColor(float3 n, float cut, float3 palette) {
    const float height = saturate((n.y - cut) / (1 - cut));
    const float3 crown = float3(0.009, 0.105, 1.0);
    const float3 waist = float3(0.025, 0.59, 1.02);
    const float3 edge = float3(0.65, 1.04, 1.08);
    const float3 mid = mix(waist, crown, smoothstep(0.28, 1.0, height));
    const float3 gradient = mix(mid, edge, powr(1 - saturate(height * 2.45), 1.65));
    const float sheen = powr(saturate(dot(n, normalize(float3(-0.25, 0.68, 0.70)))), 14.0);
    // Retain the authored blue gradient. Other palettes modulate its
    // luminance profile without tinting the whites of the eyes.
    const float3 blue = gradient + float3(0.082, 0.185, 0.035) * sheen;
    const float change = smoothstep(0.0, 0.3, distance(palette, float3(0.025, 0.29, 1)));
    const float3 hue = sqrt(palette);
    const float3 color = hue * (0.68 + 0.42 * blue.g) + 0.28 * blue.r + 0.12 * sheen;
    return mix(blue, color, change);
}

// Combine spatial filtering with the shutter travel normal to a moving contour.
// The signed distance near a rounded edge changes at the radial rate of q.
static float edgeWidth(float aa, float2 q, float2 travel) {
    const float sweep = dot(q, travel) / max(length(q), 0.0001f);
    return sqrt(aa * aa + sweep * sweep);
}

static float3 characterColor(float3 blue, float3 p, float3 travel, constant SphereUniforms &u) {
    // Two spherical caps centered at +/- 0.34 rad. Project onto each cap's
    // own tangent axes so the farther eye rolls naturally around the limb.
    const float side = p.x < 0 ? -1.0 : 1.0;
    const float2 axis = float2(sin(0.34f) * side, cos(0.34f));
    const float x = dot(p.xz, float2(axis.y, -axis.x));
    const float open = p.x < 0 ? u.eyes.x : u.eyes.y;
    const float smile = u.eyes.z;
    const float y = p.y - max(0.0f, u.material.y + 0.36f)
        - smile * (0.058 - 3.8 * x * x);
    const float2 extent = float2(0.148 + 0.031 * smile, 0.023 + 0.285 * open + 0.022 * smile);
    const float radius = min(extent.x, extent.y);
    const float2 q = abs(float2(x, y)) - extent + radius;
    const float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
    const float dx = dot(travel.xz, float2(axis.y, -axis.x));
    const float2 shift = float2(dx, travel.y + smile * 7.6 * x * dx);
    const float aa = edgeWidth(clamp(0.65f * fwidth(d), 0.002f, 0.05f),
                               max(q, 0.0), shift * sign(float2(x, y)));
    const float coverage = 1 - smoothstep(-aa, aa, d);
    // Cool bevel and a short crescent highlight on the upper-left shoulder.
    const float2 uv = float2(x, y) / extent;
    const float bevel = smoothstep(-0.048, 0.0, d);
    const float glint = smoothstep(0.54, 0.97, dot(uv, float2(-0.65, 0.7))) * open;
    const float3 porcelain = mix(float3(0.84, 0.92, 1), float3(1, 0.995, 1),
                                 smoothstep(-1.0, 0.6, uv.y));
    const float3 light = porcelain - float3(0.11, 0.065, 0) * bevel + glint * 0.14;
    const float aura = 1 - smoothstep(-0.02, 0.15, d);
    const float3 color = mix(blue + float3(0.18, 0.16, 0.06) * aura, light, coverage);
    return mix(blue, color, u.eyes.w * step(0.7, dot(p.xz, axis)));
}

// Rolled, curved opening with a recessed blue lens, mirrored brow, raised gasket
// and brushed pearl housing. Sculpt the shape in direction space, including the
// side hinge. The environment reflection stays high as the face turns underneath.
static float3 visorColor(float3 n, float3 p, float3 travel, float aa) {
    const float top = smoothstep(-0.45, 0.83, n.y);
    const float3 pearl = mix(float3(0.41, 0.52, 0.92), float3(1.02, 1.03, 1.15), top);
    const float band = abs(p.y + 0.18 * p.z - 0.66);
    float3 shell = pearl + 0.15 * powr(saturate(0.78 * n.z - 0.55 * n.x + 0.36 * n.y), 19.0);
    shell *= 1 - 0.22 * (1 - smoothstep(0.002, 0.006 + aa, abs(band - 0.025)));
    shell = mix(shell, float3(0.14, 0.46, 1.13), 1 - smoothstep(0.013, 0.013 + aa, band));

    // The top and chin sweep back, narrowing into the temple.
    const float side = max(0.0, 0.63 - p.z);
    const float y = p.y + 0.085 * side - 0.028;
    const float2 edge = float2(side * 0.77, y * (1 + 0.18 * side));
    const float d = length(edge) - 0.38;
    const float ds = side > 0 ? -travel.z : 0;
    const float2 shift = float2(0.77 * ds,
        (travel.y + 0.085 * ds) * (1 + 0.18 * side) + 0.18 * y * ds);
    const float lensAA = edgeWidth(aa, edge, shift);
    const float glint = powr(saturate(dot(n, normalize(float3(0.55, 0.63, 0.52)))), 27.0);
    const float strip = powr(saturate(1 - abs(n.x + 0.43) * 3.4), 2.0);
    const float3 chrome = float3(0.032, 0.065, 0.38) +
        float3(0.085, 0.23, 0.65) * smoothstep(0.012, 0.116, d);
    const float ridge = 1 - smoothstep(0.0, 0.012 + aa, abs(d - 0.119));
    const float3 bevel = chrome * (0.6 + 0.45 * top) +
        (0.29 * strip + 0.57 * glint + 0.23 * ridge) * float3(0.76, 0.89, 1.3);
    const float3 gasket = mix(float3(0.013, 0.016, 0.135), bevel,
                              smoothstep(0.002, 0.028, d) * (1 - smoothstep(0.116, 0.143, d)));
    const float3 casing = mix(gasket, shell * (0.66 + 0.34 * smoothstep(0.14, 0.185, d)),
                             smoothstep(0.143 - lensAA, 0.143 + lensAA, d));
    const float3 core = mix(float3(0.065, 0.22, 1.04), float3(0.035, 0.82, 1.18),
                             smoothstep(-0.22, 0.34, -y + 0.12 * p.z));
    const float horizon = smoothstep(0.13, 0.14 + aa, p.y - 0.15 * n.z + 0.07 * n.x);
    const float3 lens = core * (0.49 + 0.5 * smoothstep(0.0, 0.26, -d)) +
        float3(0.14, 0.25, 0.62) * (horizon * 0.47 + 0.65 * glint + 0.22 * strip);
    float3 result = mix(lens, casing, smoothstep(-0.022 - lensAA, lensAA, d));
    const float2 hinge = float2(p.z + 0.395, p.y + 0.067);
    const float hub = length(hinge);
    const float hubAA = edgeWidth(aa, hinge, travel.zy);
    const float ringAA = max(0.008f, hubAA);
    const float3 pin = mix(float3(0.035, 0.075, 0.35), float3(0.30, 0.69, 1.13),
        smoothstep(0.059 - ringAA, 0.059 + ringAA, hub) -
        smoothstep(0.0755 - ringAA, 0.0755 + ringAA, hub));
    return mix(result, pin, 1 - smoothstep(0.097 - hubAA, 0.097 + hubAA, hub));
}

static float2 rotatePair(float2 p, float angle) {
    const float c = cos(angle), s = sin(angle);
    return float2(c * p.x - s * p.y, s * p.x + c * p.y);
}

// A long exposure around the vertical axis. Azimuth only enters through
// periodic functions with integral frequencies, suppressed at the poles.
static float3 streakColor(float3 n, float spin, float aa) {
    const float v = n.y * 22.0 + 0.24 * sin(3.0 * n.y + spin * 0.38);
    const float a = atan2(n.x, n.z + 1e-7) - spin;
    const float fade = smoothstep(0.04, 0.34, length(n.xz));
    const float3 offset = float3(0, 2.0944, 4.1888);
    // Integrate three longitude samples along the direction of travel.
    const float3 phase = offset + v * 0.49;
    const float3 travel = phase + 2 * a + 0.64 * sin(a + 0.41 * v);
    const float3 trail = 0.54 * cos(travel) + 0.31 * cos(travel + 0.53) + 0.15 * cos(travel + 1.16);
    const float3 tint = 0.51 + 0.49 * mix(cos(phase), trail, fade);
    const float wave = sin(v + fade * 0.38 * sin(a));
    const float width = 0.15 + min(0.64, aa * 17.0);
    const float glow = smoothstep(-0.31 - width, -0.31 + width, wave);
    return float3(0.07, 0.12, 0.62) * (1.0 - glow) +
        (0.11 + 1.02 * tint) * (0.24 + 0.76 * glow) +
        0.13 * smoothstep(0.67, 1.0, wave);
}

// Glossy floating droplets. Each is a spherical cap with its own tangent
// frame and soft shadow. No UV atlas, meridian or flattened pole.
static float3 formColor(float3 n, float aa, constant SphereUniforms &u, constant float4 *seeds) {
    const float t = u.motion.y;
    const float3 tone = powr(u.palette.rgb, float3(0.61, 0.54, 0.5));
    const float3 dark = mix(float3(0.077, 0.016, 0.32), 0.38 * tone, u.layers.w);
    float3 result = dark * (0.65 + 0.51 * n.z);
    for (int layer = 0; layer < 3; ++layer) {
        float3 q = n;
        const float k = float(layer);
        const float pace = layer == 0 ? -0.16 : (layer == 1 ? 0.31 : 0.19);
        q.xz = rotatePair(q.xz, t * pace + 0.39 * sin(0.47 * t + k));
        q.yz = rotatePair(q.yz, 0.58 * sin(t * 0.54 + 2.1 * k));
        q.xy = rotatePair(q.xy, 0.3 * sin(0.4 * t + k));
        const int start = layer == 0 ? 0 : (layer == 1 ? 42 : 78);
        const int end = layer == 0 ? 42 : (layer == 1 ? 78 : 96);
        for (int i = start; i < end; i++) {
            const float4 seed = seeds[i];
            if (dot(q, seed.xyz) < 0.82) continue;
            const float phase = float(i) * 2.39996323;
            const float3 right = normalize(float3(seed.z, 0, -seed.x));
            const float3 up = cross(seed.xyz, right);
            const float scale = seed.w * (0.94 + 0.13 * sin(1.35 * t + phase));
            const float2 local = float2(dot(q, right), dot(q, up)) / scale;
            const float2 p = rotatePair(local, phase + 0.58 * sin(phase + 1.16 * t));
            // Rounded triangles, scalloped rosettes and plump oblongs.
            const float r = length(p);
            const float2 dir = p / max(r, 0.001);
            const float c2 = dir.x * dir.x - dir.y * dir.y;
            const float c3 = dir.x * (2 * c2 - 1);
            const float c4 = 2 * c2 * c2 - 1;
            const float lobes = i % 3 == 0 ? c3 : (i % 3 == 1 ? c4 : c2);
            const float d = r - 0.91 - 0.114 * lobes * smoothstep(0.16, 0.68, r);
            const float width = min(0.18, aa / scale);
            const float shade = 1 - smoothstep(-0.03, 0.31, d + local.y * 0.108);
            result = mix(result, dark * 0.42, 0.81 * shade);
            if (d > width) continue;
            const float3 spectrum = 0.065 + 1.02 *
                powr(0.5 + 0.5 * cos(phase + float3(0, 2.0944, 4.1888)), float3(2.4));
            const float3 color = mix(spectrum, tone, u.layers.w);
            const float rim = smoothstep(-0.17, 0.0, d);
            const float depth = smoothstep(-0.82, 0.88, local.y - local.x * 0.36);
            const float2 spec = rotatePair(local - float2(-0.31, 0.43), 0.54);
            const float gleam = 1 - smoothstep(0.39, 1.0, length(spec * float2(3.5, 7.7)));
            // A circular smoothstep integrates to pi * (radius^2 + blur^2 / 5)
            // until blur exceeds the radius. Keep that estimate at long range.
            const float blur = length(float2(0.02, 0.65 * width));
            const float gain = (0.066 * 0.066 + 0.2 * 0.02 * 0.02) / (0.066 * 0.066 + 0.2 * blur * blur);
            const float dotLight = gain * (1 - smoothstep(0.066 - blur, 0.066 + blur,
                length(local - float2(0.045, 0.54))));
            const float3 glass = color * (0.69 + 0.38 * depth + rim * 0.27) +
                0.14 * depth * depth + rim * 0.21 + 0.88 * gleam + 0.64 * dotLight;
            result = mix(result, glass * (0.68 + 0.20 * k), 1 - smoothstep(-width, width, d));
        }
    }
    return result;
}

#include "../../shaders/Displays.h"

static float3 showColor(float3 n, constant SphereUniforms &u, constant float4 *seeds, texture2d<float> globe) {
    const float aa = clamp(0.64 * length(fwidth(n)), 0.001, 0.04);
    if (u.material.w > 0) {
        return artwork(int(u.material.w), n, u.face * n, u.eyes.xyz, u.palette.w, aa, globe);
    }
    // The forms rise from the base, then drain back down to it.
    float forms = u.layers.z;
    if (u.motion.z == 0) forms = smoothstep(0.0, 0.42, forms - 0.29 * (1 + n.y));
    const float streaks = u.layers.y * (1 - forms);
    float3 color = 0;
    if (u.layers.z < 1 && u.layers.y < 1) {
        const float3 blue = displayColor(n, u.material.y, u.layers.z > 0 || u.layers.y > 0
            ? float3(0.025, 0.29, 1) : u.palette.rgb);
        const float3 p = u.face * n;
        // Inverse yaw about building up in face space. Approximate a 1/90 s
        // exposure with a symmetric smoothstep, capped at 0.04 rad per side.
        const float3 travel = cross(p, u.face[1]) * clamp(u.motion.w / 144.0, -0.04, 0.04);
        const float3 base = u.layers.x > 0 ?
            mix(blue, visorColor(n, p, travel, aa), u.layers.x) : blue;
        color = characterColor(base, p, travel, u) * (1 - forms - streaks);
    }
    if (streaks > 0) color += streakColor(n, u.motion.x, aa) * streaks;
    if (forms > 0) color += formColor(n, aa, u, seeds) * forms;
    return color;
}

// Decode the authored extended sRGB before either lighting or display processing.
static float3 linearDisplay(float3 color) {
    float3 c = max(color, 0.0);
    return select(powr((c + 0.055) / 1.055, float3(2.4)), c / 12.92, c <= 0.04045);
}

struct ShowVertex {
    float4 position [[position]];
    float2 uv;
};

vertex ShowVertex showVertex(uint index [[vertex_id]]) {
    float2 uv = float2(index == 1 ? 2 : 0, index == 2 ? 2 : 0);
    return {float4(uv * float2(2, -2) + float2(-1, 1), 0, 1), uv};
}

// Equal-area directions around the entire building. The first texture row is the cut.
// Evaluate the full-power art without the shell, lens, visibility mask or power envelope.
fragment float4 showFragment(ShowVertex in [[stage_in]], texture2d<float> globe [[texture(4)]],
                             constant SphereUniforms &u [[buffer(0)]], constant float4 *seeds [[buffer(1)]]) {
    float angle = 2 * M_PI_F * (in.uv.x - 0.5);
    float y = mix(u.material.y, 1.0f, in.uv.y);
    float r = sqrt(max(0.0f, 1 - y * y));
    float3 n = float3(r * sin(angle), y, r * cos(angle));
    float3 c = linearDisplay(showColor(n, u, seeds, globe));
    float3 excess = max(c - 0.75, 0.0);
    return float4(min(c, 0.75) + excess / (1 + 4 * excess), 1);
}

// The display as a whole ball for a menu. Most of the artwork is centered a little above the
// equator, so look down on it slightly. The caller moves the cut to the lower pole.
fragment float4 orbFragment(ShowVertex in [[stage_in]], texture2d<float> globe [[texture(4)]],
                            constant SphereUniforms &u [[buffer(0)]], constant float4 *seeds [[buffer(1)]]) {
    // Leave one pixel around the ball for its soft edge.
    const float pixel = 2 * fwidth(in.uv.x);
    const float radius = max(0.5f, 1 - pixel);
    const float2 q = float2(2 * in.uv.x - 1, 1 - 2 * in.uv.y) / radius;
    const float r = length(q);
    const float coverage = saturate(0.5f + (1 - r) * radius / pixel);
    // Stay on the limb outside the ball, which keeps the derivatives of the edge pixels finite.
    const float2 p = q / max(r, 1.0f);
    const float z = sqrt(max(0.0f, 1 - dot(p, p)));
    const float c = cos(0.17f), s = sin(0.17f);
    const float3 n = normalize(float3(p.x, c * p.y + s * z, c * z - s * p.y));

    const float falloff = (0.60 + 0.40 * smoothstep(0.0, 0.8, z)) * (0.88 + 0.12 * smoothstep(-1.0, 0.1, p.y));
    const float3 lit = showColor(n, u, seeds, globe) * falloff;
    const float3 color = linearDisplay(mix(float3(0.018, 0.022, 0.035), lit, u.material.x));
    // The same gain and shoulder as the building in opticalComposite.
    const float3 radiance = color * 1.30;
    const float3 excess = max(radiance - 0.68, 0.0);
    const float3 mapped = min(radiance, 0.68) + excess / (1.0 + excess / 0.32);
    const float peak = max(max(radiance.r, radiance.g), radiance.b);
    const float gain = max(max(mapped.r, mapped.g), mapped.b) / max(peak, 0.0001f);
    const float3 v = saturate(mix(mapped, radiance * gain, 0.36 * smoothstep(0.68, 1.55, peak)));
    const float3 encoded = select(1.055 * powr(v, float3(1.0 / 2.4)) - 0.055, 12.92 * v, v <= 0.0031308);
    return float4(encoded, 1) * coverage;
}

static float3 plinthColor(float3 p, float3 material, float3 palette) {
    const float down = (material.y - p.y) / material.z;
    if (down > 0.9999) return float3(0.018, 0.024, 0.035);
    // Recessed bays, an overhanging rail and sparse warm service lights.
    // Integer angular frequencies close at the meridian. Filter the fine
    // details by the projected bay width before they can shimmer.
    float2 radial = normalize(p.xz);
    float bay = atan2(radial.x, radial.y) * 96.0;
    float footprint = 96.0 * length(fwidth(radial));
    float detail = 1.0 - smoothstep(0.9, 2.8, footprint);
    float frame = smoothstep(0.50, 0.96, cos(bay)) * detail;
    float glazing = smoothstep(0.30, 0.42, down) * (1.0 - smoothstep(0.71, 0.83, down));
    float fascia = 1.0 - smoothstep(0.04, 0.24, down);
    float rail = 1.0 - smoothstep(0.025, 0.09, abs(down - 0.20));
    float reflection = 0.5 + 0.5 * cos(0.125 * bay + 0.7 * sin(0.0625 * bay));
    float aperture = glazing * (1.0 - frame);
    float door = smoothstep(0.72, 0.98, cos(bay / 8.0)) * aperture * detail;
    float3 trim = float3(0.025, 0.032, 0.047) * (0.50 + 0.50 * reflection);
    float3 lamps = float3(0.65, 0.44, 0.22) * door *
        (1.0 - smoothstep(0.035, 0.15, abs(down - 0.50)));
    float3 reflected = sqrt(palette) * material.x *
        (0.20 * fascia + 0.13 * rail + (0.025 + 0.105 * reflection) * aperture);
    return trim + lamps * (0.17 + 0.83 * material.x) + reflected;
}

static float4 shadeBuilding(SphereVertex in, constant SphereUniforms &u, constant float4 *seeds, texture2d<float> globe) {
    if (in.base > 0.5) return float4(plinthColor(in.local, u.material.xyz, u.palette.rgb), u.viewer.w);

    const float3 n = normalize(in.local);
    const float3 eye = normalize(u.viewer.xyz - in.local);
    const float incidence = saturate(dot(n, eye));
    const float3 housing = float3(0.018, 0.022, 0.035) + float3(0.034, 0.039, 0.05)
        * saturate(0.48 + 0.42 * n.y - 0.22 * n.x + 0.18 * (1 - incidence));
    float panels = ledSurface(n, incidence);
    float skirt = smoothstep(0.0, 0.045, n.y - u.material.y);
    float falloff = (0.71 + 0.29 * smoothstep(0.0, 0.82, incidence)) * (0.84 + 0.16 * skirt);
    float3 lit = showColor(n, u, seeds, globe) * falloff;
    return float4(mix(housing, lit, u.material.x) * panels, u.viewer.w);
}

fragment float4 sphereFragment(SphereVertex in [[stage_in]], texture2d<float> globe [[texture(4)]], constant SphereUniforms &u [[buffer(0)]],
                              constant float4 *seeds [[buffer(1)]]) {
    return shadeBuilding(in, u, seeds, globe);
}

// The shell by day: a gray solid under the open sky, with its display on top. Compiled apart, so that
// the night stays exactly as it was.
constant bool standsInDaylight [[function_constant(1)]];

struct SphereDaylight {
    float4 sky, ground, sunlight; // SceneLight, exposed like the camera picture. sky.w is the share of day
    float4 sun; // unit vector toward the sun in building space, and the brightness left to the display
    float4 air, glare; // what distance fades to and how much, and what the window adds
};

static float3 inDaylight(float3 display, SphereVertex in, constant SphereUniforms &u, constant SphereDaylight &day) {
    const bool plinth = in.base > 0.5;
    const float3 n = normalize(plinth ? float3(in.local.x, 0, in.local.z) : in.local);
    const float3 eye = normalize(u.viewer.xyz - in.local);
    // Less sky reaches the foot of the dome.
    const float open = mix(0.55, 1.0, smoothstep(0.0, 0.7, in.local.y - u.material.y));
    const float3 around = mix(day.ground.rgb, day.sky.rgb, 0.5 + 0.5 * n.y) * open;
    const float rim = powr(1 - saturate(dot(n, eye)), 4.0);
    const float3 shell = 0.024 * (around + 0.6 * day.sunlight.rgb * saturate(dot(n, day.sun.xyz))) + 0.09 * rim * around;
    float3 lit = display * day.sun.w + shell;
    lit = mix(lit, day.air.rgb, day.air.w) + day.glare.rgb;
    // The composite brightens a display by this much. In daylight it has no such power.
    return mix(display, lit / 1.30, day.sky.w);
}

static float4 shadeLinear(SphereVertex in, constant SphereUniforms &u, constant float4 *seeds, constant SphereDaylight &day, texture2d<float> globe) {
    float3 linear = linearDisplay(shadeBuilding(in, u, seeds, globe).rgb);
    if (standsInDaylight) linear = inDaylight(linear, in, u, day);
    // The negative material tag is the fitted GLB shell. A unit-sphere
    // coverage test would clip its wider upper shoulders.
    if (abs(in.base) > 0.5) return float4(linear, 1);
    // The squared distance from the local origin to this viewing ray is
    // one at the tangent. Soften the inner pixel only, before glow and
    // roof masking. This leaves the cut, plinth and outside camera intact.
    float3 offset = cross(in.local, normalize(u.viewer.xyz - in.local));
    float inside = 1 - dot(offset, offset);
    float coverage = smoothstep(0.0, max(1e-6, fwidth(inside)), inside);
    return float4(linear, 1) * coverage;
}

fragment float4 sphereLinear(SphereVertex in [[stage_in]], texture2d<float> globe [[texture(4)]], constant SphereUniforms &u [[buffer(0)]],
                              constant float4 *seeds [[buffer(1)]], constant SphereDaylight &day [[buffer(3)]]) {
    return shadeLinear(in, u, seeds, day, globe);
}

fragment float4 sphereMasked(SphereVertex in [[stage_in]], texture2d<float> globe [[texture(4)]], constant SphereUniforms &u [[buffer(0)]],
                              constant float4 *seeds [[buffer(1)]],
                             texture2d<float> roof [[texture(5)]]) {
    float4 color = shadeBuilding(in, u, seeds, globe);
    color.a *= roof.read(uint2(in.position.xy)).r;
    return color;
}

fragment float4 sphereLinearMasked(SphereVertex in [[stage_in]], texture2d<float> globe [[texture(4)]], constant SphereUniforms &u [[buffer(0)]],
                              constant float4 *seeds [[buffer(1)]],
                                   constant float2 &texel [[buffer(2)]], constant SphereDaylight &day [[buffer(3)]],
                                   texture2d<float> roof [[texture(5)]]) {
    // Premultiply both energy and coverage before any bloom or lens filtering.
    constexpr sampler s(filter::linear, address::clamp_to_edge);
    return shadeLinear(in, u, seeds, day, globe) * roof.sample(s, in.position.xy * texel).r;
}

// Figures already occupy the shared samples. Only a nearer display sample can replace one
// and contribute to bloom. Keep the unamplified light separate from the camera radiance.
struct MixedDisplay {
    float4 scene [[color(0)]];
    float4 emission [[color(1)]];
};

fragment MixedDisplay sphereMixed(SphereVertex in [[stage_in]], texture2d<float> globe [[texture(4)]],
                                  constant SphereUniforms &u [[buffer(0)]], constant float4 *seeds [[buffer(1)]],
                                  constant float2 &texel [[buffer(2)]], constant SphereDaylight &day [[buffer(3)]],
                                  constant float2 &options [[buffer(4)]], texture2d<float> roof [[texture(5)]]) {
    constexpr sampler s(filter::linear, address::clamp_to_edge);
    float4 shell = shadeLinear(in, u, seeds, day, globe);
    if (options.y > 0) shell *= roof.sample(s, in.position.xy * texel).r;
    const float3 air = float3(0.014, 0.017, 0.026) * options.x;
    return {float4(shell.rgb * 1.30 + shell.a * air, shell.a), shell};
}
