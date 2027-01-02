// Texel-level rime (иней) and snow. The ONE source of the pattern: the raster overlay imports it with
// #moj_import and TexelRT compiles it into its ray tracing shaders, so both renderers cover the same texels.
// t = world texel (16 per block), n = axis aligned face normal, f = frost amount of the column, 0..1,
// below = side faces: texels under the top edge of the whole wall (negative or large = no edge here).
// Planar: nothing depends on the position inside a block, so a wall or floor is one continuous surface.
// Returns sRGB colour + coverage alpha.

uint faekHash(uint v) {
    uint s = v * 747796405u + 2891336453u;
    uint w = ((s >> ((s >> 28u) + 4u)) ^ s) * 277803737u;
    return (w >> 22u) ^ w;
}

float faekRand(ivec3 c, uint salt) {
    uint h = faekHash(uint(c.x) ^ faekHash(uint(c.y) ^ faekHash(uint(c.z) ^ salt)));
    return float(h >> 8u) * (1.0 / 16777216.0);
}

// value noise on a lattice of (1 << k) texels; integer cells keep it exact far from the world origin
float faekNoise(ivec3 t, int k, uint salt) {
    ivec3 c = t >> k;
    vec3 w = (vec3(t & ivec3((1 << k) - 1)) + 0.5) / float(1 << k);
    w = w * w * (3.0 - 2.0 * w);
    float a = mix(faekRand(c, salt), faekRand(c + ivec3(1, 0, 0), salt), w.x);
    float b = mix(faekRand(c + ivec3(0, 1, 0), salt), faekRand(c + ivec3(1, 1, 0), salt), w.x);
    float d = mix(faekRand(c + ivec3(0, 0, 1), salt), faekRand(c + ivec3(1, 0, 1), salt), w.x);
    float e = mix(faekRand(c + ivec3(0, 1, 1), salt), faekRand(c + ivec3(1, 1, 1), salt), w.x);
    return mix(mix(a, b, w.y), mix(d, e, w.y), w.z);
}

vec4 faekFrost(ivec3 t, vec3 n, float f, int below, bool ice) {
    if (f <= 0.02 || n.y < -0.5) return vec4(0.0);
    bool up = n.y > 0.5;
    float grain = faekRand(t, 11u);
    float big = faekNoise(t, 4, 23u);
    float mid = faekNoise(t, 2, 37u);
    float v = clamp((big - 0.5) * 1.3 + (mid - 0.5) * 0.7 + (grain - 0.5) * 0.3 + 0.5, 0.0, 1.0);
    // branching crystal veins: ridges of a second noise field
    float vein = 1.0 - abs(faekNoise(t, 3, 53u) + 0.35 * faekNoise(t, 1, 71u) - 0.675) * 2.6;

    float snow, rime;
    if (up) {
        snow = step(v, (f - 0.42) * 1.85);
        rime = step(v, f * 1.3);
    } else {
        int u = abs(n.x) > 0.5 ? t.z : t.x;
        int drip = 1 + int(faekRand(ivec3(u, int(n.x * 2.0 + n.z * 3.0), 0), 97u) * 4.0 * f);
        snow = f > 0.5 && below >= 0 && below < drip ? 1.0 : 0.0;    // snow lip over the top edge of the wall
        float patches = faekNoise(t, 5, 131u);                       // wind-blown patches a couple of blocks across
        rime = step(v, f * (0.16 + 0.55 * patches));
    }
    float spark = grain > 0.975 ? 0.07 : 0.0;
    if (ice) {                                                       // metal / polished: a clear glaze, no snow on it
        float wet = faekNoise(t, 4, 171u);
        if (v > f * 1.5) return vec4(0.0);
        bool streak = vein > 1.0 - 0.22 * f;
        float a = streak ? 0.75 : 0.28 + 0.3 * f * wet;
        vec3 c = streak ? vec3(0.88, 0.95, 1.0) : vec3(0.60, 0.79, 0.94) + (wet - 0.5) * 0.18;
        return vec4(min(c + spark * 2.0, vec3(1.0)), a);
    }
    if (snow > 0.5) {
        float shade = (grain - 0.5) * 0.05 + (mid - 0.5) * 0.08;
        return vec4(clamp(vec3(0.86, 0.89, 0.94) + shade + spark, 0.0, 1.0), 1.0);
    }
    if (rime > 0.5) {
        bool crystal = vein > 1.0 - 0.45 * f;
        float a = crystal ? 0.85 : 0.3 + 0.35 * f * grain;
        vec3 c = crystal ? vec3(0.90, 0.95, 1.0) : vec3(0.74, 0.84, 0.95);
        return vec4(min(c + spark, vec3(1.0)), a);
    }
    return vec4(0.0);
}
