// Automatic diffuse illumination. Coordinates are in radii about the center,
// +Y up, +Z toward the original observer. The display turns independently.
#ifdef __METAL_VERSION__
#define ST2 float2
#define ST3 float3
#define ST4 float4
#define STREET_DATA constant float4 *street
constant float streetGround[64] = {
#else
#define ST2 vec2
#define ST3 vec3
#define ST4 vec4
#define STREET_DATA vec4 street[17]
const float streetGround[64] = float[64](
#endif
    // tools/night_spill_study.py, 512 x 512 integration, reciprocal radii 1 to 1/8.
    // The base blocks the lowest LEDs. The brightest ring is a little farther out.
    .075256,.150757,.207520,.244873,.265137,.275635,.278076,.276855,
    .271729,.264404,.256592,.247192,.238281,.228394,.218872,.209106,
    .199341,.189941,.180786,.171631,.162720,.154175,.145752,.137817,
    .130005,.122437,.115112,.108093,.101379,.094849,.088684,.082703,
    .077026,.071594,.066406,.061432,.056732,.052277,.048035,.044006,
    .040222,.036652,.033264,.030121,.027161,.024399,.021835,.019440,
    .017227,.015190,.013313,.011604,.010040,.008621,.007339,.006191,
    .005165,.004261,.003469,.002781,.002188,.001687,.001268,.000926
#ifdef __METAL_VERSION__
};
#else
);
#endif

float streetPool(float r) {
    if (r <= .987 || r >= 8.0) return 0.0;
    float index = 72.0 * (1.0 - 1.0 / max(1.0, r));
    int i = min(int(index), 62);
    float amount = mix(streetGround[i], streetGround[i + 1], index - float(i));
    return amount * smoothstep(.987, 1.02, r) * (1.0 - smoothstep(4.0, 8.0, r));
}

float streetCross(ST2 a, ST2 b) { return a.x * b.y - a.y * b.x; }

// Intersect a ray with a finite vertical segment. Return travel and fraction
// across the face. The same test handles camera visibility and light blockers.
ST2 streetHit(ST3 start, ST3 ray, ST4 ends, ST2 heights) {
    ST2 edge = ends.zw - ends.xy;
    float det = streetCross(ray.xz, edge);
    if (abs(det) < .000001) return ST2(-1.0);
    ST2 offset = ends.xy - start.xz;
    float t = streetCross(offset, edge) / det;
    float u = streetCross(offset, ray.xz) / det;
    float y = start.y + t * ray.y;
    if (u < 0.0 || u > 1.0 || y < heights.x || y > heights.y) return ST2(-1.0);
    return ST2(t, u);
}

// The header holds ground gain, wall count, wall gain and finish (dry=0,
// damp=1, wet=2, plus 4 for glass). Marked areas replace their own category.
struct StreetSurface {
    ST3 point;
    ST3 normal;
    float diffuse;
    float coverage;
    int face; // -1 pavement, -2 user-defined vertical plane, >=0 surveyed wall
};

