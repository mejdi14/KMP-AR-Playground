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

static float4 formaToneMap(float3 color) {
    float3 highlight = max(color - 0.8f, 0.0f);
    return float4(min(color, 0.8f) + highlight / (1 + 5 * highlight), 1);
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
    return formaToneMap(light + in.emissionMetal.rgb);
}

// Keep the diorama in its original Y-up units for animation, ray lengths and material effects.
constant float islandScale = 0.08463884f;
constant float3 islandOffset = float3(0.02854079f, 0.25307013f, 0.00355953f);
constant float tankHalf = 4.496f;
constant float tankBottom = -2.99f;
constant float3 islandSun = float3(0.17724483f, 0.81915212f, 0.54550350f);
constant float islandExposure = 1.35f;

struct IslandSurface {
    float4 position [[position]];
    float3 normal;
    float3 toEye;
    float4 baseRoughness;
    float4 emissionMetal;
    float3 raw;
};

static float4 islandCamera(float3 raw, constant FormaTransforms &t) {
    return t.model * float4(raw * islandScale + islandOffset, 1);
}

static float3 islandEye(float4 camera, constant FormaTransforms &t) {
    float3x3 rotation(t.board[0].xyz, t.board[1].xyz, t.board[2].xyz);
    return transpose(rotation) * -camera.xyz / (length(t.model[0].xyz) * islandScale);
}

vertex IslandSurface formaIsland(FormaVertex in [[stage_in]], constant FormaTransforms &t [[buffer(1)]],
                                  constant float4x4 &pose [[buffer(3)]]) {
    float3 raw = (pose * float4(in.position, 1)).xyz;
    float4 camera = islandCamera(raw, t);
    float3 normal = (pose * float4(in.normal, 0)).xyz;
    return {t.projection * camera, normal, islandEye(camera, t),
            float4(formaLinear(in.baseRoughness.rgb), in.baseRoughness.a), in.emissionMetal, raw};
}

static float3 islandLighting(IslandSurface in) {
    float3 n = normalize(in.normal);
    float3 base = in.baseRoughness.rgb;
    float3 ambient = mix(float3(0.102f, 0.133f, 0.061f), float3(0.584f, 0.738f, 0.815f), n.y * 0.5f + 0.5f);
    float3 diffuse = base * (1 - in.emissionMetal.a);
    float3 f0 = mix(float3(0.04f), base, in.emissionMetal.a);
    float3 direct = formaLight(n, normalize(in.toEye), islandSun, diffuse, f0, in.baseRoughness.a);
    return ambient * base * (1.5f / M_PI_F) + 3.8f * float3(1, 0.799f, 0.578f) * direct + in.emissionMetal.rgb;
}

fragment float4 formaBoat(IslandSurface in [[stage_in]]) {
    return formaToneMap(islandExposure * islandLighting(in));
}

static float islandCaustic(float2 uv, float time) {
    float2 p = fract(uv * (1.9f / (2 * M_PI_F))) * (2 * M_PI_F) - 250;
    float2 i = p;
    float c = 1;
    for (int n = 1; n <= 4; ++n) {
        float t = time * (1 - 3.5f / n);
        i = p + float2(cos(t - i.x) + sin(t + i.y), sin(t - i.y) + cos(t + i.x));
        float2 ripple = float2(sin(i.x + t), cos(i.y + t));
        c += 1 / length(p * 0.005f / max(abs(ripple), 1e-5f));
    }
    return min(pow(abs(1.17f - pow(c * 0.25f, 1.4f)), 8.0f), 1.5f);
}

// Intersect the ray from a submerged fragment to the camera with the three facing tank planes.
static float islandWaterPath(float3 p, float3 toEye) {
    float3 lo = float3(-tankHalf, tankBottom, -tankHalf);
    float3 hi = float3(tankHalf, 0, tankHalf);
    float3 distance = select(p - lo, hi - p, toEye > 0);
    float3 fraction = select(float3(1), distance / max(abs(toEye), 1e-6f), abs(toEye) > 1e-6f);
    return length(toEye) * saturate(min3(fraction.x, fraction.y, fraction.z));
}

