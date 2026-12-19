#include <metal_stdlib>
using namespace metal;

struct SphereVertex {
    float4 position [[position]];
    float3 normal;
};

vertex SphereVertex sphereVertex(uint index [[vertex_id]],
                                const device float3 *vertices [[buffer(0)]],
                                constant float4x4 &clip [[buffer(1)]]) {
    const float3 point = vertices[index];
    return { clip * float4(point, 1), point };
}

fragment float4 sphereFragment(SphereVertex in [[stage_in]], constant float &visibility [[buffer(0)]]) {
    const float3 light = normalize(float3(-0.4, 0.8, 0.5));
    const float value = 0.25 + 0.55 * saturate(dot(normalize(in.normal), light));
    return float4(float3(value), visibility);
}
