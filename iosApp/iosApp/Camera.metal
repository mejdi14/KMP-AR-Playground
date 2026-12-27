#include <metal_stdlib>
using namespace metal;
#include "../../shaders/Scan.h"

struct CameraVertex {
    float4 position [[position]];
    float2 uv;
    float2 display;
};

vertex CameraVertex cameraVertex(uint index [[vertex_id]],
                                 constant float3x3 &displayToImage [[buffer(0)]]) {
    // One oversized triangle covers the drawable. Flip only clip-space y.
    float2 display = float2(index == 1 ? 2 : 0, index == 2 ? 2 : 0);
    float4 clip = float4(display * float2(2, -2) + float2(-1, 1), 0, 1);
    return {clip, (displayToImage * float3(display, 1)).xy, display};
}

static float3 cameraRGB(CameraVertex in, texture2d<float> luma, texture2d<float> chroma) {
    constexpr sampler image(filter::linear, address::clamp_to_edge);
    float y = luma.sample(image, in.uv).r;
    float2 cbcr = chroma.sample(image, in.uv).rg - 128.0f / 255.0f;
    // ARFrame.capturedImage uses full-range BT.601. The output is already
    // display-encoded RGB, so the drawable must not apply another sRGB curve.
    float3 rgb = y + cbcr.x * float3(0, -0.344136, 1.772)
                   + cbcr.y * float3(1.402, -0.714136, 0);
    return saturate(rgb);
}

fragment float4 cameraFragment(CameraVertex in [[stage_in]],
                               texture2d<float> luma [[texture(0)]],
                               texture2d<float> chroma [[texture(1)]],
                               constant float4 *scan [[buffer(3)]]) {
    float3 rgb = cameraRGB(in, luma, chroma);
    if (scan[0].x <= 0.) return float4(rgb, 1);
    float contrast = 0;
    if (scan[1].x > 0) {
        constexpr sampler s(filter::linear, address::clamp_to_edge);
        float2 delta = 2.5 / float2(luma.get_width(), luma.get_height());
        float y = luma.sample(s, in.uv).r;
        for (int i = 0; i < 4; i++) {
            float2 d = i < 2 ? float2(delta.x, 0) : float2(0, delta.y);
            contrast = max(contrast, abs(y - luma.sample(s, in.uv + (i % 2 ? d : -d)).r));
        }
    }
    return float4(scanColor(rgb, in.position.xy, contrast, scan), 1);
}

// A soft threshold rejects the unlit shell and plinth. The camera never enters
// this pyramid, even when a streetlight is brighter than the display.
kernel void reduceGlow(texture2d<float, access::sample> source [[texture(0)]],
                       texture2d<half, access::write> result [[texture(1)]],
                       constant uint &first [[buffer(0)]], uint2 id [[thread_position_in_grid]]) {
    if (id.x >= result.get_width() || id.y >= result.get_height()) return;
    constexpr sampler s(filter::linear, address::clamp_to_edge);
    float2 uv = (float2(id) + 0.5) / float2(result.get_width(), result.get_height());
    float2 d = 1.0 / float2(source.get_width(), source.get_height());
    float3 c = (source.sample(s, uv + d).rgb + source.sample(s, uv - d).rgb
              + source.sample(s, uv + float2(d.x, -d.y)).rgb
              + source.sample(s, uv + float2(-d.x, d.y)).rgb) * 0.25;
    if (first) {
        c *= smoothstep(0.055, 0.40, max3(c.r, c.g, c.b));
    } else {
        c = mix(c, source.sample(s, uv).rgb, 0.35);
    }
    result.write(half4(half3(c), 1), id);
}

static float3 linearCamera(float3 rgb) {
    return select(powr((rgb + 0.055) / 1.055, float3(2.4)), rgb / 12.92, rgb <= 0.04045);
}

static float3 encodeSDR(float3 v) {
    return select(1.055 * powr(v, float3(1.0 / 2.4)) - 0.055, 12.92 * v, v <= 0.0031308);
}

struct ProjectedPatch {
    float3x3 inverse;
    float4 response; // gradient toward sphere, distance gain, editor enabled
};
struct SpillLighting {
    ProjectedPatch facade;
    ProjectedPatch pavement;
    float4 tint; // w is zero if inactive, otherwise one plus spill strength
    float3x3 footprint;
};

