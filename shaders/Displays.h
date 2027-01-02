// Shared by Metal and OpenGL ES. n is a unit direction on the building, with
// +Z toward the original observer. t is a loop angle, never wall-clock time.
#ifdef __METAL_VERSION__
#define D2 float2
#define D3 float3
#define AZIMUTH atan2
#else
#define D2 vec2
#define D3 vec3
#define AZIMUTH atan
#endif

// Fixed module seams and a staggered emitter lattice. Suppress each frequency
// before it reaches Nyquist, including at the azimuth wrap and poles.
float ledSurface(D3 n, float incidence) {
    float lat = asin(clamp(n.y, -0.99999, 0.99999));
    float lon = AZIMUTH(n.x, n.z + 1e-7);
    float radius = length(n.xz);
    float dx = length(fwidth(n.xz / max(0.001, radius)));
    float dy = fwidth(lat);
    float col = lon * 96.0;
    float row = lat * 260.0;
    float columns = (1.0 - smoothstep(0.008, 0.026, dx)) * smoothstep(0.08, 0.32, radius);
    float rows = 1.0 - smoothstep(0.003, 0.011, dy);
    float seams = 0.038 * columns * smoothstep(0.74, 1.0, cos(col))
                + 0.032 * rows * smoothstep(0.55, 1.0, cos(row));
    float modules = 0.009 * columns * rows * sin(37.0 * lon + row * 0.37) * cos(row * 0.21);
    float detail = columns * (1.0 - smoothstep(0.9, 2.6, max(dx * 672.0, dy * 780.0)));
    float emitters = cos(7.0 * col + 0.65 * sin(1.5 * row)) * cos(3.0 * row);
    return 1.0 - seams + modules + 0.055 * detail * incidence * emitters;
}

float lightBand(float distance, float width) {
    float q = distance / width;
    return 1.0 / (1.0 + q * q);
}

// Two curtains with separate folds. Fade the vertical ray detail before the
// longitudes converge at the pole. The stars stay fixed behind the curtains.
D3 aurora(D3 n, float t, float aa) {
    float a = AZIMUTH(n.x, n.z + 1e-7);
    float span = length(n.xz);
    float fine = 1.0 - smoothstep(0.008, 0.023, aa);
    D3 color = mix(D3(0.026, 0.023, 0.14), D3(0.14, 0.15, 0.44),
                   smoothstep(-0.2, 1.0, n.y));
    D2 grid = n.xy * 12.0;
    D2 cell = floor(grid);
    D2 star = fract(grid) - 0.5 - 0.34 * sin(cell.yx * D2(31.3, 5.7) + cell * 13.2);
    float sparkle = smoothstep(0.28, 1.0, cos(dot(cell, D2(1.7, 4.1))));
    color += D3(0.82, 0.93, 1.1) * fine * sparkle * (1.0 - smoothstep(0.01, 0.1, length(star)));
    for (int i = 0; i < 2; ++i) {
        float k = float(i);
        float u = a + 1.8 * k + (i == 0 ? t : -t) + 0.16 * n.y;
        float fold = sin(3.0 * u + 0.9 * sin(2.0 * u + t)) + 0.36 * sin(7.0 * u - 2.0 * t);
        float h = n.y - 0.32 + 0.36 * k - 0.21 * span * fold;
        float rays = 0.16 * sin(37.0 * u + fold * 6.0) + 0.10 * sin(83.0 * u - fold * 5.0);
        float silk = 0.79 + span * (0.15 * sin(10.0 * u - t) + fine * rays);
        float hem = lightBand(h, 0.034 + aa);
        float veil = smoothstep(-0.085 - aa, 0.018, h) * exp(-4.4 * max(0.0, h));
        D3 hue = i == 0 ? D3(0.57, 0.27, 1.05) : D3(0.075, 1.1, 0.68);
        hue = mix(hue, D3(0.05, 0.54, 1.08), 0.5 + 0.44 * sin(t) - 0.32 * k);
        color += silk * (hue * (0.65 * veil + 0.52 * hem) + D3(0.24, 0.34, 0.29) * hem);
    }
    return color;
}

// Moving knots of hot plasma. Warp the sampling direction in 3D so filaments
// continue across the back and crown without a texture seam.
D3 solarFlare(D3 n, float t, float aa) {
    D3 p = n;
    p.xz = rotatePair(p.xz, t);
    D3 flow = D3(t, -t, 2.0 * t);
    D3 q = 3.8 * p + 0.82 * sin(4.4 * p.yzx + flow) + 0.37 * cos(7.1 * p.zxy - flow);
    float heat = 0.0;
    float weight = 0.53;
    for (int i = 0; i < 4; ++i) {
        q += 0.54 * sin(q.yzx + flow);
        float ridge = dot(sin(q), cos(q.zxy)) * 0.55;
        float detail = 1.0 - smoothstep(0.4, 1.5, aa * (5.0 / weight));
        heat += weight * mix(0.38, lightBand(ridge, 0.21), detail);
        q = q.zxy * 2.03 + 1.25;
        weight *= 0.56;
    }
    float flare = saturate(dot(p, normalize(D3(0.84, 0.27, 0.47))));
    float rim = 1.0 - abs(n.z);
    heat += 0.21 * rim * rim + 0.34 * pow(flare, 14.0) + 0.065 * sin(t);
    D3 lava = mix(D3(0.39, 0.008, 0.028), D3(1.14, 0.25, 0.015), smoothstep(0.06, 0.49, heat));
    lava = mix(lava, D3(1.28, 0.85, 0.16), smoothstep(0.42, 0.84, heat));
    return lava + D3(0.16, 0.37, 0.74) * smoothstep(0.72, 1.08, heat);
}

