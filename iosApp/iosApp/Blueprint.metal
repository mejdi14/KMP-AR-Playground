#include <metal_stdlib>
using namespace metal;

// Layouts match the lists of BlueprintFrame. Positions are display pixels from the top left.
struct BlueprintPanel {
    packed_float2 corners[4];
    float opacity[4];
};
struct BlueprintLine {
    float2 a, b;
    float4 shape; // half width, 1 for text, middle of the label
    float4 color;
};

struct BlueprintVertex {
    float4 position [[position]];
    float4 color;
    float2 local;
    float3 shape [[flat]]; // half length, half width, 1 for text
};

static float4 blueprintClip(float2 pixel, float2 size) {
    return float4(pixel / size * float2(2, -2) + float2(-1, 1), 0, 1);
}

vertex BlueprintVertex blueprintPanel(uint id [[vertex_id]], uint instance [[instance_id]],
                                      constant BlueprintPanel *panels [[buffer(0)]],
                                      constant float2 &size [[buffer(1)]]) {
    constant BlueprintPanel &panel = panels[instance];
    return {blueprintClip(panel.corners[id], size), float4(0.75, 0.87, 1, panel.opacity[id]), 0, float3(0, 0, -1)};
}

vertex BlueprintVertex blueprintLine(uint id [[vertex_id]], uint instance [[instance_id]],
                                     constant BlueprintLine *lines [[buffer(0)]],
                                     constant float2 &size [[buffer(1)]], constant uint &masked [[buffer(2)]],
                                     texture2d<float> visibility [[texture(0)]]) {
    constant BlueprintLine &line = lines[instance];
    float2 along = line.b - line.a;
    float reach = length(along);
    along = reach > 0.0001 ? along / reach : float2(1, 0);
    float3 shape = float3(reach / 2, line.shape.xy);
    float2 local = (float2(id & 1, id >> 1) * 2 - 1) * float2(shape.x + shape.y + 1, shape.y + 1);
    float2 pixel = (line.a + line.b) / 2 + along * local.x + float2(-along.y, along.x) * local.y;
    float4 color = line.color;
    // Half a number would read as another number. Show a label whole or not at all.
    if (masked && shape.z > 0) color.a *= step(0.5, visibility.read(uint2(clamp(line.shape.zw, 0, size - 1))).r);
    return {blueprintClip(pixel, size), color, local, shape};
}

// Walls, curtains and people hide the drawing as they hide the sphere.
fragment float4 blueprintFragment(BlueprintVertex in [[stage_in]], texture2d<float> visibility [[texture(0)]],
                                  constant uint &masked [[buffer(0)]]) {
    float alpha = in.color.a;
    if (in.shape.z >= 0) {
        float2 over = abs(in.local) - float2(in.shape.x, 0);
        // Joined segments meet without overlapping. Text strokes have round ends.
        float edge = in.shape.z > 0 ? length(max(over, 0)) - in.shape.y : over.y - in.shape.y;
        alpha *= saturate(0.5 - edge);
        if (in.shape.z == 0) alpha *= saturate(0.5 - over.x);
    }
    if (masked && in.shape.z <= 0) alpha *= visibility.read(uint2(in.position.xy)).r;
    return float4(in.color.rgb * alpha, alpha);
}