static float3 patchResponse(float3 ndc, constant ProjectedPatch &patch) {
    if (patch.response.z == 0) return 0;
    float3 local = patch.inverse * ndc;
    if (local.z <= 0) return 0;
    float2 p = local.xy / local.z;
    // Soft rectangular boundary with rounded corners. The slope reaches
    // zero at both ends of the feather, even when two patches overlap.
    float2 q = p * p;
    float radius4 = dot(q, q);
    float weight = 1 - smoothstep(0.015, 1.0, radius4);
    float facing = clamp(0.76 + 0.32 * dot(p, patch.response.xy), 0.35, 1.0);
    float guide = patch.response.w * (1 - smoothstep(0.02, 0.12, abs(radius4 - 1)));
    return float3(weight * facing * patch.response.z, guide, weight);
}

fragment float4 opticalComposite(CameraVertex in [[stage_in]],
                                 texture2d<float> luma [[texture(0)]],
                                 texture2d<float> chroma [[texture(1)]],
                                 constant float4 *scan [[buffer(3)]],
                                 texture2d<float> building [[texture(2)]],
                                 texture2d<float> tight [[texture(3)]],
                                 texture2d<float> wide [[texture(4)]],
                                 texture2d<float> roof [[texture(5)]],
                                 constant uint &hasRoof [[buffer(2)]],
                                 constant float4 &optics [[buffer(0)]],
                                 constant SpillLighting &spill [[buffer(1)]]) {
    constexpr sampler s(filter::linear, address::clamp_to_edge);
    const float3 rgb = cameraRGB(in, luma, chroma);
    float reveal = revealMask(in.position.xy, scan);
    float3 wire = reveal < 1 ? scanColor(rgb, in.position.xy, 0, scan) : rgb;
    if (reveal == 0) return float4(wire, 1);
    const float2 texel = 1.0 / float2(building.get_width(), building.get_height());
    const float2 uv = optics.w < 0 ? in.display : in.position.xy * texel;
    const float visibility = hasRoof ? roof.read(uint2(in.position.xy)).r : 1;
    if (visibility == 0) return float4(rgb, 1);
    float4 shell = optics.w < 0 ? building.sample(s, uv) : building.read(uint2(in.position.xy));
    float3 glow = float3(0);
    if (optics.x > 0) {
        // The soft outer lobe comes from the low-resolution shell only.
        // Leave the camera out of the scatter and avoid a hard bloom boundary.
        float3 scatter = wide.sample(s, uv).rgb;
        if (optics.w > 0.0) {
            float2 d = 0.78 / float2(wide.get_width(), wide.get_height());
            float3 halo = wide.sample(s, uv + d).rgb + wide.sample(s, uv - d).rgb
                + wide.sample(s, uv + float2(d.x, -d.y)).rgb + wide.sample(s, uv + float2(-d.x, d.y)).rgb;
            scatter = mix(scatter, halo * 0.25, 0.58);
        }
        glow = mix(tight.sample(s, uv).rgb, scatter, 0.63) * (0.25 * optics.x);
    }
    float contact = 0.0;
    float2 response = float2(0.0);
    float4 marked = float4(0.0);
    if (spill.tint.w > 0.0 && shell.a == 0.0) {
        float3 ndc = float3(uv * float2(2.0, -2.0) + float2(-1.0, 1.0), 1.0);
        float3 wallLight = patchResponse(ndc, spill.facade);
        float3 ground = patchResponse(ndc, spill.pavement);
        // Weighted diffuse responses in xy, raw mirror feathers in zw.
        marked = float4(wallLight.x, ground.x, wallLight.z, ground.z);
        // Keep deep gaps and luminous windows intact. Only the user's
        // pavement region can receive a contact shadow or grazing reflection.
        float value = max(max(rgb.r, rgb.g), rgb.b);
        float receiver = smoothstep(0.026, 0.11, value) * (1.0 - smoothstep(0.38, 0.77, value));
        if (ground.x > 0.0) {
            float3 foot = spill.footprint * ndc;
            if (foot.z > 0.000001) {
                float2 local = foot.xy / foot.z;
                float radius = length(local);
                float penumbra = 1.0 - smoothstep(0.91, 1.34, radius);
                contact = penumbra * receiver * saturate(ground.x * 2.5) * (spill.tint.w - 1.0);
                float streak = 1.0 / (1.0 + 2.8 * local.x * local.x);
                ground.x *= (1.0 - 0.90 * penumbra) * (0.9 + 1.12 * streak);
            }
        }
        response.y = max(wallLight.y, ground.y);
        response.x = max(1.18 * marked.x, ground.x) * receiver;
    }
    if (shell.a == 0 && !any(glow > 0) && !any(response > 0)) return float4(mix(wire, rgb, reveal), 1);

    if (shell.a > 0) {
        // Recover straight radiance and separate the silhouette from fractional
        // roof coverage. The roof gates the entire effect once at the end.
        shell.rgb /= shell.a;
        shell.a = saturate(shell.a / visibility);
        // Normalize the kernel by coverage. Keep the opaque building edge
        // independent of brightness, including during blackout.
        if (optics.w > 0) {
            float2 d = texel * 0.75;
            float4 soft = building.sample(s, uv + d) + building.sample(s, uv - d)
                        + building.sample(s, uv + float2(-d.x, d.y))
                        + building.sample(s, uv + float2(d.x, -d.y));
            shell.rgb = mix(shell.rgb, soft.rgb / max(0.001, soft.a), 0.55);
        }
        // Low-intensity airlight, no atmospheric veil over the real image.
        float3 radiance = shell.rgb * 1.30 + float3(0.014, 0.017, 0.026) * optics.z;
        // Unit slope at the shoulder and smooth convergence to display white.
        float3 excess = max(radiance - 0.68, 0.0);
        shell.rgb = min(radiance, 0.68) + excess / (1 + excess / 0.32);
    }

    const float3 scene = linearCamera(rgb);
    // Estimate reflectance from the local camera pixel. Keep shadow detail
    // and surface grain instead of adding a constant colored veil.
    float3 surface = scene * (1.0 - 0.78 * contact);
    if (response.x > 0) {
        float gray = dot(scene, float3(0.2126, 0.7152, 0.0722));
        float3 bounce = spill.tint.rgb * response.x * 8.0 * mix(scene, float3(gray), 0.62);
        surface += (1 - scene) * bounce / (1 + bounce);
    }
    surface = mix(surface, float3(0.50, 0.86, 1.0), 0.77 * response.y);
    float3 result = mix(surface, shell.rgb, shell.a);
    // Reduce scattering at existing bright lights using remaining headroom.
    result += glow * (1 - result) * (1.0 - 0.85 * contact);
    // Fixed, zero-mean sub-code dither on the synthetic display only. No
    // temporal seed or sampled camera details can swim through the shell.
    float2 pixel = in.position.xy;
    float grain = fract(52.982 * fract(dot(pixel, float2(0.06711056, 0.00583715)))) - 0.5;
    float amount = shell.a * visibility * optics.y * (1.0 / 255.0);
    float3 encoded = encodeSDR(mix(scene, result, optics.y * visibility));
    return float4(mix(wire, saturate(encoded + grain * amount), reveal), 1);
}