// Chord distance from a slowly orbiting vanishing point. Log spacing makes
// each ring accelerate as it approaches the rim. Filter before taking fract.
D3 neonTunnel(D3 n, float t, float aa) {
    D3 p = n;
    p.xz = rotatePair(p.xz, 0.19 * sin(t));
    p.yz = rotatePair(p.yz, 0.23 + 0.095 * cos(2.0 * t));
    float r = length(p - D3(0.0, 0.0, 1.0));
    float angle = AZIMUTH(p.y, p.x + 1e-7);
    float depth = log(0.05 + r);
    float swirl = angle + 0.82 * depth + t;
    float lane = cos(8.0 * swirl);
    float ring = 3.65 * depth - 6.0 * t / 6.2831853 + 0.075 * lane;
    float width = clamp(0.64 * fwidth(ring), 0.015, 0.5);
    float edge = fract(ring + 0.5) - 0.5;
    float strip = 1.0 - smoothstep(0.045 - width, 0.045 + width, abs(edge));
    float rail = lightBand(edge - 0.14, 0.027 + 0.28 * width);
    float arc = 0.52 + 0.48 * cos(3.0 * angle - 1.9 * depth - 2.0 * t);
    float bevel = smoothstep(-0.42, 0.02, edge) * (1.0 - smoothstep(0.02, 0.46, edge));
    float spokes = smoothstep(0.93 - 4.0 * aa, 1.0, lane);
    D3 hue = mix(D3(0.04, 0.91, 1.22), D3(1.22, 0.056, 0.71),
                 0.5 + 0.5 * sin(depth * 6.0 + angle * 2.0 - t));
    D3 light = hue * ((0.35 + 0.73 * arc) * (strip + 0.47 * bevel + 0.42 * rail) + 0.18 * spokes);
    light += D3(0.45, 0.49, 0.75) * strip * arc + D3(0.16, 0.045, 0.38) * (0.5 + 0.5 * lane);
    return D3(0.025, 0.012, 0.10) + light * smoothstep(0.04, 0.25 + 2.0 * aa, r)
        * smoothstep(0.02, 0.21, length(p.xy));
}

// Counter-rotating layers of faceted petals with gold rims and cast shadows.
D3 prismBloom(D3 n, float t, float aa) {
    D3 p = n;
    p.yz = rotatePair(p.yz, 0.235);
    float r = length(p - D3(0.0, 0.0, 1.0));
    float angle = AZIMUTH(p.y, p.x + 1e-7);
    float bloom = 0.5 + 0.5 * sin(t);
    D3 color = D3(0.21, 0.018, 0.29);
    for (int i = 0; i < 4; ++i) {
        float k = float(i);
        float a = angle * 8.0 + k * 2.6 + (i % 2 == 0 ? t : -t) * 2.0 + 1.9 * r;
        float fan = sqrt(max(0.0, 0.5 + 0.5 * cos(a)));
        float size = (1.22 - 0.29 * k) * (0.86 + 0.14 * bloom);
        float d = r - size * (0.52 + 0.5 * fan);
        float ridge = lightBand(sin(a * 0.5) * r, 0.038);
        float facet = 0.66 + 0.27 * sin(a) + 0.32 * ridge;
        float hue = 0.5 + 0.5 * sin(2.3 * k + t + 3.0 * r);
        D3 petal = mix(D3(0.57, 0.056, 0.78), D3(1.21, 0.19, 0.29), hue);
        petal = mix(petal, D3(1.24, 0.65, 0.13), smoothstep(-0.25, 0.0, d) * bloom);
        petal *= facet * (0.55 + 0.45 * smoothstep(0.24, 0.95, r / size));
        petal += D3(1.0, 0.87, 0.55) * lightBand(d + 0.015, 0.012 + aa);
        color *= 0.46 + 0.54 * smoothstep(0.0, 0.115, d);
        color = mix(color, petal, 1.0 - smoothstep(-aa * 2.0, aa * 2.0, d));
    }
    return mix(D3(1.4, 1.09, 0.56), color, smoothstep(0.035, 0.12 + aa, r));
}

// The iris turns with the gaze. The pearl shell, curved lids and reflections
// remain in the building frame so the iris slides underneath them.
D3 cosmicEye(D3 n, D3 gaze, float openEye, float t, float aa) {
    float r = length(gaze - D3(0.0, 0.0, 1.0));
    float angle = AZIMUTH(gaze.y, gaze.x + 1e-7);
    float pupil = 0.158 + 0.032 * sin(2.0 * t) + 0.014 * sin(3.0 * t);
    float fiber = 0.14 * sin(32.0 * angle + 3.0 * sin(7.0 * angle + 9.0 * r));
    fiber += 0.16 * sin(71.0 * angle - 18.0 * r) + 0.09 * cos(113.0 * angle + 7.0 * r);
    fiber *= smoothstep(22.0, 67.0, r / aa);
    float inner = lightBand(r - pupil - 0.054 - 0.045 * fiber, 0.05);
    D3 iris = mix(D3(0.065, 0.27, 0.62), D3(0.03, 1.09, 0.92), 0.55 + 0.45 * sin(16.0 * r + 2.6));
    iris = mix(iris, D3(1.13, 0.70, 0.21), inner) * (0.89 + fiber - 0.5 * gaze.y);
    D3 ink = D3(0.016, 0.018, 0.094);
    iris = mix(ink, iris, smoothstep(pupil - aa, pupil + aa, r) * (1.0 - smoothstep(0.32, 0.438, r)));
    D3 pearl = mix(D3(0.34, 0.24, 0.68), D3(0.98, 1.01, 1.14), saturate(n.z + 0.1 * n.y));
    D3 eye = mix(iris, pearl, smoothstep(0.432 - aa, 0.46 + aa, r));
    eye += 0.23 * lightBand(n.y - 0.33 + 0.17 * n.x, 0.056) * saturate(n.z);
    eye += 1.3 * (1.0 - smoothstep(0.048 - aa, 0.061 + aa, length(n.xy - D2(-0.14, 0.31))));
    eye += 0.87 * (1.0 - smoothstep(0.014, 0.027 + aa, length(n.xy - D2(-0.045, 0.37))));
    float aperture = openEye * (0.75 - 0.47 * n.x * n.x);
    float d = abs(n.y - 0.15 * n.z) - aperture;
    D3 lid = mix(D3(0.16, 0.048, 0.37), D3(0.56, 0.22, 0.89), smoothstep(0.0, 0.53, d));
    lid += D3(0.43, 0.47, 0.98) * lightBand(d - 0.052, 0.017 + aa);
    return mix(eye * (1.0 - 0.58 * smoothstep(-0.16, 0.0, d)), lid, smoothstep(-aa, aa, d));
}

// Fixed-width AA in local surface units. Reuse the footprint computed before any branching.
float paint(float d, float aa) {
    return 1.0 - smoothstep(-aa, aa, d);
}

float circleMask(D2 p, float radius, float aa) {
    return paint(length(p) - radius, aa);
}

#ifdef __METAL_VERSION__
#define DISPLAY_MAP texture2d<float>
#else
#define DISPLAY_MAP sampler2D
#endif

