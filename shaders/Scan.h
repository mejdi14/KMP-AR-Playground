// Display pixels are top-left on both backends. s follows SkylineScan.advance.
// The contour controls sweep timing only. Fine edges come from the current image.
#ifdef __METAL_VERSION__
#define V2 float2
#define V3 float3
#define V4 float4
#define ANGLE atan2
#define SCAN_DATA constant float4 *s
#else
#define V2 vec2
#define V3 vec3
#define V4 vec4
#define ANGLE atan
#define SCAN_DATA vec4 s[15]
#endif

float bell(float x) { return exp(-x*x); }
float stroke(float d, float halfWidth) {
    return 1. - smoothstep(halfWidth - .7, halfWidth + .7, abs(d));
}
float segment(V2 p, V2 a, V2 b) {
    V2 v = b - a;
    return length(p - a - v * clamp(dot(p - a, v) / dot(v, v), 0., 1.));
}
// Small monoline numerals in the same coordinate system as their hit targets.
float numeral(V2 p, int i) {
    if (i == 0) return min(segment(p,V2(.06,-.34),V2(.06,.34)),
                           segment(p,V2(-.15,-.19),V2(.06,-.34)));
    if (i == 1) {
        float arc = abs(length(p - V2(0.,-.15)) - .19);
        if (p.y > -.15 && p.x < .13) arc = 1.;
        return min(arc, min(segment(p,V2(.157,-.045),V2(-.20,.34)),
                            segment(p,V2(-.20,.34),V2(.21,.34))));
    }
    V2 u = V2(p.x, abs(p.y) - .17);
    return u.x < 0. && u.y < -.075 ? 1. : abs(length(u) - .175);
}

float revealMask(V2 p, SCAN_DATA) {
    if (s[0].x <= 0.) return 1.;
    if (s[1].w <= 0.) return 0.;
    V4 circle = s[2 + int(max(0., s[1].y))];
    float q = (p.y - circle.y) / max(circle.z, 1.);
    return smoothstep(-.105,.105,q - mix(1.25,-1.55,s[1].w));
}

V3 scanColor(V3 rgb, V2 p, float contrast, SCAN_DATA) {
    V2 sizePx = s[0].xy;
    if (sizePx.x <= 0.) return rgb;
    V2 uv = p / sizePx;
    float unit = min(sizePx.x, sizePx.y);
    float px = max(.65, unit / 1200.);
    float t = s[0].z;
    float life = s[1].x;
    V3 ice = V3(.82,.94,1.05);
    V3 energyRGB = V3(0.);
    if (life > 0.) {
        float column = clamp(uv.x * 40. - .5, 0., 38.999);
        int a = int(column), b = a + 1;
        float roofY = mix(s[5+a/4][a%4], s[5+b/4][b%4], fract(column));
        float below = (uv.y - roofY) / max(.05, 1. - roofY);
        float edge = smoothstep(.015,.23,contrast);
        float coast = .12 * pow(abs(uv.x*2.-1.), 1.76);
        float d = s[0].w * 1.23 - coast - (1. - below) - .014 * edge;
        float mask = smoothstep(-.036,.016,below);
        float seen = smoothstep(-.012,.013,d);
        float wave = 2.85*bell(d/.010) + .64*bell(d/.028) + .29*bell(d/.081);
        float trail = .58*bell((d-.047)/.004) + .28*bell((d-.084)/.003);
        // Trace the detected roof and draw a fine survey lattice across the illuminated area.
        V2 grid = V2(p.x - .5*sizePx.x, p.y - roofY * sizePx.y);
        grid.x /= 1. + .28 * max(0., below);
        grid.y = mix(grid.y, p.y, .64);
        V2 cell = abs(fract(grid / (24.*px) + .5) - .5) * 24.*px;
        float lines = stroke(min(cell.x,cell.y),.46*px);
        float points = stroke(length(cell),1.32*px);
        float ridge = stroke((uv.y-roofY)*sizePx.y,1.3*px);
        float mesh = .18*lines + .89*points + .59*edge + .51*ridge;
        float light = wave + trail + 1.6*edge*bell((d-.031)/.055);
        energyRGB += ice * life * (mask*(light + seen*mesh) + .52*ridge*seen);
        rgb = mix(rgb, dot(rgb,V3(.299,.587,.114))*V3(.64,.79,.92), .44*mask*life*seen);
    }
    for (int i=0; i<3; ++i) {
        V4 circle = s[2+i];
        float r = circle.z, vis = circle.w;
        if (r <= 0. || vis <= 0.) continue;
        V2 v = p - circle.xy;
        if (abs(v.x) > r + .065*unit || v.y < -r - .12*unit || v.y > r) continue;
        V2 q = v/r;
        float l = length(q);
        float nz = sqrt(max(0.,1.-l*l));
        float lock = i == int(s[1].y) ? s[1].z : 0.;
        V3 ink = mix(ice,V3(.32,1.,.84),lock);
        float floorY = mix(.56,.48,lock);
        float cut = q.y - floorY - .175*nz;
        float inside = (1.-smoothstep(-.007,.007,cut))*(1.-smoothstep(.993,1.007,l));
        float sweep = smoothstep(-.15,.12,q.y-mix(.89,-1.25,vis));
        float theta = ANGLE(q.x,max(.0001,nz));
        float mer = abs(sin(theta*10.+t*.26))*r*.1*nz*sqrt(max(.01,1.-q.y*q.y));
        float lat = abs(sin(asin(clamp(q.y-.175*nz,-1.,1.))*14.))*r/14.;
        float wire = max(stroke(mer,.71*px),stroke(lat,.71*px));
        float rim = (1.-smoothstep(floorY,floorY+.03,q.y)) *
                    (1.65*stroke(length(v)-r,1.42*px)+.28*bell((length(v)-r)/(12.*px)));
        float shell = inside*(.055+.23*(1.-nz)*(1.-nz)+wire*(.24+.36*nz)) + rim;
        V2 base = V2(v.x,(v.y-floorY*r)/.185);
        float dr = length(base)-r*mix(.83,.92,lock);
        float pulse = fract(.61*t+.26*float(i));
        float foot = stroke(dr,2.7*px)*1.68 + bell(dr/(15.*px))*.41;
        foot += stroke(dr-12.*px,1.6*px)*step(.15,sin(ANGLE(base.y,base.x+.0001)*52.-t*1.2))*.9;
        foot += stroke(dr-pulse*42.*px,1.9*px)*.75*(1.-pulse);
        float front = q.y - mix(1.25,-1.55,s[1].w);
        float flash = (2.8*bell(front/.024)+.54*bell(front/.1))*inside;
        energyRGB += vis*(ink*(shell*sweep+foot*(1.-smoothstep(0.,.16,s[1].w)))+ice*flash);
        float label = vis*(1.-s[1].z);
        V2 badge = V2(v.x, v.y+r+.067*unit);
        float radius = .031*unit;
        float dist = length(badge);
        float stem = stroke(v.x,.73*px)*step(radius,badge.y)*step(v.y,-r);
        rgb *= 1. - .84*label*(1.-smoothstep(radius-1.,radius+1.,dist));
        energyRGB += ink*label*(stem+2.6*stroke(dist-radius,1.16*px)
                     + 3.2*stroke(numeral(badge/radius,i)*radius,.049*radius));
    }
    return 1. - (1.-rgb)*exp(-energyRGB);
}
