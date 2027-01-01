// Texel-level rime (иней) and snow. The ONE source of the pattern: the raster overlay imports it with
// #moj_import and TexelRT compiles it into its ray tracing shaders, so both renderers cover the same texels.
// t = world texel (16 per block), n = axis aligned face normal, f = frost amount of the column, 0..1.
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

vec4 faekFrost(ivec3 t, vec3 n, float f) {
    if (f <= 0.02 || n.y < -0.5) return vec4(0.0);
    bool up = n.y > 0.5;
    float grain = faekRand(t, 11u);
    float big = faekNoise(t, 4, 23u);
    float mid = faekNoise(t, 2, 37u);
    float v = clamp((big - 0.5) * 1.3 + (mid - 0.5) * 0.7 + (grain - 0.5) * 0.3 + 0.5, 0.0, 1.0);
    // branching crystal veins: ridges of a second noise field
    float vein = 1.0 - abs(faekNoise(t, 3, 53u) + 0.35 * faekNoise(t, 1, 71u) - 0.675) * 2.6;

    ivec2 uv = up ? t.xz : (abs(n.x) > 0.5 ? t.zy : t.xy);
    ivec2 l = uv & ivec2(15);
    float edge = 1.0 - float(min(min(l.x, 15 - l.x), min(l.y, 15 - l.y))) / 7.0;   // frost grows from block edges

    float snow, rime;
    if (up) {
        snow = step(v, (f - 0.42) * 1.85);
        rime = step(v - edge * 0.16, f * 1.25);
    } else {
        int below = 15 - (t.y & 15);                    // texels below the top edge of the block
        int drip = int(faekRand(ivec3(uv.x, t.y >> 4, int(n.x * 2.0 + n.z * 3.0)), 97u) * 6.0 * f);
        snow = f > 0.5 && below <= drip ? 1.0 : 0.0;    // snow lip hanging over the edge
        float fall = 1.0 - float(below) / 15.0;
        rime = step(v, f * (0.18 + 0.6 * fall * fall));
    }
    float spark = grain > 0.975 ? 0.07 : 0.0;
    if (snow > 0.5) {
        float shade = (grain - 0.5) * 0.05 + (mid - 0.5) * 0.08;
        return vec4(clamp(vec3(0.91, 0.94, 0.98) + shade + spark, 0.0, 1.0), 1.0);
    }
    if (rime > 0.5) {
        bool crystal = vein > 1.0 - 0.45 * f;
        float a = crystal ? 0.85 : 0.28 + 0.32 * f * grain + 0.15 * edge;
        vec3 c = crystal ? vec3(0.90, 0.95, 1.0) : vec3(0.74, 0.84, 0.95);
        return vec4(min(c + spark, vec3(1.0)), a);
    }
    return vec4(0.0);
}
