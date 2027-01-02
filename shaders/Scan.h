// Shared by both renderers. s follows BlueprintScan.uniforms, in display pixels from the top left:
// s[0] is width, height, dimming and reveal. s[1] is the sphere's circle, then 1 for a plain fade.
#ifdef __METAL_VERSION__
#define V2 float2
#define V3 float3
#define SCAN_DATA constant float4 *s
#else
#define V2 vec2
#define V3 vec3
#define SCAN_DATA vec4 s[2]
#endif

// The sphere fills with light from the ground up.
float revealMask(V2 p, SCAN_DATA) {
    if (s[0].x <= 0.) return 1.;
    if (s[1].w > 0. || s[1].z <= 0.) return s[0].w;
    if (s[0].w <= 0.) return 0.;
    float q = (p.y - s[1].y) / s[1].z;
    return smoothstep(-.105, .105, q - mix(1.25, -1.55, s[0].w));
}

// Quiet, bluish camera picture behind the drawing.
V3 scanColor(V3 rgb, SCAN_DATA) {
    if (s[0].x <= 0.) return rgb;
    float gray = dot(rgb, V3(.299, .587, .114));
    return mix(rgb, V3(gray), .68 * s[0].z) * mix(V3(1.), V3(.33, .37, .46), s[0].z);
}
