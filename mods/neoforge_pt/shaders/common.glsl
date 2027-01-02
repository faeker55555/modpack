// TexelRT shared definitions. Included by pass_primary / pass_trace / pass_resolve.
// All geometry lives in camera-relative space: camera at the origin, sections are TLAS instances
// translated by (sectionOrigin - cameraPos) computed in double precision on the CPU.
#extension GL_EXT_ray_query : require
#extension GL_EXT_buffer_reference : require
#extension GL_EXT_buffer_reference2 : require
#extension GL_EXT_shader_explicit_arithmetic_types_int64 : require

#ifdef TRACE_1D
layout(local_size_x = 64) in;
#else
layout(local_size_x = 8, local_size_y = 8) in;
#endif

struct Vertex { float x, y, z, u, v; uint tint; uint info; uint pad; };
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer VertBuf { Vertex v[]; };

struct SectionInfo {
    uint64_t vertAddr;
    int ox, oy, oz;      // section origin in blocks (world, integer)
    uint nOpaque;
    float rx, ry, rz;    // section origin relative to the camera this frame
    uint nCutout;        // s-0537: top bit = the sun may come through glass or water here (RtRenderer.markTinted)
};

struct Pix {
    vec4 pos;   // xyz: texel centre (camera relative), w: primary hit distance
    vec4 nrm;   // xyz: geometric facing normal
    vec4 alb;   // rgb albedo (linear), a = emission 0..1
    uvec4 k;    // x key, y cache slot, z bit0 surface hit / 0 = sky, bit1 metal, bit2 entity, bits 8..15 labPBR subsurface scattering (0..255), w 1 = frame winner for this texel
    vec4 sn;    // xyz: shading normal (labPBR normal map), w: ambient occlusion
    vec4 sp;    // rgb: specular F0 (metals: albedo / hardcoded metal), w: GGX alpha
};

// cache entry: rad.rgb = cosine-averaged INDIRECT radiance (sun at the texel itself is excluded),
//              rad.w   = averaged sun visibility 0..1 (soft shadow), used with the per-pixel shading normal.
//              refl.rgb = temporally accumulated glossy reflection radiance of the texel (written by pass B, winner only),
//              refl.w   = averaged sun visibility seen THROUGH the texel from behind (subsurface scattering texels only, see sssSunVis),
//              rmeta    = bits 0..7 effective reflection history length (0 = none yet), bits 8..31 octahedral view direction
//                         the reflection was traced for (history is cut when the view moves, more for sharper surfaces).
//              count    = bits 0..15 history length, bits 16..31 invalidation epoch the texel has caught up with (see applyInvalidation in pass_primary).
//              st       = adaptive sampler state (TexelAS, see docs/SAMPLER_RESEARCH.md), written by pass_trace only:
//                st.x float bits: relative per-path variance nu2 of the texel's luminance estimate (0 = unknown, prior is used),
//                st.y outlier suspicion (0 none, 1 last probe too bright, 2 too dark; two strikes in a row = real change),
//                st.z (frame << 4) | paths traced that frame (0..15),  st.w float bits: drift clock the texel last caught up with.
//              With TexelAS on, `count` is the effective number of PATHS in the history (decayed by drift), otherwise frames.
//              64 B = one aligned half cache line; 2^25 entries = exactly 2 GiB, so every byte offset still fits in an int32.
struct CacheEntry { uint key; uint frame; uint count; uint rmeta; vec4 rad; vec4 refl; uvec4 st; };
const uint CNT_MASK = 0xFFFFu;

layout(set = 0, binding = 0) uniform accelerationStructureEXT tlas;
layout(set = 0, binding = 1) uniform sampler2D atlas;
layout(set = 0, binding = 2, std430) readonly buffer Sections { SectionInfo sec[]; };
// s-0534: the G-buffer in memory is packed to 48 B per pixel (was 96: 200 MB per 1080p frame, written and read again). `pos` and `k` are stored as they are
// and may be read directly; everything else goes through loadPix() / storePix().
struct PixP { vec4 pos; uvec4 k; uint nrm; uint alb; uint sn; uint sp; };
layout(set = 0, binding = 3, std430) buffer GBuf { PixP pix[]; };
vec2 octWrap(vec2 v) { return (1.0 - abs(v.yx)) * vec2(v.x >= 0.0 ? 1.0 : -1.0, v.y >= 0.0 ? 1.0 : -1.0); }
vec2 octE(vec3 v) { v /= (abs(v.x) + abs(v.y) + abs(v.z)); return v.y >= 0.0 ? v.xz : octWrap(v.xz); }
vec3 octD(vec2 e) { vec3 v = vec3(e.x, 1.0 - abs(e.x) - abs(e.y), e.y); if (v.y < 0.0) v.xz = octWrap(v.xz); return normalize(v); }
uint octEnc32(vec3 n) { return packSnorm2x16(octE(n)); }          // axis aligned normals survive exactly
vec3 octDec32(uint u) { return octD(unpackSnorm2x16(u)); }
layout(set = 0, binding = 4, std430) buffer Cache { CacheEntry cache[]; };
#ifdef UPSCALE
layout(set = 0, binding = 5, std430) readonly buffer OutBuf { uint outPix[]; };
layout(set = 0, binding = 14, std430) writeonly buffer UpBuf { uint upPix[]; };   // s-0370: window-resolution result of pass_upscale
#else
layout(set = 0, binding = 5, std430) writeonly buffer OutBuf { uint outPix[]; };
#endif
// s-0361: dense list of the pixels that trace this frame (filled by pass_compact). Words 0..2 = indirect dispatch (groups of 64, 1, 1), 3 = count.
// s-0534: words 4..7: meterSum / meterN = log-luminance sum and weight of the resolved frame (auto exposure), read back by the CPU.
layout(set = 0, binding = 13, std430) buffer WinBuf { uint winGroups; uint winOne0; uint winOne1; uint winCount; uint meterSum; uint meterN; uint meterLin; uint winWant; uint winList[]; };   // winWant (s-0535): paths all winners ask for this frame, in 1/16
// s-0686: faek_frost columns (top+2048) << 8 | frost, see FrostApi
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer FrostBuf { uint c[]; };
layout(set = 0, binding = 6, std140) uniform Frame {
    vec4 camRight;
    vec4 camUp;
    vec4 camFwd;
    vec4 view;     // x tan(fovY/2), y aspect, z width, w height
    vec4 lightDir; // xyz direction towards the active light (sun or moon), w day factor 0..1
    vec4 lightCol; // rgb light colour (already cos-weighted units: E/pi), w sky intensity
    uvec4 u0;      // x frame, y debug view, z bounces, w paths per texel per frame
    vec4 f0;       // x exposure, y emission scale, z texels per block, w history cap
    uvec4 u1;      // x cache mask, y section count, z pbr flags (1 materials, 2 reflections, 4 pbr emission)
    vec4 f1;       // x normal strength, y ao strength, z reflection strength
    vec4 f2;       // x fog density, y cave multiplier, z fog base height (world y), w camera world y
    uvec4 u2;      // x flags: 1 MIS, 2 fog, 4 camera in lava, 8 cached fog, 16 trilinear fog, 32 spatial reuse, 64 spectral GI; y fog steps; z,w floor(camera world x), floor(camera world z)
    vec4 f3;       // xyz fractional part of the camera world position, w floor(camera world y)
    uvec4 ev0;     // x edit-invalidation epoch (events sent by Java so far, low 16 bits are used), y ring size (32)
    vec4 evA[32];  // ring of block edit events (slot = (epoch - 1) & 31): xyz camera-relative centre, w influence radius in blocks
    vec4 evB[32];  // x radius (blocks) inside which the texel history is dropped completely, y length of the sun shadow cone (0 = none)
    vec4 ad0;      // TexelAS: x drift clock (mod 4096), y spp budget scale 0..1, z target relative standard error, w outlier z threshold
    uvec4 ad1;     // TexelAS: x flags (1 = adaptive), y max paths per texel and frame, z probe period (frames), w deficit horizon (frames)
    vec4 water0;   // x volume steps (0 = single step), y vanilla look, z refraction, w sun shadow samples in the volume
    vec4 water1;   // x extinction scale, y reflection scale, z sun in-scatter scale, w ambient in-scatter scale
    vec4 anim0;    // s-0368 animated sprites: x = v scale of the original atlas in the animated atlas, y = animation count
    uvec4 anim[64]; // per animation: x = float vAdd, y = float vStep, z = frame count, w = frametime ticks | interpolate << 8
    vec4 hl0;      // s-0537 light in the player's hand: xyz position (camera relative), w reach in blocks (0 = none)
    vec4 hl1;      // rgb its colour x strength (E/pi at one block), w rain wetness 0..1
    uvec4 fx;      // x: 1 sunlight is filtered by glass and water, 2 caustics; y: 1 = stained glass or ice is near (coloured shafts); z: float bits, strength of the caustics; w: float bits, snow glitter strength (0 = off)
    ivec4 lodOrigin;       // xy: origin chunk (camChunkX - 32, camChunkZ - 32); zw: real sections [minY, maxY]
    uvec4 lodMask[32];     // 64x64 chunk bitmask of fully resident real chunks (suppresses LoD inside real geometry)
    vec4 il;          // s-0666: x dropped-item light count, y 1 = far haze on
    vec4 ilP[8];      // dropped glowing items: xyz camera-relative position, w reach
    vec4 ilC[8];      // rgb colour x strength, same scale as hl1
    vec4 hz[8];       // s-0666: per compass direction (32 sectors, angle atan(z, x)) the distance where the loaded terrain ends
    uint64_t frostAddr; uint frostOn; float frostFar;   // frostOn: bit 0 = faek_frost, bits 8..15 = snowfall traced as flakes (s-0704)
    // s-0686: rime / snow (faek_frost); frostFar = typical amount beyond the window
};
// s-0368: the atlas texture is the original block atlas in its top part plus every frame of every animated sprite below it.
// `animId` (the vertex `pad` field, 0 = static) selects the frame at the current time (f1.w); frames come in mcmeta order.
vec4 atlasTex(vec2 uv, int animId, float lod) {
    float v = uv.y * anim0.x;
    if (animId > 0 && animId <= int(anim0.y)) {
        uvec4 e = anim[animId - 1];
        float vAdd = uintBitsToFloat(e.x), vStep = uintBitsToFloat(e.y);
        int n = int(e.z);
        float ft = float(max(1u, e.w & 255u));
        float fk = f1.w * 20.0 / ft;                     // seconds -> ticks -> frames
        float k0 = mod(floor(fk), float(n));
        vec4 a = textureLod(atlas, vec2(uv.x, v + vAdd + k0 * vStep), lod);
        if (((e.w >> 8u) & 1u) != 0u && n > 1) {         // mcmeta "interpolate": crossfade to the next frame
            float k1 = mod(k0 + 1.0, float(n));
            vec4 b = textureLod(atlas, vec2(uv.x, v + vAdd + k1 * vStep), lod);
            return mix(a, b, fract(fk));
        }
        return a;
    }
    return textureLod(atlas, vec2(uv.x, v), lod);
}

layout(set = 0, binding = 7) uniform sampler2D atlasN;   // labPBR _n  (rg normal xy, b ao, a height)
layout(set = 0, binding = 8) uniform sampler2D atlasS;   // labPBR _s  (r smoothness, g f0 / metal, b porosity|sss, a emission)
layout(set = 0, binding = 10, std430) readonly buffer Lights { uvec4 lhead; uvec4 lt[]; };   // emissive triangles: x count, y total weight (float bits), z 1 = list capped, w cut weight (float bits): lights with weight <= w are not in the list
// World-space volumetric fog cell cache (hash of cells whose size grows with distance, see applyFogCached): cell-averaged
// air openness, sun visibility and emissive in-scatter. 32 B per cell, FOG_CELLS entries, no probing (a collision overwrites).
struct FogCell { uint key; uint stamp; float open; float sun; vec4 lt; };   // lt.rgb emissive in-scatter, lt.w sample count
layout(set = 0, binding = 11, std430) buffer FogBuf { FogCell fog[]; };
layout(set = 0, binding = 12, std430) buffer RsvBuf { uvec4 rsv[]; };   // texel light reservoirs, 2 x uvec4 (32 B) per cache slot; only touched when u2.x bit 5 (32) is set (see 'texel light reservoirs' at the end of this file)
layout(set = 0, binding = 16, std430) buffer FiltBuf { vec4 filt[]; };      // s-0534: reconstructed light per cache slot (pass_recon), only with u2.x bit 8 (256)
const uint FOG_MASK = (1u << 19) - 1u;
const int SKY_W = 64, SKY_H = 48;
const int FROX_W = 128, FROX_H = 72, FROX_D = 24;                            // s-0534 froxel fog grid (pass_fog)
layout(set = 0, binding = 18, std430) buffer FroxBuf { vec4 frox[]; };     // rgb light scattered towards the eye up to the slice end, a transmittance
layout(set = 0, binding = 17, std430) buffer SkyBuf { vec4 sky[]; };       // s-0534: sky lookup table (pass_sky): azimuth from the sun x sqrt(elevation)
layout(set = 0, binding = 9) uniform sampler2D atlasE;   // runtime entity texture atlas (mobs, players, items with own textures)

// vertex `info` bits: 0..3 block light emission, 0x100 alpha tested, 0x200 water surface (only water rays see it),
// 0x400 dynamic entity (shaded directly, no texel cache), 0x800 sample atlasE instead of atlas.
const uint INFO_CUTOUT = 0x100u, INFO_WATER = 0x200u, INFO_ENTITY = 0x400u, INFO_ENTATLAS = 0x800u, INFO_GLASS = 0x1000u, INFO_ONESIDED = 0x2000u, INFO_EMAP = 0x4000u;
// s-0565: INFO_CLEAR = cutout-layer glass (glass, panes): its see-through texels (alpha 0) are glass surfaces too. INFO_ICE = translucent ice (IOR 1.31, frosted).
const uint INFO_CLEAR = 0x10u, INFO_ICE = 0x20u;
// s-0565 (u-0117): INFO_SELF = the first-person player's own body. Camera, shadow and bounce rays pass through it; mirror rays (traceMirror) see it.
const uint INFO_SELF = 0x40u;
const uint INFO_LEAVES = 0x200000u, INFO_ICEBLOCK = 0x400000u;   // s-0704
const uint INFO_BODY = 0x100000u;   // s-0703: cutout-layer face of a solid block: not a thin sheet for SSS
bool gMirror = false;
// INFO_FLAT (s-0459): terrain LOD cell. tint = albedo (no texture, no labPBR), u/v = cell centre (section local x/z), pad = LOD level.
const uint INFO_FLAT = 0x8000u;
const uint INFO_TILED = 0x80u;      // s-0578: merged block faces (QuadMerger): UVs repeat inside the sprite rectangle given by pad (texels) and info bits 16..19 (log2 size)
// s-0457: labPBR (_n/_s atlases) is addressed with block-atlas uvs, so it applies to every hit that samples the block atlas: terrain AND captured
// block models (Sable sub-level blocks, falling blocks, ...). Only skins in the runtime entity atlas (INFO_ENTATLAS) have no labPBR.
bool hasLabPbr(uint info) { return (info & (INFO_ENTATLAS | INFO_FLAT)) == 0u; }
// INFO_GLASS (translucent render layer: stained glass, ice, slime ...): with u1.z bit 32 only texels with alpha <= GLASS_SOLID_ALPHA are
// translucent; they are invisible to regular rays (GI, shadows, reflections) and composited by traceTransl() in the resolve pass.
const float GLASS_SOLID_ALPHA = 0.96;
// labPBR subsurface scattering (u1.z bit 64): thickness (blocks) of the layer sun light may cross, see sssSunVis().
const float SSS_THICKNESS = 1.8;
const float SSS_BLUR = 0.40;          // s-0369: radius (blocks) of the random disc the SSS sun ray starts from
const float SSS_LAYER_TRANS = 0.6;    // s-0369: sun transmission of every extra leaf layer
const int SSS_MAX_LAYERS = 5;
// u1.z bits: 1 labPBR, 2 pbr reflections, 4 pbr emission, 8 water, 16 texel-perfect reflections, 32 translucent glass, 64 labPBR subsurface scattering.  u1.w: camera submerged.  f1.w: time (s).

const float PI = 3.14159265;

// ------------------------------------------------------------------ froxel fog (s-0534)
const float FROX_FAR = 160.0;
float froxEnd(int k) { float x = float(k + 1) / float(FROX_D); return FROX_FAR * x * x; }        // slice ends grow quadratically: 0.3 blocks at the eye, 13 at the far end
vec4 froxTap(ivec2 c, int k) { return k < 0 ? vec4(0.0, 0.0, 0.0, 1.0) : frox[(k * FROX_H + c.y) * FROX_W + c.x]; }
vec4 fogLookup(vec2 uv, float dist) {
    vec2 q = uv * vec2(float(FROX_W), float(FROX_H)) - 0.5;
    ivec2 b = ivec2(floor(q));
    vec2 f = q - vec2(b);
    float z = sqrt(clamp(dist / FROX_FAR, 0.0, 1.0)) * float(FROX_D) - 1.0;                      // continuous slice index, -1 = at the eye
    int k = int(floor(z));
    float fz = z - float(k);
    ivec2 lo = clamp(b, ivec2(0), ivec2(FROX_W - 1, FROX_H - 1)), hi = clamp(b + 1, ivec2(0), ivec2(FROX_W - 1, FROX_H - 1));
    int k1 = min(k + 1, FROX_D - 1);
    vec4 a = mix(mix(froxTap(lo, k), froxTap(ivec2(hi.x, lo.y), k), f.x), mix(froxTap(ivec2(lo.x, hi.y), k), froxTap(hi, k), f.x), f.y);
    vec4 c = mix(mix(froxTap(lo, k1), froxTap(ivec2(hi.x, lo.y), k1), f.x), mix(froxTap(ivec2(lo.x, hi.y), k1), froxTap(hi, k1), f.x), f.y);
    return mix(a, c, fz);
}

// ------------------------------------------------------------------ TexelAS helpers
// Scalar used to judge noise: linear, red-weighted a bit more than luma so red-lit caves (ore, lava) do not look 'converged'.
float noiseLum(vec3 c) { return dot(c, vec3(0.4, 0.4, 0.2)); }
const float TAS_PRIOR_N = 6.0;       // pseudo samples of the unit-variance prior mixed into every variance estimate
float tasDarkFloor() { return 4e-4 / max(f0.x, 1e-3); }   // radiance below which noise is invisible after exposure + gamma
float tasVarEff(float nu2, float n) { return (nu2 * n + TAS_PRIOR_N) / (n + TAS_PRIOR_N); }
// s-0535: paths a texel wants this frame (TexelAS, before any budget). nEff = effective paths in its history, 0 = fresh.
float texelPaths(float nu2, float nEff, float capN) {
    if (nEff <= 0.0) return float(ad1.y);
    float nReq = max(min(tasVarEff(nu2, nEff) / (ad0.z * ad0.z), 0.75 * capN), min(4.0, 0.75 * capN));
    float deficit = nReq - nEff;
    return deficit > 0.0 ? clamp(deficit / float(max(ad1.w, 1u)), 1.0, float(ad1.y)) : 1.0 / float(max(ad1.z, 1u));
}
// The class of that wish goes through the g-buffer in 3 spare bits (k.w bits 1..3): 0 = probe only, 1..7 = 1, 2, 3, 4, 6, 9, 15 paths.
const float WANT_PATHS[8] = float[8](0.0, 1.0, 2.0, 3.0, 4.0, 6.0, 9.0, 15.0);
uint wantClass(float w) { return w < 0.75 ? 0u : w < 1.5 ? 1u : w < 2.5 ? 2u : w < 3.5 ? 3u : w < 5.0 ? 4u : w < 7.5 ? 5u : w < 12.0 ? 6u : 7u; }

