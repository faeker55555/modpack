// s-0575: texel reconstruction with a learned latent (FrameParams.reconstruct = 3), port of latent_s0566/train_latent.py (--mode latent --L 4 --hidden 8 --pat 32).
// Every texel keeps 4 numbers z in [-1, 1]. The net reads each neighbour's z and the texel's own, returns a weight and a message per neighbour, and
// z' = tanh(weighted mean of the messages + linear(own inputs)). The shown light is still a weighted mean of real samples.
// z lives behind the filt array (one more vec4 per cache slot): (texel key, z01, z23, 0). The key makes a reused slot start from z = 0.
// Updated in place: a neighbour may already hold this frame's z (training was synchronous).
#include "latent_net.glsl"
#include "offgrid.glsl"
layout(set = 0, binding = 16, std430) buffer LatBuf { uvec4 lat[]; };
const uint REFRESH = 8u;
// s-0578: 'always on' (u2.x bit 16384): no hand-over to the raw mean, and no texel counts as better than this many paths, so the net keeps smoothing.
const float ALWAYS_N = 12.0;
float lg2(float x) { return log2(max(x, 1e-6)); }
vec4 latentOf(uint slot, uint key, uint base) {
    uvec4 e = lat[base + slot];
    return e.x == key ? vec4(unpackSnorm2x16(e.y), unpackSnorm2x16(e.z)) : vec4(0.0);
}
const ivec2 NB[32] = ivec2[32](
    ivec2(-2, -2), ivec2(-1, -2), ivec2(0, -2), ivec2(1, -2), ivec2(2, -2), ivec2(-2, -1), ivec2(-1, -1), ivec2(0, -1), ivec2(1, -1), ivec2(2, -1),
    ivec2(-2, 0), ivec2(-1, 0), ivec2(1, 0), ivec2(2, 0), ivec2(-2, 1), ivec2(-1, 1), ivec2(0, 1), ivec2(1, 1), ivec2(2, 1),
    ivec2(-2, 2), ivec2(-1, 2), ivec2(0, 2), ivec2(1, 2), ivec2(2, 2),
    ivec2(5, 0), ivec2(-5, 0), ivec2(0, 5), ivec2(0, -5), ivec2(4, 4), ivec2(4, -4), ivec2(-4, 4), ivec2(-4, -4));