// The two NASA maps are north-up, centered at Greenwich. Estimate the texture footprint
// in direction space, where a pixel straddling +/-180 degrees is still a small pixel.
D3 globeSample(DISPLAY_MAP globe, D3 p, float aa) {
    float span = length(p.xz);
    float v = asin(clamp(p.y, -1.0, 1.0)) / 3.14159265;
    D2 uv = D2(0.5 + AZIMUTH(p.x, p.z + 1e-7) / 6.28318531, 0.5 - v);
    float lod = max(0.0, log2(325.95 * aa / max(0.12, span)));
#ifdef __METAL_VERSION__
    constexpr sampler atlas(s_address::repeat, t_address::clamp_to_edge, filter::linear, mip_filter::linear);
    return globe.sample(atlas, uv, level(lod)).rgb;
#else
    return textureLod(globe, uv, lod).rgb;
#endif
}

// A moving cloud layer with broad weather fronts and high-frequency wisps.
// Only the terrain comes from the satellite mosaic.
float clouds(D3 p, float t, float aa) {
    p.xz = rotatePair(p.xz, 0.19 * sin(t));
    D3 q = p * D3(9.0, 18.0, 9.0);
    q += 1.8 * cos(q.yzx * 0.44 + sin(q.zxy * 0.48 + t));
    float v = 0.0;
    float scale = 1.0;
    for (int i = 0; i < 5; i++) {
        q += sin(q.yzx + 0.68 * sin(q.zxy + t));
        float weight = 1.0 - smoothstep(0.39, 1.7, 18.0 * aa / scale);
        v += weight * scale * dot(sin(q), cos(q.zxy));
        q = q.zxy * 1.94 + 3.75;
        scale *= 0.63;
    }
    return smoothstep(0.48, 2.45, v);
}

D3 earthDisplay(D3 n, float t, float aa, DISPLAY_MAP globe) {
    D3 p = n;
    p.xy = rotatePair(p.xy, -0.409);
    p.xz = rotatePair(p.xz, t - 0.41);
    D3 surfaceColor = globeSample(globe, p, aa);
    D3 sun = normalize(D3(-0.74, 0.4, 0.64));
    float day = dot(n, sun);
    float sea = smoothstep(0.045, 0.23, surfaceColor.b - surfaceColor.r);
    float fresnel = 1.0 - saturate(n.z);
    float shine = pow(saturate(dot(n, normalize(sun + D3(0.0, 0.0, 1.0)))), 47.0);
    D3 land = surfaceColor * D3(1.03, 1.11, 1.12) + D3(0.0, 0.08, 0.19) * sea;
    float cover = clouds(p,t,aa);
    land = mix(land, D3(1.06,1.08,1.15), cover * 0.84);
    D3 oceanGlint = sea * shine * D3(0.62, 0.56, 0.46) * (1.0 - cover);
    D3 sky = D3(0.04, 0.36, 0.98) * (0.095 + 1.75 * fresnel * fresnel);
    sky += D3(0.37, 0.76, 1.2) * pow(fresnel, 7.0);
    D3 night = D3(0.009, 0.022, 0.092) + 0.082 * land;
    return mix(night, land * (0.55 + 0.6 * sqrt(saturate(day))) + oceanGlint,
               smoothstep(-0.07, 0.19, day)) + sky * (0.24 + 0.76 * smoothstep(-0.69, 0.46, day));
}

D3 lunarDisplay(D3 n, float t, float aa, DISPLAY_MAP globe) {
    D3 p = n;
    // Keep the familiar near side visible as the terminator sweeps over the maria.
    p.xy = rotatePair(p.xy, 0.16 + 0.075 * cos(t));
    p.yz = rotatePair(p.yz, 0.22 + 0.12 * sin(t));
    p.xz = rotatePair(p.xz, 0.32 * sin(t));
    D3 terrain = globeSample(globe, p, aa);
    D3 broad = globeSample(globe, p, aa * 5.0);
    D3 detail = terrain - broad;
    float sunAngle = 0.38 + 1.06 * sin(t);
    D3 sun = normalize(D3(-sin(sunAngle), 0.15, cos(sunAngle)));
    float mu = dot(sun, n);
    float relief = clamp(dot(detail, D3(0.28, 0.57, 0.15)), -0.11, 0.11);
    float lit = smoothstep(-0.09, 0.085, mu + 0.68 * relief);
    float diffuse = sqrt(saturate(mu)) * 0.51 + 0.53;
    D3 ground = max(D3(0.02), (terrain - 0.55) * 1.58 + 0.51 + 0.86 * detail);
    D3 shadow = D3(0.052, 0.09, 0.185) * (0.45 + ground);
    return mix(shadow, ground * D3(1.03, 1.01, 1.0) * diffuse, lit)
        + D3(0.075, 0.106, 0.16) * lightBand(mu, 0.078);
}

// Eight leather panels. Rotate the grooves and pebble field together under fixed arena lighting.
D3 basketball(D3 n, float t, float aa) {
    D3 p = n;
    p.xy = rotatePair(p.xy, 0.52 + 0.21 * sin(t));
    p.xz = rotatePair(p.xz, t + 0.21);
    p.yz = rotatePair(p.yz, -0.37 + 0.14 * sin(2.0 * t));
    float bow = abs(p.x) - (0.27 + 0.61 * p.z * p.z);
    float d = min(min(abs(p.z), abs(p.y)), abs(bow) * 0.8);
    float seam = paint(d - 0.026, aa);
    float lip = lightBand(d - 0.041, 0.009 + aa);
    float latitude = asin(clamp(p.y, -1.0, 1.0));
    float row = latitude * 49.0;
    float cells = max(1.0, floor(178.0 * cos(floor(row + 0.5) / 49.0) + 0.5));
    float col = AZIMUTH(p.x, p.z + 1e-7) * (cells / 6.2831853) + floor(row + 0.5) * 0.5;
    D2 grain = fract(D2(col, row) + 0.5) - 0.5;
    float detail = 1.0 - smoothstep(0.002, 0.0105, aa);
    float bump = paint(length(grain) - 0.396, min(0.42, 0.05 + aa * 40.0));
    float pores = detail * ((bump - 0.5) * 0.21 + bump * (grain.y - grain.x) * 0.49);
    float light = saturate(dot(n, normalize(D3(-0.56, 0.68, 0.53))));
    float gloss = pow(saturate(dot(n, normalize(D3(-0.36, 0.62, 0.82)))), 16.0);
    D3 leather = mix(D3(0.62, 0.114, 0.021), D3(1.18, 0.52, 0.136), sqrt(light));
    leather += D3(0.31, 0.26, 0.195) * gloss;
    leather *= (1.0 + pores) * (0.71 + 0.29 * smoothstep(0.023, 0.06, d));
    D3 rubber = D3(0.035, 0.025, 0.034) + 0.072 * light + 0.065 * gloss;
    D3 color = mix(leather, rubber, seam) + lip * D3(0.23, 0.155, 0.059);
    return color + D3(0.36, 0.14, 0.029) * pow(1.0 - abs(n.z), 3.0);
}

