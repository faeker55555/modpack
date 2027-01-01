// travcost: BVH box tests, triangle tests and alpha candidates per ray type for a TexelRT scene dump (RtRenderer.dumpScene).
// The RTX driver's acceleration structure is opaque (ray query exposes no traversal counters), so this builds its OWN two-level
// binned-SAH BVH (one BLAS per section, like the renderer) over the same triangles. Use it for relative hot spots only.
//   travcost scene.bin outDir [divisor=2]
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <set>
#include <string>
#include <thread>
#include <vector>

struct V { float x, y, z; };
static V operator+(V a, V b) { return {a.x + b.x, a.y + b.y, a.z + b.z}; }
static V operator-(V a, V b) { return {a.x - b.x, a.y - b.y, a.z - b.z}; }
static V operator*(V a, float s) { return {a.x * s, a.y * s, a.z * s}; }
static float dot(V a, V b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
static V cross(V a, V b) { return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x}; }
static V norm(V a) { return a * (1.f / std::sqrt(std::max(dot(a, a), 1e-30f))); }
static float ax(V a, int i) { return i == 0 ? a.x : i == 1 ? a.y : a.z; }

struct Box {
    V lo{1e30f, 1e30f, 1e30f}, hi{-1e30f, -1e30f, -1e30f};
    void add(V p) { lo = {std::min(lo.x, p.x), std::min(lo.y, p.y), std::min(lo.z, p.z)}; hi = {std::max(hi.x, p.x), std::max(hi.y, p.y), std::max(hi.z, p.z)}; }
    void add(const Box &b) { add(b.lo); add(b.hi); }
    float area() const { V d = hi - lo; return d.x < 0 ? 0 : d.x * d.y + d.y * d.z + d.z * d.x; }
};
struct Vert { float x, y, z, u, v; uint32_t tint, info, pad; };
struct Tri { V a, e1, e2; float u[3], v[3]; uint32_t info; bool cutout; };
struct Node { Box box; int first, count, left; };    // leaf when count > 0, else children left, left+1

struct Bvh {
    std::vector<Node> n;
    std::vector<int> idx;
    void build(const std::vector<Box> &b, int leaf) {
        idx.resize(b.size());
        for (size_t i = 0; i < b.size(); i++) idx[i] = (int)i;
        n.clear();
        n.push_back({});
        split(b, 0, 0, (int)b.size(), leaf);
    }
    void split(const std::vector<Box> &b, int me, int first, int count, int leaf) {
        Box box, cb;
        for (int i = first; i < first + count; i++) { box.add(b[idx[i]]); cb.add((b[idx[i]].lo + b[idx[i]].hi) * .5f); }
        n[me] = {box, first, count, -1};
        if (count <= leaf) return;
        V ext = cb.hi - cb.lo;
        int axis = ext.x > ext.y ? (ext.x > ext.z ? 0 : 2) : (ext.y > ext.z ? 1 : 2);
        int mid = first + count / 2;
        float lo = ax(cb.lo, axis), w = ax(ext, axis);
        if (w > 1e-6f) {
            Box bb[16]; int bc[16] = {0};
            auto bin = [&](int i) { return std::min(15, (int)((ax((b[i].lo + b[i].hi) * .5f, axis) - lo) / w * 16)); };
            for (int i = first; i < first + count; i++) { int k = bin(idx[i]); bb[k].add(b[idx[i]]); bc[k]++; }
            float best = 1e30f; int cut = -1;
            for (int s = 1; s < 16; s++) {
                Box l, r; int nl = 0, nr = 0;
                for (int k = 0; k < s; k++) if (bc[k]) { l.add(bb[k]); nl += bc[k]; }
                for (int k = s; k < 16; k++) if (bc[k]) { r.add(bb[k]); nr += bc[k]; }
                if (!nl || !nr) continue;
                float cost = l.area() * nl + r.area() * nr;
                if (cost < best) { best = cost; cut = s; }
            }
            if (cut >= 0) {
                auto it = std::partition(idx.begin() + first, idx.begin() + first + count, [&](int i) { return bin(i) < cut; });
                mid = (int)(it - idx.begin());
            }
        }
        int l = (int)n.size();
        n.push_back({}); n.push_back({});
        n[me].left = l; n[me].count = 0;
        split(b, l, first, mid - first, leaf);
        split(b, l + 1, mid, first + count - mid, leaf);
    }
};
struct Blas { std::vector<Tri> tri; Bvh bvh; };