// ------------------------------------------------------------------ rng / hashing
uint pcg(uint v) {
    uint s = v * 747796405u + 2891336453u;
    uint w = ((s >> ((s >> 28u) + 4u)) ^ s) * 277803737u;
    return (w >> 22u) ^ w;
}
float rnd(inout uint s) {
    s = s * 747796405u + 2891336453u;
    uint w = ((s >> ((s >> 28u) + 4u)) ^ s) * 277803737u;
    w = (w >> 22u) ^ w;
    return float(w) * (1.0 / 4294967296.0);
}
uint hashKey(ivec3 w, int f) {
    uint h = pcg(uint(w.x));
    h = pcg(h ^ uint(w.y));
    h = pcg(h ^ uint(w.z));
    h = pcg(h ^ uint(f) ^ 0x9E3779B9u);
    return max(h, 1u);
}
// Cache key of a block-face texel (s-0534): 4 x 4 neighbouring texels of a face share a run of 16 cache slots (low 4 bits = position in the tile, rest = hash of
// the tile), so neighbouring pixels and the reconstruction filter hit the same cache lines. Probing steps by whole tiles (16 slots).
const uint PROBE_STEP = 16u;
uint texKey(ivec3 w, int ax, int face) {
    int a = ax == 0 ? 1 : 0, b = ax == 2 ? 1 : 2;
    uint lo = uint(w[a] & 3) | (uint(w[b] & 3) << 2);
    w[a] >>= 2;
    w[b] >>= 2;
    return (max(hashKey(w, face), 16u) & ~15u) | lo;
}
vec3 cosSample(vec3 n, inout uint s) {
    float u1 = rnd(s), u2 = rnd(s);
    float r = sqrt(u1), phi = 6.2831853 * u2;
    vec3 t = abs(n.y) < 0.99 ? normalize(cross(n, vec3(0, 1, 0))) : vec3(1, 0, 0);
    vec3 b = cross(n, t);
    return normalize(t * (r * cos(phi)) + b * (r * sin(phi)) + n * sqrt(max(0.0, 1.0 - u1)));
}

// ------------------------------------------------------------------ camera / sky
vec3 camRay(ivec2 p) {
    vec2 res = view.zw;
    vec2 ndc = vec2((float(p.x) + 0.5) / res.x * 2.0 - 1.0, 1.0 - (float(p.y) + 0.5) / res.y * 2.0);
    return normalize(camFwd.xyz + camRight.xyz * (ndc.x * view.x * view.y) + camUp.xyz * (ndc.y * view.x));
}
// s-0534: physically based sky from the lookup table. Below the horizon: the horizon colour fading to a dim ground bounce.
vec3 skyLut(vec3 d) {
    vec3 sun = lightDir.w > 0.0 ? lightDir.xyz : -lightDir.xyz;
    float dl = max(length(d.xz), 1e-5), sl = length(sun.xz);
    float ca = sl > 1e-4 ? clamp(dot(d.xz, sun.xz) / (dl * sl), -1.0, 1.0) : 1.0;
    float x = acos(ca) * (float(SKY_W - 1) / PI);
    float y = sqrt(asin(clamp(d.y, 0.0, 1.0)) * (2.0 / PI)) * float(SKY_H - 1);
    int x0 = min(int(x), SKY_W - 2), y0 = min(int(y), SKY_H - 2);
    float fx = x - float(x0), fy = y - float(y0);
    int i = y0 * SKY_W + x0;
    vec3 c = mix(mix(sky[i].rgb, sky[i + 1].rgb, fx), mix(sky[i + SKY_W].rgb, sky[i + SKY_W + 1].rgb, fx), fy);
    if (d.y < 0.0) c *= mix(1.0, 0.35, clamp(-d.y * 3.0, 0.0, 1.0));
    return c;
}
bool skyOn() { return (u2.x & 512u) != 0u; }
vec3 skyRadiance(vec3 d) {
    if (skyOn()) {                    // light from the sky: single scattering alone is bluer than a real clear sky, so part of the colour is taken out (what the eye sees keeps it)
        vec3 c = skyLut(d);
        return mix(vec3(dot(c, vec3(0.28, 0.50, 0.22))), c, 0.55);
    }
    float day = lightDir.w;
    float h = clamp(d.y, -1.0, 1.0);
    vec3 zen = mix(vec3(0.008, 0.012, 0.035), vec3(0.16, 0.34, 0.85), day);
    vec3 hor = mix(vec3(0.015, 0.02, 0.045), vec3(0.62, 0.72, 0.88), day);
    vec3 c = mix(hor, zen, pow(clamp(h, 0.0, 1.0), 0.45));
    if (h < 0.0) c = mix(hor, hor * 0.35, clamp(-h * 3.0, 0.0, 1.0));
    return c * lightCol.w;
}

// s-0534: what an eye (or a mirror) sees when nothing is in the way: sky, square sun and moon (8 x 8 texels like the vanilla sprites), stars, block clouds.
// GI rays use skyRadiance() only: the sun is sampled by its own shadow rays and must not be counted twice.
float skyHash(ivec2 c, uint s) { return float(pcg(uint(c.x) ^ pcg(uint(c.y) ^ s)) >> 8) * (1.0 / 16777216.0); }
float cloudNoise(vec2 p) {
    ivec2 i = ivec2(floor(p));
    vec2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(skyHash(i, 11u), skyHash(i + ivec2(1, 0), 11u), f.x), mix(skyHash(i + ivec2(0, 1), 11u), skyHash(i + ivec2(1, 1), 11u), f.x), f.y);
}
bool cloudAt(ivec2 c) {        // one cell = 12 x 12 blocks, like vanilla
    vec2 p = vec2(c);
    return cloudNoise(p * 0.11) * 0.62 + cloudNoise(p * 0.31 + 17.0) * 0.38 > 0.56 - 0.34 * anim0.w;      // rain closes the gaps
}
vec4 cloudLayer(vec3 d) {      // rgb radiance, a coverage. Exact cell walk (2D DDA) through the slab y = 192..197 around the camera.
    float cy = f3.w + f3.y;
    float y0 = 192.0 - cy, y1 = 197.0 - cy;
    if (abs(d.y) < 0.012) return vec4(0.0);
    float ta = y0 / d.y, tb = y1 / d.y;
    float t0 = max(min(ta, tb), 0.0), t1 = max(ta, tb);
    if (t1 <= 0.0 || t0 > 2400.0) return vec4(0.0);
    const float C = 12.0;
    vec2 org = vec2(float(int(u2.z) & 0xFFFF) + f3.x + f1.w * 0.6, float(int(u2.w) & 0xFFFF) + f3.z);      // drifts like vanilla clouds; the pattern repeats every 65536 blocks
    vec2 p = (org + d.xz * t0) / C;
    ivec2 c = ivec2(floor(p));
    vec2 dd = d.xz / C;
    ivec2 st = ivec2(dd.x < 0.0 ? -1 : 1, dd.y < 0.0 ? -1 : 1);
    vec2 inv = 1.0 / max(abs(dd), vec2(1e-7));
    vec2 tm = vec2(dd.x < 0.0 ? fract(p.x) : 1.0 - fract(p.x), dd.y < 0.0 ? fract(p.y) : 1.0 - fract(p.y)) * inv;
    float t = t0;
    int side = 1;              // 1 = entered through top / bottom, 0 = x side, 2 = z side
    for (int i = 0; i < 40; i++) {
        if (cloudAt(c)) {
            float fade = 1.0 - smoothstep(900.0, 2400.0, t);
            vec3 n = side == 0 ? vec3(-float(st.x), 0.0, 0.0) : side == 2 ? vec3(0.0, 0.0, -float(st.y)) : vec3(0.0, d.y > 0.0 ? -1.0 : 1.0, 0.0);
            float ndl = max(dot(n, lightDir.xyz), 0.0);
            float back = pow(max(dot(d, lightDir.xyz), 0.0), 6.0);                                 // light shining through towards the eye
            vec3 amb = skyRadiance(vec3(0.0, 1.0, 0.0)) * (0.9 + 0.5 * n.y) + skyRadiance(normalize(vec3(d.x, 0.08, d.z))) * 0.45;
            vec3 col = amb + lightCol.rgb * (0.16 + 0.42 * ndl + 0.55 * back);
            return vec4(col, 0.86 * fade);
        }
        if (tm.x < tm.y) { t = t0 + tm.x; tm.x += inv.x; c.x += st.x; side = 0; } else { t = t0 + tm.y; tm.y += inv.y; c.y += st.y; side = 2; }
        if (t > t1) break;
    }
    return vec4(0.0);
}
vec3 skyViewSun(vec3 d, bool sunDisc) {
    vec3 col = skyOn() ? skyLut(d) : skyRadiance(d);
    if (!skyOn()) {
        if (sunDisc && lightDir.w > 0.5 && dot(d, lightDir.xyz) > 0.9996) col += lightCol.rgb * 12.0;
        return col;
    }
    vec3 sun = lightDir.w > 0.0 ? lightDir.xyz : -lightDir.xyz;
    vec3 ux = normalize(vec3(sun.y, -sun.x, 1e-5)), uz = cross(ux, sun);       // frame that turns with the celestial sphere (east-west axis)
    float cs = dot(d, sun);
    vec3 q = vec3(dot(d, ux), cs, dot(d, uz));
    const float HS = 0.075;                                                    // half size of the sun square (tangent units)
    if (sunDisc && cs > 0.9 && d.y > -0.02) {
        vec2 s = q.xz / cs;
        float m = max(abs(s.x), abs(s.y));
        if (m < HS) col += mix(vec3(1.0, 0.55, 0.25), vec3(1.0, 0.95, 0.85), clamp(sun.y * 4.0, 0.0, 1.0)) * (m < HS * 0.75 ? 26.0 : 17.0);
    } else if (cs < -0.9 && sun.y < 0.25 && d.y > -0.02) {
        vec2 s = q.xz / -cs;
        const float HM = 0.055;
        if (max(abs(s.x), abs(s.y)) < HM) {
            ivec2 tx = ivec2(floor((s / HM * 0.5 + 0.5) * 8.0));               // 8 x 8 texels with fixed darker maria
            float cr = skyHash(tx, 77u) > 0.68 ? 0.62 : 1.0;
            col += vec3(0.80, 0.86, 1.0) * (0.95 * cr * smoothstep(0.25, 0.0, sun.y));
        }
    }
    float night = smoothstep(0.02, -0.16, sun.y);
    if (night > 0.0 && d.y > 0.0 && lightCol.w > 0.0) {                        // stars: square points on a cube map that turns with the sky
        vec3 a = abs(q);
        vec2 uv; int f;
        if (a.x >= a.y && a.x >= a.z) { uv = q.yz / a.x; f = q.x > 0.0 ? 0 : 1; }
        else if (a.y >= a.z) { uv = q.xz / a.y; f = q.y > 0.0 ? 2 : 3; }
        else { uv = q.xy / a.z; f = q.z > 0.0 ? 4 : 5; }
        vec2 g = (uv * 0.5 + 0.5) * 220.0;
        ivec2 c = ivec2(floor(g));
        float h = skyHash(c + ivec2(f * 1000, 0), 5u);
        if (h > 0.9945) {
            vec2 o = vec2(skyHash(c, 6u + uint(f)), skyHash(c, 16u + uint(f))) * 0.6 + 0.2;
            float r = 0.10 + 0.13 * skyHash(c, 26u);
            if (max(abs(g.x - float(c.x) - o.x), abs(g.y - float(c.y) - o.y)) < r) {
                float b = 0.25 + 1.6 * pow(skyHash(c, 36u + uint(f)), 5.0);
                col += mix(vec3(0.75, 0.85, 1.0), vec3(1.0, 0.86, 0.68), skyHash(c, 46u)) * (b * night * smoothstep(0.0, 0.25, d.y));
            }
        }
    }
    if ((u2.x & 1024u) != 0u) {
        vec4 cl = cloudLayer(d);
        col = mix(col, cl.rgb, cl.a);
    }
    return col;
}
vec3 skyView(vec3 d) { return skyViewSun(d, true); }

// ------------------------------------------------------------------ triangle fetch / hit
struct Hit {
    float t;
    int s;          // section index
    vec3 lp;        // section-local hit position (exact, barycentric)
    vec3 n;         // geometric normal facing the ray
    vec3 tn;        // tangent along +u (zero when no usable frame / back face)
    vec3 bn;        // bitangent pointing "up" in the texture (-v), right handed with n
    vec2 uv;
    int anim;       // s-0368: animation id of the hit sprite (0 = static), from the vertex `pad` field
    vec2 uvm;       // water: sprite rectangle of the hit triangle (atlas uv), for the vanilla water texture lookup
    vec2 uvM;
    uint tint;
    uint info;
    uint light;     // entities: block light | sky light << 8 (0..15 each)
    float lw;       // emissive light selection weight of the hit triangle (0 = not in the light list)
    float area;     // area of the hit triangle when it is an emissive light
    bool back;      // s-0565, traceTransl() only: hit from behind (glass quads are wound outwards, so this means the ray is leaving the block)
    uint eq;        // entities (s-0445): model-space quad id (vertex pad >> 8), 0 = no model-space identity (lit directly)
    uint tk;        // entities: model-space texel key (quad id + skin texel cell + side); slanted block faces: 1 (tc is set)
    vec3 tc;        // entities: camera-relative centre of the hit skin texel on the triangle's plane; slanted block faces: section space centre of the texture texel
};
// Entity vertex layout (EntityCapture): info bits 16..23 = history cap in frames (0 = static), pad = block light | sky light << 4 | qid << 8.

void fetchTri(int s, int geom, int prim, out Vertex a, out Vertex b, out Vertex c) {
    uint tri = uint(prim) + (geom == 0 ? 0u : sec[s].nOpaque);
    VertBuf vb = VertBuf(sec[s].vertAddr);
    a = vb.v[3u * tri];
    b = vb.v[3u * tri + 1u];
    c = vb.v[3u * tri + 2u];
}

// s-0578: wraps the UV of a merged face back into its sprite. Hit.anim must be 0 for such faces (pad holds the rectangle).
vec2 tileUv(uint info, uint pad, vec2 uv) {
    vec2 sz = vec2(textureSize(atlas, 0)) * vec2(1.0, anim0.x);
    float s = float(1u << ((info >> 16u) & 15u));
    vec2 lo = vec2(float(pad & 0xFFFFu), float(pad >> 16u));
    return (lo + clamp(mod(uv * sz - lo, s), 0.001, s - 0.001)) / sz;
}

vec4 sampleAlbedoTex(uint info, vec2 uv, int animId) {
    if ((info & INFO_FLAT) != 0u) return vec4(1.0);
    return (info & INFO_ENTATLAS) != 0u ? textureLod(atlasE, uv, 0.0) : atlasTex(uv, animId, 0.0);
}

// cullOneSided (s-0372): vanilla back-face culls its cutout layer, so a ray that passes through a transparent texel of a leaf must not
// then hit the inside of the same block's far face (the double-face look). INFO_ONESIDED quads are ignored when hit from behind.
bool candidateSolidX(rayQueryEXT rq, bool cullOneSided) {
    int s = rayQueryGetIntersectionInstanceCustomIndexEXT(rq, false);
    int g = rayQueryGetIntersectionGeometryIndexEXT(rq, false);
    int p = rayQueryGetIntersectionPrimitiveIndexEXT(rq, false);
    vec2 bc = rayQueryGetIntersectionBarycentricsEXT(rq, false);
    Vertex a, b, c;
    fetchTri(s, g, p, a, b, c);
    if ((a.info & INFO_WATER) != 0u) return false;      // water is only visible to traceWater()
    if ((a.info & INFO_SELF) != 0u && !gMirror) return false;
    if ((a.info & INFO_FLAT) != 0u) {
        // Real-chunk exclusion: never draw LoD inside a chunk whose real sections are resident in [lodOrigin.z, lodOrigin.w]
        int mcx = ((sec[s].ox + int(floor(a.u))) >> 4) - lodOrigin.x;
        int mcz = ((sec[s].oz + int(floor(a.v))) >> 4) - lodOrigin.y;
        if (mcx >= 0 && mcx < 64 && mcz >= 0 && mcz < 64) {
            uint midx = uint(mcz * 64 + mcx);
            if ((lodMask[midx >> 7u][(midx >> 5u) & 3u] & (1u << (midx & 31u))) != 0u) {
                float wy = (1.0 - bc.x - bc.y) * a.y + bc.x * b.y + bc.y * c.y;
                if (wy >= float(lodOrigin.z) && wy <= float(lodOrigin.w)) return false;
            }
        }
        // terrain LOD cell (s-0459): visible only while its centre lies in its distance ring [lo, hi); level 0 starts where the real sections end (evB[0].z),
        // level j ends at base * 2^j (evB[1].z) + 4 cells overlap so a ring never leaves a hole; nothing beyond evB[2].z
        int lv = int(a.pad & 255u);            // s-0576: bits 8.. = LOD material
        float d = length(vec2(sec[s].rx + a.u, sec[s].rz + a.v));
        float hi = min(evB[1].z * float(1 << lv) + 4.0 * float(1 << lv), evB[2].z);
        float lo = lv == 0 ? evB[0].z : evB[1].z * float(1 << (lv - 1));
        if (d < lo || d >= hi) return false;
        // s-0543: cross-fade between terrain rings. The cells of the nearer ring thin out stochastically (per cell, world stable) over the 4 cells where the next ring
        // already is fully present, so the seam is a dither and cannot open a hole.
        float cs = float(1 << lv);
        float hiOwn = evB[1].z * cs + 4.0 * cs;
        if (hiOwn < evB[2].z && d > hiOwn - 4.0 * cs) {
            uint hs = pcg(uint(sec[s].ox + int(floor(a.u))) * 73856093u ^ pcg(uint(sec[s].oz + int(floor(a.v))) * 19349663u + 7u));
            if (float(hs >> 8) * (1.0 / 16777216.0) < (d - (hiOwn - 4.0 * cs)) / (4.0 * cs)) return false;
        }
        return true;
    }
    if (cullOneSided && (a.info & INFO_ONESIDED) != 0u) {
        vec3 pa = vec3(a.x, a.y, a.z);
        if (dot(cross(vec3(b.x, b.y, b.z) - pa, vec3(c.x, c.y, c.z) - pa), rayQueryGetWorldRayDirectionEXT(rq)) > 0.0) return false;
    }
#ifdef EXP_NO_ALPHA
    return true;
#endif
    vec2 uv = (1.0 - bc.x - bc.y) * vec2(a.u, a.v) + bc.x * vec2(b.u, b.v) + bc.y * vec2(c.u, c.v);
    float al = sampleAlbedoTex(a.info, uv, (a.info & INFO_ENTITY) != 0u ? 0 : int(a.pad)).a;
    if ((a.info & INFO_GLASS) != 0u && (u1.z & 32u) != 0u) return al > GLASS_SOLID_ALPHA;   // translucent texels: traceTransl() only
    return al > 0.1;
}

bool candidateSolid(rayQueryEXT rq) { return candidateSolidX(rq, false); }