// marked.xy carry the distance-weighted wall and road responses. The raw
// patch feathers in zw bound reflected rays independently of diffuse gain.
StreetSurface streetSurface(ST3 foot, ST3 eye, STREET_DATA, ST4 marked) {
    StreetSurface s;
    s.point = ST3(0.0);
    s.normal = ST3(0.0, 1.0, 0.0);
    s.diffuse = 0.0;
    s.coverage = 0.0;
    s.face = -1;
    const float h = .41860465; // SphereProfile.CENTER_ABOVE_GROUND
    if (eye.y + h <= .0001) return s;
    int count = min(int(street[0].y), 8);
    float across = 0.0;
    if (count > 0 || marked.z > 0.0) {
        // Do not divide by foot.z here. Walls may cross the horizon.
        ST3 ray = ST3(foot.x, -h * foot.z, foot.y) - eye * foot.z;
        float rayLength = length(ray);
        if (rayLength < .0000001) return s;
        ray /= rayLength;
        float travel = foot.z > 0.0 ? rayLength / foot.z : 1e12;
        for (int i = 0; i < count; ++i) {
            ST2 hit = streetHit(eye, ray, street[1 + 2*i], street[2 + 2*i].xy);
            if (hit.x > 0.0 && hit.x < travel) {
                s.face = i;
                travel = hit.x;
                across = hit.y;
            }
        }
        // Prefer a measured normal inside a marked window. If the survey
        // missed it, intersect the upright plane through the user's tap.
        if (s.face < 0 && marked.z > 0.0) {
            ST2 n = street[4].zw;
            float denom = dot(ray.xz, n);
            if (denom < -.00001) {
                float t = dot(street[2].zw - eye.xz, n) / denom;
                if (t > 0.0 && t < travel) {
                    s.point = eye + ray * t;
                    s.normal = ST3(n.x, 0.0, n.y);
                    s.face = -2;
                    s.coverage = marked.z;
                    s.diffuse = 1.18 * marked.x;
                    return s;
                }
            }
        }
        if (s.face >= 0) {
            bool automatic = street[0].z > 0.0;
            if (!automatic && marked.z <= 0.0) return s;
            s.point = eye + travel * ray;
            ST4 ends = street[1 + 2*s.face];
            ST2 heights = street[2 + 2*s.face].xy;
            ST2 edge = ends.zw - ends.xy;
            ST2 normal = ST2(edge.y, -edge.x) / max(length(edge), .00001);
            normal *= sign(dot(eye.xz - ends.xy, normal));
            s.normal = ST3(normal.x, 0.0, normal.y);
            float height = max(.00001, heights.y - heights.x);
            float endGap = min(across, 1.0 - across);
            float gap = min(s.point.y - heights.x, heights.y - s.point.y);
            float border = min(endGap, gap / height);
            s.coverage = smoothstep(0.0, .055, border);

            // Cap the vertical diffuse feather at .22 radii. Reflections
            // keep the full face-relative feather and the raw mark boundary.
            float mask = smoothstep(0.0, .055, min(endGap, gap / min(height, 4.0)));
            if (!automatic) {
                s.coverage *= marked.z;
                mask *= min(1.0, 1.5 * marked.x);
            }

            // Ease diffuse distance above the crown more on nearby walls.
            // The height slope starts at one and stays positive even up close.
            float horizontal2 = dot(s.point.xz, s.point.xz);
            float y = s.point.y;
            if (y > 1.0) {
                float above = y - 1.0;
                float easing = mix(.83, .65, smoothstep(2.0, 4.0, sqrt(horizontal2)));
                y -= easing * above * (above / (1.0 + above));
            }
            float distance2 = horizontal2 + y*y;
            float facing = max(0.0, dot(-s.point.xz, normal) / sqrt(max(.00001, distance2)));
            s.diffuse = mask * facing * (2.6 / max(1.0, distance2)) *
                (1.0 - smoothstep(36.0, 81.0, distance2));
            return s;
        }
    }
    if (foot.z <= .000001 || (street[0].x <= 0.0 && marked.w <= 0.0)) return s;
    s.point = ST3(foot.x / foot.z, -h, foot.y / foot.z);
    float r = length(s.point.xz);
    // Specular paths can land well beyond the diffuse pool, especially at
    // low viewing angles. Never truncate mirror rays at the lookup radius.
    if (r <= .987) return s;
    s.coverage = max(street[0].x, marked.w);
    s.diffuse = 5.25 * max(street[0].x, min(1.0, 1.5 * marked.y)) * streetPool(r);
    return s;
}

// A diffuse path ends at the center. A specular one ends at the actual LED.
// The two segments may be blocked by different buildings.
bool streetBlocked(ST3 start, ST3 endPoint, int face, STREET_DATA) {
    int count = min(int(street[0].y), 8);
    for (int i = 0; i < count; ++i) {
        ST2 hit = streetHit(start, endPoint - start, street[1 + 2*i], street[2 + 2*i].xy);
        if (i != face && hit.x > .0001 && hit.x < .9999) return true;
    }
    return false;
}

ST3 streetMaterial(ST3 scene, float value, float lift) {
    float gray = dot(scene, ST3(.2126, .7152, .0722));
    ST3 albedo = max(ST3(.006), mix(scene, ST3(gray), .62));
    return (albedo + lift) * smoothstep(6.0/255.0, 22.0/255.0, value);
}

// Palette fallback when the offscreen display is unavailable.
ST3 streetBounce(ST3 rgb, ST3 scene, ST3 foot, ST4 eye, STREET_DATA, ST3 tint) {
    float value = max(rgb.r, max(rgb.g, rgb.b));
    if (eye.w <= 0.0 || value <= 6.0/255.0 || value >= .77) return ST3(0.0);
    StreetSurface s = streetSurface(foot, eye.xyz, street, ST4(0.0));
    if (s.diffuse <= 0.0 || streetBlocked(ST3(0.0), s.point, s.face, street)) return ST3(0.0);
    float receive = 1.0 - smoothstep(.38, .77, value);
    return tint * streetMaterial(scene, value, 0.0) * (8.0 * eye.w * receive * s.diffuse);
}