// A copper fox mask on a gold shell. The cheeks, snout and brow follow the head.
// The pupils lead the glances and each eyelid has its own clock.
D3 sunsetFox(D3 n, D3 p, D3 eyes, float t, float aa) {
    D3 ink = D3(0.121, 0.044, 0.084);
    D3 cream = D3(1.16, 0.94, 0.719);
    float key = saturate(dot(n, normalize(D3(-0.35, 0.71, 0.78))));
    D3 coat = mix(D3(0.89, 0.224, 0.024), D3(1.18, 0.73, 0.117), key);
    coat += D3(0.05, 0.13, 0.21) * pow(key, 9.0);
    float side = p.x < 0.0 ? -1.0 : 1.0;
    D2 q = D2(abs(p.x), p.y);
    float laugh = eyes.z;
    float opening = side < 0.0 ? eyes.x : eyes.y;
    float ear = length((q - D2(0.58, 0.525)) * D2(1.0, 0.67)) + 0.38 * (q.y - 0.52);
    D3 face = mix(coat, ink, paint(ear - 0.157, aa) * smoothstep(0.30, 0.43, q.y));
    face = mix(face, D3(0.995, 0.37, 0.29), paint(ear - 0.1, aa) * smoothstep(0.37, 0.45, q.y));
    float muzzle = q.y + 0.055 - 0.088 * cos(6.5 * q.x) - 0.23 * q.x * q.x;
    face = mix(face, cream * (0.87 + 0.13 * key), paint(muzzle, aa));
    face = mix(face, D3(1.15, 0.36, 0.265), 0.76 * circleMask((q - D2(0.54,-0.052)) * D2(0.8,1.3), 0.108, 0.063));
    D2 localEye = q - D2(0.322, 0.124 + 0.033 * laugh);
    float lid = mix(0.018, 0.173, opening);
    localEye.y += (1.0 - opening) * (3.85 * localEye.x * localEye.x - 0.018);
    float eye = length(localEye * D2(1.0, 0.137 / lid)) - 0.137;
    face = mix(face, ink, paint(eye, aa * 0.137 / lid));
    D2 irisP = localEye - D2(side * 0.039 * sin(t * 3.0), 0.012 * sin(t * 2.0));
    D3 iris = mix(D3(0.035,0.023,0.102), D3(0.52,0.22,0.12), smoothstep(0.02,0.12,-irisP.y));
    iris += 1.24 * circleMask(irisP - D2(-side * 0.038, 0.056), 0.043, aa);
    iris += 0.64 * circleMask(irisP - D2(side * 0.038,-0.05), 0.017, aa);
    face = mix(face, iris, paint(eye + 0.018, aa) * opening);
    D2 brow = q - D2(0.339, 0.39 + 0.04 * (1.0 - opening));
    brow.y += 1.3 * brow.x * brow.x + 0.32 * brow.x;
    face = mix(face, cream, circleMask(brow * D2(0.42, 1.0), 0.043, aa));
    D2 smile = q - D2(0.068, -0.153);
    smile.y -= 5.8 * smile.x * smile.x;
    float mouth = min(length(smile * D2(0.2, 1.0)) - 0.018,
                      length((q - D2(0.0, -0.185)) * D2(0.84, 1.0)) - 0.097 * laugh);
    face = mix(face, ink, paint(mouth, aa));
    face = mix(face, D3(1.1,0.25,0.32), circleMask((q-D2(0.0,-0.226))*D2(0.69,1.0), 0.04, aa)*laugh);
    float nose = length((q - D2(0.0,-0.073)) * D2(0.77,1.0)) - 0.21 * (q.y + 0.073);
    face = mix(face, ink, paint(nose - 0.058, aa));
    face += 0.35 * circleMask(D2(p.x+0.022, p.y+0.048)*D2(0.64,1.0), 0.014, aa);
    return mix(coat, face, smoothstep(0.12,0.36,p.z));
}
// Polar ink fronts. The edge of each advancing layer is the union of rounded lobes.
// Incoming bands occlude and cast a soft shadow on the next color.
D3 colorFalls(D3 n, float t, float aa) {
    D3 p = n;
    p.yz = rotatePair(p.yz, 0.254 + 0.061 * sin(t));
    p.xz = rotatePair(p.xz, -0.15 * cos(t));
    float angle = AZIMUTH(p.y, p.x + 1e-7);
    float r = length(p - D3(0.0, 0.0, 1.0));
    float curl = angle + 0.56 * r + 0.34 * sin(t + 2.0 * r);
    float d = 0.66 * sin(7.0 * curl - t) + 0.27 * sin(13.0 * angle + 2.0 * t);
    d += 0.34 * sqrt(0.53 + 0.5 * cos(24.0 * curl + 1.1 * d + t));
    float wave = 7.25 * r - 8.0 * t / 6.28318531 + d * smoothstep(0.0, 0.64, r);
    float layer = floor(wave);
    float f = fract(wave);
    float width = clamp(0.54 * fwidth(wave), 0.006, 0.5);
    float hue = 2.35619449 * layer + 0.34 * cos(t);
    D3 phase = D3(0.0, 4.1887902, 2.0943951);
    D3 paintColor = 0.57 + 0.56 * cos(hue + phase);
    D3 under = 0.57 + 0.56 * cos(hue + 2.35619449 + phase);
    paintColor = mix(paintColor, under * 0.36, smoothstep(1.0 - width, 1.0, f));
    float depth = 0.34 + 0.73 * smoothstep(0.0, 0.55, f + width);
    D3 color = paintColor * depth;
    color += D3(0.85, 0.75, 0.61) * lightBand(f - 0.87, 0.038 + 0.24 * width);
    color *= 0.45 + 0.55 * smoothstep(0.0, 0.096 + width, abs(f - 0.17));
    return mix(D3(0.94, 0.15, 0.34), color, smoothstep(0.0, 0.17 + aa, r));
}