// A vertical half-plane strip projects to a triangle whose third vertex is
// the vanishing point of gravity. Hardware clips homogeneous X/Y/W even when
// both corners are outside the viewport. Depth is irrelevant for this matte.
vertex float4 roofVertex(uint id [[vertex_id]], constant float4 *corners [[buffer(0)]],
                         constant float4x4 &clip [[buffer(1)]]) {
    uint i = id % 3;
    float4 point = i == 2 ? float4(0, -1, 0, 0) : corners[id / 3 + i];
    float4 p = clip * point;
    return float4(p.xy, 0.5 * p.w, p.w);
}

fragment float roofFragment() { return 0; }

struct RoofCorner {
    float4 position [[position]];
    float size [[point_size]];
    float selected;
};

vertex RoofCorner cornerVertex(uint id [[vertex_id]], constant float4 *corners [[buffer(0)]],
                               constant float4x4 &clip [[buffer(1)]], constant int &selected [[buffer(2)]]) {
    bool highlight = int(id) == selected;
    return { clip * corners[id], highlight ? 27.0f : 17.0f, highlight ? 1.0f : 0.0f };
}

fragment float4 cornerFragment(RoofCorner in [[stage_in]]) {
    return float4(mix(float3(0.28, 1, 1), float3(1, 0.63, 0.08), in.selected), 1);
}

fragment float4 landmarkFragment(float2 point [[point_coord]]) {
    float radius = length(point - 0.5);
    if (radius < 0.30 || radius > 0.49) discard_fragment();
    return radius < 0.35 || radius > 0.44 ? float4(0, 0, 0, 1) : float4(1, 0, 1, 1);
}