// s-0534: instance mask of a ray that starts at o. Far terrain tiles (bit 2) are all "ask the shader" geometry (distance ring test), so rays that start inside the
// real chunks skip them; only the camera ray (pass_primary) and rays that start out there look at them.
uint rayMask(vec3 o) { float r = evB[0].z; return r > 0.0 && dot(o.xz, o.xz) < r * r * 0.72 ? 0x03u : 0xFFu; }
// Centre of the texture texel under a hit, on the triangle's plane, from the triangle's edges and their uv differences. cell = the texel's place in the atlas.
vec3 uvTexel(vec3 lp, vec2 uv, vec2 sz, vec3 e1, vec3 e2, vec2 d1, vec2 d2, out vec2 cell) {
    cell = floor(uv * sz);
    float dt = d1.x * d2.y - d2.x * d1.y;
    if (abs(dt) <= 1e-12) return lp;
    vec2 dd = clamp((cell + 0.5) / sz - uv, vec2(-2.0) / sz, vec2(2.0) / sz);
    return lp + ((e1 * d2.y - e2 * d1.y) * dd.x + (e2 * d1.x - e1 * d2.x) * dd.y) / dt;
}
bool traceClosestM(vec3 o, vec3 d, float tmin, float tmax, uint mask, out Hit h) {
    rayQueryEXT rq;
    rayQueryInitializeEXT(rq, tlas, gl_RayFlagsNoneEXT, mask, o, tmin, d, tmax);
    while (rayQueryProceedEXT(rq)) {
        if (rayQueryGetIntersectionTypeEXT(rq, false) == gl_RayQueryCandidateIntersectionTriangleEXT) {
            if (candidateSolidX(rq, true)) rayQueryConfirmIntersectionEXT(rq);
        }
    }
    if (rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionNoneEXT) return false;
    int s = rayQueryGetIntersectionInstanceCustomIndexEXT(rq, true);
    int g = rayQueryGetIntersectionGeometryIndexEXT(rq, true);
    int p = rayQueryGetIntersectionPrimitiveIndexEXT(rq, true);
    vec2 bc = rayQueryGetIntersectionBarycentricsEXT(rq, true);
    Vertex a, b, c;
    fetchTri(s, g, p, a, b, c);
    float w0 = 1.0 - bc.x - bc.y;
    vec3 pa = vec3(a.x, a.y, a.z), pb = vec3(b.x, b.y, b.z), pc = vec3(c.x, c.y, c.z);
    h.t = rayQueryGetIntersectionTEXT(rq, true);
    h.s = s;
    h.lp = w0 * pa + bc.x * pb + bc.y * pc;
    h.uv = w0 * vec2(a.u, a.v) + bc.x * vec2(b.u, b.v) + bc.y * vec2(c.u, c.v);
    h.tint = a.tint;
    h.info = a.info;
    h.anim = (a.info & INFO_ENTITY) != 0u ? 0 : int(a.pad);
    if ((a.info & INFO_TILED) != 0u) { h.anim = 0; h.uv = tileUv(a.info, a.pad, h.uv); }
    h.light = a.pad;
    h.lw = 0.0;
    h.area = 0.0;
    h.eq = 0u;
    h.tk = 0u;
    h.tc = vec3(0.0);
    if ((a.info & INFO_ENTITY) != 0u) {
        uint pl = a.pad;
        h.light = (pl & 15u) | (((pl >> 4u) & 15u) << 8u);     // block | sky << 8, as entityRadiance expects
        h.eq = pl >> 8u;
    }
    if ((a.info & 15u) != 0u && (a.info & (INFO_WATER | INFO_ENTITY | INFO_FLAT)) == 0u) {   // s-0576: LOD lava is not in the light list
        // same importance weight the CPU used to build the light list: emission * area / (d^2 + 64)
        h.area = 0.5 * length(cross(pb - pa, pc - pa));
        vec3 cen = vec3(sec[s].rx, sec[s].ry, sec[s].rz) + (pa + pb + pc) * (1.0 / 3.0);
        h.lw = (float(a.info & 15u) * (1.0 / 15.0)) * h.area / (dot(cen, cen) + 64.0);
        // lights at or below the CPU's cut weight were dropped from the (capped) list: treat them as plain emitters
        if (!(h.lw > uintBitsToFloat(lhead.w))) h.lw = 0.0;
    }
    vec3 n = normalize(cross(pb - pa, pc - pa));
    bool back = dot(n, d) > 0.0;
    h.n = back ? -n : n;
    h.tn = vec3(0.0);
    h.bn = vec3(0.0);
    if ((a.info & INFO_ENTITY) != 0u && h.eq != 0u) {
        // Model-space texel (s-0445): the skin texel under the hit, found by uv alone. Its key is (quad id, texel cell, side) and does not
        // depend on where the entity is or how it is posed; its centre is placed on the triangle's plane with the uv derivatives.
        vec2 sz = (a.info & INFO_ENTATLAS) != 0u ? vec2(textureSize(atlasE, 0)) : vec2(textureSize(atlas, 0)) * vec2(1.0, anim0.x);
        vec2 cell;
        vec3 pcen = uvTexel(h.lp, h.uv, sz, pb - pa, pc - pa, vec2(b.u - a.u, b.v - a.v), vec2(c.u - a.u, c.v - a.v), cell);
        h.tc = vec3(sec[s].rx, sec[s].ry, sec[s].rz) + pcen;
        h.tk = hashKey(ivec3(int(h.eq), int(cell.x), int(cell.y)), back ? 8 : 7);
    } else if ((a.info & (INFO_ENTITY | INFO_FLAT)) == 0u && max(abs(n.x), max(abs(n.y), abs(n.z))) <= 0.995) {
        // s-0538 slanted block face (plants, flowing lava, leaning torches): its texels do not lie on the world grid. Section space centre of the texture texel, see snapTexelLod.
        vec2 cell;
        h.tc = uvTexel(h.lp, h.uv, vec2(textureSize(atlas, 0)) * vec2(1.0, anim0.x), pb - pa, pc - pa, vec2(b.u - a.u, b.v - a.v), vec2(c.u - a.u, c.v - a.v), cell);
        h.tk = 1u;
    }
    if (!back && hasLabPbr(h.info) && (u1.z & 1u) != 0u) {
        // tangent frame from the triangle's own uv derivatives (only needed for normal maps)
        vec3 dp1 = pb - pa, dp2 = pc - pa;
        vec2 du1 = vec2(b.u - a.u, b.v - a.v), du2 = vec2(c.u - a.u, c.v - a.v);
        float det = du1.x * du2.y - du2.x * du1.y;
        if (abs(det) > 1e-12) {
            float r = 1.0 / det;
            vec3 T = (dp1 * du2.y - dp2 * du1.y) * r;       // dP/du
            vec3 Bv = (dp2 * du1.x - dp1 * du2.x) * r;      // dP/dv (v grows downwards in the atlas)
            T = T - n * dot(n, T);
            float tl = length(T);
            if (tl > 1e-8) {
                T /= tl;
                vec3 Bu = cross(n, T);
                if (dot(Bu, -Bv) < 0.0) Bu = -Bu;           // keep the handedness the uv layout dictates
                h.tn = T;
                h.bn = Bu;
            }
        }
    }
    return true;
}

bool traceClosest(vec3 o, vec3 d, float tmax, out Hit h) { return traceClosestM(o, d, 0.0004, tmax, rayMask(o), h); }

// s-0565: traceClosest for a mirrored ray: the player's own body is visible to it
bool traceMirror(vec3 o, vec3 d, float tmax, out Hit h) {
    gMirror = true;
    bool r = traceClosest(o, d, tmax, h);
    gMirror = false;
    return r;
}

// Water surface query: only sees INFO_WATER triangles (instances of sections that contain water, mask bit 2;
// opaque geometry is culled by the ray flag). Returns the surface facing the ray.
bool traceTransl(vec3 o, vec3 d, float tmax, bool glassToo, out Hit h) {
    h.t = 0.0; h.s = 0; h.lp = vec3(0.0); h.n = vec3(0.0, 1.0, 0.0); h.tn = vec3(0.0); h.bn = vec3(0.0);
    h.uv = vec2(0.0); h.anim = 0; h.uvm = vec2(0.0); h.uvM = vec2(1.0); h.tint = 0xFFFFFFFFu; h.info = 0u; h.light = 0u; h.lw = 0.0; h.area = 0.0; h.eq = 0u; h.tk = 0u; h.tc = vec3(0.0);
    bool wOn = (u1.z & 8u) != 0u;
    bool gOn = glassToo && (u1.z & 32u) != 0u;
    if (!wOn && !gOn) return false;
    rayQueryEXT rq;
    // mask 0x02: only sections that contain water / glass; opaque-class geometry is culled by the flag, so a miss is almost free
    rayQueryInitializeEXT(rq, tlas, gl_RayFlagsCullOpaqueEXT, 0x02, o, 0.0004, d, tmax);
    while (rayQueryProceedEXT(rq)) {
        if (rayQueryGetIntersectionTypeEXT(rq, false) == gl_RayQueryCandidateIntersectionTriangleEXT) {
            int s = rayQueryGetIntersectionInstanceCustomIndexEXT(rq, false);
            int g = rayQueryGetIntersectionGeometryIndexEXT(rq, false);
            int p = rayQueryGetIntersectionPrimitiveIndexEXT(rq, false);
            Vertex a, b, c;
            fetchTri(s, g, p, a, b, c);
            if ((a.info & INFO_WATER) != 0u) {
                if (wOn) rayQueryConfirmIntersectionEXT(rq);
            } else if (gOn && (a.info & INFO_GLASS) != 0u) {
                vec2 bc = rayQueryGetIntersectionBarycentricsEXT(rq, false);
                vec2 uv = (1.0 - bc.x - bc.y) * vec2(a.u, a.v) + bc.x * vec2(b.u, b.v) + bc.y * vec2(c.u, c.v);
                float al = atlasTex(uv, int(a.pad), 0.0).a;
                if ((al > 0.04 || (a.info & INFO_CLEAR) != 0u) && al <= GLASS_SOLID_ALPHA) rayQueryConfirmIntersectionEXT(rq);
            }
        }
    }
    if (rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionNoneEXT) return false;
    int s = rayQueryGetIntersectionInstanceCustomIndexEXT(rq, true);
    int g = rayQueryGetIntersectionGeometryIndexEXT(rq, true);
    int p = rayQueryGetIntersectionPrimitiveIndexEXT(rq, true);
    vec2 bc = rayQueryGetIntersectionBarycentricsEXT(rq, true);
    Vertex a, b, c;
    fetchTri(s, g, p, a, b, c);
    float w0 = 1.0 - bc.x - bc.y;
    vec3 pa = vec3(a.x, a.y, a.z), pb = vec3(b.x, b.y, b.z), pc = vec3(c.x, c.y, c.z);
    h.t = rayQueryGetIntersectionTEXT(rq, true);
    h.s = s;
    h.lp = w0 * pa + bc.x * pb + bc.y * pc;
    h.uv = w0 * vec2(a.u, a.v) + bc.x * vec2(b.u, b.v) + bc.y * vec2(c.u, c.v);
    h.tint = a.tint;
    h.info = a.info;
    h.anim = (a.info & INFO_ENTITY) != 0u ? 0 : int(a.pad);
    if ((a.info & INFO_TILED) != 0u) { h.anim = 0; h.uv = tileUv(a.info, a.pad, h.uv); }
    h.uvm = min(min(vec2(a.u, a.v), vec2(b.u, b.v)), vec2(c.u, c.v));
    h.uvM = max(max(vec2(a.u, a.v), vec2(b.u, b.v)), vec2(c.u, c.v));
    if ((a.info & INFO_TILED) != 0u) {
        vec2 sz = vec2(textureSize(atlas, 0)) * vec2(1.0, anim0.x);
        h.uvm = vec2(float(a.pad & 0xFFFFu), float(a.pad >> 16u)) / sz;
        h.uvM = h.uvm + float(1u << ((a.info >> 16u) & 15u)) / sz;
    }
    vec3 n = normalize(cross(pb - pa, pc - pa));
    h.back = dot(n, d) > 0.0;
    h.n = h.back ? -n : n;
    return true;
}
bool traceWater(vec3 o, vec3 d, float tmax, out Hit h) { return traceTransl(o, d, tmax, false, h); }

bool occludedM(vec3 o, vec3 d, float tmax, uint mask) {
    rayQueryEXT rq;
    rayQueryInitializeEXT(rq, tlas, gl_RayFlagsTerminateOnFirstHitEXT, mask, o, 0.0004, d, tmax);
    while (rayQueryProceedEXT(rq)) {
        if (rayQueryGetIntersectionTypeEXT(rq, false) == gl_RayQueryCandidateIntersectionTriangleEXT) {
            if (candidateSolid(rq)) rayQueryConfirmIntersectionEXT(rq);
        }
    }
    return rayQueryGetIntersectionTypeEXT(rq, true) != gl_RayQueryCommittedIntersectionNoneEXT;
}

bool occluded(vec3 o, vec3 d, float tmax) { return occludedM(o, d, tmax, rayMask(o)); }
bool ppVisible(vec3 o, vec3 wi, float tmax, vec3 target, inout uint rng, out float w);

// ------------------------------------------------------------------ texel sampler
// ------------------------------------------------------------------ texel LOD (s-0458)
// Distance LOD of the LIGHTING grid: a flat (axis aligned) block face far from the camera is lit on a coarser grid,
// 16 -> 8 -> 4 -> 2 -> 1 texels per block (T_L = floor(T / 2^L)), so one cache texel always covers ~2-4 screen pixels instead of
// dropping below one. The DISPLAY grid stays at T texels per block: pass A stores where the pixel's full-resolution ("virtual")
// texel sits inside its coarse texel and the resolve pass interpolates the cached light of the coarse texel and its coplanar
// neighbours at that position (lodInterp). A coarse 8x8 face is thus shown as 16x16 texels whose in-between texels are interpolated.
// ev0.z = float bits of the LOD start distance in blocks (<= 0 = LOD off), ev0.w = deepest level (1..4).
// The level is a function of the BLOCK FACE (distance of the block-cell centre / face plane), so all hits of one face agree on it
// and the key of a texel never depends on where inside the texel the ray hit.
int texelLodLevel(Hit h, int ax, float T) {
    float d0 = uintBitsToFloat(ev0.z);
    int maxL = int(ev0.w & 255u);
    float bw = float((ev0.w >> 8) & 255u) * 0.01;      // s-0543: width of the dithered transition between two levels, in levels
    if (d0 <= 0.0 || maxL <= 0) return 0;
    vec3 q = floor(h.lp) + 0.5;
    q[ax] = floor(h.lp[ax] * T + 0.5) / T;
    float d = length(vec3(sec[h.s].rx, sec[h.s].ry, sec[h.s].rz) + q);
    // s-0543: the level used to jump at a hard ring. Now each block FACE (never a pixel) flips to the next level with a probability that grows over the last
    // `bw` levels before the ring, so the seam becomes a world-stable block-granular dither instead of a line.
    float x = 1.0 + log2(max(d, 1e-3) / d0);
    if (x < 1.0 - bw) return 0;
    float u = 0.0;
    if (bw > 0.0) {
        vec3 bq = floor(q); bq[ax] = floor(q[ax] + 0.5);
        ivec3 so = ivec3(sec[h.s].ox, sec[h.s].oy, sec[h.s].oz) + ivec3(bq);
        u = float(pcg(pcg(uint(so.x) * 73856093u) ^ pcg(uint(so.y) * 19349663u + 17u) ^ pcg(uint(so.z) * 83492791u + 31u) ^ uint(ax * 977 + 5)) >> 8) * (1.0 / 16777216.0);
    }
    return clamp(int(floor(x + u * bw)), 0, maxL);
}

// Quantises a hit to the centre of its world-space texel (1/texelsPerBlock of a block, or the coarser LOD texel) on the
// surface plane and returns a stable 32-bit texel id. Everything downstream (rng seed, cache slot,
// light sampling origin) uses the texel centre, so noise is per texel, not per pixel.
// lodBits (0 when the texel is not LOD'd): bits 4..7 level, bits 8..15 / 16..23 = offset of the full-resolution texel centre from the
// coarse texel centre along the two tangent axes (ascending axis order), in coarse texel units, (byte - 128) / 127.
vec3 snapTexelLod(Hit h, out uint key, out uint lodBits) {
    lodBits = 0u;
    if ((h.info & INFO_ENTITY) != 0u && h.eq != 0u) {      // model-space texel (EntityCapture): identity from the quad + skin texel
        key = h.tk;
        return h.tc;
    }
    if ((h.info & INFO_FLAT) != 0u) {
        // terrain LOD cell (s-0459): the lighting texel is a G x G block cell of the world grid on the (axis aligned) face, G = 1 .. 32 growing with the
        // distance (one texel stays ~4 pixels). Plane index = rounded plane coordinate, so cells of different height never share a texel.
        vec3 an0 = abs(h.n);
        int ax0 = an0.x > an0.y ? (an0.x > an0.z ? 0 : 2) : (an0.y > an0.z ? 1 : 2);
        vec3 org = vec3(sec[h.s].rx, sec[h.s].ry, sec[h.s].rz);
        int gl = clamp(int(floor(log2(max(length(org + h.lp), 1.0) / 96.0))), 0, 5);
        float G = float(1 << gl);
        ivec3 so = ivec3(sec[h.s].ox, sec[h.s].oy, sec[h.s].oz);
        ivec3 tcf = ivec3(0);
        vec3 psf = h.lp;
        for (int k = 0; k < 3; k++) {
            float wk = h.lp[k] + float(so[k]);
            if (k == ax0) { tcf[k] = int(floor(wk + 0.5)); }
            else { float cell = floor(wk / G); tcf[k] = int(cell); psf[k] = (cell + 0.5) * G - float(so[k]); }
        }
        int fc = ax0 * 2 + (h.n[ax0] > 0.0 ? 0 : 1);
        key = hashKey(tcf, 64 + gl * 8 + fc);
        return org + psf;
    }
    if (h.tk != 0u && (h.info & INFO_ENTITY) == 0u) {
        // s-0538 slanted block face: one light value per TEXTURE texel, taken at its centre. (A 3D grid of 1/16 block cells used to cut the texels of a plant into slivers, and
        // the light was taken wherever a ray happened to hit.) The centre in 1/64 block names the texel; the two sides of a plane are lit separately.
        key = hashKey(ivec3(floor(h.tc * 64.0 + 0.137)) + ivec3(sec[h.s].ox, sec[h.s].oy, sec[h.s].oz) * 64, h.n.x + 0.37 * h.n.z + 0.11 * h.n.y > 0.0 ? 6 : 14);
        return vec3(sec[h.s].rx, sec[h.s].ry, sec[h.s].rz) + h.tc;
    }
    float T = f0.z;
    vec3 an = abs(h.n);
    int ax = an.x > an.y ? (an.x > an.z ? 0 : 2) : (an.y > an.z ? 1 : 2);
    vec3 ps = h.lp;
    ivec3 tc = ivec3(floor(h.lp * T));
    int face = 6;
    if (an[ax] > 0.995) {
        face = ax * 2 + (h.n[ax] > 0.0 ? 0 : 1);
        int lvl = 0;
        float TL = T;
        if ((h.info & (INFO_WATER | INFO_ENTITY | INFO_GLASS)) == 0u) {      // s-0543: glass / ice keep their own texel grid at every distance (no LOD seam in a pane)
            lvl = texelLodLevel(h, ax, T);
            if (lvl > 0) {
                TL = max(1.0, floor(T / float(1 << lvl)));
                if (TL >= T) { lvl = 0; TL = T; }
            }
        }
        if (lvl == 0) {
            for (int k = 0; k < 3; k++) {
                if (k != ax) ps[k] = (floor(h.lp[k] * T) + 0.5) / T;
            }
            tc[ax] = int(floor(h.lp[ax] * T + 0.5));
        } else {
            int nf = int(floor(h.lp[ax] * T + 0.5));                 // full-resolution plane index, then mapped to the coarse one
            tc[ax] = int(floor(float(nf) * TL / T + 0.5));
            uint qb[2] = uint[2](0u, 0u);
            int n = 0;
            for (int k = 0; k < 3; k++) {
                if (k == ax) continue;
                int c = int(floor(h.lp[k] * TL));
                tc[k] = c;
                ps[k] = (float(c) + 0.5) / TL;
                float vc = (floor(h.lp[k] * T) + 0.5) / T * TL - (float(c) + 0.5);   // virtual texel centre inside the coarse texel
                qb[n++] = uint(clamp(int(round(vc * 127.0)), -127, 127) + 128);
            }
            lodBits = (uint(lvl) << 4) | (qb[0] << 8) | (qb[1] << 16);
            face += 8 * lvl;
        }
        ivec3 w = tc + ivec3(sec[h.s].ox, sec[h.s].oy, sec[h.s].oz) * int(TL);
        key = texKey(w, ax, face);
        return vec3(sec[h.s].rx, sec[h.s].ry, sec[h.s].rz) + ps;
    }
    ivec3 w = tc + ivec3(sec[h.s].ox, sec[h.s].oy, sec[h.s].oz) * int(T);
    key = hashKey(w, face);
    return vec3(sec[h.s].rx, sec[h.s].ry, sec[h.s].rz) + ps;
}
vec3 snapTexel(Hit h, out uint key) {
    uint lb;
    return snapTexelLod(h, key, lb);
}