// The wave is sampled in columns. A bead stays attached to its column as the
// surface rolls, so it travels in an arc instead of blinking between grid cells.
D3 goldenTide(D3 n, float t, float aa) {
    float a = AZIMUTH(n.x, n.z + 1e-7);
    float span = length(n.xz);
    D3 gold = D3(1.14, 0.67, 0.17);
    D3 color = D3(0.028, 0.019, 0.06) + D3(0.069, 0.022, 0.062) * n.y;
    for (int i = 0; i < 5; i++) {
        float k = float(i);
        float columns = 106.0 - k * 15.0;
        float grid = a * columns / 6.28318531 + k * 13.0 - (2.0 + k) * t / 6.28318531;
        float cell = floor(grid);
        float x = 6.28318531 * (cell + 0.5 - k * 13.0 + (2.0 + k) * t / 6.28318531) / columns;
        float wave = 0.225 + 0.226 * sin(2.0*x - 2.0*t + 0.61*k) + 0.1 * cos(4.0*x + t + k);
        float ripple = 0.054 * sin(7.0*x + 3.0*t - k);
        float v = n.y - wave - ripple;
        float size = 0.015 + 0.0085 * k;
        float row = v / size + 0.31 * sin(27.0*x + k);
        D2 p = D2(fract(grid) - 0.5, fract(row + 0.5) - 0.5);
        // Rectangular lattice becomes close to circular on the curved display.
        p.x *= 2.05 * max(0.41, span);
        float particle = cos(17.0*x + 7.0 * floor(row + 0.5) + k * 7.0);
        float density = 1.0 - smoothstep(0.023, 0.40 - 0.026 * k, abs(v));
        float radius = (0.32 + 0.093 * particle) * density;
        float footprint = min(0.6, aa / size);
        float dotSize = circleMask(p, radius, footprint) * density;
        float spark = pow(saturate(cos(9.0*x + 4.0*t + 2.0*k + particle * 6.0)), 12.0);
        float glint = circleMask(p - D2(-0.09,0.12), 0.105, footprint);
        D3 bead = mix(gold, D3(1.12,1.05,0.83), 0.39 + 0.32 * particle);
        bead *= 0.62 + 0.4 * p.y - 0.32 * p.x + 0.81 * glint + 0.76 * spark;
        color = mix(color, bead, dotSize * (0.6 + 0.1*k));
        color += gold * (0.058 * density + 0.14 * lightBand(v, 0.06));
    }
    return color * smoothstep(0.01, 0.32, span) + D3(0.04,0.026,0.043);
}

// Analytic intersections with soft lobes inside the display. Blend the front
// depths and their normals where two volumes join, then light the merged skin.
D3 liquidBallet(D3 n, float t, float aa) {
    D3 p = n;
    p.yz = rotatePair(p.yz, 0.26);
    D2 q = p.xy;
    D3 bg = mix(D3(0.075,0.014,0.2), D3(0.13,0.09,0.5), 0.5 + 0.5*p.y);
    float depth = -2.0;
    float inside = -1.0;
    D3 norm = D3(0.0, 0.0, 1.0);
    D3 tint = D3(0.0);
    for (int i = 0; i < 8; ++i) {
        float k = float(i);
        float a = k * 2.4 + (i < 4 ? t : -t);
        float w = sin(2.0*t + k*3.1);
        D2 center = D2(0.63*cos(a),0.46*sin(a)) * (0.77 + 0.37 * w);
        D2 delta = q - center;
        float radius = 0.296 + 0.067 * sin(k * 23.0 + t) + 0.044*w;
        float disk = radius - length(delta);
        float z = sqrt(max(0.0, radius*radius - dot(delta,delta)));
        float surfaceZ = z + 0.14 * cos(a + k) + 2.6 * min(0.0, disk);
        float blend = smoothstep(-0.135, 0.135, surfaceZ - depth);
        D3 hue = 0.58 + 0.49 * cos(k * 3.7 + t + D3(0.0, 2.08, 4.14));
        norm = mix(norm, D3(delta, z) / radius, blend);
        tint = mix(tint, hue, blend);
        depth = mix(depth, surfaceZ, blend) + 0.07 * blend * (1.0 - blend);
        float soft = max(0.0, 0.11 - abs(inside - disk));
        inside = max(inside,disk) + soft * soft / 0.44;
    }
    D3 m = normalize(norm + D3(0.0,0.0,0.005));
    float diffuse = saturate(dot(m, normalize(D3(-0.4,0.65,0.7))));
    float rim = pow(1.0 - saturate(m.z), 2.0);
    D3 reflection = reflect(D3(0.0,0.0,-1.0), m);
    float softbox = lightBand(reflection.y - 0.71, 0.083) * smoothstep(-0.56,0.85,reflection.z);
    float gleam = pow(saturate(dot(m, normalize(D3(-0.35,0.47,0.81)))), 62.0);
    D3 glaze = tint * (0.33 + 0.82 * diffuse) + tint.zxy * rim * 0.68;
    glaze += D3(1.18,1.12,1.08) * (0.76*softbox + gleam + 0.22 * rim);
    glaze += D3(0.16,0.36,0.61) * lightBand(reflection.x+0.65, 0.095);
    return mix(bg + tint * 0.19 * lightBand(inside, 0.09), glaze, paint(-inside,aa * 1.4));
}

// Advect a direction in 3D. The eddies and narrow streaks cross both poles
// without flushing the texture or wrapping a screen-aligned rectangle.
D3 silkCurrent(D3 n, float t, float aa) {
    D3 p = n;
    p.xy = rotatePair(p.xy, 0.41 * cos(t));
    D3 phase = D3(t, -t, 2.0*t);
    D3 q = 3.1*p + D3(0.0,0.7,1.2);
    for (int i = 0; i < 5; i++) {
        q += (0.77 - 0.106 * float(i)) * cos(q.yzx + phase + 1.3 * sin(q.zxy));
        q = q.zxy * 1.15;
    }
    float fold = dot(sin(q + phase), D3(0.63,0.52,0.31));
    float u = 2.62*fold + 0.29*q.x + sin(t);
    D3 pigment = 0.53 + 0.52 * cos(D3(0.15, 2.92, 4.54) + u);
    float fine = 1.0 - smoothstep(0.04, 0.39, fwidth(u));
    float veins = lightBand(sin(4.0*u + 0.34*q.z), 0.19) * fine;
    float gloss = lightBand(fold - 0.2,0.089 + 1.3 * aa);
    D3 color = pigment * (0.65 + 0.32 * cos(3.0*u) + 0.24*veins);
    color += D3(0.49,0.67,0.72) * gloss + D3(0.13,0.087,0.28);
    return color;
}