static std::vector<Blas> blas;
static Bvh tlas;
static std::vector<uint8_t> atlas;
static int atlasW, atlasH;
static float uvScale;

struct Count { uint32_t box = 0, tri = 0, cand = 0; };
struct Hit { float t; const Tri *tri = nullptr; };

static bool slab(const Box &b, V o, V inv, float tmax, float &tn) {
    float t0 = 0, t1 = tmax;
    for (int i = 0; i < 3; i++) {
        float a = (ax(b.lo, i) - ax(o, i)) * ax(inv, i), c = (ax(b.hi, i) - ax(o, i)) * ax(inv, i);
        t0 = std::max(t0, std::min(a, c)); t1 = std::min(t1, std::max(a, c));
    }
    tn = t0;
    return t0 <= t1;
}

static bool testTri(const Tri &t, V o, V d, Hit &h, Count &c) {
    c.tri++;
    V p = cross(d, t.e2);
    float det = dot(t.e1, p);
    if (std::fabs(det) < 1e-12f) return false;
    float f = 1.f / det;
    V s = o - t.a;
    float u = dot(s, p) * f;
    if (u < 0 || u > 1) return false;
    V q = cross(s, t.e1);
    float v = dot(d, q) * f;
    if (v < 0 || u + v > 1) return false;
    float tt = dot(t.e2, q) * f;
    if (tt <= 1e-4f || tt >= h.t) return false;
    if (t.cutout) {                                     // non-opaque geometry: one shader round trip per candidate
        c.cand++;
        if (t.info & 0x1200u) return false;             // water / translucent glass: solid rays do not see them
        float tu = t.u[0] * (1 - u - v) + t.u[1] * u + t.u[2] * v, tv = (t.v[0] * (1 - u - v) + t.v[1] * u + t.v[2] * v) * uvScale;
        int x = std::clamp((int)(tu * atlasW), 0, atlasW - 1), y = std::clamp((int)(tv * atlasH), 0, atlasH - 1);
        if ((t.info & 0x100u) && atlas[4 * (size_t)(y * atlasW + x) + 3] <= 25) return false;
    }
    h.t = tt; h.tri = &t;
    return true;
}

template <class Leaf> static bool walk(const Bvh &b, V o, V inv, const float &tmax, Count &c, bool rootTested, Leaf leaf) {
    int stack[128], sp = 0;
    float tn;
    if (!rootTested) { c.box++; if (!slab(b.n[0].box, o, inv, tmax, tn)) return false; }
    stack[sp++] = 0;
    while (sp) {
        const Node &nd = b.n[stack[--sp]];
        if (nd.count) { for (int i = nd.first; i < nd.first + nd.count; i++) if (leaf(b.idx[i])) return true; continue; }
        float t0, t1;
        c.box += 2;
        bool h0 = slab(b.n[nd.left].box, o, inv, tmax, t0), h1 = slab(b.n[nd.left + 1].box, o, inv, tmax, t1);
        if (h0 && h1) {
            int nearC = t0 <= t1 ? nd.left : nd.left + 1;
            stack[sp++] = nearC == nd.left ? nd.left + 1 : nd.left;
            stack[sp++] = nearC;
        } else if (h0) stack[sp++] = nd.left;
        else if (h1) stack[sp++] = nd.left + 1;
    }
    return false;
}

static Hit trace(V o, V d, float tmax, bool any, Count &c) {
    Hit h{tmax};
    V inv{1.f / (std::fabs(d.x) < 1e-9f ? 1e-9f : d.x), 1.f / (std::fabs(d.y) < 1e-9f ? 1e-9f : d.y), 1.f / (std::fabs(d.z) < 1e-9f ? 1e-9f : d.z)};
    walk(tlas, o, inv, h.t, c, false, [&](int s) {
        const Blas &bl = blas[s];
        return walk(bl.bvh, o, inv, h.t, c, true, [&](int i) { return testTri(bl.tri[i], o, d, h, c) && any; });
    });
    return h;
}

static uint32_t pcg(uint32_t v) { uint32_t s = v * 747796405u + 2891336453u; uint32_t w = ((s >> ((s >> 28u) + 4u)) ^ s) * 277803737u; return (w >> 22u) ^ w; }
static float rnd(uint32_t &s) { s = pcg(s); return (s >> 8) * (1.f / 16777216.f); }

static void rd(FILE *f, void *p, size_t n) { if (n && fread(p, 1, n, f) != n) { fprintf(stderr, "short read\n"); exit(1); } }