// Read-only probe of the cache (used by reflections): false when the texel was never traced.
bool cacheLookup(uint key, out vec4 rad) {
    uint mask = u1.x;
    uint base = key & mask;
    rad = vec4(0.0);
    for (uint i = 0u; i < 8u; i++) {
        uint idx = (base + i * PROBE_STEP) & mask;
        uint k = cache[idx].key;
        if (k == key) {
            if ((cache[idx].count & CNT_MASK) == 0u) return false;
            rad = cache[idx].rad;
            return true;
        }
        if (k == 0u) return false;
    }
    return false;
}

// Slot of a traced texel, 0xFFFFFFFF when it is not in the cache.
uint cacheFind(uint key) {
    uint mask = u1.x;
    uint base = key & mask;
    for (uint i = 0u; i < 8u; i++) {
        uint idx = (base + i * PROBE_STEP) & mask;
        uint k = cache[idx].key;
        if (k == key) return (cache[idx].count & CNT_MASK) == 0u ? 0xFFFFFFFFu : idx;
        if (k == 0u) return 0xFFFFFFFFu;
    }
    return 0xFFFFFFFFu;
}

// Grid coordinates of a flat block-face texel, rebuilt from the g-buffer (s-0534). a / b = the two in-plane axes. Pix.k.z bit 4 says the texel is on the grid.
void texelGrid(Pix g, out ivec3 tc, out int ax, out int a, out int b, out int face) {
    int lvl = int((g.k.w >> 4u) & 15u);
    float T = f0.z;
    float TL = lvl == 0 ? T : max(1.0, floor(T / float(1 << lvl)));
    vec3 an = abs(g.nrm.xyz);
    ax = an.x > an.y ? (an.x > an.z ? 0 : 2) : (an.y > an.z ? 1 : 2);
    a = ax == 0 ? 1 : 0;
    b = ax == 2 ? 1 : 2;
    face = ax * 2 + (g.nrm[ax] > 0.0 ? 0 : 1) + 8 * lvl;
    ivec3 camI = ivec3(int(u2.z), int(f3.w), int(u2.w));
    vec3 wp = g.pos.xyz + f3.xyz;
    tc[a] = int(floor(wp[a] * TL)) + camI[a] * int(TL);
    tc[b] = int(floor(wp[b] * TL)) + camI[b] * int(TL);
    int nf = int(floor(wp[ax] * T + 0.5)) + camI[ax] * int(T);
    tc[ax] = lvl == 0 ? nf : int(floor(float(nf) * TL / T + 0.5));
}

// s-0458: light of a pixel whose texel was LOD'd. The pixel's full-resolution (virtual) texel sits at (oa, ob) coarse texel units from the
// centre of its cached coarse texel; blend the own texel with the three coplanar neighbours on that side bilinearly. A neighbour that was never
// traced (not visible, other LOD level, other plane) drops out and the remaining weights are renormalised. The coarse texel coordinates are
// rebuilt from the camera relative texel centre (exact: centres are half a coarse texel away from any cell border).
vec4 lodInterp(Pix g, vec4 own) {
    uint lb = g.k.w;
    int lvl = int((lb >> 4u) & 15u);
    if (lvl == 0) return own;
    float T = f0.z;
    float TL = max(1.0, floor(T / float(1 << lvl)));
    vec3 an = abs(g.nrm.xyz);
    int ax = an.x > an.y ? (an.x > an.z ? 0 : 2) : (an.y > an.z ? 1 : 2);
    int a = ax == 0 ? 1 : 0;
    int b = ax == 2 ? 1 : 2;
    int face = ax * 2 + (g.nrm[ax] > 0.0 ? 0 : 1) + 8 * lvl;
    ivec3 camI = ivec3(int(u2.z), int(f3.w), int(u2.w));
    vec3 wp = g.pos.xyz + f3.xyz;
    ivec3 tc;
    tc[a] = int(floor(wp[a] * TL)) + camI[a] * int(TL);
    tc[b] = int(floor(wp[b] * TL)) + camI[b] * int(TL);
    int nf = int(floor(wp[ax] * T + 0.5)) + camI[ax] * int(T);
    tc[ax] = int(floor(float(nf) * TL / T + 0.5));
    float oa = (float((lb >> 8u) & 255u) - 128.0) / 127.0;
    float ob = (float((lb >> 16u) & 255u) - 128.0) / 127.0;
    int sa = oa < 0.0 ? -1 : 1;
    int sb = ob < 0.0 ? -1 : 1;
    float fa = abs(oa), fb = abs(ob);
    float wOwn = (1.0 - fa) * (1.0 - fb);
    vec4 sum = own * wOwn;
    float wsum = wOwn;
    for (int i = 1; i < 4; i++) {
        float wt = ((i & 1) != 0 ? fa : 1.0 - fa) * ((i & 2) != 0 ? fb : 1.0 - fb);
        if (wt <= 1e-4) continue;
        ivec3 t2 = tc;
        if ((i & 1) != 0) t2[a] += sa;
        if ((i & 2) != 0) t2[b] += sb;
        vec4 r2;
        if ((u2.x & 256u) != 0u) {
            uint ns = cacheFind(texKey(t2, ax, face));
            if (ns != 0xFFFFFFFFu && u0.x - cache[ns].frame < 2u) { sum += filt[ns] * wt; wsum += wt; }      // filt is only current for texels on screen
        } else if (cacheLookup(texKey(t2, ax, face), r2)) { sum += r2 * wt; wsum += wt; }
    }
    return sum / wsum;
}

#include "frost_pattern.glsl"

// s-0686: texel rime / snow at a hit: sRGB colour + coverage. Same pattern and exposure rule as the faek_frost raster overlay.
// s-0686: metal or very smooth texels (labPBR _s) glaze over with ice, rough ones collect snow
bool frostIcy(Hit h) {
    if ((u1.z & 1u) == 0u || (h.info & INFO_ENTATLAS) != 0u) return false;
    vec4 st = textureLod(atlasS, h.uv, 0.0);
    return st.g * 255.0 > 229.5 || st.r > 0.8;
}

// airship blocks are captured in world space: bring the hit into each ship's column grid
vec4 frostShip(Hit h) {
    FrostBuf fb = FrostBuf(frostAddr);
    uint count = min(fb.c[65536], 8u);
    vec3 rel = vec3(sec[h.s].rx, sec[h.s].ry, sec[h.s].rz) + h.lp;
    for (uint i = 0u; i < count; i++) {
        uint o = 65540u + i * 16u;
        vec3 p, nl;
        for (uint r = 0u; r < 3u; r++) {
            vec4 row = vec4(uintBitsToFloat(fb.c[o + r * 4u]), uintBitsToFloat(fb.c[o + r * 4u + 1u]), uintBitsToFloat(fb.c[o + r * 4u + 2u]), uintBitsToFloat(fb.c[o + r * 4u + 3u]));
            p[r] = dot(row.xyz, rel) + row.w;
            nl[r] = dot(row.xyz, h.n);
        }
        nl = normalize(nl);
        vec3 an = abs(nl);
        if (max(an.x, max(an.y, an.z)) < 0.99) continue;
        vec3 n = round(nl);
        ivec2 size = ivec2(int(fb.c[o + 14u] & 65535u), int(fb.c[o + 14u] >> 16u));
        ivec3 inner = ivec3(floor(p - n * 0.01)), probe = ivec3(floor(p + n * 0.01));
        if (any(lessThan(inner.xz, ivec2(0))) || any(greaterThanEqual(inner.xz, size))) continue;
        uint cols = 65536u + fb.c[o + 15u];
        uint v = fb.c[cols + uint(inner.z * 64 + inner.x)];
        float top = float(int(v >> 8u) - 2048);
        if (v == 0u || p.y > top + 0.02) continue;        // above the deck: a mob or an item, not the ship
        if (!any(lessThan(probe.xz, ivec2(0))) && !any(greaterThanEqual(probe.xz, size))) {
            uint q = fb.c[cols + uint(probe.z * 64 + probe.x)];
            if (q != 0u && p.y < float(int(q >> 8u) - 2048) - (n.y > 0.5 ? 0.995 : 0.005)) continue;
        }
        ivec3 texel = ivec3(int(fb.c[o + 12u]) * 16, 0, int(fb.c[o + 13u]) * 16) + ivec3(floor((p - n * 0.01) * 16.0));
        return faekFrost(texel, n, float(v & 255u) * (1.0 / 255.0), int(top) * 16 - 1 - texel.y, frostIcy(h));
    }
    return vec4(0.0);
}

int so_y(Hit h) { return int(sec[h.s].oy); }

vec4 frostAt(Hit h) {
    if ((frostOn & 1u) == 0u || (h.info & (INFO_WATER | INFO_GLASS | INFO_SELF)) != 0u) return vec4(0.0);
    if ((h.info & INFO_ENTITY) != 0u) return (h.info & 15u) != 0u ? vec4(0.0) : frostShip(h);   // s-0705: glowing faces (lava in a tank) do not rime
    if ((h.info & INFO_ENTATLAS) != 0u) return vec4(0.0);
    if ((h.info & INFO_LEAVES) != 0u) {                 // s-0704: white all over, no exposure test
        ivec3 so = ivec3(sec[h.s].ox, sec[h.s].oy, sec[h.s].oz);
        ivec3 col = so + ivec3(floor(h.lp + h.n * 0.01));
        ivec2 rel = col.xz - ivec2(int(u2.z), int(u2.w));
        float f = frostFar;
        if (abs(rel.x) <= 126 && abs(rel.y) <= 126) {
            uint v = FrostBuf(frostAddr).c[uint(col.x & 255) | (uint(col.z & 255) << 8)];
            if (v != 0u) f = float(v & 255u) * (1.0 / 255.0) * step(float(int(v >> 8u) - 2048) - 16.0, float(so.y) + h.lp.y);   // cave leaves stay green
        }
        return faekLeaf(so * 16 + ivec3(floor((h.lp - h.n * 0.01) * 16.0)), f);
    }
    vec3 an = abs(h.n);
    if (max(an.x, max(an.y, an.z)) < 0.99) {
        // crossed plant planes (grass, flowers, ferns): rime that thickens towards the tips
        if ((h.info & INFO_CUTOUT) == 0u || an.y > 0.1 || min(an.x, an.z) < 0.6) return vec4(0.0);
        ivec3 po = ivec3(sec[h.s].ox, sec[h.s].oy, sec[h.s].oz);
        ivec3 pc = po + ivec3(floor(h.lp));
        ivec2 pr = pc.xz - ivec2(int(u2.z), int(u2.w));
        float pf = frostFar;
        if (abs(pr.x) <= 126 && abs(pr.y) <= 126) {
            uint v = FrostBuf(frostAddr).c[uint(pc.x & 255) | (uint(pc.z & 255) << 8)];
            if (v == 0u || float(so_y(h)) + h.lp.y < float(int(v >> 8u) - 2048) - 0.05) return vec4(0.0);
            pf = float(v & 255u) * (1.0 / 255.0);
        }
        ivec3 pt = po * 16 + ivec3(floor(h.lp * 16.0));
        float up = fract(h.lp.y);
        if (faekRand(pt, 11u) >= pf * (0.25 + 0.75 * up)) return vec4(0.0);
        return vec4(0.88, 0.91, 0.95, 0.95);
    }
    vec3 n = round(h.n);
    ivec3 so = ivec3(sec[h.s].ox, sec[h.s].oy, sec[h.s].oz);
    ivec3 col = so + ivec3(floor(h.lp + n * 0.01));       // the air column in front of the face
    ivec2 rel = col.xz - ivec2(int(u2.z), int(u2.w));
    bool inside = abs(rel.x) <= 126 && abs(rel.y) <= 126;
    float f = n.y > 0.5 ? frostFar : 0.0;
    if (inside) {
        uint v = FrostBuf(frostAddr).c[uint(col.x & 255) | (uint(col.z & 255) << 8)];
        if (v == 0u) return vec4(0.0);
        float top = float(int(v >> 8u) - 2048);           // first air y above the column's surface
        float y = float(so.y) + h.lp.y;
        if (y < top - (n.y > 0.5 ? 0.995 : 0.005)) return vec4(0.0);      // under a roof / overhang
        f = float(v & 255u) * (1.0 / 255.0);
        if (n.y > 0.5 && (h.info & INFO_FLAT) == 0u) {
            // blend towards the neighbour columns of the same height, per texel, so the cover reads as one mass and not as blocks
            vec2 q = (floor((h.lp.xz - n.xz * 0.01) * 16.0) + 0.5) / 16.0 + vec2(so.xz) - vec2(0.5);
            ivec2 b = ivec2(floor(q));
            vec2 w = q - vec2(b);
            float acc = 0.0;
            for (int k = 0; k < 4; k++) {
                ivec2 o = b + ivec2(k & 1, k >> 1);
                uint nv = FrostBuf(frostAddr).c[uint(o.x & 255) | (uint(o.y & 255) << 8)];
                float val = (nv >> 8u) == (v >> 8u) ? float(nv & 255u) * (1.0 / 255.0) : f;
                acc += val * ((k & 1) == 1 ? w.x : 1.0 - w.x) * ((k >> 1) == 1 ? w.y : 1.0 - w.y);
            }
            f = acc;
        }
    }
    // flat far terrain has no texels to speak of: plain coverage
    if ((h.info & INFO_FLAT) != 0u) return vec4(0.91, 0.94, 0.98, n.y > 0.5 ? clamp((f - 0.2) * 1.3, 0.0, 1.0) : 0.0);
    ivec3 texel = so * 16 + ivec3(floor((h.lp - n * 0.01) * 16.0));
    int below = -1;                                       // side faces: distance under the wall's top edge, from its own column
    ivec3 wall = so + ivec3(floor(h.lp - n * 0.01));
    ivec2 wrel = wall.xz - ivec2(int(u2.z), int(u2.w));
    if (n.y < 0.5 && abs(wrel.x) <= 127 && abs(wrel.y) <= 127) {
        uint w = FrostBuf(frostAddr).c[uint(wall.x & 255) | (uint(wall.z & 255) << 8)];
        if (w != 0u) below = (int(w >> 8u) - 2048) * 16 - 1 - texel.y;
    }
    return faekFrost(texel, n, f, below, frostIcy(h));
}

// s-0704: the texel of a hit on an ice block, for faekIce()
ivec3 iceTexel(Hit h) { return ivec3(sec[h.s].ox, sec[h.s].oy, sec[h.s].oz) * 16 + ivec3(floor((h.lp - h.n * 0.01) * 16.0)); }

void surfaceOf(Hit h, out vec3 alb, out float emis) {
    vec3 tex = (h.info & INFO_FLAT) != 0u ? vec3(1.0) : ((h.info & INFO_ENTATLAS) != 0u ? textureLod(atlasE, h.uv, 0.0) : atlasTex(h.uv, h.anim, 0.0)).rgb;
    vec3 tint = vec3(float((h.tint >> 16) & 255u), float((h.tint >> 8) & 255u), float(h.tint & 255u)) * (1.0 / 255.0);
    alb = pow(clamp(tex * tint, 0.0, 1.0), vec3(2.2));
    emis = float(h.info & 15u) * (1.0 / 15.0);
    if ((h.info & INFO_FLAT) != 0u) {
        // s-0666 (#9): distant terrain has one flat colour per cell; give it pixel-art grain. World anchored; the grain doubles in size with distance.
        float dist = length(vec3(sec[h.s].rx, sec[h.s].ry, sec[h.s].rz) + h.lp);
        float g = exp2(clamp(floor(log2(max(dist, 1.0) / 160.0)), -2.0, 3.0));
        vec3 q = (h.lp - h.n * 0.01) / g;
        ivec3 cell = ivec3(floor(vec3(sec[h.s].ox, sec[h.s].oy, sec[h.s].oz) / g + q));
        uint hs = pcg(uint(cell.x) * 73856093u ^ pcg(uint(cell.z) * 19349663u ^ pcg(uint(cell.y) + 11u)));
        alb *= 0.82 + 0.36 * float(hs >> 8) * (1.0 / 16777216.0);
    }
    if ((u1.z & 4u) != 0u && (h.info & (INFO_ENTATLAS | INFO_ENTITY | INFO_FLAT)) == 0u) {
        float e = textureLod(atlasS, h.uv, 0.0).a * 255.0;      // labPBR: 0..254 emission, 255 = none
        // INFO_EMAP (s-0375): the sprite has an emission map, so only its texels emit; the block light level is just the fallback
        if ((h.info & INFO_EMAP) != 0u) emis = e < 254.5 ? e / 254.0 : 0.0;
        else if (e < 254.5) emis = max(emis, e / 254.0);
    }
    bool iceBlk = (h.info & INFO_ICEBLOCK) != 0u;
    vec4 fr = (iceBlk ? h.n.y > 0.5 : emis <= 0.0) ? frostAt(h) : vec4(0.0);   // s-0706: one inlined copy, not two
    if (iceBlk) {
        vec3 ic = faekIce(iceTexel(h));
        alb *= mix(vec3(0.72, 0.87, 0.98), vec3(1.10), smoothstep(0.25, 0.75, ic.x));
        alb = mix(alb, vec3(0.78, 0.86, 0.95), ic.y * 0.7);
        if (h.n.y > 0.5 && (frostOn & 1u) != 0u) alb = mix(alb, vec3(0.80, 0.84, 0.90), ic.z * fr.a);
    }
    if (!iceBlk && fr.a > 0.0) alb = mix(alb, pow(fr.rgb, vec3(2.2)), fr.a);
}

// ------------------------------------------------------------------ labPBR 1.3
const vec3 METALS[8] = vec3[8](
    vec3(0.56, 0.57, 0.58),   // 230 iron
    vec3(1.00, 0.71, 0.29),   // 231 gold
    vec3(0.91, 0.92, 0.92),   // 232 aluminium
    vec3(0.55, 0.56, 0.55),   // 233 chrome
    vec3(0.95, 0.64, 0.54),   // 234 copper
    vec3(0.63, 0.63, 0.65),   // 235 lead
    vec3(0.67, 0.64, 0.60),   // 236 platinum
    vec3(0.95, 0.93, 0.88));  // 237 silver

struct Material {
    vec3 ns;       // shading normal
    float ao;
    float alpha;   // GGX alpha = (1 - perceptual smoothness)^2
    vec3 f0;
    bool metal;
    float sss;     // labPBR 1.3 subsurface scattering 0..1 (_s blue 65..255), only with u1.z bit 64
};