// A rotating globe of emissive nodes. Long arcs are great circles clipped to
// a pair of endpoints. Each pulse travels along the arc, with a fading tail.
D3 signalGlobe(D3 n, float t, float aa) {
    D3 p = n;
    p.xy = rotatePair(p.xy, 0.36);
    p.xz = rotatePair(p.xz, -t);
    float a = AZIMUTH(p.x,p.z + 1e-7);
    float lat = asin(clamp(p.y,-1.0,1.0));
    float span = length(p.xz);
    D2 grid = D2(a,lat) * (112.0 / 6.28318531);
    D2 cell = floor(grid);
    D2 delta = fract(grid) - 0.5;
    float m = sin(3.0*p.x - 4.0*p.y + 2.6*sin(p.z*4.0)) + 0.62*cos(p.x*11.0+4.0*p.z);
    float nodes = circleMask(delta, 0.19 + 0.106*sin(cell.x*5.0+cell.y*11.0), aa*15.0);
    D3 mint = D3(0.061,1.1,0.68);
    D3 color = D3(0.008,0.044,0.108) + D3(0.0,0.16,0.25) * (1.0 - abs(n.z));
    float land = smoothstep(-0.31,0.09,m);
    color += mint * (0.049 + 0.6 * nodes) * (0.28 + 0.72*land) * smoothstep(0.16,0.5,span);
    color += mint * 0.11 * lightBand(sin(lat*12.0) * sin(a*12.0), 0.038 + aa);
    for (int i = 0; i < 10; ++i) {
        float k = float(i);
        D3 v = p;
        v.xz = rotatePair(v.xz,k*2.399963);
        v.xy = rotatePair(v.xy, 1.21 * sin(k*4.52));
        float path = AZIMUTH(v.x, v.z + 1e-7);
        float range = saturate(1.0 - abs(path)*0.63);
        float band = abs(v.y - 0.45 * sin(3.15*k+0.41*k) - 0.18 * range * range);
        float head = fract(0.38197*k + t*3.0/6.28318531)*3.16 - 1.58;
        float tail = head - path;
        float pulse = exp(-4.0*abs(tail)) * smoothstep(-0.043,0.02,tail);
        float hotspot = lightBand(length(D2(tail,band)),0.031 + aa);
        D3 hue = mix(mint,D3(0.37,0.62,1.13),0.5+0.5*sin(7.0*k));
        float route = (0.37 + pulse) * lightBand(band,0.005 + aa);
        color += (hue * (route + 0.15*lightBand(band,0.022)) + 1.41*hotspot) * smoothstep(0.0,0.25,range);
    }
    return color;
}
// The iris rides the eye, the lids stay in the display frame and the catchlights
// sit on the cornea. Fade spokes below the pixel footprint before they can strobe.
D3 giantEye(D3 n, D3 gaze, float openEye, float t, float aa) {
    float r = length(gaze - D3(0.0,0.0,1.0));
    float a = AZIMUTH(gaze.y, gaze.x + 1e-7);
    float pupil = 0.192 + 0.024 * sin(2.0*t) - 0.013 * sin(5.0*t);
    float fiber = 0.11*cos(43.0*a + 12.0*r + 3.0*sin(11.0*a));
    fiber += 0.123*sin(94.0*a + 1.5*sin(26.0*a + 19.0*r)) * smoothstep(13.0,45.0,r/aa);
    fiber += 0.08*sin(159.0*a + 3.0*cos(25.0*a - 13.0*r)) * smoothstep(24.0,70.0,r/aa);
    float corona = r - pupil - 0.094 - 0.023*sin(13.0*a) - 0.067*fiber;
    D3 iris = mix(D3(0.079,0.27,0.37),D3(0.19,0.81,0.93),0.49 + 0.48*sin(6.0*a + 8.0*r));
    iris += D3(0.17,0.16,0.06)*lightBand(corona,0.044);
    iris = mix(iris, D3(0.86,0.5,0.16),0.82*paint(corona,0.041));
    iris *= (0.96 + 1.51*fiber - 0.42*gaze.y) * (0.73 + 0.24*cos(31.0*r+fiber*9.0));
    D3 ink = D3(0.009,0.022,0.037);
    iris = mix(ink,iris,smoothstep(pupil-aa,pupil+aa,r) * paint(r-0.459,0.029));
    float vessel = sin(a*23.0 + 1.62*sin(a*8.0 + 14.0*r) + 0.24*cos(a*7.0 - 57.0*r));
    float vein = lightBand(vessel,0.065+aa*4.0) * smoothstep(0.55,1.25,r) * 0.29;
    D3 sclera = mix(D3(0.51,0.37,0.405), D3(1.0,1.01,0.995),saturate(n.z+0.16*n.y));
    sclera -= D3(0.02,0.69,0.58) * vein;
    D3 eye = mix(iris, sclera, smoothstep(0.487-aa,0.513+aa,r));
    D2 q = n.xy - gaze.xy*0.42;
    q.y += 0.17*q.x;
    float reflection = circleMask((q-D2(-0.15,0.159))*D2(0.74,1.0),0.043,aa);
    reflection += 0.78*circleMask(q-D2(-0.273,0.095),0.029,aa);
    reflection += 0.32*lightBand(length(q+D2(0.0,0.42))-0.722,0.028)*smoothstep(0.0,0.24,q.y);
    eye += D3(1.02,1.11,1.21) * reflection * saturate(n.z);
    float lid = abs(n.y - 0.17*n.z) - openEye * (0.862 - 0.51*n.x*n.x);
    D3 skin = mix(D3(0.2,0.068,0.061), D3(0.93,0.54,0.38), smoothstep(0.0,0.32,lid));
    skin += D3(0.26,0.11,0.096)*lightBand(lid-0.034,0.017);
    return mix(eye * (1.0-0.66*smoothstep(-0.114,0.0,lid)),skin,smoothstep(-aa,aa,lid));
}

