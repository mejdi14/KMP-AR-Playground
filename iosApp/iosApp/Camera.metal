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

fragment float4 cameraFragment(CameraVertex in [[stage_in]],
                               texture2d<float> luma [[texture(0)]],
                               texture2d<float> chroma [[texture(1)]]) {
    constexpr sampler image(filter::linear, address::clamp_to_edge);
    float y = luma.sample(image, in.uv).r;
    float2 cbcr = chroma.sample(image, in.uv).rg - 128.0f / 255.0f;
    // ARFrame.capturedImage uses full-range BT.601. The output is already
    // display-encoded RGB, so the drawable must not apply another sRGB curve.
    float3 rgb = y + cbcr.x * float3(0, -0.344136, 1.772)
                   + cbcr.y * float3(1.402, -0.714136, 0);
    return float4(rgb, 1);
}
