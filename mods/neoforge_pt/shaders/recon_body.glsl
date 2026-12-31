// s-0534 texel-space reconstruction (u2.x bit 8 = 256, FrameParams.reconstruct: 1 = fitted filter, 2 = small trained net). Runs over the frame's winner texels
// after pass_trace and writes the light the resolve pass shows into filt[slot]. The texel's own history in the cache is never touched, so nothing is blurred
// permanently and the result converges to the texel's own mean. Every value stays one constant per texel; only LIGHT is shared, never surface colour, so
// textures stay sharp. Input: what a texel remembers (mean light, sun visibility, relative variance, number of paths) and the same for its 24 coplanar
// neighbours on the texel grid. Both variants return a weighted mean of real samples, so neither can invent light.
// Trained / fitted offline against converged references (train_recon.py, constants in recon_net.glsl).
// Work is spent where it matters: young texels every frame, settled ones once per REFRESH frames (whole 4x4 tiles together, they share cache lines).
#include "recon_net.glsl"
#include "offgrid.glsl"
const uint REFRESH = 8u;
// s-0578: 'always on' (u2.x bit 16384): no hand-over to the raw mean, and no texel counts as better than this many paths, so the net keeps smoothing.
const float ALWAYS_N = 12.0;
float lg2(float x) { return log2(max(x, 1e-6)); }
void main() {
    uint tid = gl_GlobalInvocationID.x;
    if (tid >= winCount) return;
    uint idx = winList[tid];
    uvec4 gk = pix[idx].k;
    if ((gk.z & 1u) == 0u || (gk.w & 1u) == 0u || gk.y == 0xFFFFFFFFu) return;
    uint slot = gk.y;
    if (cache[slot].key != gk.x) return;
    float n0 = float(cache[slot].count & CNT_MASK);
    uint sy = cache[slot].st.y;
    uint age = (u0.x - (sy >> 8)) & 0xFFFFFFu;
    if (n0 >= 48.0 && (sy >> 8) != 0u && age <= REFRESH && ((u0.x + (gk.x >> 4)) & (REFRESH - 1u)) != 0u) return;
    cache[slot].st.y = (sy & 255u) | ((u0.x & 0xFFFFFFu) << 8);
    vec4 own = cache[slot].rad;
    float ve0 = tasVarEff(uintBitsToFloat(cache[slot].st.x), n0);
    bool always = (u2.x & 16384u) != 0u;
    float nCap = always ? ALWAYS_N : 65535.0;
    float rel0 = ve0 / max(min(n0, nCap), 1.0);
    if ((gk.z & 16u) == 0u && (always || rel0 >= 0.25 * ad0.z * ad0.z)) { filt[slot] = offGridLight(idx, slot, gk, own, n0, nCap); return; }
    if ((gk.z & 16u) == 0u || (!always && rel0 < 0.25 * ad0.z * ad0.z)) { filt[slot] = own; return; }
    Pix g = loadPix(idx);
    ivec3 tc;
    int ax, a, b, face;
    texelGrid(g, tc, ax, a, b, face);
    vec3 sunC = lightCol.rgb * max(dot(g.nrm.xyz, lightDir.xyz), 0.0);
    float eps = tasDarkFloor();
    float l0 = noiseLum(own.rgb + sunC * own.w) + eps;
    float s0 = rel0 * l0 * l0;
    float pr0 = min(n0, nCap) / ve0;
#ifdef RECON_NET
    vec4 R[24];
    vec4 Q[24];                                      // luminance, precision, noise variance, squared distance
    int cnt = 0;
    float ws = pr0, wl = l0 * pr0;
#else
    float w0 = pow(pr0, RK_PREC);
    vec4 sum = own * w0;
    float wsum = w0;
#endif
    // s-0535: the neighbourhood touches at most 2 x 2 tiles of 4 x 4 texels, and the texels of a tile lie next to each other in the table. So a tile is searched once
    // and its other texels are read from the same place. Searching all 24 one by one took up to 8 reads each once the table was full (long flights).
    ivec2 tl = ivec2(tc[a] - 2, tc[b] - 2) >> 2;
    int tileAt[4] = int[4](-1, -1, -1, -1), tileMiss[4] = int[4](0, 0, 0, 0);
    tileAt[((tc[a] >> 2) - tl.x) + 2 * ((tc[b] >> 2) - tl.y)] = int(slot & ~15u);
    for (int dy = -2; dy <= 2; dy++) for (int dx = -2; dx <= 2; dx++) {
        if (dx == 0 && dy == 0) continue;
        ivec3 t2 = tc;
        t2[a] += dx;
        t2[b] += dy;
        int ti = ((t2[a] >> 2) - tl.x) + 2 * ((t2[b] >> 2) - tl.y);
        uint k2 = texKey(t2, ax, face), ns = tileAt[ti] >= 0 ? uint(tileAt[ti]) | (k2 & 15u) : 0xFFFFFFFFu;
        if (ns == 0xFFFFFFFFu || cache[ns].key != k2 || (cache[ns].count & CNT_MASK) == 0u) {
            if (tileMiss[ti] > 1) continue;            // mostly out of sight: two full searches are enough
            ns = cacheFind(k2);
            if (ns == 0xFFFFFFFFu) { tileMiss[ti]++; continue; }
            tileAt[ti] = int(ns & ~15u);
        }
        vec4 r = cache[ns].rad;
        float n = float(cache[ns].count & CNT_MASK);
        float ve = tasVarEff(uintBitsToFloat(cache[ns].st.x), n);
        n = min(n, nCap);
        float l = noiseLum(r.rgb + sunC * r.w) + eps;
        float s = ve / n * l * l;
        float r2 = float(dx * dx + dy * dy);
#ifdef RECON_NET
        float pr = n / ve;
        float w = pr * exp(-r2 * 0.12);
        ws += w;
        wl += w * l;
        R[cnt] = r;
        Q[cnt++] = vec4(l, pr, s, r2);
#else
        float d = l - l0;
        float w = pow(n / ve, RK_PREC) * exp(-r2 * RK_R2 - d * d / (RK_TOL * (s0 + s) + RK_FLOOR * l0 * l0));
        sum += r * w;
        wsum += w;
#endif
    }
#ifdef RECON_NET
    float lg = wl / ws;                              // guide: plain weighted mean of the neighbourhood
    float sp = 0.0, swn = 0.0;
    for (int i = 0; i < cnt; i++) {
        float w = Q[i].y * exp(-Q[i].w * 0.12), d = Q[i].x - lg;
        sp += d * d * w;
        swn += w;
    }
    sp /= max(swn, 1e-6);
    float dl0 = clamp(lg2(l0) - lg2(lg), -4.0, 4.0), lp0 = lg2(pr0) * 0.15, lsp = lg2(sp / (lg * lg) + 1e-4) * 0.12;
    // inputs that are the same for all neighbours are folded into the first layer's bias
    vec4 c0 = vec4(0.0, dl0 * 0.5, 0.0, lp0), c1 = vec4(0.0, lsp, 0.0, 0.0);
    vec4 B0 = NA00 * c0 + NA01 * c1 + NBA0, B1 = NA10 * c0 + NA11 * c1 + NBA1;
    float w0 = pr0 * exp(clamp(dot(NO, vec4(dl0 * 0.5, lp0, lsp, min(abs(dl0), 4.0) * 0.5)) + NBO, -12.0, 12.0));
    vec4 sum = own * w0;
    float wsum = w0;
    float llg = lg2(lg), den = s0 + 1e-4 * lg * lg;
    for (int i = 0; i < cnt; i++) {
        float d = Q[i].x - l0;
        vec4 f0v = vec4(clamp(lg2(Q[i].x) - llg, -4.0, 4.0) * 0.5, 0.0, lg2(Q[i].y) * 0.15, 0.0);
        vec4 f1v = vec4(Q[i].w * 0.08, 0.0, log(1.0 + d * d / (den + Q[i].z)) * 0.4, R[i].w - own.w);
        vec4 h0 = max(NA00 * f0v + NA01 * f1v + B0, vec4(0.0)), h1 = max(NA10 * f0v + NA11 * f1v + B1, vec4(0.0));
        vec4 k0 = max(NB00 * h0 + NB01 * h1 + NBB0, vec4(0.0)), k1 = max(NB10 * h0 + NB11 * h1 + NBB1, vec4(0.0));
        float w = Q[i].y * exp(clamp(dot(NC0, k0) + dot(NC1, k1) + NBC, -12.0, 12.0));
        sum += R[i] * w;
        wsum += w;
    }
#endif
    filt[slot] = sum / max(wsum, 1e-9);
}
