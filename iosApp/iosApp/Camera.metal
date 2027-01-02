#include <metal_stdlib>
using namespace metal;
#include "../../shaders/Scan.h"
#include "../../shaders/StreetLight.h"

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
    return float4(scanColor(rgb, scan), 1);
}

// Build the glow in small steps, so no level is ever enlarged by more than two.
// The camera never enters it, even when a streetlight is brighter than the display.
constexpr sampler glowSampler(filter::linear, address::clamp_to_edge);

// The rendered building to a quarter of its size. Four 2 x 2 reads along each axis weigh
// every source pixel equally, wherever it falls in a cell, so moving never changes the total.
kernel void startGlow(texture2d<float> source [[texture(0)]],
                      texture2d<half, access::write> result [[texture(1)]],
                      uint2 id [[thread_position_in_grid]]) {
    if (id.x >= result.get_width() || id.y >= result.get_height()) return;
    float2 uv = (float2(id) + 0.5) / float2(result.get_width(), result.get_height());
    float2 d = 1.0 / float2(source.get_width(), source.get_height());
    float3 sum = 0;
    float covered = 0, weights = 0;
    for (int y = 0; y < 4; y++) {
        for (int x = 0; x < 4; x++) {
            float4 c = source.sample(glowSampler, uv + d * float2(2 * x - 3, 2 * y - 3));
            float coverage = c.a * (x % 3 ? 0.375 : 0.125) * (y % 3 ? 0.375 : 0.125);
            if (coverage == 0) continue;
            float3 light = c.rgb / c.a;
            float peak = max3(light.r, light.g, light.b);
            // A lone bright pixel counts for less than its neighbors, so it cannot flicker.
            float weight = coverage / (1 + peak);
            // The unlit shell and plinth must not shine. Judge the material by itself.
            // Including its coverage would eat into the silhouette as it moves.
            sum += light * weight * smoothstep(0.015, 0.06, peak);
            covered += coverage;
            weights += weight;
        }
    }
    result.write(half4(half3(weights > 0 ? sum * covered / weights : 0), 1), id);
}

// Half the size with the 13 reads of Call of Duty: Advanced Warfare. Five overlapping
// boxes, the central one worth half.
kernel void shrinkGlow(texture2d<float> source [[texture(0)]],
                       texture2d<half, access::write> result [[texture(1)]],
                       uint2 id [[thread_position_in_grid]]) {
    if (id.x >= result.get_width() || id.y >= result.get_height()) return;
    float2 uv = (float2(id) + 0.5) / float2(result.get_width(), result.get_height());
    float2 d = 1.0 / float2(source.get_width(), source.get_height());
    float3 sum = 0.125 * source.sample(glowSampler, uv).rgb;
    for (int i = 0; i < 4; i++) {
        float2 corner = float2(i & 1 ? 1 : -1, i & 2 ? 1 : -1);
        float2 side = i & 1 ? float2(corner.y, 0) : float2(0, corner.y);
        sum += 0.125 * source.sample(glowSampler, uv + d * corner).rgb
             + 0.03125 * source.sample(glowSampler, uv + 2 * d * corner).rgb
             + 0.0625 * source.sample(glowSampler, uv + 2 * d * side).rgb;
    }
    result.write(half4(half3(sum), 1), id);
}

// Twice the size through a 3 x 3 tent, added to the level of that size.
kernel void growGlow(texture2d<float> source [[texture(0)]],
                     texture2d<half, access::write> result [[texture(1)]],
                     texture2d<float> level [[texture(2)]],
                     constant float2 &weight [[buffer(0)]],
                     uint2 id [[thread_position_in_grid]]) {
    if (id.x >= result.get_width() || id.y >= result.get_height()) return;
    float2 uv = (float2(id) + 0.5) / float2(result.get_width(), result.get_height());
    float2 d = 1.0 / float2(source.get_width(), source.get_height());
    float3 sum = 0;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            sum += source.sample(glowSampler, uv + d * float2(x, y)).rgb * (x ? 1 : 2) * (y ? 1 : 2);
        }
    }
    result.write(half4(half3(level.read(id).rgb * weight.x + sum * (weight.y / 16)), 1), id);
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
    float4 eye; // camera relative to the center in unturned radii, nighttime strength
    float4 showInfo; // Spill times power, cosine and sine of the turn, current map ready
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

// The shadow of the placed object. ShadowPass draws it once per pose, away from the camera.
struct ShadowPoint {
    packed_float3 position; // in standing heights, the ground at zero
    uchar4 bones; // two indices and the share of the second
};

static float3 shadowPoint(const device ShadowPoint &v, constant float4x4 *pose) {
    const float4 at = float4(v.position, 1);
    return mix((pose[v.bones.x] * at).xyz, (pose[v.bones.y] * at).xyz, v.bones.z / 255.0);
}

struct GroundShadowVertex {
    float4 position [[position]];
    float2 hidden [[flat]];
};

// Slide every point down one ray of light onto the ground. Later rays pass nearer and add up.
vertex GroundShadowVertex groundShadowVertex(uint index [[vertex_id]], uint ray [[instance_id]],
                                             const device ShadowPoint *points [[buffer(0)]],
                                             constant float4 *rays [[buffer(1)]], constant float4x4 *pose [[buffer(2)]],
                                             constant float2 &shape [[buffer(3)]]) {
    const float3 at = shadowPoint(points[index], pose);
    const float2 ground = (at.xz + rays[ray].xy * max(at.y, 0.0)) * shape.x;
    return {float4(ground.x, -ground.y, 1 - (ray + 1) * shape.y, 1), rays[ray].zw};
}

fragment float2 groundShadowFragment(GroundShadowVertex in [[stage_in]]) { return in.hidden; }

vertex float4 shadowDepthVertex(uint index [[vertex_id]], const device ShadowPoint *points [[buffer(0)]],
                                constant float4x4 &light [[buffer(1)]], constant float4x4 *pose [[buffer(2)]]) {
    const float3 at = (light * float4(shadowPoint(points[index], pose), 1)).xyz;
    return float4(at.xy * float2(2, -2) + float2(-1, 1), at.z, 1);
}

struct GroundShadow {
    float3x3 map; // screen to the ground map, all zero without a shadow
    float4 strength; // contact, cast, daylight
};