Material decodePbr(Hit h, vec3 alb) {
    Material m;
    m.ns = h.n;
    m.ao = 1.0;
    m.alpha = 1.0;
    m.f0 = vec3(0.04);
    m.metal = false;
    m.sss = 0.0;
    vec4 nt = textureLod(atlasN, h.uv, 0.0);
    vec4 st = textureLod(atlasS, h.uv, 0.0);
    float rough = 1.0 - st.r;
    m.alpha = max(rough * rough, 0.004);
    if ((u1.z & 64u) != 0u) {
        float bl = st.b * 255.0;                       // 0..64 porosity, 65..255 subsurface scattering
        if (bl > 64.5) m.sss = min((bl - 65.0) * (1.0 / 190.0), 1.0);
    }
    float g = st.g * 255.0;
    if (g > 229.5) {
        m.metal = true;
        int id = int(g + 0.5) - 230;
        // s-0688: labPBR tints the built-in metals with the albedo; without it copper turns into a pale pink mirror
        m.f0 = (id >= 0 && id < 8) ? METALS[id] * alb : alb;     // 255 (and unknown ids): albedo is the F0
    } else {
        m.f0 = vec3(g / 255.0);
    }
    if (dot(h.tn, h.tn) > 0.5) {
        vec2 xy = (nt.xy * 2.0 - 1.0) * f1.x;
        float l2 = dot(xy, xy);
        if (l2 > 0.95) xy *= sqrt(0.95 / l2);
        float z = sqrt(max(0.0, 1.0 - dot(xy, xy)));
        m.ns = normalize(h.tn * xy.x + h.bn * xy.y + h.n * z);
    }
    m.ao = mix(1.0, nt.b, f1.y);
    bool iceBlk = (h.info & INFO_ICEBLOCK) != 0u;
    float cover = !iceBlk || h.n.y > 0.5 ? frostAt(h).a : 0.0;   // s-0706: one call site
    if (iceBlk) {
        vec3 ic = faekIce(iceTexel(h));
        float snow = h.n.y > 0.5 ? ic.z * step(0.2, cover) : 0.0;
        m.metal = false;
        m.f0 = vec3(snow > 0.5 ? 7.0 / 255.0 : 0.02);
        m.alpha = snow > 0.5 ? 0.5 : mix(0.006, 0.18, ic.y);
        if (snow > 0.5) m.ns = h.n;
    } else if (cover > 0.2) {            // s-0686: covered texels are rough dielectric, not the block underneath
        m.metal = false;
        m.f0 = vec3(frostIcy(h) ? 0.04 : 7.0 / 255.0);     // 7/255 = the snow marker: pass_resolve glitters on it
        m.alpha = frostIcy(h) ? 0.02 : max(m.alpha, 0.45);     // ice is glossy, snow is not
        m.ns = h.n;
    }
    return m;
}

// Sun/moon visibility at a point (soft cone), 0 or 1 per sample. No cosine: the shading normal applies later.
float sunVisL(vec3 P, vec3 N, inout uint rng, out vec3 L) {        // L = the direction inside the sun disc that was tested
    L = lightDir.xyz;
    if (dot(N, L) <= 0.0) return 0.0;
    vec3 t = abs(L.y) < 0.99 ? normalize(cross(L, vec3(0, 1, 0))) : vec3(1, 0, 0);
    vec3 b = cross(L, t);
    float r = 0.045 * sqrt(rnd(rng)), phi = 6.2831853 * rnd(rng);
    L = normalize(L + t * (r * cos(phi)) + b * (r * sin(phi)));
    if (dot(N, L) <= 0.0) return 0.0;
    return occludedM(P + N * 0.002, L, 1000.0, lightDir.y < 0.3 ? 0xFFu : rayMask(P)) ? 0.0 : 1.0;      // a low sun is hidden by far hills too
}
// modpack issue #3: a sun ray stopped by a SOLID subsurface block (snow ...) goes on through it, dimmed by the thickness crossed, so what lets light
// through also casts a lighter shadow. o = ray start, L = direction towards the sun. Returns the share of the sunlight that arrives.
const float SSS_SHADOW_MFP = 0.12;     // blocks: the light falls to 1/e. s-0703 (#22): was 0.9, a full snow block lit its own shadow; thin layers still pass
float sunThroughSss(vec3 o, vec3 L) {
    float f = 1.0, thick = 0.0;
    bool inside = false;
    for (int i = 0; i < 6; i++) {
        Hit h;
        if (!traceClosest(o, L, 1000.0, h)) return inside ? 0.0 : f;
        if ((h.info & (INFO_ENTITY | INFO_FLAT | INFO_CUTOUT)) != 0u) return 0.0;
        vec3 alb;
        float em;
        surfaceOf(h, alb, em);
        Material m = decodePbr(h, alb);
        if (m.sss <= 0.0) return 0.0;
        if (inside) {                                   // the far face: h.t of material lies behind us
            thick += h.t;
            f *= m.sss * exp(-h.t / SSS_SHADOW_MFP) * dot(sqrt(alb), vec3(0.2126, 0.7152, 0.0722));
            if (f < 0.02) return 0.0;
        }
        inside = !inside;
        o += L * (h.t + 0.002);
    }
    return 0.0;
}

float sunVis(vec3 P, vec3 N, inout uint rng) { vec3 L; return sunVisL(P, N, rng, L); }

// Sun visibility for subsurface scattering of a texel whose surface faces AWAY from the sun (s-0369: smooth version).
// The old version was a hard 0/1 per texel: every leaf texel looked through its own random cutout holes. Now
//  * the ray starts at a random point of a disc of radius SSS_BLUR (blocks) around the texel in its tangent plane, so the
//    per-frame samples of the texel cache average over the neighbourhood (a blurred, smooth value instead of texel noise),
//  * leaf-like cutout layers (INFO_CUTOUT) do not block, they attenuate: every layer after the first (the exit side of the
//    block the light leaves through) multiplies by SSS_LAYER_TRANS, more than SSS_MAX_LAYERS layers block completely,
//  * back faces of anything else within SSS_THICKNESS blocks are still ignored; any other solid blocks.
float sssSunVis(vec3 P, vec3 N, inout uint rng) {   // THIN SHEETS only (cutout leaves / plants); solid blocks: sssWalk()
    vec3 L = lightDir.xyz;
    vec3 t = abs(L.y) < 0.99 ? normalize(cross(L, vec3(0, 1, 0))) : vec3(1, 0, 0);
    vec3 bt = cross(L, t);
    float r = 0.045 * sqrt(rnd(rng)), phi = 6.2831853 * rnd(rng);
    L = normalize(L + t * (r * cos(phi)) + bt * (r * sin(phi)));
    vec3 tn = abs(N.y) < 0.99 ? normalize(cross(N, vec3(0, 1, 0))) : vec3(1, 0, 0);
    vec3 bn = cross(N, tn);
    float rr = SSS_BLUR * sqrt(rnd(rng)), ph = 6.2831853 * rnd(rng);
    vec3 o = P + (tn * cos(ph) + bn * sin(ph)) * rr - N * 0.002;
    int layers = 0;
    rayQueryEXT rq;
    rayQueryInitializeEXT(rq, tlas, gl_RayFlagsTerminateOnFirstHitEXT, rayMask(P), o, 0.0004, L, 1000.0);
    while (rayQueryProceedEXT(rq)) {
        if (rayQueryGetIntersectionTypeEXT(rq, false) == gl_RayQueryCandidateIntersectionTriangleEXT) {
            int s = rayQueryGetIntersectionInstanceCustomIndexEXT(rq, false);
            int g = rayQueryGetIntersectionGeometryIndexEXT(rq, false);
            int p = rayQueryGetIntersectionPrimitiveIndexEXT(rq, false);
            Vertex a, b2, c;
            fetchTri(s, g, p, a, b2, c);
            bool leaf = (a.info & (INFO_CUTOUT | INFO_BODY)) == INFO_CUTOUT;   // s-0703: a grass block is not a leaf
            if (!leaf) {
                vec3 gn = cross(vec3(b2.x, b2.y, b2.z) - vec3(a.x, a.y, a.z), vec3(c.x, c.y, c.z) - vec3(a.x, a.y, a.z));
                if (dot(gn, L) > 0.0 && rayQueryGetIntersectionTEXT(rq, false) < SSS_THICKNESS) continue;
            }
            if (!candidateSolid(rq)) continue;
            if (leaf && layers < SSS_MAX_LAYERS) { layers++; continue; }
            rayQueryConfirmIntersectionEXT(rq);
        }
    }
    if (rayQueryGetIntersectionTypeEXT(rq, true) != gl_RayQueryCommittedIntersectionNoneEXT) return 0.0;
    return layers <= 1 ? 1.0 : pow(SSS_LAYER_TRANS, float(layers - 1));
}

// Solid angle of the sun cone (tangent-plane disc of radius 0.045) and its cosine.
const float SUN_OMEGA = 0.00636, SUN_COS = 0.99899;

// Sun/moon next-event estimation with a small cone for soft penumbrae.
vec3 sunNEE(vec3 P, vec3 N, inout uint rng) {
    vec3 L = lightDir.xyz;
    if (dot(N, L) <= 0.0) return vec3(0);
    vec3 t = abs(L.y) < 0.99 ? normalize(cross(L, vec3(0, 1, 0))) : vec3(1, 0, 0);
    vec3 b = cross(L, t);
    float r = 0.045 * sqrt(rnd(rng)), phi = 6.2831853 * rnd(rng);
    L = normalize(L + t * (r * cos(phi)) + b * (r * sin(phi)));
    float c = dot(N, L);
    if (c <= 0.0) return vec3(0);
    if (occluded(P + N * 0.002, L, 1000.0)) return vec3(0);
    float wl = 1.0;
    if ((u2.x & 1u) != 0u) {                         // MIS: cone sampling vs cosine sampling hitting the sun disc
        float pl = 1.0 / SUN_OMEGA, pb = c / PI;
        wl = pl * pl / (pl * pl + pb * pb);
    }
    return lightCol.rgb * (c * wl);
}

// Entities (mobs, players, dropped items) move every frame, so they bypass the texel cache: lit directly with
// vanilla light levels (sky / block) for ambient and a real soft-shadowed sun ray.
vec3 entityRadiance(Hit h, vec3 P, inout uint rng) {
    vec3 alb;
    float em;
    surfaceOf(h, alb, em);
    float bl = float(h.light & 255u) * (1.0 / 15.0);
    float sl = float((h.light >> 8u) & 255u) * (1.0 / 15.0);
    vec3 N = h.n;
    vec3 sky = skyRadiance(normalize(N * 0.5 + vec3(0.0, 1.0, 0.0))) * (0.55 + 0.45 * N.y) * pow(sl, 1.6) * 0.9;
    vec3 blk = vec3(1.0, 0.72, 0.42) * (bl * bl) * 1.4;
    vec3 sun = lightCol.rgb * (sunVis(P, N, rng) * max(dot(N, lightDir.xyz), 0.0));
    return alb * (sky + blk + sun) + alb * (em * f0.y);
}

// Radiance leaving an entity texel as seen by a secondary ray: the texel's cache entry (model-space texels) when it has been traced,
// direct lighting otherwise (entity never seen by the camera, texel cache disabled, hash miss).
vec3 entityBounce(Hit h, vec3 P, inout uint rng) {
    if (h.eq != 0u) {
        vec4 rad;
        if (cacheLookup(h.tk, rad)) {
            vec3 alb;
            float em;
            surfaceOf(h, alb, em);
            return alb * (rad.rgb + lightCol.rgb * (rad.w * max(dot(h.n, lightDir.xyz), 0.0)) + em * f0.y);
        }
    }
    return entityRadiance(h, P, rng);
}

// ------------------------------------------------------------------ emissive lights (NEE / MIS / fog)
// Light list entry i = lt[5i .. 5i+4]: [0] p0 (camera relative) + cumulative selection probability,
// [1] e1 + tint bits, [2] e2 + info bits, [3] uv0 uv1, [4] uv2.

// Radiance leaving an emissive texel: albedo * emission * scale (same as surfaceOf + emission * f0.y).
vec3 emittedRadiance(uint info, uint tint, vec2 uv, out bool opaque) {
    vec4 tex = atlasTex(uv, 0, 0.0);          // light list: frame 0 (the CPU does not track animation ids per light)
    opaque = (info & INFO_CUTOUT) == 0u || tex.a > 0.1;     // opaque-class triangles ignore alpha, like the rays do
    vec3 tc = vec3(float((tint >> 16) & 255u), float((tint >> 8) & 255u), float(tint & 255u)) * (1.0 / 255.0);
    vec3 alb = pow(clamp(tex.rgb * tc, 0.0, 1.0), vec3(2.2));
    float em = float(info & 15u) * (1.0 / 15.0);
    if ((u1.z & 4u) != 0u) {
        float e = textureLod(atlasS, uv, 0.0).a * 255.0;
        if ((info & INFO_EMAP) != 0u) em = e < 254.5 ? e / 254.0 : 0.0;      // s-0375: emission map replaces the block light level
        else if (e < 254.5) em = max(em, e / 254.0);
    }
    return alb * (em * f0.y);
}

// Picks an emissive triangle from the light CDF and a uniform point on it.
// pdfW = solid-angle density of the whole procedure (selection * area sampling).
float g_lampPl = -1.0;   // s-0697: set by sampleLight() for torch-like lights: the MIS density that replaces pdfW
bool sampleLight(vec3 P, inout uint rng, out vec3 wi, out float dist, out vec3 Le, out float pdfW) {
    wi = vec3(0.0, 1.0, 0.0); dist = 1.0; Le = vec3(0.0); pdfW = 1.0;
    uint n = lhead.x;
    if (n == 0u) return false;
    float u = rnd(rng);
    uint lo = 0u, hi = n - 1u;
    while (lo < hi) {
        uint mid = (lo + hi) >> 1u;
        if (uintBitsToFloat(lt[5u * mid].w) >= u) hi = mid; else lo = mid + 1u;
    }
    uint i = lo;
    float pSel = uintBitsToFloat(lt[5u * i].w) - (i > 0u ? uintBitsToFloat(lt[5u * (i - 1u)].w) : 0.0);
    if (pSel <= 0.0) return false;
    vec4 a = uintBitsToFloat(lt[5u * i]), b = uintBitsToFloat(lt[5u * i + 1u]), c = uintBitsToFloat(lt[5u * i + 2u]);
    vec4 uvA = uintBitsToFloat(lt[5u * i + 3u]), uvB = uintBitsToFloat(lt[5u * i + 4u]);
    uint tintBits = lt[5u * i + 1u].w, infoBits = lt[5u * i + 2u].w;       // exact integers (never pass through float registers)
    float r1 = rnd(rng), r2 = rnd(rng);
    float su = sqrt(r1), bu = 1.0 - su, bv = r2 * su;
    vec3 q = a.xyz + b.xyz * bu + c.xyz * bv;
    vec3 cn = cross(b.xyz, c.xyz);
    float cl = length(cn);
    if (cl < 1e-9) return false;
    vec3 d = q - P;
    float d2 = dot(d, d);
    if (d2 < 1e-5) return false;
    dist = sqrt(d2);
    wi = d / dist;
    float cosL = abs(dot(cn, wi)) / cl;
    if (cosL < 1e-3) return false;
    pdfW = (pSel / (0.5 * cl)) * d2 / cosL;
    g_lampPl = (infoBits & INFO_CUTOUT) != 0u ? d2 / cosL : -1.0;
    vec2 uv = uvA.xy * (1.0 - bu - bv) + uvA.zw * bu + uvB.xy * bv;
    bool opaque;
    Le = emittedRadiance(infoBits, tintBits, uv, opaque);
    return opaque;
}

uint packRGB9E5(vec3 c);
vec3 unpackRGB9E5(uint v);
#include "regir.glsl"

// s-0534: with radiance cells a path has 1-2 vertices, so lamp sampling is affordable with a capped list too (unlisted lights keep weight 1: h.lw = 0). It was off
// in every scene with > 8192 emissive triangles, which left lava caves to pure chance (fireflies).
bool lightMisActive() { return (u2.x & 1u) != 0u && lhead.x > 0u && (lhead.z == 0u || (u2.x & 128u) != 0u); }   // off while the list is capped: MIS with a capped list costs +2..9 ms GPU at aerial views (s-0338 measurement)

// Next-event estimate of the cosine-weighted emissive light arriving at P (normal N), returned as
// Le * cos / pdf * w_light, i.e. the integrand of E = (1/pi) * Int Li cos dw is this value / pi.
vec3 lightNEE(vec3 P, vec3 N, inout uint rng) {
    vec3 o = P + N * 0.002;
    vec3 rg;
    if (regirOn() && regirNEE(P, N, rng, rg)) return rg;
    vec3 wi, Le;
    float dist, pdfW;
    if (!sampleLight(o, rng, wi, dist, Le, pdfW)) return vec3(0.0);
    float cosV = dot(N, wi);
    if (cosV <= 0.0) return vec3(0.0);
    float ppw;
    if (!ppVisible(o, wi, dist * 0.998 - 0.01, o + wi * dist, rng, ppw)) return vec3(0.0);
    float pb = cosV / PI;
    float pk = pdfW * regirMisK();
    if (regirOn() && float(REGIR_LAMP_MIS) > 0.0 && g_lampPl >= 0.0) pk = float(REGIR_LAMP_MIS) * g_lampPl;
    float wl = pk * pk / (pk * pk + pb * pb);      // power heuristic against cosine sampling
    return Le * (cosV / pdfW * wl * ppw);
}

// Weight of a cosine-sampled ray that hit an emissive triangle (counterpart of lightNEE's wl).
float bsdfHitWeight(Hit h, vec3 dir, float pb) {
    // torch-like lights: a fixed density, also while the list is capped (NEE applies its half of the weight there too)
    if (h.lw > 0.0 && regirOn() && float(REGIR_LAMP_MIS) > 0.0 && (h.info & INFO_CUTOUT) != 0u) {
        float c = abs(dot(h.n, dir));
        float pn = float(REGIR_LAMP_MIS) * h.t * h.t / max(c, 1e-4);
        return pb * pb / (pb * pb + pn * pn);
    }
    if (h.lw <= 0.0 || !lightMisActive()) return 1.0;
    float W = uintBitsToFloat(lhead.y);
    float cosL = abs(dot(h.n, dir));
    if (W <= 0.0 || cosL < 1e-4 || h.area <= 0.0) return 1.0;
    float pl = regirMisK() * (h.lw / W) / h.area * h.t * h.t / cosL;
    return pb * pb / (pb * pb + pl * pl);
}

// ------------------------------------------------------------------ reflection history helpers
// 12 + 12 bit octahedral packing of a unit vector (used to remember which view direction a texel's reflection history is for).
uint octEncode24(vec3 v) {
    v /= (abs(v.x) + abs(v.y) + abs(v.z));
    vec2 e = v.y >= 0.0 ? v.xz : (1.0 - abs(v.zx)) * vec2(v.x >= 0.0 ? 1.0 : -1.0, v.z >= 0.0 ? 1.0 : -1.0);
    uvec2 q = uvec2(clamp(e * 0.5 + 0.5, 0.0, 1.0) * 4095.0 + 0.5);
    return q.x | (q.y << 12);
}
vec3 octDecode24(uint b) {
    vec2 e = vec2(float(b & 4095u), float((b >> 12) & 4095u)) * (2.0 / 4095.0) - 1.0;
    vec3 v = vec3(e.x, 1.0 - abs(e.x) - abs(e.y), e.y);
    if (v.y < 0.0) {
        vec2 t = (1.0 - abs(v.zx)) * vec2(v.x >= 0.0 ? 1.0 : -1.0, v.z >= 0.0 ? 1.0 : -1.0);
        v.x = t.x;
        v.z = t.y;
    }
    return normalize(v);
}