#ifdef __METAL_VERSION__
#define STREET_MAP texture2d<float>
#define STREET_ANGLE atan2
#else
#define STREET_MAP sampler2D
#define STREET_ANGLE atan
#endif

// The map covers the luminous shell in equal-area coordinates. Undo only
// the building turn. Face motion and show time are already in the texture.
ST2 streetUV(ST3 n, ST2 turn) {
    float x = dot(n.xz, ST2(turn.x, -turn.y));
    float z = dot(n.xz, turn.yx);
    float u = dot(n.xz, n.xz) > 1e-10 ? STREET_ANGLE(x, z) * .159154943 + .5 : .5;
    return ST2(u, clamp((n.y + .36) / 1.36, 0.0, 1.0));
}

ST3 streetRead(STREET_MAP art, ST2 uv, float lod) {
#ifdef __METAL_VERSION__
    constexpr sampler filterArt(coord::normalized, s_address::repeat, t_address::clamp_to_edge,
                                filter::linear, mip_filter::linear);
    return art.sample(filterArt, uv, level(lod)).rgb;
#else
    return textureLod(art, uv, lod).rgb;
#endif
}

// Equal-area mip averages approximate the projected solid angle. At a
// distance mip 4 has eight sectors and four bands. A nearby surface sees
// fewer panels. Ground favors lower LEDs, walls see more of the crown.
ST3 streetIrradiance(STREET_MAP art, ST3 p, ST2 turn, bool ground) {
    float farWeight = smoothstep(1.0, 3.8, length(p));
    ST2 uv = streetUV(p / max(length(p), .00001), turn);
    float lod = mix(2.4, 4.0, farWeight);
    float span = mix(.027, .115, farWeight);
    float low = ground ? .065 : max(.08, uv.y - .13);
    float high = ground ? mix(.15, .41, farWeight) : min(.9, uv.y + .31);
    ST3 middle = streetRead(art, ST2(uv.x, mix(low, high, .32)), lod);
    ST3 sides = streetRead(art, ST2(uv.x - span, low), lod)
              + streetRead(art, ST2(uv.x + span, low), lod);
    ST3 top = streetRead(art, ST2(uv.x, high), lod);
    ST3 light = middle * .4 + sides * .18 + top * .24;
    return light * (1.8 / (1.0 + .8 * max(light.r, max(light.g, light.b))));
}

// Analytic reflected ray. The hit point supplies longitude and latitude,
// including LEDs on the far side of the sphere or outside the camera view.
ST4 streetMirror(StreetSurface s, ST3 eye, STREET_DATA, ST2 turn, float wet) {
    bool road = s.face == -1;
    ST3 q = s.point;
    float d2 = dot(q, q);
    if (d2 <= 1.0 || dot(-q, s.normal) <= 0.0) return ST4(0.0);
    ST3 incident = normalize(q - eye);
    float cosine = clamp(-dot(incident, s.normal), 0.0, 1.0);
    if (cosine <= .00001) return ST4(0.0);
    ST3 n = s.normal;
    float film = 1.0;
    float rough = .5;
    if (road) {
        // A stationary uneven water film. Filter fine ripples at a distance
        // and give damp patches less coverage and a broader reflected image.
        float fade = 1.0 - smoothstep(6.0, 18.0, length(q - eye));
        ST2 ripple = sin(ST2(19.0*q.x + 7.0*q.z, 31.0*q.z - 5.0*q.x))
                   + .45 * sin(ST2(41.0*q.x - 12.0*q.z, 67.0*q.z + 11.0*q.x));
        float patchiness = .5 + .21 * ripple.x + .14 * ripple.y;
        float smoothRoad = smoothstep(.22, .72, patchiness);
        film = wet > 1.5 ? .68 + .32 * smoothRoad : .08 + .4 * smoothRoad;
        float slope = fade * min(.35 * cosine, wet > 1.5 ? .006 : .012);
        n = normalize(ST3(slope * ripple.x, 1.0, slope * ripple.y));
        rough = (wet > 1.5 ? 1.0 : 2.45) + .55 * (1.0 - smoothRoad);
    }
    ST3 w = reflect(incident, n);
    float b = dot(q, w);
    // Cross-product form avoids cancellation for distant receivers.
    ST3 offset = cross(q, w);
    float disc = 1.0 - dot(offset, offset);
    if (disc <= 0.0 || b >= 0.0) return ST4(0.0);
    float t = -b - sqrt(disc);
    ST3 hit = q + w * t;
    if (t <= 0.0 || hit.y <= -.36) return ST4(0.0);
    // The wide, opaque plinth can hide a low LED even on a valid sphere hit.
    if (q.y < -.36) {
        float limit = (-.36 - q.y) / (hit.y - q.y);
        ST2 line = hit.xz - q.xz;
        float along = clamp(-dot(q.xz, line) / max(dot(line, line), 1e-8), 0.0, limit);
        if (length(q.xz + along * line) < .987) return ST4(0.0);
    }
    if (streetBlocked(q, hit, s.face, street)) return ST4(0.0);
    float edge = smoothstep(0.0, road ? .105 : .025, disc) * smoothstep(-.36, -.315, hit.y);
    float f0 = road ? .02 : .055;
    float grazing = 1.0 - cosine;
    float fresnel = f0 + (1.0 - f0) * grazing*grazing*grazing*grazing*grazing;
    float lod = min(5.0, rough + log2(max(1.0, t * .32)));
    // Keep the full filter on damp film, near grazing and at the far mips.
    if (!road || wet > 1.5) {
        float detail = smoothstep(.025, .16, cosine) * (1.0 - smoothstep(2.0, 5.0, lod));
        lod -= (road ? .4 : .25) * detail;
    }
    return ST4(streetUV(hit, turn), lod, edge * film * fresnel * s.coverage * (road ? 1.15 : 2.8));
}