// Bell contraction lifts the body. Several trailing strands follow the same stroke
// with increasing phase lag toward their tips. Local y is positive toward the crown.
D3 jellyfish(D3 water, D2 p, float beat, float aa, D3 pigment) {
    float stroke = sin(beat);
    p.y -= 0.104*stroke;
    float width = 0.93 + 0.12*cos(beat);
    p.x /= width;
    float y = p.y;
    float hem = 0.11 - 0.173*p.x*p.x + 0.035*cos(17.0*p.x + beat);
    float dome = length(D2(p.x, (y - 0.04) * (1.19 + 0.1*stroke))) - 1.0;
    float h = max(0.0,-y);
    float sway = sin(beat - 2.26*h) * (0.042 + 0.104*h);
    float threads = 0.0;
    for (int i=0; i<7; ++i) {
        float k = float(i) - 3.0;
        float strand = k*0.207 * (1.0-0.16*h) + sway + 0.083*sin(beat + 1.53*k - 4.9*h);
        float end = 1.68 + 0.49*cos(4.0*k) + 0.29*sin(beat-k);
        float d = p.x - strand;
        float ribbon = 0.014 + 0.027 * (0.5 + 0.5*cos(beat + k + h*14.0));
        threads += lightBand(d, ribbon+0.31*aa) * paint(h-end,0.39) * ribbon/(ribbon + 0.37*aa);
    }
    water += pigment * 0.63 * threads * (1.0 - smoothstep(-0.73,0.11,y));
    float cover = paint(max(dome,hem-y),aa);
    float core = lightBand(length(D2(p.x, 1.5*(y-0.17))),0.45);
    float ribs = pow(saturate(cos(17.0*p.x*(1.0 + y) + 0.66*stroke)),5.0);
    float rim = lightBand(dome,0.031 + aa) + lightBand(y-hem,0.038 + aa);
    D3 bell = pigment*(0.39+0.85*core+0.23*ribs+0.36*rim) + D3(0.74,0.91,1.03)*rim*0.53;
    D3 result = mix(water, bell + 0.27*water, cover*0.91);
    return result + pigment * 0.29*lightBand(max(dome,hem-y),0.15);
}

// A little school passes at two depths. Tail beats trail the body turn.
D3 reefFish(D3 water, D2 p, float beat, float aa) {
    float tail = smoothstep(0.0, 1.25, -p.x);
    p.y += 0.17 * tail * sin(beat + p.x);
    float body = length(p * D2(1.0, 1.82)) - 1.0;
    float fin = max(max(p.x + 0.75, -p.x - 1.48 + 0.11*cos(p.y*6.0)), abs(p.y) + 0.58*p.x + 0.344);
    float d = min(body,fin);
    float band = abs(p.x - 0.24*p.y*p.y);
    D3 fish = mix(D3(1.17,0.355,0.042),D3(1.19,0.93,0.68),paint(abs(band-0.44)-0.125,aa));
    fish *= 0.72 + 0.43*p.y + 0.31*paint(d+0.12,aa);
    fish = mix(fish,D3(0.034,0.041,0.078),circleMask(p-D2(0.64,0.079),0.116,aa));
    return mix(water,fish,paint(d,aa));
}

D3 aquarium(D3 n, float t, float aa) {
    float a = AZIMUTH(n.x, n.z+1e-7);
    float h = n.y;
    float span = length(n.xz);
    float sun = 0.55 + 0.28*sin(9.0*a+t+0.51*h) + 0.17*cos(23.0*a-2.0*t-2.0*h);
    float lens = 0.58+0.42*sin(43.0*a+4.0*t+1.6*h+2.0*sin(9.0*a+t));
    D3 color = mix(D3(0.012,0.037,0.176), D3(0.0,0.69,0.86), smoothstep(-0.48,1.12,h));
    color += D3(0.14,0.48,0.55) * sun * (0.46+0.54*lens) * span * smoothstep(-0.48,0.91,h);
    // Suspended air bubbles, with a different current at each depth.
    for (int i=0; i<2; ++i) {
        float k = float(i);
        D2 grid = D2(a * (48.0 + k*27.0) / 6.28318531 + 0.18*sin(8.0*h+2.0*t), h*(7.0+5.0*k) - (6.0+3.0*k)*t/6.28318531);
        float phase = cos(floor(grid.x)*6.28318531*(7.0+k)/(48.0+27.0*k));
        grid.y += phase * 7.0;
        float seed = 2.0 * 3.14159265 * floor(grid.y) / (6.0+3.0*k) + 20.0*phase;
        D2 point = fract(grid)-0.5 - 0.34*sin(D2(2.0*seed, 5.0*seed));
        float bubble = length(point);
        float radius = 0.047 + 0.034*sin(3.0*seed);
        float key = saturate(0.38 + 2.9*(point.y-point.x));
        color += D3(0.38,0.84,0.96)*key*lightBand(bubble-radius,0.026)*span*smoothstep(-0.5,0.84,cos(seed));
    }
    // Project the bells onto meridians, with independent swimming speeds.
    for (int i=0; i<3; ++i) {
        float k = float(i);
        float center = (i==0 ? -0.75 : (i==1 ? 0.84 : -0.065)) + 0.23*sin(t+k*1.72);
        float y = (i==0 ? 0.44 : (i==1 ? 0.235 : 0.418)) + 0.125*sin(2.0*t+k*2.7);
        float scale = i==0 ? 0.13 : (i==1 ? 0.17 : 0.29);
        D2 p = D2(sin(a-center),h-y)/scale;
        p.x -= 0.28*p.y*cos(t+k*1.72);
        if (cos(a-center)>0.0 && abs(p.x)<1.9 && p.y<1.6 && p.y> -3.1) {
            D3 pigment = i==2 ? D3(1.04,0.28,0.69) : D3(0.19,0.77,1.12);
            color = jellyfish(color,p, (4.0+k)*t+3.0*k,aa/scale,pigment);
        }
    }
    for (int i=0; i<6; ++i) {
        float k = float(i);
        float route = a - t - 0.19 + k*0.18 + (i>2 ? 3.14 : 0.0);
        float y = 0.038 + 0.12*sin(2.0*t - k*0.7) + 0.065*cos(k*8.0+t*3.0);
        float scale = 0.082 + 0.024*cos(k*3.5);
        D2 fish = D2(sin(route),h-y)/scale;
        if (cos(route)>0.0 && abs(fish.x)<1.9 && abs(fish.y)<1.16) {
            color = reefFish(color, fish, 33.0*t+k*2.35, aa/scale);
        }
    }
    return color;
}

