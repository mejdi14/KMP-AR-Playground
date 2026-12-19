#include <metal_stdlib>
using namespace metal;

struct CameraVertex {
    float4 position [[position]];
    float2 uv;
};

vertex CameraVertex cameraVertex(uint index [[vertex_id]],
                                 constant float3x3 &displayToImage [[buffer(0)]]) {
    // One oversized triangle covers the drawable. Flip only clip-space y.
    float2 display = float2(index == 1 ? 2 : 0, index == 2 ? 2 : 0);
    float4 clip = float4(display * float2(2, -2) + float2(-1, 1), 0, 1);
    return {clip, (displayToImage * float3(display, 1)).xy};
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
                               texture2d<float> chroma [[texture(1)]]) {
    return float4(cameraRGB(in, luma, chroma), 1);
}

// A soft threshold rejects the unlit shell and plinth. The camera never enters
// this pyramid, even when a streetlight is brighter than the display.
kernel void reduceGlow(texture2d<float, access::sample> source [[texture(0)]],
                       texture2d<half, access::write> result [[texture(1)]],
                       constant uint &first [[buffer(0)]], uint2 id [[thread_position_in_grid]]) {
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

fragment float4 opticalComposite(CameraVertex in [[stage_in]],
                                 texture2d<float> luma [[texture(0)]],
                                 texture2d<float> chroma [[texture(1)]],
                                 texture2d<float> building [[texture(2)]],
                                 texture2d<float> tight [[texture(3)]],
                                 texture2d<float> wide [[texture(4)]],
                                 constant float4 &optics [[buffer(0)]]) {
    constexpr sampler s(filter::linear, address::clamp_to_edge);
    const float3 rgb = cameraRGB(in, luma, chroma);
    const float2 texel = 1.0 / float2(building.get_width(), building.get_height());
    const float2 uv = in.position.xy * texel;
    float4 shell = building.read(uint2(in.position.xy));
    float3 glow = float3(0);
    if (optics.x > 0) {
        glow = mix(tight.sample(s, uv).rgb, wide.sample(s, uv).rgb, 0.46) * (0.18 * optics.x);
    }
    if (shell.a == 0 && !any(glow > 0)) return float4(rgb, 1);

    if (shell.a > 0) {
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
        float3 radiance = shell.rgb * 1.30 + float3(0.009, 0.014, 0.025) * optics.z;
        // Unit slope at the shoulder and smooth convergence to display white.
        float3 excess = max(radiance - 0.68, 0.0);
        shell.rgb = min(radiance, 0.68) + excess / (1 + excess / 0.32);
    }

    const float3 scene = linearCamera(rgb);
    float3 result = mix(scene, shell.rgb, shell.a);
    // Reduce scattering at existing bright lights using remaining headroom.
    result += glow * (1 - result);
    return float4(encodeSDR(mix(scene, result, optics.y)), 1);
}