fragment float4 formaTerrain(IslandSurface in [[stage_in]], constant float &seconds [[buffer(2)]]) {
    float3 p = in.raw;
    if (p.y > 0.05f || max(abs(p.x), abs(p.z)) > tankHalf + 0.02f) {
        return formaToneMap(islandExposure * islandLighting(in));
    }
    float depth = max(-p.y, 0.0f);
    float under = 1 - smoothstep(-0.1f, 0.015f, p.y);
    if (under > 0) {
        float facing = 0.25f + 0.75f * smoothstep(-0.2f, 0.9f, normalize(in.normal).y);
        float caustic = islandCaustic(p.xz, seconds * 0.55f) * under * facing;
        in.baseRoughness.rgb *= 1 + 1.7f * caustic * exp(-depth * 0.22f);
    }
    float band = 1 - smoothstep(0.0f, 0.05f, abs(p.y + 0.004f));
    if (band > 0) {
        float foam = 0.5f + 0.5f * sin(p.x * 17 + seconds * 1.3f) * sin(p.z * 15 - seconds * 1.1f);
        in.baseRoughness.rgb = mix(in.baseRoughness.rgb, float3(0.9f, 0.94f, 0.92f),
                                   band * smoothstep(0.3f, 0.9f, foam) * 0.6f);
    }
    float3 light = islandLighting(in);
    float path = islandWaterPath(p, in.toEye);
    float3 transmission = exp(-float3(0.62f, 0.105f, 0.15f) * (depth * 0.9f + path));
    float3 scatter = float3(0.006f, 0.17f, 0.145f) * (1 - exp(-path * 0.3f));
    return formaToneMap(islandExposure * mix(light, light * transmission + scatter, under));
}

static float islandWave(float2 p, float t) {
    // Use the same pinned height for the position and both normal samples.
    float edge = tankHalf - max(abs(p.x), abs(p.y));
    float h = 0.0045f * sin(dot(p, float2(0.83f, 0.55f)) * 3.1f + t * 1.4f + sin(p.y * 0.9f + t * 0.3f))
         + 0.0040f * sin(dot(p, float2(-0.47f, 0.88f)) * 4.3f + t * 1.9f + sin(p.x * 1.1f - t * 0.4f))
         + 0.0030f * sin(dot(p, float2(0.62f, -0.78f)) * 6.7f + t * 2.6f)
         + 0.0022f * sin(dot(p, float2(-0.95f, -0.31f)) * 9.4f + t * 3.3f)
         + 0.0016f * sin(dot(p, float2(0.21f, 0.98f)) * 13.1f + t * 4.1f);
    return h * smoothstep(0.0f, 0.08f, edge);
}

struct IslandWave {
    float4 position [[position]];
    float3 normal;
    float3 toEye;
    float3 boatLocal;
    float2 xz;
};

vertex IslandWave formaWaves(FormaVertex in [[stage_in]], constant FormaTransforms &t [[buffer(1)]],
                             constant float &seconds [[buffer(2)]], constant float4x4 &boat [[buffer(3)]]) {
    // The source plane rotates -90 degrees around X. Its local Y points along -Z.
    float2 p = float2(in.position.x, -in.position.z);
    float h = islandWave(p, seconds);
    float hx = islandWave(p + float2(0.02f, 0), seconds);
    float hy = islandWave(p + float2(0, 0.02f), seconds);
    float3 normal = normalize(float3(h - hx, 0.02f, hy - h));
    float3 raw = in.position + float3(0, h, 0);
    float4 camera = islandCamera(raw, t);
    float3x3 rotation(boat[0].xyz, boat[1].xyz, boat[2].xyz);
    float3 local = transpose(rotation) * (raw - boat[3].xyz);
    return {t.projection * camera, normal, islandEye(camera, t), local, raw.xz};
}