// showInfo = display power times Spill, cos(turn), sin(turn), map valid.
// The native composite applies camera visibility and its shoulder only once.
ST3 streetShow(ST3 rgb, ST3 scene, ST3 foot, ST4 eye, STREET_DATA,
               STREET_MAP showMap, ST4 showInfo, ST4 marked) {
    float value = max(rgb.r, max(rgb.g, rgb.b));
    if (eye.w <= 0.0 || showInfo.x <= 0.0 || showInfo.w <= 0.0) return ST3(0.0);
    StreetSurface s = streetSurface(foot, eye.xyz, street, marked);

    bool ground = s.face == -1;
    bool glass = street[0].w >= 4.0;
    float wet = street[0].w - (glass ? 4.0 : 0.0);
    ST3 light = ST3(0.0);
    if (s.diffuse > 0.0 && value > 6.0/255.0 && value < .77 && !streetBlocked(ST3(0.0), s.point, s.face, street)) {
        ST3 color = streetIrradiance(showMap, s.point, showInfo.yz, ground);
        // Existing street lighting can make a surface look too reflective.
        // Keep the shadow gate and lift through neutral code 24 (~.0181).
        // Above it, one RGB gain preserves hue as luminance rises toward .05.
        ST3 material = streetMaterial(scene, value, .009);
        float luminance = dot(material, ST3(.2126, .7152, .0722));
        float gain = 1.0 / (1.0 + 20.0 * max(0.0, luminance - .0181));
        light = color * material * (gain * 8.0 * s.diffuse);
    }
    if (wet > 0.0 || glass) {
        ST4 spec = ST4(0.0);
        if (value < .77 && s.coverage > 0.0 && (ground ? wet > 0.0 : glass)) {
            spec = streetMirror(s, eye.xyz, street, showInfo.yz, wet);
            // Give dim reflections a little more contrast on visible surfaces.
            // Preserve pure mirror response on black and strong Fresnel peaks.
            if (!ground || wet > 1.5) {
                float boost = .18 * smoothstep(6.0/255.0, 22.0/255.0, value);
                spec.w *= 1.0 + boost * (1.0 - smoothstep(.4, 1.0, spec.w));
            }
        }
        // Resolve the texture outside the ray's divergent control flow.
        // Even a miss supplies valid UV and LOD for the whole fragment quad.
        light += streetRead(showMap, spec.xy, spec.z) * spec.w;
    }
    return light * (showInfo.x * eye.w * (1.0 - smoothstep(.38, .77, value)));
}

// Callers with a single weight per surface use it for both responses.
ST3 streetShow(ST3 rgb, ST3 scene, ST3 foot, ST4 eye, STREET_DATA,
               STREET_MAP showMap, ST4 showInfo, ST2 marked) {
    return streetShow(rgb, scene, foot, eye, street, showMap, showInfo,
                      ST4(marked, min(ST2(1.0), 1.5 * marked)));
}

#undef STREET_MAP
#undef STREET_ANGLE
#undef ST2
#undef ST3
#undef ST4
#undef STREET_DATA
