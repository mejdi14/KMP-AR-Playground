#include <metal_stdlib>
using namespace metal;

struct SphereVertex {
    float4 position [[position]];
    float3 local;
    float base [[flat]];
};

struct SphereUniforms {
    float4 viewer; // object-space eye position and tracking visibility
    float4 material; // attenuated emission, cut height, plinth height, reserved
    float3x3 face; // building-local direction to animated face basis
    float4 eyes; // left and right openness, arch, opacity
    float4 palette; // mean linear RGB cue shared with the camera composite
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
    const float3 crown = float3(0.008, 0.145, 1.0);
    const float3 waist = float3(0.015, 0.62, 1.0);
    const float3 edge = float3(0.56, 1.0, 1.0);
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

static float3 characterColor(float3 blue, float3 n, constant SphereUniforms &u) {
    // Two spherical caps centered at +/- 0.34 rad. Project onto each cap's
    // own tangent axes so the farther eye rolls naturally around the limb.
    const float3 p = u.face * n;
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
    const float aa = clamp(0.65f * fwidth(d), 0.002f, 0.05f);
    const float coverage = 1 - smoothstep(-aa, aa, d);
    // Cool bevel and a short crescent highlight on the upper-left shoulder.
    const float2 uv = float2(x, y) / extent;
    const float bevel = smoothstep(-0.048, 0.0, d);
    const float glint = smoothstep(0.54, 0.97, dot(uv, float2(-0.65, 0.7))) * open;
    const float3 porcelain = mix(float3(0.84, 0.92, 1), float3(1, 0.995, 1),
                                 smoothstep(-1.0, 0.6, uv.y));
    const float3 light = porcelain - float3(0.11, 0.065, 0) * bevel + glint * 0.14;
    const float aura = 1 - smoothstep(-0.02, 0.095, d);
    const float3 color = mix(blue + float3(0.13, 0.105, 0.03) * aura, light, coverage);
    return mix(blue, color, u.eyes.w * step(0.7, dot(p.xz, axis)));
}

static float3 plinthColor(float3 p, float3 material, float3 palette) {
    const float down = (material.y - p.y) / material.z;
    if (down > 0.9999) return float3(0.018, 0.024, 0.035);
    // Fade dark mullions before they become subpixel. Derivatives of the radial
    // direction stay continuous at the back meridian where the angle wraps.
    const float2 radial = normalize(p.xz);
    const float angle = atan2(radial.x, radial.y);
    const float cycles = 96.0 * length(fwidth(radial)) / (2 * M_PI_F);
    const float ribs = smoothstep(0.66, 0.97, cos(angle * 96)) * (1 - smoothstep(0.18, 0.5, cycles));
    const float rim = 1 - smoothstep(0.03, 0.25, down);
    const float glass = smoothstep(0.28, 0.4, down) * (1 - smoothstep(0.76, 0.86, down));
    const float3 metal = float3(0.036, 0.045, 0.065) + 0.042 * rim;
    const float3 bounce = 0.20 * sqrt(palette) * (rim + 0.38 * glass * (1 - ribs));
    return metal + bounce * material.x;
}

static float4 shadeBuilding(SphereVertex in, constant SphereUniforms &u) {
    if (in.base > 0.5) return float4(plinthColor(in.local, u.material.xyz, u.palette.rgb), u.viewer.w);

    const float3 n = normalize(in.local);
    const float3 eye = normalize(u.viewer.xyz - in.local);
    const float incidence = saturate(dot(n, eye));
    const float3 housing = float3(0.018, 0.022, 0.035) + float3(0.034, 0.039, 0.05)
        * saturate(0.48 + 0.42 * n.y - 0.22 * n.x + 0.18 * (1 - incidence));
    const float falloff = 0.78 + 0.22 * smoothstep(0.0, 0.88, incidence);
    const float3 lit = characterColor(displayColor(n, u.material.y, u.palette.rgb), n, u) * falloff;
    return float4(mix(housing, lit, u.material.x), u.viewer.w);
}

fragment float4 sphereFragment(SphereVertex in [[stage_in]], constant SphereUniforms &u [[buffer(0)]]) {
    return shadeBuilding(in, u);
}

static float4 shadeLinear(SphereVertex in, constant SphereUniforms &u) {
    // The authored palette is extended sRGB. Preserve values above white.
    float3 c = max(shadeBuilding(in, u).rgb, 0.0);
    float3 linear = select(powr((c + 0.055) / 1.055, float3(2.4)), c / 12.92, c <= 0.04045);
    return float4(linear, 1);
}

fragment float4 sphereLinear(SphereVertex in [[stage_in]], constant SphereUniforms &u [[buffer(0)]]) {
    return shadeLinear(in, u);
}

fragment float4 sphereMasked(SphereVertex in [[stage_in]], constant SphereUniforms &u [[buffer(0)]],
                             texture2d<float> roof [[texture(5)]]) {
    float4 color = shadeBuilding(in, u);
    color.a *= roof.read(uint2(in.position.xy)).r;
    return color;
}

fragment float4 sphereLinearMasked(SphereVertex in [[stage_in]], constant SphereUniforms &u [[buffer(0)]],
                                   texture2d<float> roof [[texture(5)]]) {
    // Premultiply both energy and coverage before any bloom or lens filtering.
    return shadeLinear(in, u) * roof.read(uint2(in.position.xy)).r;
}