// Gunwale half-widths at the 24 evenly spaced cross sections of Boat_Hull in static.bin.
constant float hullWidths[] = {
    0, 0.255f, 0.333f, 0.382f, 0.415f, 0.438f, 0.455f, 0.467f, 0.477f, 0.485f, 0.493f, 0.500f,
    0.460f, 0.457f, 0.451f, 0.441f, 0.427f, 0.408f, 0.382f, 0.350f, 0.309f, 0.255f, 0.180f, 0
};

static bool islandInsideBoat(float3 p) {
    if (abs(p.x) >= 1.25f || abs(p.z) > 0.5f) return false;
    float x = p.x / 1.25f;
    float section = (x + 1) * 11.5f;
    int i = min(int(section), 22);
    float width = mix(hullWidths[i], hullWidths[i + 1], section - i);
    // Fit the tapered ribs between the outer and inner skins at the moving waterline.
    float bow = max(x, 0.0f);
    float low = 0.035f + 0.024f * x * x + 0.038f * bow * bow;
    float mid = 0.098f + 0.035f * x * x + 0.032f * bow * bow;
    float high = 0.199f + 0.0525f * x * x + 0.0225f * bow * bow;
    float y = p.y - 0.015f;
    float taper = y < mid ? mix(0.50f, 0.766f, saturate((y - low) / (mid - low)))
                          : mix(0.766f, 0.94f, saturate((y - mid) / (high - mid)));
    return abs(p.z) < (width - 0.015f) * taper;
}

// A narrow antialiased edge in screen pixels, independent of placement scale.
static float islandRim(float2 distances) {
    float2 pixels = distances / max(fwidth(distances), 1e-5f);
    return 1 - smoothstep(0.0f, 1.35f, min(pixels.x, pixels.y));
}

static float4 islandWithRim(float3 color, float alpha, float rim) {
    float edge = 0.55f * rim;
    float opacity = mix(alpha, 1.0f, edge);
    float3 light = mix(color * alpha, formaLinear(float3(216, 251, 243) / 255), edge);
    return float4(light / opacity, opacity);
}

fragment float4 formaWater(IslandWave in [[stage_in]]) {
    float rim = islandRim(tankHalf - abs(in.xz));
    if (islandInsideBoat(in.boatLocal)) discard_fragment();
    float3 n = normalize(in.normal);
    float3 v = normalize(in.toEye);
    float fresnel = 0.02f + 0.98f * pow(1 - saturate(dot(n, v)), 5.0f);
    float3 reflected = reflect(-v, n);
    float3 sky = 1.1f * mix(float3(0.62f, 0.74f, 0.82f), float3(0.20f, 0.38f, 0.64f),
                            smoothstep(0.0f, 0.75f, reflected.y));
    float sun = saturate(dot(reflected, islandSun));
    float glint = pow(sun, 900.0f) * 6 + pow(sun, 70.0f) * 0.12f;
    float3 light = sky * fresnel + float3(1, 0.94f, 0.82f) * glint + float3(0.02f, 0.2f, 0.18f) * 0.06f;
    float alpha = saturate(fresnel + glint + 0.06f);
    return islandWithRim(formaToneMap(islandExposure * light / alpha).rgb, alpha, rim);
}

vertex FormaPreview formaWall(FormaVertex in [[stage_in]], constant FormaTransforms &t [[buffer(1)]]) {
    float along = abs(in.normal.x) > 0.5f ? in.position.z : in.position.x;
    return {t.projection * islandCamera(in.position, t), float2(along, in.position.y)};
}

fragment float4 formaGlass(FormaPreview in [[stage_in]]) {
    float rim = islandRim(float2(tankHalf - abs(in.uv.x), min(-in.uv.y, in.uv.y - tankBottom)));
    return islandWithRim(formaLinear(float3(191, 240, 230) / 255), 0.06f, rim);
}
