#include <metal_stdlib>
using namespace metal;

// A solid figure lit by the day around it. Only the sphere is a display.
struct FigureVertex {
    packed_float3 position;
    float u;
    packed_float3 normal;
    float v;
    packed_float4 tangent;
    uchar4 bones; // two indices and the share of the second
};

struct FigureFragment {
    float4 position [[position]];
    float3 local;
    float3 normal;
    float4 tangent;
    float2 uv;
};

struct FigureUniforms {
    float4x4 clip;
    float4 eye; // viewer in figure space, haze amount
    float4 texel; // 1 / HDR target size for the mask
    float4 sun; // unit vector toward the sun in figure space
    float4x4 depths[2]; // figure space to the depth maps from the sun and from above
    float4 shade; // how much a figure keeps from itself, of the sun and of the sky
    float4 sky, ground, sunlight; // SceneLight, exposed like the camera picture
    float4 air, glare; // what distance fades to, and what the window adds
};

// The share of a wide light that the figure itself hides. A disk of bilinear comparisons.
static float selfShade(float3 at, float3 n, uint side, float width, uint count, constant FigureUniforms &u, depth2d_array<float> depths) {
    constexpr sampler nearer(filter::linear, address::clamp_to_edge, compare_func::less_equal);
    // Step off the surface by the width of the disk, or a slope would shade itself.
    const float3 p = (u.depths[side] * float4(at + n * (0.004 + 0.5 * width), 1)).xyz;
    float seen = 0;
    for (uint i = 0; i < count; i++) {
        const float angle = i * 2.39996323;
        const float2 d = sqrt((i + 0.5) / count) * width * 0.6 * float2(cos(angle), sin(angle)); // the map spans 1.7
        seen += depths.sample_compare(nearer, p.xy + d, side, p.z - 0.001);
    }
    return 1 - seen / count;
}

vertex FigureFragment figureVertex(uint index [[vertex_id]], const device FigureVertex *vertices [[buffer(0)]],
                                   constant FigureUniforms &u [[buffer(1)]], constant float4x4 *pose [[buffer(2)]]) {
    const device FigureVertex &v = vertices[index];
    const float share = v.bones.z / 255.0;
    const float4x4 bone = pose[v.bones.x] * (1 - share) + pose[v.bones.y] * share;
    const float4 at = bone * float4(v.position, 1);
    return { u.clip * at, at.xyz, (bone * float4(v.normal, 0)).xyz,
             float4((bone * float4(v.tangent.xyz, 0)).xyz, v.tangent.w), float2(v.u, v.v) };
}

struct StaticVertex { float4 pointU, normalV, tangent; };

vertex FigureFragment shinjiVertex(uint index [[vertex_id]], const device StaticVertex *vertices [[buffer(0)]],
                                   constant FigureUniforms &u [[buffer(1)]]) {
    const device StaticVertex &v = vertices[index];
    return {u.clip * float4(v.pointU.xyz, 1), v.pointU.xyz, v.normalV.xyz, v.tangent, float2(v.pointU.w, v.normalV.w)};
}

fragment float4 figureFragment(FigureFragment in [[stage_in]], bool front [[front_facing]],
                               constant FigureUniforms &u [[buffer(0)]], constant uint &hasMask [[buffer(1)]],
                               constant float4 &material [[buffer(2)]],
                               constant float &metallic [[buffer(3)]],
                               texture2d<float> color [[texture(0)]], texture2d<float> bumps [[texture(1)]],
                               texture2d<float> surface [[texture(2)]], texture2d<float> mask [[texture(5)]],
                               depth2d_array<float> depths [[texture(6)]]) {
    constexpr sampler s(filter::linear, mip_filter::linear, address::repeat, max_anisotropy(4));
    constexpr sampler screen(filter::linear, address::clamp_to_edge);
    const bool textured = material.w < 0;
    const float2 xy = textured ? bumps.sample(s, in.uv).rg * 2 - 1 : float2(0);
    const float3 side = normalize(in.normal), along = normalize(in.tangent.xyz);
    float3 n = normalize(along * xy.x + cross(side, along) * in.tangent.w * xy.y
                         + side * sqrt(max(0.05, 1 - dot(xy, xy))));
    if (!front) n = -n;
    const float3 v = normalize(u.eye.xyz - in.local);
    const float3 albedo = textured ? color.sample(s, in.uv).rgb : material.rgb;
    float2 finish = textured ? surface.sample(s, in.uv).rg : float2(material.w, metallic);
    if (material.w == -1) finish.y = 0;
    // Widen highlights where the normal turns within a pixel, so that small bevels do not sparkle.
    const float3 dx = dfdx(n), dy = dfdy(n);
    const float rough = sqrt(saturate(finish.x * finish.x + min(0.25, 0.5 * (dot(dx, dx) + dot(dy, dy)))));
    const float3 mirror = mix(float3(0.04), albedo, finish.y);

    // The sky and the ground in view, and a soft sun that stays put in the world.
    const float3 sky = u.sky.rgb, ground = u.ground.rgb;
    const float3 sun = u.sun.xyz, sunlight = u.sunlight.rgb;
    const float3 h = normalize(sun + v);
    const float nl = saturate(dot(n, sun)), nv = max(0.02, dot(n, v)), nh = saturate(dot(n, h));
    const float a = max(0.03, rough * rough), a2 = a * a;
    const float d = nh * nh * (a2 - 1) + 1, k = 0.5 * a;
    const float gloss = a2 / (4 * d * d * (nl * (1 - k) + k) * (nv * (1 - k) + k));
    const float edge = powr(1 - saturate(dot(v, h)), 5.0);
    const float3 bounce = reflect(-v, n);
    const float3 above = mix(ground, sky, smoothstep(-0.25 - rough, 0.25 + rough, bounce.y));
    const float rim = powr(1 - nv, 5.0) * (1 - rough);
    // Arms darken the body, and a bowed torso the lap.
    const float3 smooth = front ? side : -side;
    const float open = 1 - u.shade.y * selfShade(in.local, smooth, 1, 0.07, 10, u, depths);
    const float lighted = nl > 0 ? nl * (1 - u.shade.x * selfShade(in.local, smooth, 0, 0.018, 10, u, depths)) : 0;
    float3 lit = albedo * (1 - finish.y) * (mix(ground, sky, 0.5 + 0.5 * n.y) * open + sunlight * lighted)
        + (mirror + (1 - mirror) * rim * 0.3) * above * open
        + (mirror + (1 - mirror) * edge) * sunlight * min(gloss, 8.0) * lighted;
    // Like the phone's own picture: strong light in the shadows, and whites that stay below the sky.
    const float peak = max3(lit.r, lit.g, lit.b), over = max(0.0, peak - 0.4);
    lit *= (min(peak, 0.4) + over / (1 + over / 0.48)) / max(peak, 0.0001);
    // The street shades the feet and legs a little. Haze and glare lie in front of the figure.
    lit *= mix(0.72, 1.0, smoothstep(0.0, 0.45, in.local.y));
    lit = mix(lit, u.air.rgb, u.eye.w) + u.glare.rgb;
    const float seen = hasMask ? mask.sample(screen, in.position.xy * u.texel.xy).r : 1;
    return float4(lit, 1) * seen;
}
