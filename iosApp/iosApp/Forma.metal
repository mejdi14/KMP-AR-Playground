#include <metal_stdlib>
using namespace metal;

static float3 formaLinear(float3 rgb) {
    return select(pow((rgb + 0.055f) / 1.055f, float3(2.4f)), rgb / 12.92f, rgb <= 0.04045f);
}

struct FormaPreview {
    float4 position [[position]];
    float2 uv;
};

vertex FormaPreview formaPreview(uint index [[vertex_id]], constant float2 &crop [[buffer(0)]],
                                 constant int &rotation [[buffer(1)]]) {
    float2 screen = float2(index == 1 ? 2 : 0, index == 2 ? 2 : 0);
    float2 uv = (screen - 0.5f) * crop + 0.5f;
    // Undo the clockwise sensor-to-display rotation after undoing aspect fill.
    switch (rotation) {
        case 90:  uv = float2(uv.y, 1 - uv.x); break;
        case 180: uv = 1 - uv; break;
        case 270: uv = float2(1 - uv.y, uv.x); break;
    }
    return {float4(screen * float2(2, -2) + float2(-1, 1), 0, 1), uv};
}

static float3 formaCameraLinear(float3 rgb, bool rec709Transfer, bool p3Primaries) {
    float3 linear = rec709Transfer
        ? select(pow((rgb + 0.099f) / 1.099f, float3(1.0f / 0.45f)), rgb / 4.5f, rgb < 0.081f)
        : formaLinear(rgb);
    if (p3Primaries) {
        // P3 D65 to sRGB, both in linear light. Metal matrices are column-major.
        const float3x3 p3ToSRGB(float3(1.224940f, -0.042057f, -0.019638f),
                                float3(-0.224940f, 1.042057f, -0.078636f),
                                float3(0, 0, 1.098274f));
        linear = saturate(p3ToSRGB * linear);
    }
    return linear;
}

fragment float4 formaCamera(FormaPreview in [[stage_in]], texture2d<float> luma [[texture(0)]],
                            texture2d<float> chroma [[texture(1)]], constant float4 &coefficients [[buffer(0)]],
                            constant uint2 &colorFlags [[buffer(1)]]) {
    constexpr sampler image(filter::linear, address::clamp_to_edge);
    float y = luma.sample(image, in.uv).r;
    float2 cbcr = chroma.sample(image, in.uv).rg - 128.0f / 255.0f;
    float3 rgb = y + cbcr.x * float3(0, coefficients.y, coefficients.w)
                   + cbcr.y * float3(coefficients.x, coefficients.z, 0);
    // The target encodes sRGB after lighting and shadow blending.
    return float4(formaCameraLinear(saturate(rgb), colorFlags.x != 0, colorFlags.y != 0), 1);
}

struct FormaTransforms {
    float4x4 projection;
    float4x4 board;
    float4x4 model;
};

vertex FormaPreview formaShadow(uint index [[vertex_id]], constant FormaTransforms &t [[buffer(1)]],
                                constant float &side [[buffer(2)]]) {
    float2 xy = float2(index & 1, index >> 1) - 0.5f;
    return {t.projection * t.board * float4(xy.x * side, 0, xy.y * side, 1), xy * 2};
}

fragment float4 formaContact(FormaPreview in [[stage_in]]) {
    float radius = length(in.uv);
    float opacity = 0.68f * (1 - smoothstep(0.0f, 1.0f, radius));
    return float4(0.011f, 0.005f, 0.002f, opacity);
}

struct FormaVertex {
    float3 position [[attribute(0)]];
    float3 normal [[attribute(1)]];
    float4 baseRoughness [[attribute(2)]];
    float4 emissionMetal [[attribute(3)]];
};

struct FormaSurface {
    float4 position [[position]];
    float3 normal;
    float3 toEye;
    float4 baseRoughness;
    float4 emissionMetal;
};

vertex FormaSurface formaModel(FormaVertex in [[stage_in]], constant FormaTransforms &t [[buffer(1)]]) {
    float4 p = t.model * float4(in.position, 1);
    // Keep lights, normals and eye vectors in the product's local studio frame.
    float3x3 rotation(t.board[0].xyz, t.board[1].xyz, t.board[2].xyz);
    return {t.projection * p, in.normal, transpose(rotation) * -p.xyz,
            float4(formaLinear(in.baseRoughness.rgb), in.baseRoughness.a), in.emissionMetal};
}

// GGX with Schlick Fresnel and a finite highlight width for the two softboxes.
static float3 formaLight(float3 n, float3 v, float3 l, float3 diffuse, float3 f0, float roughness) {
    float3 h = normalize(v + l);
    float nl = saturate(dot(n, l));
    float nv = max(dot(n, v), 0.001f);
    float nh = saturate(dot(n, h));
    float a = roughness * roughness + 0.075f;
    float a2 = a * a;
    float d = nh * nh * (a2 - 1) + 1;
    float distribution = a2 / (M_PI_F * d * d);
    float k = (roughness + 1) * (roughness + 1) / 8;
    float visibility = 0.25f / (mix(nl, 1.0f, k) * mix(nv, 1.0f, k));
    float3 fresnel = mix(f0, float3(1), pow(1 - saturate(dot(v, h)), 5.0f));
    return nl * ((1 - fresnel) * diffuse / M_PI_F + fresnel * distribution * visibility);
}

fragment float4 formaFinish(FormaSurface in [[stage_in]]) {
    float3 n = normalize(in.normal);
    float3 v = normalize(in.toEye);
    float roughness = in.baseRoughness.a;
    float metal = in.emissionMetal.a;
    float3 base = in.baseRoughness.rgb;
    float3 diffuse = base * (1 - metal);
    float3 f0 = mix(float3(0.04f), base, metal);
    float3 sky = mix(float3(0.65f, 0.43f, 0.38f), float3(1, 0.94f, 0.86f), 0.5f + 0.5f * n.y);
    float3 light = sky * (0.48f * diffuse + 0.24f * f0);
    light += float3(2.45f, 2.16f, 1.85f) *
        formaLight(n, v, normalize(float3(3.6f, 4.5f, 1.8f)), diffuse, f0, roughness);
    light += float3(1.65f, 1.36f, 1.15f) *
        formaLight(n, v, normalize(float3(-2, 2, -3)), diffuse, f0, roughness);
    float3 color = light + in.emissionMetal.rgb;
    float3 highlight = max(color - 0.8f, 0.0f);
    return float4(min(color, 0.8f) + highlight / (1 + 5 * highlight), 1);
}
