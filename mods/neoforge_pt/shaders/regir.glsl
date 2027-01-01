// ------------------------------------------------------------------ ReGIR light grid (u2.x bit 16 = 65536)
// World-space cells of 4 blocks, toroidal 32x16x32 around the camera. Every slot of a cell holds ONE light point picked by RIS
// (REGIR_M candidates from the global light CDF, target = intensity / distance^2 to the cell), built by pass_regir without any ray.
// A path vertex resamples REGIR_K slots of its (jittered) cell against its own position and normal and traces at most ONE shadow ray.
// Only cells that a vertex asked for in the last 2 frames are built; an unbuilt cell falls back to the old CDF sample.
#ifndef REGIR_M
#define REGIR_M 24
#endif
#ifndef REGIR_K
#define REGIR_K 4
#endif
#ifndef REGIR_MISK
#define REGIR_MISK 8.0       // MIS: how much denser than the plain CDF the resampled light density is taken to be (both strategies use the same value)
#endif
#ifndef REGIR_ONESIDED
#define REGIR_ONESIDED 0     // 1 / -1: reject the back of opaque emitters by winding. OFF: winding is not reliable (harness lava lost 70% of its light with 1)
#endif
#ifndef REGIR_RR
#define REGIR_RR 0.08      // faint winners (luminance below this) get a shadow ray only with probability c / REGIR_RR; 0 = always trace
#endif
const ivec3 RG_DIM = ivec3(32, 16, 32);
const uint RG_CELLS = 32u * 16u * 32u, RG_SLOTS = 64u;
const float RG_CELL = 4.0;
// rgh: x = frame of the last query + 1, yzw = world cell. rgb: tag of the cell and frame that the slots were built for.
// rgs: 2 uvec4 per slot: {point (camera relative), W}, {Le rgb9e5, light normal oct, area pdf of the plain CDF, 1 = one sided}
layout(set = 0, binding = 20, std430) buffer RegirBuf { uvec4 rgh[16384]; uint rgb[16384]; uvec4 rgs[]; };

bool regirOn() { return (u2.x & 65536u) != 0u && lhead.x > 0u; }
float regirMisK() { return regirOn() ? REGIR_MISK : 1.0; }
ivec3 rgCamI() { return ivec3(int(u2.z), int(f3.w), int(u2.w)); }
uint rgIndex(ivec3 c) { ivec3 m = c & (RG_DIM - 1); return uint(m.x + RG_DIM.x * (m.y + RG_DIM.y * m.z)); }
uint rgTag(ivec3 c, uint frame) { return pcg(uint(c.x) ^ pcg(uint(c.y) ^ pcg(uint(c.z) ^ pcg(frame)))); }

// Cell of a (jittered) camera relative position; marks it as wanted. False: outside the grid or not built this frame.
bool rgLookup(vec3 P, inout uint rng, out uint idx) {
    vec3 j = vec3(rnd(rng), rnd(rng), rnd(rng)) - 0.5;
    ivec3 camI = rgCamI();
    ivec3 c = (ivec3(floor(P + j * RG_CELL + f3.xyz)) + camI) >> 2;
    ivec3 d = c - (camI >> 2);
    idx = 0u;
    if (any(lessThan(d, -RG_DIM / 2)) || any(greaterThanEqual(d, RG_DIM / 2))) return false;
    idx = rgIndex(c);
    if (rgh[idx].x != u0.x + 1u) rgh[idx] = uvec4(u0.x + 1u, uvec3(c));
    return rgb[idx] == rgTag(c, u0.x);
}

// One random slot of a cell: light point, normal, radiance, unbiased contribution weight W (area measure).
bool rgSlot(uint idx, inout uint rng, out vec3 q, out vec3 nL, out vec3 Le, out float W, out float pdfA, out bool oneSided) {
    uint s = 2u * (idx * RG_SLOTS + min(uint(rnd(rng) * float(RG_SLOTS)), RG_SLOTS - 1u));
    uvec4 a = rgs[s];
    q = uintBitsToFloat(a.xyz); W = uintBitsToFloat(a.w);
    nL = vec3(0.0, 1.0, 0.0); Le = vec3(0.0); pdfA = 0.0; oneSided = false;
    if (!(W > 0.0)) return false;
    uvec4 b = rgs[s + 1u];
    Le = unpackRGB9E5(b.x); nL = octDec32(b.y); pdfA = uintBitsToFloat(b.z); oneSided = b.w != 0u;
    return true;
}

// ReGIR next-event estimate, same units as lightNEE(). False = the grid cannot serve this point.
bool regirNEE(vec3 P, vec3 N, inout uint rng, out vec3 res) {
    res = vec3(0.0);
    uint idx;
    if (!rgLookup(P, rng, idx)) return false;
    vec3 o = P + N * 0.002;
    float wsum = 0.0, selT = 0.0, selCos = 0.0, selCosL = 0.0, selD2 = 1.0, selPdf = 0.0;
    vec3 selQ = vec3(0.0), selLe = vec3(0.0);
    for (int i = 0; i < REGIR_K; i++) {
        vec3 q, nL, Le;
        float W, pdfA;
        bool one;
        if (!rgSlot(idx, rng, q, nL, Le, W, pdfA, one)) continue;
        vec3 d = q - o;
        float d2 = dot(d, d);
        if (d2 < 1e-4) continue;
        vec3 wi = d * inversesqrt(d2);
        float cosV = dot(N, wi), cosL = one ? -dot(nL, wi) : abs(dot(nL, wi));
        if (cosV <= 0.0 || cosL < 1e-3) continue;             // behind the surface or the back of the lamp: never worth a ray
        float t = dot(Le, vec3(0.3, 0.5, 0.2)) * cosV * cosL / d2;
        if (!(t > 0.0)) continue;
        float w = t * W;
        wsum += w;
        if (rnd(rng) * wsum < w) { selQ = q; selLe = Le; selT = t; selCos = cosV; selCosL = cosL; selD2 = d2; selPdf = pdfA; }
    }
    if (!(selT > 0.0)) return true;
    float W = wsum / (float(REGIR_K) * selT);
    float pl = REGIR_MISK * selPdf * selD2 / selCosL, pb = selCos / PI;
    res = selLe * (selCos * selCosL / selD2 * W * (pl * pl / (pl * pl + pb * pb)));
    float c = dot(res, vec3(0.3, 0.5, 0.2));
    if (c < float(REGIR_RR)) {                                       // unbiased roulette on the shadow ray of a faint sample
        float pr = max(c / max(float(REGIR_RR), 1e-6), 0.05);
        if (rnd(rng) > pr) { res = vec3(0.0); return true; }
        res /= pr;
    }
    float dist = sqrt(selD2);
    if (occluded(o, (selQ - o) / dist, dist * 0.998 - 0.01)) res = vec3(0.0);
    return true;
}