// ------------------------------------------------------------------ s-0534: radiance cells (u2.x bit 7 = 128, FrameParams.radianceCells)
// Bounced light only. A path that leaves a texel and lands on a block face reads what is already known about the light arriving there instead of
// tracing on (the idea of NVIDIA's SHaRC, on Minecraft's own grid): one cell = half a block of one block face near the camera, doubling with the
// distance. A half-block cell never straddles two block faces, so walls do not leak. What the CAMERA sees still comes from the texel's own samples.
//   * paths whose cell is young (or a random share of the others) sample the vertex completely and add the result with atomics (ar..an),
//   * pass_cells folds those sums into the running mean `rad` once per frame, so hundreds of paths per cell and frame all count,
//   * the read-back light already contains every further bounce, so 1 ray replaces up to `bounces` x (1 closest hit + 2 shadow rays).
// rad.rgb = cosine-averaged incoming radiance without the sun, rad.w = sun visibility: same meaning as CacheEntry.rad.
struct RCell { uint key; uint last; float n; uint r0; vec4 rad; uint ar; uint ag; uint ab; uint av; uint an; uint r1; uint r2; uint r3; };
layout(set = 0, binding = 15, std430) buffer RCellBuf { RCell rcell[]; };
const uint RC_MASK = (1u << 18) - 1u;
const float RC_FIX = 4096.0;         // fixed point of the per-frame sums
const float RC_MIN = 12.0;           // samples a cell needs before paths may end in it
const float RC_CAP = 768.0;          // history length in samples
bool cellsOn() { return (u2.x & 128u) != 0u; }
#ifndef NEEPP_QMIN
#define NEEPP_QMIN 0.1
#endif
#ifndef NEEPP_RES
#define NEEPP_RES 1
#endif
#ifndef NEEPP_MIN
#define NEEPP_MIN 16
#endif
// s-0700: true = the lamp point is visible; w = 1/q of the roulette that let the ray be traced.
bool ppVisible(vec3 o, vec3 wi, float tmax, vec3 target, inout uint rng, out float w) {
    w = 1.0;
#ifdef NEEPP
    ivec3 cam = rgCamI();
    ivec3 a = ivec3(floor((o + f3.xyz) * float(NEEPP_RES))) + cam * NEEPP_RES;
    ivec3 b = ivec3(floor(target + f3.xyz)) + cam;
    uint h = pcg(uint(a.x) * 73856093u ^ pcg(uint(a.y) * 19349663u ^ pcg(uint(a.z) * 83492791u ^ pcg(uint(b.x) ^ pcg(uint(b.y) ^ pcg(uint(b.z)))))));
    uint idx = h & RC_MASK, fld = (h >> 20) % 3u;
    uint s = fld == 0u ? rcell[idx].r1 : fld == 1u ? rcell[idx].r2 : rcell[idx].r3;
    uint n = s >> 16, v = s & 0xFFFFu;
    if (n >= uint(NEEPP_MIN)) {
        float q = clamp((float(v) + 0.5) / (float(n) + 1.0), float(NEEPP_QMIN), 1.0);
        if (rnd(rng) >= q) return false;
        w = 1.0 / q;
    }
    bool vis = !occluded(o, wi, tmax);
    uint add = 0x10000u + (vis ? 1u : 0u);
    uint half_ = ((n >> 1) << 16) | (v >> 1);              // forget slowly so that block edits are picked up (racy on purpose)
    if (fld == 0u) { if (n > 1024u) rcell[idx].r1 = half_; else atomicAdd(rcell[idx].r1, add); }
    else if (fld == 1u) { if (n > 1024u) rcell[idx].r2 = half_; else atomicAdd(rcell[idx].r2, add); }
    else { if (n > 1024u) rcell[idx].r3 = half_; else atomicAdd(rcell[idx].r3, add); }
    return vis;
#else
    return !occluded(o, wi, tmax);
#endif
}

uint rcKey(Hit h) {
    vec3 an = abs(h.n);
    int ax = an.x > an.y ? (an.x > an.z ? 0 : 2) : (an.y > an.z ? 1 : 2);
    float dist = length(vec3(sec[h.s].rx, sec[h.s].ry, sec[h.s].rz) + h.lp);
    int L = dist < 24.0 ? 0 : min(1 + int(floor(log2(dist * (1.0 / 24.0)))), 4);
    ivec3 so = ivec3(sec[h.s].ox, sec[h.s].oy, sec[h.s].oz);
    ivec3 w = (ivec3(floor(h.lp * 2.0)) + so * 2) >> L;
    int face = 6;
    if (an[ax] > 0.995) {
        face = ax * 2 + (h.n[ax] > 0.0 ? 0 : 1);
        int pl = int(floor(h.lp[ax] * 16.0 + 0.5)) + so[ax] * 16;       // plane in 1/16 block; whole blocks for the far levels
        w[ax] = L >= 2 ? (pl >> 4) : pl;
    }
    return hashKey(w, 512 + L * 8 + face);
}

// Slot of a cell; claims an empty one when the cell is new. -1: neighbourhood full (the path then simply traces on).
int rcFind(uint key) {
    uint base = key & RC_MASK;
    int empty = -1;
    for (uint i = 0u; i < 4u; i++) {
        uint idx = (base + i) & RC_MASK;
        uint k = rcell[idx].key;
        if (k == key) return int(idx);
        if (k == 0u && empty < 0) empty = int(idx);
    }
    if (empty >= 0) {
        uint o = atomicCompSwap(rcell[empty].key, 0u, key);
        if (o == 0u || o == key) return empty;
    }
    return -1;
}
void rcAdd(int c, vec3 e, float v, inout uint rng) {
    if (c < 0) return;
    uvec4 q = uvec4(clamp(vec4(e, v), vec4(0.0), vec4(24.0)) * RC_FIX + rnd(rng));
    atomicAdd(rcell[c].ar, q.x);
    atomicAdd(rcell[c].ag, q.y);
    atomicAdd(rcell[c].ab, q.z);
    atomicAdd(rcell[c].av, q.w);
    atomicAdd(rcell[c].an, 1u);
}

// Light arriving at a secondary hit that is NOT in the texel cache (never seen by the camera): the cell, or, while the cell is young, one complete
// sample of that point (sun + lamp shadow rays + one bounce that ends in a cell), which also feeds the cell. Used by mirror / water / glass rays.
vec4 cellLight(Hit h, vec3 hp, inout uint rng) {
    int c = rcFind(rcKey(h));
    if (c >= 0 && rcell[c].n >= RC_MIN && rnd(rng) > 0.02) return rcell[c].rad;
    float v = sunVis(hp, h.n, rng);
    vec3 e = lightMisActive() ? lightNEE(hp, h.n, rng) * (1.0 / PI) : vec3(0.0);
    vec3 dir = cosSample(h.n, rng);
    Hit h2;
    if (!traceClosest(hp + h.n * 0.002, dir, 256.0, h2)) e += skyRadiance(dir);
    else if ((h2.info & INFO_ENTITY) == 0u) {
        vec3 a2;
        float em2;
        surfaceOf(h2, a2, em2);
        e += a2 * (em2 * f0.y * bsdfHitWeight(h2, dir, max(dot(dir, h.n), 1e-4) * (1.0 / PI)));
        int c2 = rcFind(rcKey(h2));
        if (c2 >= 0 && rcell[c2].n >= RC_MIN) {
            vec4 r2 = rcell[c2].rad;
            e += a2 * (r2.rgb + lightCol.rgb * (r2.w * max(dot(h2.n, lightDir.xyz), 0.0)));
        }
    }
    e = min(e, vec3(24.0));
    rcAdd(c, e, v, rng);
    if (c >= 0 && rcell[c].n > 0.0) return rcell[c].rad;
    return vec4(e, v);
}

// s-0668 (#7): the cells are piecewise constant (half a block and up), which on sloped flowing water showed as hard square and triangular patches. There this blends the
// four cells around the texel along the surface plane (bilinear, taken at the 1/16 texel centre so the light stays one value per texel). Cells nobody has traced drop out.
vec4 rcSmooth(Hit h, vec4 fallback) {
    vec3 an = abs(h.n);
    int ax = an.x > an.y ? (an.x > an.z ? 0 : 2) : (an.y > an.z ? 1 : 2);
    int t1 = ax == 0 ? 1 : 0, t2 = ax == 2 ? 1 : 2;
    if (an[ax] > 0.999) {      // flat water keeps the single lookup: it is most of the water on screen (frame cost, #1)
        int c0 = rcFind(rcKey(h));
        return c0 >= 0 && rcell[c0].n > 0.0 ? rcell[c0].rad : fallback;
    }
    float dist = length(vec3(sec[h.s].rx, sec[h.s].ry, sec[h.s].rz) + h.lp);
    float cs = 0.5 * float(1 << (dist < 24.0 ? 0 : min(1 + int(floor(log2(dist * (1.0 / 24.0)))), 4)));
    vec2 at = (floor(vec2(h.lp[t1], h.lp[t2]) * 16.0) + 0.5) / 16.0;
    vec2 tc = at / cs - 0.5, i0 = floor(tc), f = tc - i0;
    vec4 sum = vec4(0.0);
    float wsum = 0.0;
    for (int k = 0; k < 4; k++) {
        vec2 o = vec2(float(k & 1), float(k >> 1)), m = mix(1.0 - f, f, o), q = (i0 + o + 0.5) * cs;
        Hit hq = h;
        hq.lp[t1] = q.x;
        hq.lp[t2] = q.y;
        hq.lp[ax] = h.lp[ax] - (h.n[t1] * (q.x - h.lp[t1]) + h.n[t2] * (q.y - h.lp[t2])) / h.n[ax];
        int c = rcFind(rcKey(hq));
        if (c < 0 || rcell[c].n <= 0.0) continue;
        float w = m.x * m.y * min(rcell[c].n, 16.0);
        sum += rcell[c].rad * w;
        wsum += w;
    }
    return wsum > 0.05 ? sum / wsum : fallback;
}

// ------------------------------------------------------------------ what the sun passes on its way to a texel (s-0537, fx.x bit 0)
// Shadow rays look straight through translucent glass and water, so a stained window threw white light and the sea floor was as bright as the beach. A texel the
// sun reaches follows that ray once more, but only through sections that hold glass or water (instance mask 2: anywhere else the ray is a near-free miss):
//   glass: the light takes the colour of the very texel of the pane it passes, so a window projects its own pixels onto the floor;
//   water: absorption along the wet part of the path, and (bit 1) caustics evaluated where the ray leaves the water.
// Everything is computed from the texel centre: one colour per texel, no noise, nothing cached, so moving water moves the light at once.
//
// causticGain: brightness of sunlight refracted by a wavy surface = 1 / |det J| of the map surface point -> floor point, for a sum of travelling waves with
// small slopes (deflection = (1 - 1/1.33) x slope x depth). The lines where det J = 0 are the bright net on the floor; clamped, so a focus never becomes a firefly.
float causticGain(vec2 p, float depth, float t) {
    const vec2 K[5] = vec2[5](vec2(2.1, 1.3), vec2(-1.7, 2.6), vec2(3.4, -2.2), vec2(-3.9, -1.5), vec2(0.8, -4.3));
    const vec2 AW[5] = vec2[5](vec2(0.062, 1.2), vec2(0.041, 1.6), vec2(0.025, 2.1), vec2(0.024, 2.3), vec2(0.022, 2.7));      // amplitude, angular speed
    float s = 0.25 * clamp(depth, 0.5, 4.5);
    float xx = 0.0, zz = 0.0, xz = 0.0;
    for (int i = 0; i < 5; i++) {
        float a = AW[i].x * sin(dot(K[i], p) + AW[i].y * t);
        xx -= a * K[i].x * K[i].x;
        zz -= a * K[i].y * K[i].y;
        xz -= a * K[i].x * K[i].y;
    }
    float det = (1.0 + s * xx) * (1.0 + s * zz) - s * s * xz * xz;
    return clamp(0.62 / max(abs(det), 0.17), 0.42, 3.4);
}
vec3 unpackTint(uint t) { return vec3(float((t >> 16) & 255u), float((t >> 8) & 255u), float(t & 255u)) * (1.0 / 255.0); }
// Share of white light a glass texel lets through, in linear light. One function for the sunlight, the shafts in the air and the view through the pane.
vec3 glassPass(vec3 c) {
    c = pow(clamp(c * 1.35, 0.0, 1.0), vec3(1.6));
    return c * mix(vec3(1.0), c / max(max(c.r, max(c.g, c.b)), 1e-3), 0.5);      // a little deeper than the sprite, but still Minecraft's own colour
}
// what: 1 = glass, 2 = water. glass = a pane was passed.
vec3 sunFilterL(vec3 P, vec3 N, vec3 L, uint what, out bool glass) {
    vec3 o = P + N * 0.003, f = vec3(1.0);
    glass = false;
    float left = 128.0;
    bool wet = false;                                                              // the last surface passed was the side of a water body
    for (int i = 0; i < 4 && left > 0.0; i++) {
        Hit h;
        if (!traceTransl(o, L, left, true, h)) break;
        if ((h.info & INFO_GLASS) != 0u) {
            vec4 tx = atlasTex(h.uv, h.anim, 0.0);
            glass = true;
            if ((what & 1u) != 0u) f *= mix(vec3(1.0), glassPass(tx.rgb * unpackTint(h.tint)), clamp(tx.a * 3.0, 0.0, 1.0));
        } else if ((what & 2u) == 0u) {                                            // only the glass is asked for: walk on
        } else if (h.n.y > -0.5) wet = true;                                       // in through the side of a water body
        else {                                                                     // out through a water top: everything since the last surface was wet ...
            if (!wet) {                                                            // ... if the texel itself is under water (opaque geometry is invisible to this ray)
                Hit u;
                wet = i == 0 && traceTransl(o, vec3(0.0, 1.0, 0.0), 64.0, false, u) && u.n.y < -0.5;
                if (!wet) break;
            }
            wet = false;
            vec3 lin = pow(clamp(unpackTint(h.tint), 0.0, 1.0), vec3(2.2));
            vec3 sigma = (vec3(1.0) - clamp(lin * 1.6, vec3(0.04), vec3(1.0))) * (0.55 * max(water1.x, 1e-3)) * vec3(0.72, 0.48, 1.0);      // waterMedium().sigma, a little clearer in green: turquoise, not violet
            f *= exp(-sigma * min(h.t, 48.0));
            if ((fx.x & 2u) != 0u) f *= mix(1.0, causticGain(vec2(float(sec[h.s].ox & 0xFFFF), float(sec[h.s].oz & 0xFFFF)) + h.lp.xz, h.t, f1.w), uintBitsToFloat(fx.z));      // light only: the water surface itself stays vanilla
        }
        o += L * (h.t + 0.003);
        left -= h.t + 0.003;
    }
    return f;
}

vec3 sunFilter(vec3 P, vec3 N) { bool g; return sunFilterL(P, N, lightDir.xyz, 3u, g); }

// s-0578: physically based subsurface scattering of SOLID blocks: a volumetric random walk (isotropic, Beer-Lambert free paths) that starts at the texel
// and goes INTO the block. Where it leaves through a face of another orientation, the sun arriving there (cosine, shadow ray) is what comes out of this texel
// (reciprocity). Leaving through the same orientation is ordinary diffuse reflection and already in the Lambertian term. Thickness therefore matters: a full
// block stays dark in the middle of a face and glows only within a few mean free paths of an edge; thin snow layers let light through.
// Returns the fraction of the sun's (E / PI) that comes out, per channel. labPBR strength s sets the mean free path (1 block = 1 m).
vec3 sssWalk(vec3 P, vec3 N, vec3 albedo, float s, inout uint rng) {
    vec3 A = clamp(albedo, 0.0, 0.98);
    vec3 alpha = 1.0 - exp(A * (-5.09406 + A * (2.61188 - A * 4.31805)));   // surface albedo -> single scattering albedo (Chiang et al. 2016)
    float mfp = mix(0.01, 0.08, s);
    vec3 t = abs(N.y) < 0.99 ? normalize(cross(N, vec3(0, 1, 0))) : vec3(1, 0, 0);
    vec3 b = cross(N, t);
    vec3 x = P + (t * (rnd(rng) - 0.5) + b * (rnd(rng) - 0.5)) / max(f0.z, 1.0) - N * 0.001;   // anywhere inside the texel
    float r = sqrt(rnd(rng)), ph = 6.2831853 * rnd(rng);
    vec3 w = t * (r * cos(ph)) + b * (r * sin(ph)) - N * sqrt(max(1.0 - r * r, 0.0));
    vec3 beta = vec3(1.0);
    uint mask = rayMask(P);
    for (int i = 0; i < 24; i++) {
        float step = -log(max(1.0 - rnd(rng), 1e-6)) * mfp;
        rayQueryEXT rq;
        rayQueryInitializeEXT(rq, tlas, gl_RayFlagsOpaqueEXT, mask, x, 0.00005, w, step);   // s-0703: includes cutout-layer bodies
        while (rayQueryProceedEXT(rq)) { }
        if (rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionTriangleEXT) {
            Vertex va, vb, vc;
            fetchTri(rayQueryGetIntersectionInstanceCustomIndexEXT(rq, true), rayQueryGetIntersectionGeometryIndexEXT(rq, true),
                     rayQueryGetIntersectionPrimitiveIndexEXT(rq, true), va, vb, vc);
            mat4x3 m = rayQueryGetIntersectionObjectToWorldEXT(rq, true);
            vec3 gn = normalize(mat3(m) * cross(vec3(vb.x, vb.y, vb.z) - vec3(va.x, va.y, va.z), vec3(vc.x, vc.y, vc.z) - vec3(va.x, va.y, va.z)));
            if (dot(gn, w) < 0.0) gn = -gn;                                   // outward, seen from inside
            if (dot(gn, N) > 0.9) return vec3(0.0);
            vec3 X = x + w * rayQueryGetIntersectionTEXT(rq, true);
            float c = dot(gn, lightDir.xyz);
            if (c <= 0.0 || occluded(X + gn * 0.002, lightDir.xyz, 1000.0)) return vec3(0.0);
            return beta * c;
        }
        x += w * step;
        beta *= alpha;
        float z = rnd(rng) * 2.0 - 1.0, a = 6.2831853 * rnd(rng), q = sqrt(1.0 - z * z);
        w = vec3(q * cos(a), z, q * sin(a));
        float keep = max(beta.r, max(beta.g, beta.b));
        if (keep < 0.3) { if (rnd(rng) * 0.3 >= keep) break; beta *= 0.3 / keep; }
    }
    return vec3(0.0);
}

// s-0578: RGB subsurface transmission in refl.w, tag 00 (same layout as packTint; red never below 8, so never a denormal).
float packSss(vec3 c, inout uint rng) {
    uvec3 u = uvec3(clamp(floor(sqrt(clamp(c, 0.0, 1.0)) * 1023.0 + rnd(rng)), vec3(8.0, 0.0, 0.0), vec3(1023.0)));
    return uintBitsToFloat((u.r << 20u) | (u.g << 10u) | u.b);
}

// s-0540: sunlight that reached a texel, as seen through glass. The visibility of a texel is an average over the sun disc; a colour taken from one ray through its middle
// stamps the pane onto the floor with hard edges and leaves a WHITE rim where the soft edge begins: a stencil, not light. So pass_trace asks for the colour along the very same
// rays that make the visibility and averages the product. Pattern and edge then blur together with the distance to the pane, as light does.
// Stored in refl.w of texels that face the sun: tag 10 in the top bits, sqrt of the product in 3 x 10 bits (red never below 8, so the word is a normal float and survives
// drivers that flush denormals). Texels turned away from the sun keep their subsurface value there (>= 0, tag 00).
bool tintTagged(float w) { return (floatBitsToUint(w) >> 30u) == 2u; }
float packTint(vec3 c, inout uint rng) {
    vec3 q = floor(sqrt(clamp(c, 0.0, 1.0)) * 1023.0 + rnd(rng));               // dithered: small steps of a long average are not lost
    uvec3 u = uvec3(clamp(q, vec3(8.0, 0.0, 0.0), vec3(1023.0)));
    return uintBitsToFloat(0x80000000u | (u.r << 20u) | (u.g << 10u) | u.b);
}
vec3 unpackTintSum(float w) {
    uint b = floatBitsToUint(w);
    vec3 c = vec3(float((b >> 20u) & 1023u), float((b >> 10u) & 1023u), float(b & 1023u)) * (1.0 / 1023.0);
    return c * c;
}