int main(int argc, char **argv) {
    if (argc < 3) return 2;
    FILE *f = fopen(argv[1], "rb");
    if (!f) return 2;
    std::string out = argv[2];
    int div = argc > 3 ? atoi(argv[3]) : 2;
    struct { int W, H; V right, up, fwd, sun; float tanH; int nSec, entTris, nLights, aw, ah; float uvs; } h;
    rd(f, &h, sizeof h);
    atlasW = h.aw; atlasH = h.ah; uvScale = h.uvs;
    struct Sec { float r[3]; int nOpaque, nCutout, lod, pad, ox, oz; std::vector<Vert> v; };
    std::vector<Sec> secs(h.nSec);
    std::set<std::pair<int, int>> real;
    for (auto &s : secs) {
        rd(f, &s, 36);
        s.v.resize((size_t)(s.nOpaque + s.nCutout) * 3);
        rd(f, s.v.data(), s.v.size() * sizeof(Vert));
        if (s.lod < 0) real.insert({s.ox >> 4, s.oz >> 4});
    }
    if (h.entTris > 0) {
        Sec e{{0, 0, 0}, 0, h.entTris, -1, 0, 0, 0, {}};
        e.v.resize((size_t)h.entTris * 3);
        rd(f, e.v.data(), e.v.size() * sizeof(Vert));
        secs.push_back(std::move(e));
    }
    std::vector<uint32_t> lt((size_t)h.nLights * 20);
    rd(f, lt.data(), lt.size() * 4);
    atlas.resize((size_t)atlasW * atlasH * 4);
    rd(f, atlas.data(), atlas.size());
    fclose(f);

    size_t nt = 0;
    std::vector<Box> top;
    for (auto &s : secs) {
        Blas bl;
        std::vector<Box> bx;
        V r{s.r[0], s.r[1], s.r[2]};
        for (int t = 0; t < s.nOpaque + s.nCutout; t++) {
            const Vert *v = &s.v[3 * t];
            if (s.lod >= 0) {                               // far terrain inside a real chunk is ignored by the shader
                int cx = (int)std::floor((s.ox + (v[0].x + v[1].x + v[2].x) / 3) / 16), cz = (int)std::floor((s.oz + (v[0].z + v[1].z + v[2].z) / 3) / 16);
                if (real.count({cx, cz})) continue;
            }
            V a = V{v[0].x, v[0].y, v[0].z} + r, b = V{v[1].x, v[1].y, v[1].z} + r, c = V{v[2].x, v[2].y, v[2].z} + r;
            bl.tri.push_back({a, b - a, c - a, {v[0].u, v[1].u, v[2].u}, {v[0].v, v[1].v, v[2].v}, v[0].info, t >= s.nOpaque});
            Box q; q.add(a); q.add(b); q.add(c);
            bx.push_back(q);
        }
        if (bx.empty()) continue;
        nt += bx.size();
        bl.bvh.build(bx, 4);
        top.push_back(bl.bvh.n[0].box);
        blas.push_back(std::move(bl));
        s.v.clear();
    }
    tlas.build(top, 1);

    const int W = h.W / div, H = h.H / div, T = 5;
    const char *names[T] = {"primary", "sun_shadow", "lamp_shadow_old", "lamp_shadow_ris", "bounce"};
    std::vector<float> img((size_t)T * 3 * W * H, -1.f), prev((size_t)W * H, 0.f);    // -1 = no ray of this type at the pixel
    std::atomic<int> row{0};
    std::atomic<long> rays[T], occ[T];
    for (int i = 0; i < T; i++) { rays[i] = 0; occ[i] = 0; }
    auto put = [&](int type, int x, int y, const Count &c, bool hit) {
        size_t p = (size_t)y * W + x, base = (size_t)type * 3 * W * H;
        img[base + p] = (float)c.box; img[base + W * H + p] = (float)c.tri; img[base + 2 * W * H + p] = (float)c.cand;
        rays[type]++; if (hit) occ[type]++;
    };
    float aspect = (float)h.W / h.H;
    auto job = [&]() {
        for (int y; (y = row++) < H;) for (int x = 0; x < W; x++) {
            uint32_t rng = pcg(y * W + x + 1);
            float nx = (x + .5f) / W * 2 - 1, ny = 1 - (y + .5f) / H * 2;
            V d = norm(h.fwd + h.right * (nx * h.tanH * aspect) + h.up * (ny * h.tanH));
            Count c0;
            Hit p = trace({0, 0, 0}, d, 4096, false, c0);
            put(0, x, y, c0, p.tri != nullptr);
            if (!p.tri) continue;
            V N = norm(cross(p.tri->e1, p.tri->e2));
            if (dot(N, d) > 0) N = N * -1;
            prev[y * W + x] = .25f + .75f * std::max(dot(N, h.sun), 0.f);
            V o = d * p.t + N * .002f;
            if (h.sun.y > 0 && dot(N, h.sun) > 0) { Count c; Hit s = trace(o, norm(h.sun), 1000, true, c); put(1, x, y, c, s.tri); }
            // lamps. old: one CDF sample. ris: 24 CDF candidates resampled by the unshadowed contribution, lamp back faces rejected.
            if (h.nLights > 0) {
                auto fl = [&](int i, int k) { float q; memcpy(&q, &lt[(size_t)i * 20 + k], 4); return q; };
                auto sample = [&](uint32_t &r, V &q, V &nl, float &pdf, bool &one) {
                    float u = rnd(r);
                    int lo = 0, hi = h.nLights - 1;
                    while (lo < hi) { int m = (lo + hi) / 2; if (fl(m, 3) >= u) hi = m; else lo = m + 1; }
                    float psel = fl(lo, 3) - (lo ? fl(lo - 1, 3) : 0.f);
                    V a{fl(lo, 0), fl(lo, 1), fl(lo, 2)}, e1{fl(lo, 4), fl(lo, 5), fl(lo, 6)}, e2{fl(lo, 8), fl(lo, 9), fl(lo, 10)};
                    float su = std::sqrt(rnd(r)), bu = 1 - su, bv = rnd(r) * su;
                    q = a + e1 * bu + e2 * bv;
                    V cn = cross(e1, e2);
                    float cl = std::sqrt(dot(cn, cn));
                    nl = cn * (1.f / std::max(cl, 1e-9f));
                    one = !(lt[(size_t)lo * 20 + 11] & 0x100u);
                    pdf = psel / std::max(.5f * cl, 1e-9f);
                    return psel > 0 && cl > 1e-9f;
                };
                V q, nl; float pdf; bool one;
                auto shadow = [&](int type, V to) {
                    V w = to - o; float dist = std::sqrt(dot(w, w));
                    Count c; Hit s = trace(o, w * (1.f / dist), dist * .998f - .01f, true, c); put(type, x, y, c, s.tri);
                };
                if (sample(rng, q, nl, pdf, one) && dot(q - o, N) > 0) shadow(2, q);
                float wsum = 0; V sel{0, 0, 0};
                for (int i = 0; i < 24; i++) {
                    if (!sample(rng, q, nl, pdf, one)) continue;
                    V w = q - o; float d2 = dot(w, w);
                    if (d2 < 1e-4f) continue;
                    V wi = w * (1.f / std::sqrt(d2));
                    float cr = dot(N, wi), cl = one ? -dot(nl, wi) : std::fabs(dot(nl, wi));
                    if (cr <= 0 || cl < 1e-3f) continue;
                    float weight = cr * cl / d2 / pdf;
                    wsum += weight;
                    if (rnd(rng) * wsum < weight) sel = q;
                }
                if (wsum > 0) shadow(3, sel);
            }
            V t = norm(std::fabs(N.y) < .99f ? cross(N, {0, 1, 0}) : V{1, 0, 0}), b = cross(N, t);
            float r = std::sqrt(rnd(rng)), phi = 6.2831853f * rnd(rng);
            V bd = norm(t * (r * std::cos(phi)) + b * (r * std::sin(phi)) + N * std::sqrt(std::max(0.f, 1 - r * r)));
            Count c; Hit s = trace(o, bd, 512, false, c); put(4, x, y, c, s.tri);
        }
    };
    std::vector<std::thread> th;
    for (unsigned i = 0; i < std::max(1u, std::thread::hardware_concurrency()); i++) th.emplace_back(job);
    for (auto &t : th) t.join();

    FILE *o = fopen((out + ".raw").c_str(), "wb");
    fwrite(img.data(), 4, img.size(), o);
    fwrite(prev.data(), 4, prev.size(), o);
    fclose(o);
    o = fopen((out + ".txt").c_str(), "w");
    fprintf(o, "size %d %d tris %zu sections %zu lights %d\n", W, H, nt, blas.size(), h.nLights);
    for (int i = 0; i < T; i++) fprintf(o, "%s rays %ld hit %ld\n", names[i], rays[i].load(), occ[i].load());
    fclose(o);
    return 0;
}