// A plum creature with three eyes, teal ear fins and one crooked tooth. The middle
// eye stays open through a wink. eyes.z grins above zero and yawns below it.
D3 plumMonster(D3 n, D3 p, D3 eyes, float t, float aa) {
    D3 ink = D3(0.082, 0.026, 0.148);
    D3 teal = D3(0.07, 0.83, 0.79);
    D3 cream = D3(1.1, 1.03, 0.88);
    float key = saturate(dot(n, normalize(D3(-0.38, 0.69, 0.62))));
    D3 coat = mix(D3(0.235, 0.061, 0.43), D3(0.73, 0.31, 0.98), key);
    coat += D3(0.17, 0.15, 0.13) * pow(key, 12.0);
    D2 q = D2(abs(p.x), p.y);

    // Stripes widen over the crown. Spots cover the back.
    float stripe = min(q.x, abs(q.x - 0.21)) - 0.046 * smoothstep(0.56, 0.84, p.y);
    coat = mix(coat, teal * (0.5 + 0.5 * key), paint(stripe, aa) * smoothstep(0.56, 0.6, p.y));
    float spots = 0.62 - sin(8.0 * p.x) * cos(8.0 * p.y);
    coat = mix(coat, D3(0.19, 0.045, 0.37), 0.7 * paint(spots, 0.03 + 8.0 * aa)
        * (1.0 - smoothstep(-0.25, 0.05, p.z)));

    // Scalloped fins with raised ribs, fanned out from each temple.
    D2 fin = q - D2(0.57, 0.27);
    float fan = AZIMUTH(fin.y, fin.x + 1e-7) - 0.45;
    float reach = length(fin);
    float web = max(reach - 0.265 - 0.026 * cos(11.0 * fan), 0.16 * (abs(fan) - 0.86));
    D3 face = mix(coat, ink, 0.6 * paint(web - 0.018, aa));
    D3 membrane = teal * (0.34 + 2.3 * reach) * (0.74 + 0.26 * cos(11.0 * fan));
    face = mix(face, membrane, paint(web, aa));

    // Three glowing freckles on each cheek.
    for (int i = 0; i < 3; ++i) {
        float k = float(i);
        D2 freckle = q - D2(0.44 + 0.065 * k, -0.075 + 0.04 * (k - 1.0) * (k - 1.0));
        face = mix(face, D3(1.14, 0.43, 0.62), 0.85 * circleMask(freckle, 0.021, aa));
    }

    D2 look = D2(0.024 * sin(3.0 * t), 0.012 * sin(2.0 * t));
    for (int i = 0; i < 3; ++i) {
        float size = i == 1 ? 0.162 : 0.118;
        float opening = i == 0 ? eyes.x : (i == 1 ? max(eyes.x, eyes.y) : eyes.y);
        D2 e = p.xy - D2(0.335 * (float(i) - 1.0), i == 1 ? 0.27 : 0.125);
        e.y += (1.0 - opening) * (3.4 * e.x * e.x - 0.02);
        float squash = size / mix(0.014, size, opening);
        float d = length(e * D2(1.0, squash)) - size;
        D2 c = e - look;
        D3 ball = cream * (0.8 + 0.2 * smoothstep(-size, 0.4 * size, e.y));
        D3 iris = mix(D3(1.16, 0.62, 0.08), D3(0.9, 0.2, 0.14), smoothstep(0.2 * size, 0.64 * size, length(c)));
        ball = mix(ball, iris, circleMask(c, 0.62 * size, aa));
        ball = mix(ball, ink, circleMask(c, 0.35 * size, aa));
        ball += circleMask(c - D2(-0.25, 0.29) * size, 0.14 * size, aa);
        face = mix(face, ink, paint(d - 0.015, aa * squash));
        face = mix(face, ball, paint(d, aa * squash) * smoothstep(0.1, 0.4, opening));
    }

    // A curved lip, a grin that drops below it and a round yawn share one opening.
    float grin = saturate(eyes.z);
    float yawn = saturate(-eyes.z);
    D2 m = p.xy - D2(0.0, -0.15);
    m.y -= 1.2 * m.x * m.x * (1.0 - yawn);
    float drop = 0.19 / (0.015 + 0.17 * grin);
    float lip = paint(length(D2(max(abs(m.x) - 0.18 + 0.07 * yawn, 0.0), m.y)) - 0.014, aa);
    float jaw = paint(length(m * D2(1.0, drop)) - 0.19, aa * drop) * paint(m.y, aa);
    float gape = circleMask((m + D2(0.0, 0.075 * yawn)) * D2(1.0, 0.8), 0.13 * yawn, aa) * smoothstep(0.0, 0.1, yawn);
    float mouth = max(lip, max(jaw, gape));
    D3 throat = mix(D3(0.2, 0.025, 0.13), D3(1.05, 0.33, 0.44),
        circleMask((m + D2(0.0, 0.185)) * D2(0.75, 1.0), 0.085, 0.012 + aa));
    face = mix(face, mix(ink, throat, max(grin, yawn)), mouth);
    D2 tooth = m - D2(0.1 - 0.03 * yawn, 0.0);
    float fang = max(0.9 * abs(tooth.x) + 0.45 * tooth.y - 0.04, -tooth.y - 0.006);
    face = mix(face, cream, paint(fang, aa));
    return mix(coat, face, smoothstep(0.1, 0.3, p.z));
}

D3 artwork(int effect, D3 n, D3 gaze, D3 eyes, float t, float aa, DISPLAY_MAP globe) {
    if (effect == 1) return aurora(n, t, aa);
    if (effect == 2) return solarFlare(n, t, aa);
    if (effect == 3) return neonTunnel(n, t, aa);
    if (effect == 4) return prismBloom(n, t, aa);
    if (effect == 5) return cosmicEye(n, gaze, eyes.x, t, aa);
    if (effect == 6) return sunsetFox(n, gaze, eyes, t, aa);
    if (effect == 7) return colorFalls(n, t, aa);
    if (effect == 8) return goldenTide(n, t, aa);
    if (effect == 9) return liquidBallet(n, t, aa);
    if (effect == 10) return silkCurrent(n, t, aa);
    if (effect == 11) return signalGlobe(n, t, aa);
    if (effect == 12) return giantEye(n, gaze, eyes.x, t, aa);
    if (effect == 13) return lunarDisplay(n, t, aa, globe);
    if (effect == 14) return earthDisplay(n, t, aa, globe);
    if (effect == 15) return aquarium(n, t, aa);
    if (effect == 16) return basketball(n, t, aa);
    return plumMonster(n, gaze, eyes, t, aa);
}

#undef DISPLAY_MAP
#undef D2
#undef D3
#undef AZIMUTH