// Sunlight on a texel (E / PI) with visibility v, coloured by what it passed. Used for bounces too: a red pane also reddens the wall next to its light patch.
vec3 sunLit(vec3 P, vec3 N, float v, int s0) {        // s0 = section of the texel
    vec3 s = lightCol.rgb * (v * max(dot(N, lightDir.xyz), 0.0));
    if ((fx.x & 1u) != 0u && (sec[s0].nCutout >> 31) != 0u && max(s.r, max(s.g, s.b)) > 0.004) s *= sunFilter(P, N);
    return s;
}

// ------------------------------------------------------------------ light in the player's hand (s-0537)
// Evaluated directly for every texel that is looked at and never cached: it moves with the camera, a cached value would trail behind. The one shadow ray starts at
// the TEXEL CENTRE, so shadow edges run along the texel grid and there is no noise. Returns irradiance / PI (cosine included), L = direction towards the light.
// One point lamp. `skip` >= 0: how far short of the lamp the shadow ray stops (a dropped item must not shadow its own light).
// `skip` < 0 (s-0705): the lamp is the fluid inside a tank, -skip = width + 8 * height of the tank in blocks. The shadow ray stops where it
// reaches the fluid box, so it has to cross the tank's real wall: opaque texels block it, window texels let it out.
vec3 pointLamp(vec3 lp, float reach, vec3 col, float skip, vec3 P, vec3 N, vec3 Ng, out vec3 L) {
    L = vec3(0.0, 1.0, 0.0);
    if (reach <= 0.0) return vec3(0.0);
    vec3 v = lp - P;
    float d2 = dot(v, v), r2 = reach * reach;
    if (d2 >= r2) return vec3(0.0);
    float d = sqrt(max(d2, 1e-6));
    L = v / d;
    float c = dot(N, L);
    if (c <= 0.0 || dot(Ng, L) <= 0.0) return vec3(0.0);
    float w = 1.0 - d2 / r2;
    vec3 e = col * (c * w * w / (d2 + 1.2));             // softened near the lamp: a wall at arm's length must not burn out
    if (max(e.r, max(e.g, e.b)) < 2e-4) return vec3(0.0);
    float tmax = d - skip;
    if (skip < 0.0) {
        float wd = mod(-skip, 8.0), ht = floor(-skip / 8.0);
        // the box must CONTAIN the fluid (Create insets it 0.0703) and stay inside the 1/16 walls; floor and lid are a quarter block deep
        vec3 hb = vec3(0.5 * wd - 0.067, 0.5 * ht - 0.24, 0.5 * wd - 0.067);
        vec3 O = P + Ng * 0.003;
        vec3 iv = 1.0 / mix(L, vec3(1e-6), lessThan(abs(L), vec3(1e-6)));
        vec3 a = (lp - hb - O) * iv, b = (lp + hb - O) * iv, lo = min(a, b);
        tmax = max(lo.x, max(lo.y, lo.z));              // entry into the fluid box; <= 0 = already inside
    }
    if (tmax > 0.02 && occluded(P + Ng * 0.003, L, tmax)) return vec3(0.0);
    return e;
}

// hand light plus glowing dropped items (s-0666); L = direction of the hand lamp, or of the last item lamp that reaches the point
vec3 heldLight(vec3 P, vec3 N, vec3 Ng, out vec3 L) {
    vec3 sum = pointLamp(hl0.xyz, hl0.w, hl1.rgb, 0.1, P, N, Ng, L);
    for (int i = 0; i < int(il.x); i++) {
        vec3 Li;
        vec3 e = pointLamp(ilP[i].xyz, ilP[i].w, ilC[i].rgb, ilC[i].w < 0.0 ? ilC[i].w : max(ilC[i].w, 0.3), P, N, Ng, Li);
        if (e.r + e.g + e.b > 0.0) { if (sum.r + sum.g + sum.b <= 0.0) L = Li; sum += e; }
    }
    return sum;
}

// Radiance leaving a secondary-ray hit: texel cache for blocks, direct lighting for entities.
// `o` is the ray origin (camera-relative), used to place entity shadow rays.
vec3 radianceAt(Hit h, vec3 dir, vec3 o) {
    if ((h.info & INFO_ENTITY) != 0u) {
        uint r = pcg(floatBitsToUint(h.t) ^ (u0.x * 0x9E3779B9u));
        return entityBounce(h, o + dir * h.t, r);
    }
    uint hk;
    vec3 hp = snapTexel(h, hk);
    vec3 alb;
    float em;
    surfaceOf(h, alb, em);
    vec4 rad;
    vec3 Eh;
    float vis;
    if (cacheLookup(hk, rad)) {
        Eh = rad.rgb;
        vis = rad.w;
    } else if (cellsOn()) {
        uint r = pcg(hk ^ (u0.x * 0x9E3779B9u));
        vec4 c = cellLight(h, hp, r);                    // s-0534: real light for surfaces the camera never saw (behind the player, around corners)
        Eh = c.rgb;
        vis = c.w;
    } else {
        Eh = skyRadiance(vec3(0.0, 1.0, 0.0)) * 0.5;     // not traced yet: cheap ambient guess
        vis = 0.0;
    }
    vec3 sun = sunLit(hp, h.n, vis, h.s);
    vec3 Lh;
    return alb * (Eh + sun + heldLight(hp, h.n, h.n, Lh) + em * f0.y);
}


// ------------------------------------------------------------------ texel light reservoirs (spatial + temporal reuse of light samples)
// ReSTIR-DI style resampling of the light sample used at the texel centre in pass_trace (docs/SAMPLER_RESEARCH.md, section 6).
// Every cache slot owns one reservoir (32 B, buffer RsvBuf): the light point y chosen the last time the texel was traced, stored as an OFFSET from the
// texel centre (independent of the camera origin), its radiance, the light normal, the unbiased contribution weight W and the confidence M.
//   word a: offset xyz (float bits), Le as shared-exponent rgb9e5
//   word b: x = octahedral light normal (16 b) | M (8 b) << 16 | frame stamp (8 b) << 24;  y = W (float bits);  z = texel key;  w = hash of the other 7 words
// The hash rejects torn reads (a neighbour texel may be written while it is read) and zero-initialised memory; the key rejects a slot that was
// recycled for another texel; the stamp limits the age to RSV_MAX_AGE frames, so a vanished emitter can ghost for a few frames only.
// Reuse is a biased 1/M resampling (neighbours must be coplanar, within ~1 block, same normal), the target function is the UNSHADOWED
// contribution lum(Le) cos cosL / d^2; visibility is always a fresh shadow ray towards the finally selected point.
const uint RSV_CAND = 4u;           // fresh candidates (CDF + area sampling, no ray) per path
const float RSV_MCAP = 12.0;        // confidence cap of a stored reservoir (candidates it counts for)
const uint RSV_MAX_AGE = 6u;        // frames
struct Rsv { vec3 q; vec3 Le; vec3 nL; float W; float M; };   // q = offset (as stored) or camera-relative light point (after the caller added the texel centre)
Rsv g_rin[3];                       // reuse inputs of the current texel (own history + spatial neighbours), q already camera relative
int g_nin = 0;

uint packRGB9E5(vec3 c) {
    c = clamp(c, vec3(0.0), vec3(65408.0));
    float m = max(c.r, max(c.g, c.b));
    if (m < 1e-12) return 0u;
    int ex = clamp(int(floor(log2(m))) + 16, 0, 31);
    float den = exp2(float(ex - 24));
    uvec3 q = uvec3(min(floor(c / den + 0.5), vec3(511.0)));
    return q.r | (q.g << 9) | (q.b << 18) | (uint(ex) << 27);
}
vec3 unpackRGB9E5(uint v) {
    float s = exp2(float(int(v >> 27) - 24));
    return vec3(float(v & 511u), float((v >> 9) & 511u), float((v >> 18) & 511u)) * s;
}
uint octEnc16(vec3 n) { uint c = octEncode24(n); return ((c & 4095u) >> 4) | ((((c >> 12) & 4095u) >> 4) << 8); }
vec3 octDec16(uint b) { return octDecode24((((b & 255u) << 4) | 8u) | ((((b >> 8) & 255u) << 4 | 8u) << 12)); }
uint rsvHash(uvec4 a, uvec4 b) { return pcg(a.x ^ pcg(a.y ^ pcg(a.z ^ pcg(a.w ^ pcg(b.x ^ pcg(b.y ^ pcg(b.z ^ 0x5bd1e995u))))))); }

// Loads the reservoir of a cache slot; r.q is the stored OFFSET from the texel centre (caller adds the centre).
bool rsvLoad(uint slot, uint key, out Rsv r) {
    r.q = vec3(0.0); r.Le = vec3(0.0); r.nL = vec3(0.0, 1.0, 0.0); r.W = 0.0; r.M = 0.0;
    uvec4 a = rsv[2u * slot];
    uvec4 b = rsv[2u * slot + 1u];
    if (b.z != key || b.w != rsvHash(a, b)) return false;
    uint m = (b.x >> 16) & 255u;
    uint age = ((u0.x & 255u) - (b.x >> 24)) & 255u;
    if (m == 0u || age > RSV_MAX_AGE) return false;
    r.q = uintBitsToFloat(a.xyz);
    r.Le = unpackRGB9E5(a.w);
    r.nL = octDec16(b.x & 0xFFFFu);
    r.W = uintBitsToFloat(b.y);
    r.M = float(m);
    return r.W > 0.0 && r.W < 1e9 && all(lessThan(abs(r.q), vec3(1e5)));
}

void rsvStore(uint slot, uint key, vec3 P, Rsv r) {
    uvec4 a = uvec4(0u), b = uvec4(0u);
    if (r.M > 0.0 && r.W > 0.0 && r.W < 1e9) {
        vec3 o = r.q - P;
        a = uvec4(floatBitsToUint(o.x), floatBitsToUint(o.y), floatBitsToUint(o.z), packRGB9E5(r.Le));
        b.x = octEnc16(r.nL) | (min(uint(r.M + 0.5), 255u) << 16) | ((u0.x & 255u) << 24);
        b.y = floatBitsToUint(r.W);
        b.z = key;
        b.w = rsvHash(a, b);
    }
    rsv[2u * slot] = a;
    rsv[2u * slot + 1u] = b;
}

// Same selection as sampleLight(), but returns the point, the light normal and the AREA density of the whole procedure.
bool sampleLightArea(inout uint rng, out vec3 q, out vec3 nL, out vec3 Le, out float pdfA) {
    q = vec3(0.0); nL = vec3(0.0, 1.0, 0.0); Le = vec3(0.0); pdfA = 1.0;
    uint n = lhead.x;
    if (n == 0u) return false;
    float u = rnd(rng);
    uint lo = 0u, hi = n - 1u;
    while (lo < hi) {
        uint mid = (lo + hi) >> 1u;
        if (uintBitsToFloat(lt[5u * mid].w) >= u) hi = mid; else lo = mid + 1u;
    }
    uint i = lo;
    float pSel = uintBitsToFloat(lt[5u * i].w) - (i > 0u ? uintBitsToFloat(lt[5u * (i - 1u)].w) : 0.0);
    if (pSel <= 0.0) return false;
    vec4 a = uintBitsToFloat(lt[5u * i]), b = uintBitsToFloat(lt[5u * i + 1u]), c = uintBitsToFloat(lt[5u * i + 2u]);
    vec4 uvA = uintBitsToFloat(lt[5u * i + 3u]), uvB = uintBitsToFloat(lt[5u * i + 4u]);
    uint tintBits = lt[5u * i + 1u].w, infoBits = lt[5u * i + 2u].w;
    float r1 = rnd(rng), r2 = rnd(rng);
    float su = sqrt(r1), bu = 1.0 - su, bv = r2 * su;
    q = a.xyz + b.xyz * bu + c.xyz * bv;
    vec3 cn = cross(b.xyz, c.xyz);
    float cl = length(cn);
    if (cl < 1e-9) return false;
    nL = cn / cl;
    pdfA = pSel / (0.5 * cl);
    vec2 uv = uvA.xy * (1.0 - bu - bv) + uvA.zw * bu + uvB.xy * bv;
    bool opaque;
    Le = emittedRadiance(infoBits, tintBits, uv, opaque);
    return opaque;
}

// RIS target function: unshadowed contribution of a light point to the receiver (P, N).
float rsvTarget(vec3 P, vec3 N, vec3 q, vec3 nL, vec3 Le) {
    vec3 d = q - P;
    float d2 = dot(d, d);
    if (d2 < 1e-5) return 0.0;
    vec3 wi = d * inversesqrt(d2);
    float cosV = dot(N, wi);
    if (cosV <= 0.0) return 0.0;
    float cosL = abs(dot(nL, wi));
    if (cosL < 1e-3) return 0.0;
    return max(dot(Le, vec3(0.3, 0.5, 0.2)), 1e-5) * cosV * cosL / d2;
}

// Light sample for one path at the texel centre: RSV_CAND fresh candidates + the reuse inputs g_rin[0..g_nin) are resampled by the target function,
// one shadow ray is traced towards the winner. Same units as lightNEE() but WITHOUT the MIS weight (the caller gives cosine-sampled emitter hits
// weight 0 at the texel vertex). `sel` is the reservoir to remember (sel.M == 0: nothing).
vec3 rsvNEE(vec3 P, vec3 N, inout uint rng, out Rsv sel) {
    sel.q = P; sel.Le = vec3(0.0); sel.nL = vec3(0.0, 1.0, 0.0); sel.W = 0.0; sel.M = 0.0;
    float wsum = 0.0, selT = 0.0, mTot = 0.0;
    for (uint i = 0u; i < RSV_CAND; i++) {
        vec3 q, nL, Le;
        float pdfA;
        mTot += 1.0;
        if (!sampleLightArea(rng, q, nL, Le, pdfA)) continue;
        float t = rsvTarget(P, N, q, nL, Le);
        if (t <= 0.0) continue;
        float w = t / pdfA;
        wsum += w;
        if (rnd(rng) * wsum < w) { sel.q = q; sel.Le = Le; sel.nL = nL; selT = t; }
    }
    for (int j = 0; j < g_nin; j++) {
        mTot += g_rin[j].M;
        float t = rsvTarget(P, N, g_rin[j].q, g_rin[j].nL, g_rin[j].Le);
        if (t <= 0.0) continue;
        float w = t * g_rin[j].W * g_rin[j].M;
        wsum += w;
        if (rnd(rng) * wsum < w) { sel.q = g_rin[j].q; sel.Le = g_rin[j].Le; sel.nL = g_rin[j].nL; selT = t; }
    }
    if (!(wsum > 0.0) || !(selT > 0.0)) return vec3(0.0);
    sel.W = wsum / (mTot * selT);
    sel.M = min(mTot, RSV_MCAP);
    vec3 o = P + N * 0.002;
    vec3 d = sel.q - o;
    float d2 = dot(d, d);
    if (d2 < 1e-5) return vec3(0.0);
    float dist = sqrt(d2);
    vec3 wi = d / dist;
    float cosV = dot(N, wi);
    float cosL = abs(dot(sel.nL, wi));
    if (cosV <= 0.0 || cosL < 1e-3) return vec3(0.0);
    float ppw;
    if (!ppVisible(o, wi, dist * 0.998 - 0.01, sel.q, rng, ppw)) return vec3(0.0);
    return sel.Le * (cosV * cosL / d2 * sel.W * ppw);
}

// ------------------------------------------------------------------ water medium (s-0367)
// Water is a participating medium: extinction sigma per block (from the biome water colour) and an in-scatter source equal to
// the radiance the medium tends to at equilibrium (skylight + sun through the Henyey-Greenstein phase function). The primary
// water ray and the submerged camera integrate this along the ray instead of applying one flat Beer-Lambert step.
struct Water { vec3 sigma; vec3 col; };

Water waterMedium(uint tint) {
    vec3 c = vec3(float((tint >> 16) & 255u), float((tint >> 8) & 255u), float(tint & 255u)) * (1.0 / 255.0);
    vec3 lin = pow(clamp(c, 0.0, 1.0), vec3(2.2));
    Water w;
    w.sigma = (vec3(1.0) - clamp(lin * 1.6, vec3(0.04), vec3(1.0))) * (0.55 * max(water1.x, 1e-3));
    w.col = lin;
    return w;
}

// Henyey-Greenstein phase, normalised over the sphere
float waterPhase(float cosT, float g) {
    float g2 = g * g;
    return (1.0 - g2) / (12.5663706 * pow(max(1.0 + g2 - 2.0 * g * cosT, 1e-4), 1.5));
}

// Source radiance the medium tends to: skylight that reaches the water + sunlight scattered into the view direction
vec3 waterSource(Water w, vec3 d, float sunVis) {
    vec3 amb = w.col * skyRadiance(vec3(0.0, 1.0, 0.0)) * (0.10 * water1.w);
    float ph = 12.5663706 * waterPhase(dot(d, lightDir.xyz), 0.6);
    vec3 sun = w.col * lightCol.rgb * (0.02 + 0.25 * ph) * sunVis;
    return amb + sun * water1.z;
}

// World-anchored sun visibility inside the water volume (s-0369). The old code shot a shadow ray from a few fixed fractions of
// every pixel ray: the sample points depended on the camera, so the shafts / shadows swam with the player. Now the visibility
// lives in a world cell cache (the FogBuf cells with a separate hash salt, cell = half a block near the camera, 1 and 2 blocks
// further out) and is read back with a trilinear filter, so it only depends on the world position.
uint wsHash(ivec3 c, uint L) {
    uint h = uint(c.x) * 0x8DA6B343u ^ uint(c.y) * 0xD8163841u ^ uint(c.z) * 0xCB1AB31Fu ^ (L + 0x57A7E00u) * 0x9E3779B9u;
    h ^= h >> 15; h *= 0x2C1B3C6Du; h ^= h >> 12; h *= 0x297A2D39u; h ^= h >> 15;
    return h;
}

float waterSunCached(vec3 p, inout uint rng) {
    float t = length(p);
    int L = t < 16.0 ? -1 : (t < 48.0 ? 0 : 1);
    uint Lu = uint(L + 1);
    ivec3 camI = ivec3(int(u2.z), int(f3.w), int(u2.w));
    ivec3 cb;
    vec3 loc;
    float invS;
    if (L < 0) { cb = camI << 1; loc = f3.xyz + p; invS = 2.0; }
    else { cb = camI >> L; loc = vec3(camI - (cb << L)) + f3.xyz + p; invS = 1.0 / float(1 << L); }
    vec3 u = loc * invS - 0.5;
    vec3 fl = floor(u);
    vec3 fr = u - fl;
    ivec3 i0 = cb + ivec3(fl);
    ivec3 nc = i0 + ivec3(step(vec3(0.5), fr));       // the cell the point is inside of
    uint nh = wsHash(nc, Lu);
    uint ni = nh & FOG_MASK, nk = nh | 1u;
    FogCell cur = fog[ni];
    bool valid = cur.key == nk && (u0.x - cur.stamp) < 400u;
    float cnt = valid ? cur.lt.w : 0.0;
    if (!valid || cnt < 6.0 || (u0.x - cur.stamp) >= 8u || rnd(rng) < 0.03) {
        vec3 q = p;
        if (L < 0) q = (vec3(nc - cb) + 0.5) * 0.5 - f3.xyz;       // half block cells lie inside ONE block: test its centre (deterministic, no flicker)
        float sv = occluded(q, lightDir.xyz, 96.0) ? 0.0 : 1.0;
        float a = valid ? (L < 0 ? 0.5 : max(1.0 / (cnt + 1.0), 1.0 / 16.0)) : 1.0;
        FogCell n;
        n.key = nk;
        n.stamp = u0.x;
        n.open = 0.0;
        n.sun = valid ? mix(cur.sun, sv, a) : sv;
        n.lt = vec4(0.0, 0.0, 0.0, min(cnt + 1.0, 40.0));
        fog[ni] = n;
        cur = n;
    }
    if (t >= 24.0) return cur.sun;
    float wsum = 0.0, sA = 0.0;
    for (int k = 0; k < 8; k++) {
        ivec3 o = ivec3(k & 1, (k >> 1) & 1, (k >> 2) & 1);
        float w = ((o.x != 0) ? fr.x : 1.0 - fr.x) * ((o.y != 0) ? fr.y : 1.0 - fr.y) * ((o.z != 0) ? fr.z : 1.0 - fr.z);
        if (w < 1e-3) continue;
        ivec3 cc = i0 + o;
        uint ch = wsHash(cc, Lu);
        FogCell fc = fog[ch & FOG_MASK];
        if (fc.key != (ch | 1u) || (u0.x - fc.stamp) >= 400u) continue;
        wsum += w; sA += w * fc.sun;
    }
    return wsum > 1e-4 ? sA / wsum : cur.sun;
}