void main() {
    uint tid = gl_GlobalInvocationID.x;
    if (tid >= winCount) return;
    uint idx = winList[tid];
    uvec4 gk = pix[idx].k;
    if ((gk.z & 1u) == 0u || (gk.w & 1u) == 0u || gk.y == 0xFFFFFFFFu) return;
    uint slot = gk.y;
    if (cache[slot].key != gk.x) return;
    float n0 = float(cache[slot].count & CNT_MASK);
    if (n0 <= 0.0) return;
    uint sy = cache[slot].st.y;
    uint age = (u0.x - (sy >> 8)) & 0xFFFFFFu;
    bool turn = ((u0.x + (gk.x >> 4)) & (REFRESH - 1u)) == 0u;
    if (n0 >= 48.0 && (sy >> 8) != 0u && age <= REFRESH && !turn) return;
    vec4 own = cache[slot].rad;
    float ve0 = tasVarEff(uintBitsToFloat(cache[slot].st.x), n0);
    bool always = (u2.x & 16384u) != 0u;
    float nCap = always ? ALWAYS_N : 65535.0;
    float rel0 = ve0 / max(min(n0, nCap), 1.0);
    if ((gk.z & 16u) == 0u && (always || rel0 >= 0.25 * ad0.z * ad0.z)) { filt[slot] = offGridLight(idx, slot, gk, own, n0, nCap); return; }
    // A settled or unfiltered surface shows its own mean, but its z is still read by neighbours, so keep that current (new ones every frame).
    bool useOwn = (gk.z & 16u) == 0u || (!always && rel0 < 0.25 * ad0.z * ad0.z);
    uint base = uint(cache.length());
    if (useOwn && lat[base + slot].x == gk.x && !turn) { filt[slot] = own; return; }
    cache[slot].st.y = (sy & 255u) | ((u0.x & 0xFFFFFFu) << 8);
    Pix g = loadPix(idx);
    ivec3 tc;
    int ax, a, b, face;
    texelGrid(g, tc, ax, a, b, face);
    vec3 sunC = lightCol.rgb * max(dot(g.nrm.xyz, lightDir.xyz), 0.0);
    float eps = tasDarkFloor();
    float l0 = noiseLum(own.rgb + sunC * own.w) + eps;
    float s0 = rel0 * l0 * l0;
    float pr0 = max(min(n0, nCap) / ve0, 1e-6);
    vec4 z = latentOf(slot, gk.x, base);
    // s-0650: 4 bytes per neighbour instead of 48 (less private memory). rad is re-read from the cache (not written by this pass),
    // z is read in the second loop, noise variance = l * l / precision, the distance follows from the NB index.
    uint S[32];                                      // cache slot | NB index << 26
    int cnt = 0;
    float ws = pr0, wl = l0 * pr0;
    float swn = 0.0, mn = 0.0, m2 = 0.0;             // running weighted mean / spread of the neighbours' luminance
    // 11 x 11 texels touch at most 4 x 4 tiles of 4 x 4
    ivec2 tl = ivec2(tc[a] - 5, tc[b] - 5) >> 2;
    int tileAt[16];
    uint tileMiss = 0u;                              // 2 bits per tile, counts 0..2
    for (int i = 0; i < 16; i++) { tileAt[i] = -1; }
    tileAt[((tc[a] >> 2) - tl.x) + 4 * ((tc[b] >> 2) - tl.y)] = int(slot & ~15u);
    for (int q = 0; q < 32; q++) {
        ivec3 t2 = tc;
        t2[a] += NB[q].x;
        t2[b] += NB[q].y;
        int ti = ((t2[a] >> 2) - tl.x) + 4 * ((t2[b] >> 2) - tl.y);
        uint k2 = texKey(t2, ax, face), ns = tileAt[ti] >= 0 ? uint(tileAt[ti]) | (k2 & 15u) : 0xFFFFFFFFu;
        if (ns == 0xFFFFFFFFu || cache[ns].key != k2 || (cache[ns].count & CNT_MASK) == 0u) {
            if (((tileMiss >> (2 * ti)) & 3u) > 1u) continue;
            ns = cacheFind(k2);
            if (ns == 0xFFFFFFFFu) { tileMiss += 1u << (2 * ti); continue; }
            tileAt[ti] = int(ns & ~15u);
        }
        float n = float(cache[ns].count & CNT_MASK);
        if (n <= 0.0) continue;
        vec4 r = cache[ns].rad;
        float ve = tasVarEff(uintBitsToFloat(cache[ns].st.x), n);
        n = min(n, nCap);
        float l = noiseLum(r.rgb + sunC * r.w) + eps;
        float r2 = float(NB[q].x * NB[q].x + NB[q].y * NB[q].y);
        float pr = n / ve;
        float w = pr * exp(-r2 * 0.12);
        ws += w;
        wl += w * l;
        swn += w;
        float dm = l - mn;
        mn += dm * w / max(swn, 1e-30);
        m2 += w * dm * (l - mn);
        S[cnt] = ns | (uint(q) << 26);
        cnt++;
    }
    float lg = wl / ws;
    float sp = (m2 + swn * (mn - lg) * (mn - lg)) / max(swn, 1e-6);
    float dl = lg2(l0) - lg2(lg), dl0 = clamp(dl, -4.0, 4.0), lp0 = lg2(pr0) * 0.15, lsp = lg2(sp / (lg * lg) + 1e-4) * 0.12;
    vec4 f00 = vec4(dl0 * 0.5, lp0, lsp, min(abs(dl), 4.0) * 0.5);
    float w0 = pr0 * exp(clamp(dot(LO0, f00) + dot(LO1, z) + LOB, -12.0, 12.0));
    vec4 sum = own * w0, msg = vec4(0.0);
    float wsum = w0, msum = 0.0;
    float llg = lg2(lg), den = s0 + 1e-4 * lg * lg;
    vec4 B0 = LA03 * z + LBA0, B1 = LA13 * z + LBA1;       // own z is the same for every neighbour
    for (int i = 0; i < cnt; i++) {
        uint ns = S[i] & 0x3FFFFFFu;
        float n = float(cache[ns].count & CNT_MASK);
        float ve = tasVarEff(uintBitsToFloat(cache[ns].st.x), n);
        float pr = min(n, nCap) / ve;
        ivec2 o = NB[S[i] >> 26];
        float r2 = float(o.x * o.x + o.y * o.y);
        vec4 r = cache[ns].rad;
        float l = noiseLum(r.rgb + sunC * r.w) + eps, d = l - l0;
        vec4 zi = latentOf(ns, cache[ns].key, base);
        vec4 i0 = vec4(clamp(lg2(l) - llg, -4.0, 4.0) * 0.5, dl0 * 0.5, lg2(pr) * 0.15, lp0);
        vec4 i1 = vec4(r2 * 0.08, lsp, log(1.0 + d * d / (den + l * l / pr)) * 0.4, r.w - own.w);
        vec4 h0 = max(LA00 * i0 + LA01 * i1 + LA02 * zi + B0, vec4(0.0)), h1 = max(LA10 * i0 + LA11 * i1 + LA12 * zi + B1, vec4(0.0));
        vec4 k0 = max(LB00 * h0 + LB01 * h1 + LBB0, vec4(0.0)), k1 = max(LB10 * h0 + LB11 * h1 + LBB1, vec4(0.0));
        float w = pr * exp(clamp(dot(LC0, k0) + dot(LC1, k1) + LCB, -12.0, 12.0));
        sum += r * w;
        wsum += w;
        msg += (LM0 * k0 + LM1 * k1 + LMB) * w;
        msum += w;
    }
    vec4 zn = tanh(msg / max(msum, 1e-9) + LU0 * f00 + LU1 * z + LUB);
    lat[base + slot] = uvec4(gk.x, packSnorm2x16(zn.xy), packSnorm2x16(zn.zw), 0u);
    filt[slot] = useOwn ? own : sum / max(wsum, 1e-9);
}