// The share of light the object takes from the level ground it stands on.
static float groundShade(float2 uv, float2 texel, float3 rgb, texture2d<float> ground, constant GroundShadow &shadow) {
    const float3 foot = shadow.map * float3(uv * float2(2, -2) + float2(-1, 1), 1);
    if (foot.z <= 0.000001) return 0;
    const float2 at = foot.xy / foot.z;
    const float away = length(at);
    if (away >= 1) return 0;
    constexpr sampler s(filter::linear, mip_filter::linear, address::clamp_to_zero, max_anisotropy(8));
    // A grazing view squeezes the map. Solve for its size on screen, since neighbors may have left early.
    const float2 dx = (shadow.map[0].xy - at * shadow.map[0].z) * texel.x / foot.z;
    const float2 dy = (shadow.map[1].xy - at * shadow.map[1].z) * texel.y / foot.z;
    // Away from the feet the single rays would show, so use a blurred copy there.
    const float2 fine = ground.sample(s, at * 0.5 + 0.5, gradient2d(dx, dy)).rg;
    const float2 soft = ground.sample(s, at * 0.5 + 0.5, gradient2d(dx, dy), min_lod_clamp(3.5)).rg;
    const float2 hidden = mix(soft, fine, smoothstep(0.25, 0.6, soft.r));
    // The far end of a cast shadow would climb whatever stands there. Let it go before that.
    const float cast = shadow.strength.y * hidden.g * (1 - smoothstep(0.18, 0.85, away));
    const float open = powr(1 - 0.96 * saturate(hidden.r) * (1 - smoothstep(0.6, 1.0, away)), shadow.strength.x);
    // At dusk, windows and street lights shine by themselves.
    const float shines = smoothstep(0.38, 0.77, max3(rgb.r, rgb.g, rgb.b)) * (1 - shadow.strength.z);
    return (1 - open * (1 - saturate(cast))) * (1 - shines);
}

// One cell counts as outside only if its neighbors are too, so window frames and fingers stay out.
kernel void outsideGrid(texture2d<float> visibility [[texture(0)]], device uint *cells [[buffer(0)]],
                        uint2 id [[thread_position_in_grid]]) {
    constexpr sampler s(filter::linear, address::clamp_to_edge);
    const uint2 size = uint2(36, 78); // OutsideView
    if (any(id >= size)) return;
    float least = 1;
    for (int i = 0; i < 25; i++) {
        const float2 at = float2(id) + 0.5 + 0.6 * float2(i % 5 - 2, i / 5 - 2);
        least = min(least, visibility.sample(s, at / float2(size)).r);
    }
    cells[id.y * size.x + id.x] = uint(least * 255);
}

// Camera noise as a tile of one camera pixel per cell. Its average is 0 and its deviation 1, stored as a
// quarter of that. CameraGrain moves it for each camera image.
constant uint grainSide = 512;

static uint3 grainHash(uint3 v) {
    v = v * 1664525u + 1013904223u;
    v += v.yzx * v.zxy;
    v ^= v >> 16u;
    return v + v.yzx * v.zxy;
}

// Neighbors share about 0.4 of their noise, as measured in flat parts of recorded images.
static float ownGrain(uint2 id) {
    float sum = 0;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            const uint2 at = uint2(int2(id) + int2(x, y)) % grainSide;
            const float3 u = (float3(grainHash(uint3(at, 0)) >> 8) + 0.5) / 16777216.0;
            sum += sqrt(-2 * log(u.x)) * cos(2 * M_PI_F * u.y) * (x ? 0.22 : 1) * (y ? 0.22 : 1);
        }
    }
    return sum / 1.0968;
}

kernel void makeGrain(texture2d<float, access::write> tile [[texture(0)]], uint2 id [[thread_position_in_grid]]) {
    if (any(id >= grainSide)) return;
    tile.write(ownGrain(id) / 4, id);
}

// ARKit does not say how its noise is stored. Find the average and the deviation of the slice in use.
kernel void measureGrain(texture3d<float, access::read> source [[texture(0)]], constant uint &slice [[buffer(0)]],
                         device float2 *level [[buffer(1)]]) {
    const uint2 size = uint2(source.get_width(), source.get_height());
    float sum = 0, square = 0;
    for (uint i = 0; i < 4096; i++) {
        const uint2 at = uint2(i % 64, i / 64) * max(size / 64, 1u) % size;
        const float v = dot(source.read(uint3(at, slice)).rgb, 1);
        sum += v;
        square += v * v;
    }
    sum /= 4096;
    *level = float2(sum, sqrt(max(square / 4096 - sum * sum, 0.0)));
}

kernel void copyGrain(texture2d<float, access::write> tile [[texture(0)]],
                      texture3d<float, access::read> source [[texture(1)]], constant uint &slice [[buffer(0)]],
                      device const float2 *level [[buffer(1)]], uint2 id [[thread_position_in_grid]]) {
    if (any(id >= grainSide)) return;
    float noise;
    if (level->y > 0.001) {
        const uint2 size = uint2(source.get_width(), source.get_height());
        const float a = dot(source.read(uint3(id % size, slice)).rgb, 1);
        const float b = dot(source.read(uint3((id + size / 2 + uint2(7, 3)) % size, slice)).rgb, 1);
        // A slowly turning mix of two places keeps the strength and hides that the source repeats.
        const float2 at = float2(id) * (2 * M_PI_F / grainSide);
        const float turn = 2.6 * sin(at.x + 2 * at.y) + 2.1 * cos(2 * at.x - at.y);
        noise = clamp(dot(float2(a, b) - level->x, float2(cos(turn), sin(turn))) / level->y, -4.0, 4.0);
    } else {
        noise = ownGrain(id);
    }
    tile.write(noise / 4, id);
}

struct CameraLook {
    float4 noise[2]; // deviation at eight tones, dark to bright
    float4 grain; // place in the tile: offset, and tiles per image
    float4 lens; // how far the lens spreads light in HDR texture coordinates, dither shift
};

static float cameraNoise(float tone, constant CameraLook &look) {
    const float at = clamp(tone * 8 - 0.5, 0.0, 7.0);
    const uint i = min(uint(at), 6u);
    return mix(look.noise[i / 4][i % 4], look.noise[(i + 1) / 4][(i + 1) % 4], at - i);
}

// Compiled apart, so that the sphere's own arithmetic stays exactly as it was.
constant bool compositesFigure [[function_constant(0)]];