// Integrates the medium along [0, len] starting inside the water; `behind` is the radiance at the far end of the segment.
// Per step analytic for a constant source (S * (1 - exp(-sigma*dt))). With sun samples enabled (water0.w > 0) the step count is
// raised to about one step per two blocks (max 24) and every step reads the world-anchored sun visibility (waterSunCached).
vec3 waterTrace(vec3 o, vec3 d, float len, vec3 behind, Water w, inout uint rng, out float trans) {
    int steps = int(water0.x + 0.5);
    if (len <= 0.0) { trans = 1.0; return behind; }
    if (steps <= 0) {                                  // one analytic step over the whole segment (the old Beer-Lambert look)
        vec3 t1 = exp(-w.sigma * len);
        trans = dot(t1, vec3(0.3333333));
        return waterSource(w, d, 1.0) * (vec3(1.0) - t1) + behind * t1;
    }
    bool sunOn = water0.w > 0.5 && max(lightCol.r, max(lightCol.g, lightCol.b)) > 0.002 && dot(lightDir.xyz, lightDir.xyz) > 0.5;
    if (sunOn) steps = max(steps, min(24, int(ceil(len * 0.5))));
    float dt = len / float(steps);
    vec3 T = vec3(1.0);
    vec3 acc = vec3(0.0);
    vec3 tr = exp(-w.sigma * dt);
    for (int i = 0; i < steps; i++) {
        float sunVis = 1.0;
        if (sunOn) sunVis = waterSunCached(o + d * (len * ((float(i) + 0.5) / float(steps))), rng);
        vec3 s = waterSource(w, d, sunVis);
        acc += T * s * (vec3(1.0) - tr);
        T *= tr;
    }
    trans = dot(T, vec3(0.3333333));
    return acc + behind * T;
}

// ------------------------------------------------------------------ s-0374: spectral path tracing (u2.x bit 6 = 64, config render.spectral)
// The scene stays authored in RGB (textures, sun, sky, lights, the RGB world cache). In spectral mode every GI path of pass_trace carries
// FOUR wavelengths (hero-wavelength sampling: one random offset, the other three equally spaced 80 nm apart, so each is uniform on
// 380..700 nm). Every RGB reflectance / emission met on the path is lifted to a spectrum at those 4 wavelengths, the throughput is a
// per-wavelength product (so colour bleeding multiplies SPECTRA, not RGB triples), and the path's radiance is projected back to linear
// sRGB with the colour matching functions before it enters the cache. Consequences: multi-bounce colours differ from the RGB product
// (saturated surfaces stay more saturated, mixed bounces get the right metameric behaviour), grey stays exactly grey, one bounce of
// any colour reproduces the RGB result (round-trip error below 2 % on the 7 basis colours, see docs/SPECTRAL.md).
//   rgbToSpec: Smits-style decomposition  c = lo*white + (mid-lo)*secondary + (hi-mid)*primary  with seven smooth non-negative basis
//   spectra (white, cyan, magenta, yellow, red, green, blue) sampled every 20 nm (17 knots, linear interpolation), fitted offline so
//   that the integral against the sRGB-matched CMFs returns the basis colour. The decomposition is linear, so it is also used for
//   unbounded emission (sky, sun, lamps).
//   specToRGB: Wyman-Sloan-Shirley multi-lobe CIE 1931 fit -> XYZ -> linear sRGB, divided per channel by its integral over 380..700 nm
//   so that a flat spectrum of 1 maps to RGB (1,1,1) (equal-energy white == RGB white, like the RGB renderer).
const float SPEC_LMIN = 380.0, SPEC_RANGE = 320.0, SPEC_STEP = 20.0;
const float SPEC_BASIS[7 * 17] = float[7 * 17](
    1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000,
    0.7292, 0.8120, 0.8952, 0.9694, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 0.7299, 0.1593, 0.0000, 0.0000, 0.0000, 0.0000, 0.0000,
    1.0000, 1.0000, 1.0000, 1.0000, 1.0000, 0.6908, 0.2128, 0.0000, 0.0000, 0.0000, 0.3451, 0.8074, 1.0000, 1.0000, 1.0000, 0.9829, 0.9470,
    0.0923, 0.0366, 0.0000, 0.0000, 0.0751, 0.3365, 0.6803, 0.9338, 1.0000, 1.0000, 1.0000, 1.0000, 0.9995, 0.9647, 0.9001, 0.8184, 0.7319,
    0.2708, 0.1880, 0.1048, 0.0306, 0.0000, 0.0000, 0.0000, 0.0000, 0.0000, 0.0000, 0.2701, 0.8407, 1.0000, 1.0000, 1.0000, 1.0000, 1.0000,
    0.0000, 0.0000, 0.0000, 0.0000, 0.0000, 0.3092, 0.7872, 1.0000, 1.0000, 1.0000, 0.6549, 0.1926, 0.0000, 0.0000, 0.0000, 0.0171, 0.0530,
    0.9077, 0.9634, 1.0000, 1.0000, 0.9249, 0.6635, 0.3197, 0.0662, 0.0000, 0.0000, 0.0000, 0.0000, 0.0005, 0.0353, 0.0999, 0.1816, 0.2681
);
vec4 g_lam = vec4(450.0, 530.0, 610.0, 690.0);   // wavelengths (nm) of the current path

float specKnot(int k, float l) {
    float x = clamp((l - SPEC_LMIN) / SPEC_STEP, 0.0, 15.999);
    int i = int(x);
    return mix(SPEC_BASIS[k * 17 + i], SPEC_BASIS[k * 17 + i + 1], x - float(i));
}
vec4 specKnot4(int k, vec4 l) { return vec4(specKnot(k, l.x), specKnot(k, l.y), specKnot(k, l.z), specKnot(k, l.w)); }

vec4 rgbToSpec(vec3 c, vec4 lam) {
    c = max(c, vec3(0.0));
    int il = (c.r <= c.g && c.r <= c.b) ? 0 : (c.g <= c.b ? 1 : 2);
    int ih = (c.r >= c.g && c.r >= c.b) ? 0 : (c.g >= c.b ? 1 : 2);
    if (ih == il) ih = (il + 1) % 3;
    float lo = c[il], hi = c[ih];
    float mid = c.r + c.g + c.b - lo - hi;
    vec4 s = vec4(lo);
    if (mid > lo) s += (mid - lo) * specKnot4(1 + il, lam);
    if (hi > mid) s += (hi - mid) * specKnot4(4 + ih, lam);
    return s;
}
vec4 sp(vec3 c) { return rgbToSpec(c, g_lam); }

float specLobe(float l, float mu, float s1, float s2) {
    float t = (l - mu) / (l < mu ? s1 : s2);
    return exp(-0.5 * t * t);
}
vec3 specCmfRGB(float l) {
    float x = 1.056 * specLobe(l, 599.8, 37.9, 31.0) + 0.362 * specLobe(l, 442.0, 16.0, 26.7) - 0.065 * specLobe(l, 501.1, 20.4, 26.2);
    float y = 0.821 * specLobe(l, 568.8, 46.9, 40.5) + 0.286 * specLobe(l, 530.9, 16.3, 31.1);
    float z = 1.217 * specLobe(l, 437.0, 11.8, 36.0) + 0.681 * specLobe(l, 459.0, 26.0, 13.8);
    vec3 c = vec3(3.2406 * x - 1.5372 * y - 0.4986 * z, -0.9689 * x + 1.8758 * y + 0.0415 * z, 0.0557 * x - 0.2040 * y + 1.0570 * z);
    return c / vec3(128.2761, 101.5039, 97.0570);
}
// Monte Carlo estimate of the RGB of a spectrum from its 4 equally spaced (uniformly distributed) wavelength samples.
vec3 specToRGB(vec4 L, vec4 lam) {
    vec3 c = specCmfRGB(lam.x) * L.x + specCmfRGB(lam.y) * L.y + specCmfRGB(lam.z) * L.z + specCmfRGB(lam.w) * L.w;
    return max(c * (SPEC_RANGE * 0.25), vec3(0.0));
}
vec4 specWavelengths(inout uint rng) {
    return vec4(SPEC_LMIN) + SPEC_RANGE * fract(vec4(rnd(rng)) + vec4(0.0, 0.25, 0.5, 0.75));
}

// ------------------------------------------------------------------ packed G-buffer access (s-0534, see PixP)
Pix loadPix(uint i) {
    PixP q = pix[i];
    Pix g;
    g.pos = q.pos;
    g.k = q.k;
    g.nrm = vec4(octDec32(q.nrm), 0.0);
    if ((q.k.z & 4u) != 0u) g.alb = vec4(unpackRGB9E5(q.alb), 0.0);                 // directly lit entity: final HDR colour
    else { g.alb = unpackUnorm4x8(q.alb); g.alb.rgb *= g.alb.rgb; }
    vec2 e = (vec2(float(q.sn & 4095u), float((q.sn >> 12) & 4095u)) - 2047.0) / 2047.0;
    g.sn = vec4(octD(e), float(q.sn >> 24) * (1.0 / 255.0));
    g.sp = unpackUnorm4x8(q.sp);
    g.sp.w *= g.sp.w;
    return g;
}
void storePix(uint i, Pix g) {
    PixP q;
    q.pos = g.pos;
    q.k = g.k;
    q.nrm = octEnc32(g.nrm.xyz);
    q.alb = (g.k.z & 4u) != 0u ? packRGB9E5(g.alb.rgb) : packUnorm4x8(vec4(sqrt(clamp(g.alb.rgb, 0.0, 1.0)), g.alb.a));
    uvec2 o = uvec2(clamp(octE(g.sn.xyz), -1.0, 1.0) * 2047.0 + 2047.5);
    q.sn = o.x | (o.y << 12) | (uint(clamp(g.sn.w, 0.0, 1.0) * 255.0 + 0.5) << 24);
    q.sp = packUnorm4x8(vec4(clamp(g.sp.rgb, 0.0, 1.0), sqrt(clamp(g.sp.w, 0.0, 1.0))));
    pix[i] = q;
}

// ------------------------------------------------------------------ the one reflection model (s-0641, group request)
// Metal, polished blocks, rain puddles, glass, ice, water and the distant LOD water / ice all mirror through these two functions.
// What differs per material is only its Fresnel term (F0 for opaque, index of refraction for dielectrics) and the user's strength sliders.
const float MIRROR_MAX = 24.0;

// Mirror direction of view vector V (towards the eye) on shading normal N: one roughness cone, never below the geometric normal Ng.
vec3 mirrorDir(vec3 V, vec3 N, vec3 Ng, float rough, inout uint rng) {
    vec3 R = reflect(-V, N);
    if (rough > 0.004) R = normalize(mix(R, cosSample(R, rng), min(rough * 1.6, 0.85)));
    float below = dot(R, Ng) - 0.02;
    if (below < 0.0) R = normalize(R - Ng * below);
    return R;
}

// What any mirror sees along R. sunDisc: false for surfaces that add an analytic sun highlight (GGX), so the sun is not counted twice.
vec3 mirrorRadiance(vec3 o, vec3 R, float range, bool sunDisc) {
    Hit h;
    bool solid = traceMirror(o, R, range, h);
    vec3 L;
    if (solid) L = radianceAt(h, R, o);
    else if (R.y < 0.0) L = skyViewSun(normalize(vec3(R.x, 0.03, R.z)), sunDisc) * 0.3;   // escaped downwards: dim horizon, not the planet
    else L = skyViewSun(R, sunDisc);
    Hit t;      // water, ice or stained glass in front of that (regular rays cannot see them)
    if ((u1.z & 40u) != 0u && traceTransl(o, R, solid ? h.t : range, true, t) && (t.info & INFO_CLEAR) == 0u) {
        if ((t.info & INFO_WATER) != 0u) {
            float c = clamp(abs(dot(t.n, R)), 0.0, 1.0);
            float F = 0.02 + 0.98 * pow(1.0 - c, 5.0);
            vec3 up = reflect(R, t.n);
            L = L * (vec3(0.75, 0.86, 0.90) * (1.0 - F)) + skyViewSun(normalize(vec3(up.x, max(up.y, 0.03), up.z)), sunDisc) * F;
        } else {
            vec4 tx = atlasTex(t.uv, t.anim, 0.0);
            vec3 tt = vec3(float((t.tint >> 16) & 255u), float((t.tint >> 8) & 255u), float(t.tint & 255u)) * (1.0 / 255.0);
            vec3 alb = pow(clamp(tx.rgb * tt, 0.0, 1.0), vec3(2.2));
            vec3 up = skyRadiance(vec3(0.0, 1.0, 0.0));
            float sunSide = max(dot(t.n, lightDir.xyz), 0.0);
            vec3 body = mix(vec3(1.0), alb, 0.55) * (up * 0.55 + lightCol.rgb * (0.25 * sunSide + 0.05)) * (0.6 + 0.4 * t.n.y);
            L = mix(L, body, solid ? clamp(tx.a, 0.0, 1.0) : 1.0);
        }
    }
    return min(L, vec3(MIRROR_MAX));
}

// ------------------------------------------------------------------ translucent texels (modpack issue #1)
// What a water or glass TEXEL shows of the world (its mirror ray; for refracting water everything behind the surface) starts at the texel centre with the
// texel's view vector, so it is the same for every pixel of the texel. It is computed once per texel, by its own pass: pass_translist picks one pixel for
// every visible texel that is due, pass_transl (pass_resolve.comp with -DTRANSL_PASS) traces those densely packed pixels and writes the table, and
// pass_resolve only reads it. A texel is re-traced every TEX_PERIOD frames (phases spread by key); one that shows a mob is re-traced every frame.
// Slot = (claim: frame | key bits, check, rg, b | write stamp), four ways per set (two ways left a few percent of the visible texels fighting for slots, and one
// uncached pixel makes its whole subgroup pay for the trace). The check word binds key and value: a collision falls back to tracing.
const uint TEX_SETS = 1u << 20, TEX_WAYS = 4u, TEX_PERIOD = 4u, TEX_LIST_CAP = 1u << 22;
const uint TEX_VOLATILE = 0x8000u;                 // sign bit of b (never negative): valid for this frame only
layout(set = 0, binding = 19, std430) coherent buffer TexBuf { uvec4 thdr; uvec4 tslot[1u << 22]; uint tlist[]; };   // thdr: groups, 1, 1, count
uint tMirrorKey(uint key) { return pcg(key ^ 0x6D2B79F5u); }
uint tBehindKey(uint key) { return pcg(key ^ 0x2C9277B5u); }
uint tCheck(uint k, uvec2 v) { return k ^ pcg(v.x ^ pcg(v.y)); }
// found: s = the slot that holds k. Otherwise s = the way written longer ago, the one to take over.
bool tFind(uint k, uint now, out uvec2 val, out uint age, out uint s) {
    uint a = (k & (TEX_SETS - 1u)) * TEX_WAYS;
    uint oldest = 0u;
    s = a;
    for (uint i = 0u; i < TEX_WAYS; i++) {
        uint chk = tslot[a + i].y;
        uvec2 v = tslot[a + i].zw;
        uint g = (now - (v.y >> 16)) & 0xFFFFu;
        if (chk == tCheck(k, v)) { s = a + i; val = v; age = g; return true; }
        if (g > oldest) { oldest = g; s = a + i; }
    }
    val = uvec2(0u);
    age = 0xFFFFu;
    return false;
}
bool tRead(uint k, out vec3 val) {
    uvec2 v;
    uint age, s;
    bool found = tFind(k, u0.x, v, age, s);
    val = vec3(unpackHalf2x16(v.x), unpackHalf2x16(v.y & 0x7FFFu).x);
    return found && age <= 2u * TEX_PERIOD && ((v.y & TEX_VOLATILE) == 0u || age == 0u);
}
void tWrite(uint k, vec3 val, bool isVolatile) {
    uvec2 old;
    uint age, s;
    tFind(k, u0.x, old, age, s);
    val = clamp(val, vec3(0.0), vec3(6.0e4));
    uvec2 v = uvec2(packHalf2x16(val.rg), (packHalf2x16(vec2(val.b, 0.0)) & 0x7FFFu) | (isVolatile ? TEX_VOLATILE : 0u) | (u0.x << 16));
    tslot[s].zw = v;
    tslot[s].y = tCheck(k, v);
}
// Lists `entry` (pixel | translucent surface number << 24) for pass_transl when the texel of k is missing or due: one claim per slot and frame.
void tRequest(uint k, uint entry) {
    uint now = u0.x, age, s;
    uvec2 v;
    bool found = tFind(k, now, v, age, s);
    if (found && (v.y & TEX_VOLATILE) == 0u && age <= TEX_PERIOD && ((k >> 20) + now) % TEX_PERIOD != 0u) return;
    uint claim = (now << 16) | (k >> 16);
    if ((atomicExchange(tslot[s].x, claim) >> 16) == (now & 0xFFFFu)) return;
    uint n = atomicAdd(thdr.w, 1u);
    if (n >= TEX_LIST_CAP) return;
    tlist[n] = entry;
    atomicMax(thdr.x, n / 64u + 1u);
}
vec3 g_missCap = vec3(1.0e4);  // resolve pass: brightest a not-yet-traced mirror may look (local light proxy, so caves do not flash)
uint g_texEntry = 0u;      // set by the resolve pass for panes BEHIND the first one; pass_translist only finds the first
// `share` = this ray is the same for every pixel of the texel. One mirrorRadiance call site on purpose: a second inlined copy of the
// ray queries at each caller made the resolve pass about 4x slower.
vec3 mirrorShared(bool share, uint key, vec3 o, vec3 R, float range, bool sunDisc) {
    share = share && (u2.x & 32768u) != 0u;
    uint k = tMirrorKey(key);
#ifndef TRANSL_PASS
    if (share) {
        vec3 old;
        bool ok = tRead(k, old);
        if (g_texEntry >= (1u << 24)) tRequest(k, g_texEntry);      // filled for the next frame
        if (ok || old != vec3(0.0)) return old;                     // stale beats a guess
    }
    // No mirror trace in this pass, on purpose: merely inlining these ray queries here made glass cost ~1.7x (s-0661 A/B), even for
    // pixels that never took the branch. pass_transl computes the value; until then (normally one frame) show a dim sky.
    return min(skyView(R), g_missCap);
#else
    vec3 L = mirrorRadiance(o, R, range, sunDisc);
    if (share) tWrite(k, L, false);
    return L;
#endif
}
