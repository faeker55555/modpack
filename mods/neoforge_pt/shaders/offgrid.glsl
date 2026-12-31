// s-0668 (#6, #8): reconstruction for texels that are NOT on the world texel grid (plant quads, slanted faces, sloped liquid, mob / item skins). The grid filters
// find neighbours by texel coordinates, which these have none of, so they used to show their raw mean. Here the neighbours are the texels of pixels close by on
// screen that lie within OG_RADIUS blocks, face the same way and are of the same kind. As in the grid filters only LIGHT is shared, never surface colour, the
// result is a weighted mean of real samples, and the texel's own history is not touched.
const float OG_RADIUS = 0.3;       // blocks
const int OG_TAPS = 24;
vec4 offGridLight(uint idx, uint slot, uvec4 gk, vec4 own, float n0, float nCap) {
    Pix g = loadPix(idx);
    int W = int(view.z), H = int(view.w);
    ivec2 p = ivec2(int(idx) % W, int(idx) / W);
    float rpx = clamp(OG_RADIUS * view.w / (2.0 * view.x * max(g.pos.w, 0.1)), 3.0, 64.0);
    float rot = float(pcg(gk.x) >> 8u) * (6.2831853 / 16777216.0);     // by texel, not by frame: no flicker
    float wsum = 4.0 * max(min(n0, nCap), 1.0);
    vec4 sum = own * wsum;
    for (int i = 0; i < OG_TAPS; i++) {
        float r = rpx * sqrt((float(i) + 0.5) / float(OG_TAPS)), a = rot + float(i) * 2.3999632;
        ivec2 q = p + ivec2(round(r * vec2(cos(a), sin(a))));
        if (any(lessThan(q, ivec2(0))) || q.x >= W || q.y >= H) continue;
        uint j = uint(q.y * W + q.x);
        uvec4 nk = pix[j].k;
        // same kind: traced (bit 0), not directly lit (bit 2), off grid (bit 4), same cutout class (bit 17)
        if ((nk.z & 1u) == 0u || (nk.z & (4u | 16u)) != 0u || ((nk.z ^ gk.z) & 0x20000u) != 0u || nk.y == 0xFFFFFFFFu || nk.y == slot) continue;
        if (cache[nk.y].key != nk.x) continue;
        float n = float(cache[nk.y].count & CNT_MASK);
        if (n <= 0.0) continue;
        Pix o = loadPix(j);
        float facing = max(dot(o.nrm.xyz, g.nrm.xyz), 0.0);
        vec3 dp = o.pos.xyz - g.pos.xyz;
        float d2 = dot(dp, dp) / (OG_RADIUS * OG_RADIUS);
        if (d2 > 1.0) continue;
        float w = min(n, nCap) * facing * facing * facing * facing * (1.0 - 0.7 * d2);
        sum += cache[nk.y].rad * w;
        wsum += w;
    }
    return sum / wsum;
}