fragment float4 opticalComposite(CameraVertex in [[stage_in]],
                                 texture2d<float> luma [[texture(0)]],
                                 texture2d<float> chroma [[texture(1)]],
                                 constant float4 *scan [[buffer(3)]],
                                 texture2d<float> building [[texture(2)]],
                                 texture2d<float> halo [[texture(3)]],
                                 texture2d<float> ground [[texture(4)]],
                                 texture2d<float> roof [[texture(5)]],
                                 texture2d<float> grainTile [[texture(6)]],
                                 texture2d<float> showMap [[texture(7)]],
                                 texture2d<float> secondGround [[texture(8)]],
                                 texture2d<float> thirdGround [[texture(9)]],
                                 constant CameraLook &look [[buffer(5)]],
                                 constant uint &hasRoof [[buffer(2)]],
                                 constant GroundShadow *shadows [[buffer(4)]],
                                 constant float4 &optics [[buffer(0)]],
                                 constant SpillLighting &spill [[buffer(1)]],
                                 constant float4 *street [[buffer(6)]]) {
    constexpr sampler s(filter::linear, address::clamp_to_edge);
    constexpr sampler tiled(filter::linear, address::repeat);
    const float3 original = cameraRGB(in, luma, chroma);
    const float3 rgb = scanColor(original, scan);
    float reveal = revealMask(in.position.xy, scan);
    if (reveal == 0) return float4(rgb, 1);
    const float2 texel = 1.0 / float2(building.get_width(), building.get_height());
    const float2 uv = optics.w < 0 || optics.w > 1.5 ? in.display : in.position.xy * texel;
    const float visibility = hasRoof ? roof.read(uint2(in.position.xy)).r : 1;
    if (visibility == 0) return float4(rgb, 1);
    // As soft as the camera's lens and its enlarged image. Premultiplied samples keep the outline free of fringes.
    const float2 d = look.lens.xy, e = float2(-d.x, d.y);
    float4 shell = 0.25 * (building.sample(s, uv + d) + building.sample(s, uv - d)
                         + building.sample(s, uv + e) + building.sample(s, uv - e));
    float3 glow = float3(0);
    if (optics.x > 0) {
        // The scatter comes from the rendered building only. The camera stays out of it.
        glow = halo.sample(s, uv).rgb * (0.25 * optics.x);
    }
    float contact = 0.0;
    float2 response = float2(0.0);
    float4 marked = float4(0.0);
    const float3 ndc = float3(uv * float2(2.0, -2.0) + float2(-1.0, 1.0), 1.0);
    const bool mapReady = spill.showInfo.w > 0;
    const bool streetLit = spill.eye.w > 0 && shell.a == 0 &&
                           optics.y > 0 && (mapReady || any(spill.tint.rgb > 0));
    if (spill.tint.w > 0.0 && shell.a == 0.0 && (spill.facade.response.z > 0 || spill.pavement.response.z > 0)) {
        float3 wallLight = patchResponse(ndc, spill.facade);
        float3 road = patchResponse(ndc, spill.pavement);
        // Weighted diffuse responses in xy, raw mirror feathers in zw.
        marked = float4(wallLight.x, road.x, wallLight.z, road.z);
        float value = max(max(rgb.r, rgb.g), rgb.b);
        float receiver = smoothstep(0.026, 0.11, value) * (1.0 - smoothstep(0.38, 0.77, value));
        if (road.x > 0.0) {
            float3 foot = spill.footprint * ndc;
            if (foot.z > 0.000001) {
                float2 local = foot.xy / foot.z;
                float radius = length(local);
                float penumbra = 1.0 - smoothstep(0.91, 1.34, radius);
                contact = penumbra * receiver * saturate(road.x * 2.5) * (spill.tint.w - 1.0);
                if (!mapReady) {
                    float streak = 1.0 / (1.0 + 2.8 * local.x * local.x);
                    road.x *= (1.0 - 0.90 * penumbra) * (0.9 + 1.12 * streak);
                }
            }
        }
        response.y = max(wallLight.y, road.y);
        if (!mapReady) response.x = max(1.18 * wallLight.x, road.x) * receiver;
    }
    // The pavement region already darkens the foot of a lit sphere. Never darken it twice.
    float shade = 0;
    if (shell.a < 1) {
        shade = max(0.78 * contact, groundShade(uv, texel, rgb, ground, shadows[0]));
        if (compositesFigure) {
            shade = max(shade, groundShade(uv, texel, rgb, secondGround, shadows[1]));
            shade = max(shade, groundShade(uv, texel, rgb, thirdGround, shadows[2]));
        }
    }
    const bool cameraOnly = shell.a == 0 && !any(glow > 0) && !any(response > 0) && shade == 0;
    if (cameraOnly && !streetLit) return float4(rgb, 1);

    const float3 scene = linearCamera(rgb);
    float3 bounce = 0;
    if (streetLit) {
        // Classify the street before Blueprint dims the image during the reveal.
        const float3 raw = scan[0].x > 0 ? linearCamera(original) : scene;
        const float3 foot = spill.footprint * ndc;
        if (mapReady) {
            bounce = streetShow(original, raw, foot, spill.eye, street, showMap, spill.showInfo, marked);
        } else {
            bounce = streetBounce(original, raw, foot, spill.eye, street, spill.tint.rgb);
        }
        if (cameraOnly && !any(bounce > 0)) return float4(rgb, 1);
    }

    if (shell.a > 0) {
        // Recover straight radiance and separate the silhouette from fractional
        // roof coverage. The roof gates the entire effect once at the end.
        // The mask is softened alike and divided out, so its own edge stays as sharp as it is.
        const float open = hasRoof ? 0.25 * (roof.sample(s, uv + d).r + roof.sample(s, uv - d).r
                                           + roof.sample(s, uv + e).r + roof.sample(s, uv - e).r) : 1;
        shell.rgb /= shell.a;
        shell.a = saturate(shell.a / max(open, 0.001));
        // Low-intensity airlight, no atmospheric veil over the real image.
        float3 radiance = shell.rgb * 1.30 + float3(0.014, 0.017, 0.026) * optics.z;
        // In a scene with figures, each model has already applied its own haze and gain.
        if (compositesFigure) radiance = shell.rgb;
        // Unit slope at the shoulder and smooth convergence to display white.
        float3 excess = max(radiance - 0.68, 0.0);
        float3 mapped = min(radiance, 0.68) + excess / (1.0 + excess / 0.32);
        // Blend toward a shared RGB gain to retain saturation in bright signage.
        float peak = max(max(radiance.r, radiance.g), radiance.b);
        float gain = max(max(mapped.r, mapped.g), mapped.b) / max(peak, 0.0001);
        shell.rgb = mix(mapped, radiance * gain, 0.36 * smoothstep(0.68, 1.55, peak));
    }

    // Estimate reflectance from the local camera pixel. Keep shadow detail
    // and surface grain instead of adding a constant colored veil.
    float3 surface = scene * (1.0 - shade);
    if (response.x > 0) {
        float gray = dot(scene, float3(0.2126, 0.7152, 0.0722));
        float3 patch = spill.tint.rgb * response.x * 8.0 * mix(scene, float3(gray), 0.62);
        bounce = max(bounce, patch);
    }
    if (any(bounce > 0)) surface += (1 - scene) * bounce / (1 + bounce);
    surface = mix(surface, float3(0.50, 0.86, 1.0), 0.77 * response.y);
    float3 result = mix(surface, shell.rgb, shell.a);
    const float3 unlit = result;
    // Reduce scattering at existing bright lights using remaining headroom.
    result += glow * (1 - result) * (1.0 - 0.85 * contact);
    const float shown = optics.y * visibility;
    float3 encoded = encodeSDR(mix(scene, result, shown));
    // The object and its glow hide some of the noise in the camera picture: the object by covering it, the glow
    // by lifting dark tones to where the display curve is flatter. Put back that share. A shadow hides none.
    const float3 weights = float3(0.2126, 0.7152, 0.0722);
    const float before = dot(mix(scene, unlit, shown), weights), after = dot(mix(scene, result, shown), weights);
    const float flatter = powr((before + 0.003) / (after + 0.003), 0.58);
    const float kept = (1 - shell.a * shown) * min(flatter, 1.0);
    const float hidden = sqrt(saturate(1 - kept * kept));
    // The camera stores color at half size. Two other places in the tile serve for it.
    const float2 cell = in.uv * look.grain.zw, away = look.grain.yx;
    const float3 noise = 4 * float3(grainTile.sample(tiled, cell + look.grain.xy).r,
                                    grainTile.sample(tiled, 0.5 * cell + away + float2(0.31, 0.63)).r,
                                    grainTile.sample(tiled, 0.5 * cell + away + float2(0.77, 0.19)).r);
    const float deviation = cameraNoise(dot(encoded, float3(0.299, 0.587, 0.114)), look);
    encoded += hidden * deviation * (noise.r + 0.15 * (noise.g * float3(0, -0.344136, 1.772) + noise.b * float3(1.402, -0.714136, 0)));
    // One code of dither against bands, also where the glow adds less than the camera's noise can hide.
    const float step = 6600 * (after - before) * powr(1 + after / 0.003, -0.58);
    const float dither = fract(52.982 * fract(dot(in.position.xy + look.lens.z, float2(0.06711056, 0.00583715)))) - 0.5;
    encoded += dither * saturate(max(shell.a * shown, step)) / 255.0;
    return float4(mix(rgb, saturate(encoded), reveal), 1);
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

struct ForegroundParameters {
    float3x3 toReference;
    float3x3 toPrevious;
    float limit;
    float elapsed;
    uint sensor; // 0 image only, 1 scene depth, 2 person segmentation
    uint refresh;
    uint flags; // 1 skip differences, 2 skip hold, 4 skip spatial resolve, 8 record stages
};

// B1/B2/B7 sample the native sensor grid without history or hole filling.
fragment float depthVisibility(CameraVertex in [[stage_in]], texture2d<float, access::read> z [[texture(0)]],
                               texture2d<uint, access::read> confidence [[texture(1)]],
                               constant float &limit [[buffer(0)]]) {
    uint2 size(z.get_width(), z.get_height());
    uint2 pixel = min(uint2(saturate(in.uv) * float2(size)), size - 1);
    float depth = z.read(pixel).r;
    if (confidence.read(pixel).r > 0 && depth > 0 && depth < limit)
        return smoothstep(.875f * limit, limit, depth);
    return 1;
}

fragment float peopleVisibility(CameraVertex in [[stage_in]], texture2d<float> matte [[texture(0)]]) {
    constexpr sampler image(filter::linear, address::clamp_to_edge);
    return 1 - matte.sample(image, in.uv).r;
}

constexpr sampler fgLinear(filter::linear, address::clamp_to_edge);

static float4 reproject(texture2d<float> image, float3x3 transform, float2 uv) {
    float3 h = transform * float3(uv, 1);
    if (h.z <= 0 || any(h.xy < 0) || any(h.xy > h.z)) return 0;
    return image.sample(fgLinear, h.xy / h.z);
}

// A single 16x16 group estimates the median brightness shift from unobstructed
// directions. A changed exposure should not cut the entire skyline out of the show.
kernel void foregroundExposure(texture2d<float> luma [[texture(0)]],
                               texture2d<float> reference [[texture(1)]],
                               constant ForegroundParameters &p [[buffer(0)]],
                               device float &offset [[buffer(1)]],
                               uint2 id [[thread_position_in_grid]],
                               uint tid [[thread_index_in_threadgroup]]) {
    threadgroup atomic_uint bins[129];
    if (p.elapsed == 0) {
        if (tid == 0) offset = 0;
        return;
    }
    if (tid < 129) atomic_store_explicit(&bins[tid], 0, memory_order_relaxed);
    threadgroup_barrier(mem_flags::mem_threadgroup);
    float2 uv = (float2(id) + .5f) / 16.f;
    float4 ref = reproject(reference, p.toReference, uv);
    if (ref.a > .95f) {
        float delta = luma.sample(fgLinear, uv).r - ref.r;
        uint bin = uint(clamp(round(delta * 128.f) + 64.f, 0.f, 127.f));
        atomic_fetch_add_explicit(&bins[bin], 1, memory_order_relaxed);
        atomic_fetch_add_explicit(&bins[128], 1, memory_order_relaxed);
    }
    threadgroup_barrier(mem_flags::mem_threadgroup);
    if (tid == 0) {
        offset = 0;
        uint count = atomic_load_explicit(&bins[128], memory_order_relaxed);
        if (count < 32) return;
        // A curtain can occupy most of the view. If a substantial part of
        // the scene is unchanged, don't normalize the curtain into the sky.
        uint stable = 0;
        for (int i = 61; i <= 67; ++i)
            stable += atomic_load_explicit(&bins[i], memory_order_relaxed);
        if (stable * 6 >= count) return;
        uint sum = 0;
        for (int i = 0; i < 128; ++i) {
            sum += atomic_load_explicit(&bins[i], memory_order_relaxed);
            if (sum > count / 2) {
                offset = float(i - 64) / 128.f;
                break;
            }
        }
    }
}

kernel void foregroundEvidence(texture2d<float> luma [[texture(0)]],
                               texture2d<float> chroma [[texture(1)]],
                               texture2d<float, access::read> sensor [[texture(2)]],
                               texture2d<uint, access::read> confidence [[texture(3)]],
                               texture2d<float> reference [[texture(4)]],
                               texture2d<float, access::write> evidence [[texture(5)]],
                               constant ForegroundParameters &p [[buffer(0)]],
                               constant float &offset [[buffer(1)]],
                               device uchar4 *stages [[buffer(2)]],
                               uint2 id [[thread_position_in_grid]]) {
    if (id.x >= evidence.get_width() || id.y >= evidence.get_height()) return;
    float2 stepUV = 1.f / float2(evidence.get_width(), evidence.get_height());
    float2 uv = (float2(id) + .5f) * stepUV;
    float3 color = float3(luma.sample(fgLinear, uv).r, chroma.sample(fgLinear, uv).rg);
    uint2 pixel = uint2(uv * float2(sensor.get_width(), sensor.get_height()));
    float coverage = 0;
    if (p.sensor == 1) {
        float z = sensor.read(pixel).r;
        if (confidence.read(pixel).r > 0 && z > 0 && z < p.limit)
            coverage = 1 - smoothstep(.875f * p.limit, p.limit, z);
    } else if (p.sensor == 2) {
        coverage = smoothstep(.2f, .8f, sensor.read(pixel).r);
    }

    // A close hand may block the camera while returning no usable depth.
    // Compare against a clear direction, allowing a cell of registration error.
    float4 ref = p.elapsed > 0 ? reproject(reference, p.toReference, uv) : float4(0);
    float sensorCoverage = coverage, difference = 0;
    if (!(p.flags & 1) && ref.a > .95f && coverage < 1) {
        float delta = abs(color.r - saturate(ref.r + offset));
        float chromaChange = length(color.gb - ref.gb);
        if (delta > .065f) {
            for (int i = 0; i < 4; ++i) {
                float2 d = i < 2 ? float2(stepUV.x, 0) : float2(0, stepUV.y);
                float4 other = reproject(reference, p.toReference, uv + (i % 2 ? d : -d));
                if (other.a > .95f) delta = min(delta, abs(color.r - saturate(other.r + offset)));
            }
        }
        // When the lens is covered the median can move with the occluder.
        bool covered = color.r < .10f && ref.r > .32f && offset < -.18f;
        float change = max(smoothstep(.065f, .13f, delta), smoothstep(.065f, .11f, chromaChange));
        difference = covered ? 1 : change;
        coverage = covered ? 1 : max(coverage, change);
    }
    if (p.flags & 8) {
        stages[id.y * evidence.get_width() + id.x] = uchar4(round(float4(sensorCoverage, difference, 0, 0) * 255));
    }
    evidence.write(float4(color, coverage), id);
}

static float colorMatch(float3 a, float3 b) {
    float3 diff = abs(a - b);
    return 1 - smoothstep(.035f, .095f, max3(diff.r, diff.g, diff.b));
}

kernel void foregroundResolve(texture2d<float> evidence [[texture(0)]],
                              texture2d<float> history [[texture(1)]],
                              texture2d<float> reference [[texture(2)]],
                              texture2d<float, access::write> state [[texture(3)]],
                              texture2d<float, access::write> replacement [[texture(4)]],
                              device uchar4 *stages [[buffer(2)]],
                              constant ForegroundParameters &p [[buffer(0)]],
                              uint2 id [[thread_position_in_grid]]) {
    if (id.x >= state.get_width() || id.y >= state.get_height()) return;
    float2 stepUV = 1.f / float2(evidence.get_width(), evidence.get_height());
    float2 uv = (float2(id) + .5f) * stepUV;
    float4 center = evidence.read(id);
    float support = 0;
    // Fill short sensor holes from similar surfaces. Only current measurements
    // vote here so a filled region cannot expand on successive frames.
    for (int y = -1; y <= 1; ++y) {
        for (int x = -1; x <= 1; ++x) {
            if (x == 0 && y == 0) continue;
            float2 d = float2(x, y) * stepUV;
            float4 a = evidence.sample(fgLinear, uv + d);
            float4 b = evidence.sample(fgLinear, uv + 3.f * d);
            support += max(a.a * colorMatch(center.rgb, a.rgb), b.a * colorMatch(center.rgb, b.rgb));
        }
    }
    float strength = max(center.a * smoothstep(.35f, 1.8f, support), smoothstep(2.f, 4.f, support));
    if (p.flags & 4) strength = center.a;
    float spatial = strength, held = 0;
    // Keep brief dropouts opaque, but release immediately on a color change.
    // Decay in seconds, independent of display refreshes or the graphics preset.
    if (!(p.flags & 2) && p.elapsed > 0 && strength < 1) {
        float4 old = reproject(history, p.toPrevious, uv);
        float hold = max(0.f, old.a - p.elapsed / .15f) * colorMatch(center.rgb, old.rgb);
        held = hold;
        strength = max(strength, hold);
    }
    if (p.flags & 8) {
        stages[id.y * evidence.get_width() + id.x].zw = uchar2(round(float2(spatial, held) * 255));
    }
    state.write(float4(center.rgb, strength), id);
    if (p.refresh != 0) {
        // Refresh clear areas only. Retain the skyline behind a stationary hand.
        float4 prior = p.elapsed > 0 ? reproject(reference, p.toReference, uv) : float4(0);
        replacement.write(strength > .15f ? prior : float4(center.rgb, 1), id);
    }
}

fragment float foregroundVisibility(CameraVertex in [[stage_in]],
                                    texture2d<float> state [[texture(0)]],
                                    texture2d<float> luma [[texture(1)]]) {
    float2 size = float2(state.get_width(), state.get_height());
    float2 pos = in.uv * size - .5f;
    float2 f = fract(pos);
    float y = luma.sample(fgLinear, in.uv).r;
    float sum = 0, weight = 0;
    for (int i = 0; i < 4; ++i) {
        float2 corner = float2(i & 1, i >> 1);
        float4 cell = state.sample(fgLinear, (floor(pos) + corner + .5f) / size);
        float2 spatial = 1 - abs(f - corner);
        float w = spatial.x * spatial.y * (1.01f - smoothstep(.025f, .095f, abs(y - cell.r)));
        sum += w * smoothstep(.12f, .45f, cell.a);
        weight += w;
    }
    return 1 - smoothstep(.12f, .65f, sum / weight);
}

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

struct WallParameters {
    float3x3 toReference;
    float3x3 toRecent;
    float3x3 toPrevious;
    float3 referenceShift;
    float3 recentShift;
    float3 previousShift;
    float limit;
    float elapsed;
    uint hasReference;
    uint hasPrevious;
    uint hasPeople;
    int step;
    uint older; // slices of the views compared against
    uint newer;
    uint phase; // 1 seeds people, 2 seeds walls that their neighbors agree on, 3 writes coverage
    float4 crop;
};

// Average luma for stable matching. People move on their own and must never act as evidence.
kernel void wallGuide(texture2d<float> luma [[texture(0)]], texture2d<float> people [[texture(1)]],
                      texture2d<float, access::write> guide [[texture(2)]], texture2d<float> chroma [[texture(3)]],
                      constant WallParameters &p [[buffer(0)]], uint2 id [[thread_position_in_grid]]) {
    if (id.x >= guide.get_width() || id.y >= guide.get_height()) return;
    float2 cell = 1.f / float2(guide.get_width(), guide.get_height());
    float2 uv = (float2(id) + .5f) * cell;
    float y = 0, person = 0;
    for (int i = 0; i < 4; ++i) {
        float2 d = (float2(i & 1, i >> 1) - .5f) * cell;
        y += .25f * luma.sample(fgLinear, uv + .5f * d).r;
        if (p.hasPeople) person = max(person, people.sample(fgLinear, uv + 6.f * d).r);
    }
    // Green is widened to exclude motion near an outline. Blue seeds the actual silhouette.
    // Alpha is the color from greenish or bluish at 0 through gray at 0.5 to reddish at 1. Blue sky raises Cb
    // as much as it lowers Cr, so the sum alone would call it gray.
    float2 color = chroma.sample(fgLinear, uv).rg;
    float warmth = 2 * min(color.r + color.g, 1.01f + color.g - color.r) - 1.5f;
    guide.write(float4(y, person, p.hasPeople ? people.sample(fgLinear, uv).r : 0, warmth), id);
}

static bool inView(float3 h) { return h.z > .02f && all(h.xy > 0) && all(h.xy < h.z); }

// Parallax in guide pixels between the two explanations. Negative where this older view misses
// the cell or a person covered it, because it then says nothing about what is there now.
static float sideways(float2 uv, float z, float3x3 turn, float3 shift,
                      texture2d_array<float> views, uint slice) {
    float3 f = turn * float3(uv, 1), n = z * f + shift;
    if (!inView(f) || !inView(n)) return -1;
    float2 a = f.xy / f.z, b = n.xy / n.z;
    if (max(views.sample(fgLinear, a, slice).g, views.sample(fgLinear, b, slice).g) >= .1f) return -1;
    return length((a - b) * float2(views.get_width(), views.get_height()));
}

// Compare the patch with an older view twice: once as distant scenery, once at the LiDAR depth.
kernel void wallMeasure(texture2d<float> guide [[texture(0)]], texture2d_array<float> views [[texture(1)]],
                        texture2d<float, access::read> depth [[texture(2)]],
                        texture2d<uint, access::read> confidence [[texture(3)]],
                        texture2d<float> history [[texture(4)]],
                        texture2d<float, access::write> state [[texture(5)]],
                        constant WallParameters &p [[buffer(0)]], uint2 id [[thread_position_in_grid]]) {
    if (id.x >= state.get_width() || id.y >= state.get_height()) return;
    // Match patches on the finer luma grid. Only the verdicts use the coarser cells.
    float2 size = float2(guide.get_width(), guide.get_height());
    float2 uv = (float2(id) + .5f) / float2(state.get_width(), state.get_height());
    float4 here = guide.sample(fgLinear, uv);
    if (any(uv < p.crop.xy) || any(uv > p.crop.zw)) {
        state.write(float4(0), id);
        return;
    }
    float z = depth.read(uint2(uv * float2(depth.get_width(), depth.get_height()))).r;
    bool proposed = z > .05f && z < p.limit;
    float near = 0, far = 0, scenery = 0;
    if (p.hasPrevious) {
        // A wall carries its result with its own parallax. Scenery only follows the rotation.
        float3 f = p.toPrevious * float3(uv, 1);
        if (inView(f)) far = history.sample(fgLinear, f.xy / f.z).g;
        float3 n = z * f + p.previousShift;
        if (proposed && inView(n)) near = history.sample(fgLinear, n.xy / n.z).r;
    }
    if (proposed) {
        float3x3 turn = p.toReference;
        float3 shift = p.referenceShift;
        float moved = p.hasReference ? sideways(uv, z, turn, shift, views, p.older) : -1;
        uint slice = p.older;
        if (p.hasReference && moved <= 1.5f) {
            float second = sideways(uv, z, p.toRecent, p.recentShift, views, p.newer);
            if (second > max(moved, 1.5f) || moved < 0) {
                slice = p.newer;
                moved = second;
                turn = p.toRecent;
                shift = p.recentShift;
            }
        }
        bool seen = moved >= 0, parallax = moved > 1.5f;
        // The projection is linear, so the patch can step through the older view.
        float2 pitch = 1.34f / size;
        float3 middle = turn * float3(uv, 1), right = turn[0] * pitch.x, down = turn[1] * pitch.y;
        float3 sum = 0, square = 0;
        float2 cross = 0;
        float person = 0;
        // Every other point of the patch, 25 in all, judges as well as all 49.
        for (int y = -3; y <= 3; ++y) {
            for (int x = y & 1 ? -3 : -2; x <= 3; x += 2) {
                float3 v = guide.sample(fgLinear, uv + pitch * float2(x, y)).r;
                if (seen) {
                    float3 qf = middle + x * right + y * down, qn = z * qf + shift;
                    float4 a = views.sample(fgLinear, qf.xy / qf.z, slice), b = views.sample(fgLinear, qn.xy / qn.z, slice);
                    v.yz = float2(a.r, b.r);
                    person = max(person, max(a.g, b.g));
                }
                sum += v;
                square += v * v;
                cross += v.x * v.yz;
            }
        }
        sum /= 25.f;
        float3 variance = max(square / 25.f - sum * sum, 0.f);
        // The patch needs visible texture. Otherwise both explanations match equally well.
        bool textured = variance.x > 9e-5f;
        float2 shared = cross / 25.f - sum.x * sum.yz;
        bool nearFits = false, farFits = false;
        float margin = 0;
        if (seen && textured) {
            float2 match = shared / sqrt((variance.x + 3e-5f) * (variance.yz + 3e-5f));
            // Still the distant view, so nothing can be in front here whatever the depth says.
            if (match.x > .7f && abs(sum.x - sum.y) < .15f && (!parallax || match.x > match.y)) scenery = 1;
            margin = abs(match.y - match.x);
            nearFits = match.y - match.x > .2f && match.y > .6f;
            farFits = match.x - match.y > .2f && match.x > .6f;
        } else if (seen) {
            // Cloud and plaster still shade a little. Trust the explanation that leaves less than
            // half the difference of the other, beyond the rounding of 8-bit luma.
            float2 match = shared / sqrt((variance.x + 3e-6f) * (variance.yz + 3e-6f));
            float2 rest = variance.x + variance.yz - 2 * shared;
            margin = abs(rest.x - rest.y) / (rest.x + rest.y + 1e-6f);
            nearFits = rest.x > 2 * rest.y + 4e-6f && match.y > .6f;
            farFits = rest.y > 2 * rest.x + 4e-6f && match.x > .6f;
        }
        if (parallax && here.g < .1f && person < .1f && (nearFits || farFits)) {
            float rate = 1 - exp(-p.elapsed * margin / .016f);
            near = mix(near, nearFits ? 1.f : 0.f, rate);
            far = mix(far, farFits ? 1.f : 0.f, rate);
        }
        // A detailed cell can be checked, so it must wait for its own proof. A plain one never can.
        if (scenery == 0 && textured && near < .25f) scenery = .5f;
    }
    state.write(float4(near, far, here.r, scenery), id);
}

kernel void wallFill(texture2d<float, access::read> source [[texture(0)]],
                     texture2d<float, access::write> result [[texture(1)]],
                     texture2d<float, access::read> depth [[texture(2)]],
                     texture2d<uint, access::read> confidence [[texture(3)]],
                     texture2d<float, access::read> guide [[texture(4)]],
                     texture2d<float, access::read> measured [[texture(5)]],
                     texture2d<float> shown [[texture(6)]],
                     constant WallParameters &p [[buffer(0)]], uint2 id [[thread_position_in_grid]]) {
    int2 size = int2(result.get_width(), result.get_height());
    if (any(int2(id) >= size)) return;
    float2 uv = (float2(id) + .5f) / float2(size);
    if (any(uv < p.crop.xy) || any(uv > p.crop.zw)) {
        result.write(float4(0), id);
        return;
    }
    float4 center = source.read(id);
    float2 votes = 2.f * center.rg;
    float total = 2;
    int covered = 0;
    int2 cells = int2(depth.get_width(), depth.get_height());
    // Person detection can miss a palm, and a plain wall has no texture to confirm. Continue
    // either along one connected LiDAR surface, never across a depth step or visible scenery.
    // Alpha is 1 for people and 0.5 for a proven wall, which must also match in brightness.
    float4 known = measured.read(id);
    float person = p.phase == 1 ? step(.5f, guide.read(2 * id).b) : center.a;
    uint trust = confidence.read(uint2(int2(id) * int2(depth.get_width(), depth.get_height()) / size)).r;
    float surface = depth.read(uint2(int2(id) * cells / size)).r;
    bool joins = surface > 0 && surface < p.limit && known.a < .75f;
    // Without parallax a wall also matches as scenery, so existing proof outranks that.
    bool claimable = known.r > .25f ? known.r > known.g : known.a < .25f;
    // City that a moving frame has just uncovered has no older view to match yet. The votes carry the scenery
    // proven next to it, so where that outweighs the wall, the wall may not continue.
    bool joinsWall = joins && trust > 1 && (center.g < .2f || center.g < center.r);
    for (int y = -1; y <= 1; ++y) {
        for (int x = -1; x <= 1; ++x) {
            int2 q = int2(id) + p.step * int2(x, y);
            if ((x == 0 && y == 0) || any(q < 0) || any(q >= size)) continue;
            float4 other = source.read(uint2(q));
            float w = 1 - smoothstep(.02f, .07f, abs(other.b - center.b));
            // Weight known neighbors only. Unknown ones carry no vote either way.
            w *= max(other.r, other.g);
            votes += w * other.rg;
            total += w;
            float from = p.phase == 1 ? step(.5f, guide.read(uint2(2 * q)).b) : other.a;
            if (from > .25f) covered += 1;
            bool body = from > .75f && joins, plain = from > .25f && from < .75f && joinsWall;
            if ((body && person < .75f) || (plain && person < .25f)) {
                int2 middle = (int2(id) + q) / 2;
                float a = depth.read(uint2(q * cells / size)).r, b = depth.read(uint2(middle * cells / size)).r;
                float4 between = measured.read(uint2(middle));
                bool connected = max(abs(a - surface), abs(b - surface)) < (.02f + .012f * p.step) * surface &&
                    between.a < .75f;
                bool alike = max(abs(other.b - center.b), abs(between.b - center.b)) < .02f + .004f * p.step;
                // LiDAR sees thin fingers but reports no confidence, exactly as it does for the depth it invents over
                // the city. There the picture must agree: no edge on the way, and no cooler than gray, unlike a garden.
                if (connected && body && (trust > 0 || (alike && guide.read(2 * id).a >= .5f))) person = 1;
                else if (connected && plain && alike && between.g < .2f) person = max(person, .5f);
            }
        }
    }
    float2 value = votes / total;
    // Agreement alone may not claim a cell that was never measured, such as city just coming into view.
    if (p.phase == 2 && person < .25f && trust > 0 && claimable && surface > 0 && surface < p.limit &&
        smoothstep(.5f, .75f, value.r / (value.r + value.g + .12f)) > .9f) person = .5f;
    // Close thin seams where the wall surrounds a crease or a pipe.
    if (p.phase == 3 && covered >= 5 && joins && trust > 0) person = max(person, .5f);
    if (p.phase == 3) {
        bool supported = surface > 0 && surface < p.limit && claimable && (trust > 0 || center.r > .5f);
        float cover = supported ? smoothstep(.5f, .75f, value.r / (value.r + value.g + .12f)) : 0;
        if (person > .25f && person < .75f) cover = 1;
        // City of the same brightness can outvote a handle, a screw or a wall that has just moved in. Close such
        // a gap if accepted wall lies on both sides of it, within four cells in every direction. One direction
        // may fail where the cell has its own proof, because the gaps are often thin streaks.
        int needed = cover == 1 || surface <= 0 || surface >= p.limit ? 5 : known.r > .75f ? 3 : known.g < .75f ? 4 : 5;
        for (int i = 0; i < 4 && needed <= 4 - i; ++i) {
            int2 d = i < 3 ? int2(i - 1, 1) : int2(1, 0);
            bool ahead = false, behind = false;
            for (int j = 2; j <= 4 && !(ahead && behind); ++j) {
                uint2 a = uint2(clamp(int2(id) + j * d, int2(0), size - 1)), b = uint2(clamp(int2(id) - j * d, int2(0), size - 1));
                ahead |= abs(source.read(a).a - .5f) < .25f && measured.read(a).g < .25f;
                behind |= abs(source.read(b).a - .5f) < .25f && measured.read(b).g < .25f;
            }
            if (ahead && behind) needed -= 1;
        }
        // A hand needs no closing, and must not leave an eased trace of itself in the wall.
        if (needed <= 0 && person < .75f) cover = 1;
        // Ease a wall in and out along its own motion so a single noisy frame cannot flicker the edge.
        // Uncovered city was not covered along that motion, so it clears at once. Hands stay immediate too.
        if (p.hasPrevious) {
            float3 f = p.toPrevious * float3(uv, 1), n = surface * f + p.previousShift;
            float3 from = surface > 0 && surface < p.limit && inView(n) ? n : f;
            if (inView(from)) cover = mix(shown.sample(fgLinear, from.xy / from.z).g, cover, 1 - exp(-p.elapsed / .07f));
        }
        result.write(float4(center.b, cover, 0, max(cover, step(.75f, person))), id);
    } else {
        result.write(float4(value, center.b, person), id);
    }
}

// Verdicts are ten display pixels wide, so the outline follows the picture instead. Near each outline,
// find the straight luma edge where a surface that looks the same along its length ends.
kernel void wallEdge(texture2d<float> shown [[texture(0)]], texture2d<float> luma [[texture(1)]],
                     texture2d<float> guide [[texture(2)]], texture2d<float, access::write> result [[texture(3)]],
                     constant WallParameters &p [[buffer(0)]], uint2 id [[thread_position_in_grid]]) {
    float2 cells = float2(shown.get_width(), shown.get_height()), pixels = float2(luma.get_width(), luma.get_height());
    float2 uv = (float2(id) + .5f) / float2(result.get_width(), result.get_height());
    if (any(int2(id) >= int2(result.get_width(), result.get_height()))) return;
    float2 slope = 0;
    float sum = 0;
    for (int y = -4; y <= 4; ++y) {
        for (int x = -4; x <= 4; ++x) {
            float c = shown.sample(fgLinear, uv + float2(x, y) / cells).g;
            slope -= c * float2(x, y);
            sum += c;
        }
    }
    // Strength, direction out of the wall, and distance from here to its edge in cells.
    float4 line = 0;
    if (all(uv > p.crop.xy) && all(uv < p.crop.zw) && length(slope) > 40.f && guide.sample(fgLinear, uv).g < .1f) {
        float start = (sum / 81.f - .5f) * 9.f * pixels.x / cells.x, angle = atan2(slope.y, slope.x);
        for (int k = -1; k <= 1; ++k) {
            float a = angle + .07f * k;
            float2 n = float2(cos(a), sin(a)), t = float2(-n.y, n.x);
            // Twelve samples along the edge, and what the last few steps across it measured.
            float3x4 last = float3x4(0), before = last;
            float rough[7] = {}, edge[4] = {};
            for (int d = 0; d < 32; ++d) {
                float2 base = uv * pixels + (start + 2.f * (d - 14)) * n;
                float3x4 v;
                for (int j = 0; j < 12; ++j)
                    v[j % 3][j / 3] = luma.sample(fgLinear, (base + 7.f * (j - 5.5f) * t) / pixels).r;
                for (int j = 0; j < 6; ++j) rough[j] = rough[j + 1];
                for (int j = 0; j < 3; ++j) edge[j] = edge[j + 1];
                rough[6] = dot(min(abs(v[0] - v[1]), .2f) + min(abs(v[1] - v[2]), .2f), 1.f / 8.f);
                edge[3] = dot(min(abs(v[0] - before[0]), .2f) + min(abs(v[1] - before[1]), .2f) + min(abs(v[2] - before[2]), .2f), 1.f / 12.f);
                before = last;
                last = v;
                if (d < 6) continue;
                // These are centered three steps back.
                float score = edge[1] + .5f * (rough[5] + rough[6]) - 2.f * max(rough[0], rough[1]);
                if (score > max(line.x, .05f)) {
                    float peak = clamp((edge[2] - edge[0]) / max(2.f * edge[1] - edge[0] - edge[2], .001f), -1.f, 1.f);
                    line = float4(score, n, (start + 2.f * (d - 17) + peak) * cells.x / pixels.x);
                }
            }
        }
    }
    result.write(line, id);
}

// Neighboring stretches of one edge agree on where it runs. Take the line with the most agreement.
kernel void wallOutline(texture2d<float> shown [[texture(0)]], texture2d<float, access::read> edges [[texture(1)]],
                        texture2d<float> measured [[texture(2)]], texture2d<float, access::read> depth [[texture(3)]],
                        texture2d<float, access::read> previous [[texture(4)]], texture2d<float> guide [[texture(5)]],
                        texture2d<float, access::write> result [[texture(6)]],
                        constant WallParameters &p [[buffer(0)]], uint2 id [[thread_position_in_grid]]) {
    int2 size = int2(result.get_width(), result.get_height());
    if (any(int2(id) >= size)) return;
    float4 cell = shown.read(id);
    // Green is the direction out of the wall, blue the distance to its edge in cells, or zero without one.
    float4 out = float4(cell.r, 0, 0, cell.a);
    float cover[9], sum = 0;
    // A line may always trim the wall, but only a wall with proof nearby may grow out to one.
    // A hand keeps its own outline.
    bool proven = cell.g > .5f, person = false;
    for (int i = 0; i < 9; ++i) {
        float2 uv = (float2(id) + .5f + 3.f * float2(i % 3 - 1, i / 3 - 1)) / float2(size);
        float4 there = shown.sample(fgLinear, uv);
        sum += cover[i] = there.g;
        person |= there.a > there.g + .1f || guide.sample(fgLinear, uv).g > .1f;
        float4 known = measured.sample(fgLinear, uv);
        proven |= known.r > .75f && known.g < .25f;
    }
    // Nor may it grow over scenery that has its own proof, such as a tower with edges along the frame.
    float4 here = measured.read(id);
    bool scenery = cell.g < .5f && here.g > .75f && here.r < .25f;
    if (proven && !person && sum > .5f && sum < 8.5f) {
        float2 blocks = float2(size) / float2(edges.get_width(), edges.get_height());
        float4 lines[25];
        for (int i = 0; i < 25; ++i) {
            int2 q = int2((float2(id) + .5f) / blocks) + int2(i % 5 - 2, i / 5 - 2);
            lines[i] = 0;
            if (any(q < 0) || any(q >= int2(edges.get_width(), edges.get_height()))) continue;
            lines[i] = edges.read(uint2(q));
            lines[i].w += dot((float2(q) + .5f) * blocks - float2(id) - .5f, lines[i].yz);
        }
        // A frame has several parallel edges. Start from the line this piece of wall had in the last picture
        // and ease to the new one, so that the outline cannot hop between them.
        float2 uv = (float2(id) + .5f) / float2(size), held = 0;
        float stay = 100;
        float3 from = depth.read(uint2(uv * float2(depth.get_width(), depth.get_height()))).r * (p.toPrevious * float3(uv, 1)) + p.previousShift;
        if (p.hasPrevious && inView(from)) {
            float2 at = from.xy / from.z * float2(size);
            float4 old = previous.read(uint2(at));
            if (old.b > 0) {
                held = float2(cos(2.f * M_PI_F * old.g), sin(2.f * M_PI_F * old.g));
                stay = (old.b - .5f) * 14.f - dot(fract(at) - .5f, held);
            }
        }
        float best = 0;
        for (int i = 6; i < 19; ++i) {
            if (lines[i].x == 0 || i % 5 == 0 || i % 5 == 4) continue;
            float2 n = lines[i].yz, turn = 0;
            float support = 0, offset = 0, match = 0;
            for (int j = 0; j < 25; ++j) {
                float w = lines[j].x * step(abs(lines[j].w - lines[i].w), .35f) * step(.97f, dot(lines[j].yz, n));
                support += w;
                offset += w * lines[j].w;
                turn += w * lines[j].yz;
            }
            for (int j = 0; j < 9; ++j)
                match += 1 - abs(cover[j] - step(3.f * dot(float2(j % 3 - 1, j / 3 - 1), n), lines[i].w));
            float score = support * max(match - 4.f, 0.f);
            if (score > best && !(scenery && lines[i].w > 0)) {
                best = score;
                out.g = fract(atan2(turn.y, turn.x) / (2.f * M_PI_F) + 1);
                float place = offset / support;
                if (abs(stay - place) < 4.f && dot(held, n) > .9f) place = mix(stay, place, 1 - exp(-p.elapsed / .07f));
                out.b = clamp(.5f + place / 14.f, 1.f / 255.f, 1.f);
            }
        }
    }
    result.write(out, id);
}

static float guidedCoverage(texture2d<float> state, texture2d<float> luma, float2 uv) {
    float2 size = float2(state.get_width(), state.get_height());
    float2 pos = uv * size - .5f, f = fract(pos), middle = (floor(pos) + 1) / size;
    float4 cover = state.gather(fgLinear, middle, int2(0), component::w);
    float4 edge = state.gather(fgLinear, middle, int2(0), component::z);
    // Most of the screen lies well inside or outside the walls.
    if (all(edge == 0) && all(cover == cover.x)) return smoothstep(.25f, .75f, cover.x);
    float4 side = float4(1 - f.x, f.x, f.x, 1 - f.x), up = float4(f.y, f.y, 1 - f.y, 1 - f.y), spatial = side * up;
    float lines = dot(spatial, float4(edge > 0)), result = 0;
    if (lines > .25f) {
        float4 angle = 2.f * M_PI_F * state.gather(fgLinear, middle, int2(0), component::y);
        float4 away = float4(f.x, f.x - 1, f.x - 1, f.x) * cos(angle) + float4(f.y - 1, f.y - 1, f.y, f.y) * sin(angle);
        float outside = dot(spatial * float4(edge > 0), away - (edge - .5f) * 14.f) / lines;
        // A tenth of a cell is about one pixel, just enough to smooth the line.
        result = 1 - smoothstep(-.1f, .1f, outside);
        if (lines > .75f) return result;
    }
    float4 near = state.gather(fgLinear, middle, int2(0), component::x);
    float4 weight = spatial * (1.01f - smoothstep(.025f, .095f, abs(luma.sample(fgLinear, uv).r - near)));
    float plain = smoothstep(.25f, .75f, dot(weight, cover) / dot(weight, float4(1)));
    return mix(plain, result, smoothstep(.25f, .75f, lines));
}

// Hands and people come from ARKit's matte, walls from the proven parallax mask.
fragment float layeredVisibility(CameraVertex in [[stage_in]], texture2d<float> people [[texture(0)]],
                                 texture2d<float> walls [[texture(1)]], texture2d<float> luma [[texture(2)]],
                                 constant uint2 &present [[buffer(0)]]) {
    float hidden = present.x ? people.sample(fgLinear, in.uv).r : 0;
    if (present.y) hidden = max(hidden, guidedCoverage(walls, luma, in.uv));
    return 1 - hidden;
}
