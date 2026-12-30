//! Binned-SAH BVH over triangles, built with rayon (parallel subtree build) and
//! queried on the CPU (closest hit). The GPU does NOT use this tree: RT cores traverse
//! the driver-built BLAS/TLAS. This tree exists for (a) CPU-side validation of the GPU
//! result, (b) future CPU queries (audio occlusion, light propagation, picking), and
//! (c) as the place to prototype custom builders/refit.

#[derive(Clone, Copy)]
pub struct Aabb {
    pub min: [f32; 3],
    pub max: [f32; 3],
}

impl Aabb {
    pub fn empty() -> Self {
        Aabb { min: [f32::INFINITY; 3], max: [f32::NEG_INFINITY; 3] }
    }
    pub fn grow(&mut self, p: [f32; 3]) {
        for i in 0..3 {
            self.min[i] = self.min[i].min(p[i]);
            self.max[i] = self.max[i].max(p[i]);
        }
    }
    pub fn merge(&mut self, o: &Aabb) {
        for i in 0..3 {
            self.min[i] = self.min[i].min(o.min[i]);
            self.max[i] = self.max[i].max(o.max[i]);
        }
    }
    pub fn area(&self) -> f32 {
        let d = [self.max[0] - self.min[0], self.max[1] - self.min[1], self.max[2] - self.min[2]];
        if d[0] < 0.0 || d[1] < 0.0 || d[2] < 0.0 {
            return 0.0;
        }
        2.0 * (d[0] * d[1] + d[1] * d[2] + d[2] * d[0])
    }
}

#[derive(Clone, Copy)]
pub struct Node {
    pub bmin: [f32; 3],
    pub bmax: [f32; 3],
    /// leaf: first index into `order`; inner: index of the right child (left child = self + 1)
    pub a: u32,
    /// leaf: primitive count (>0); inner: 0
    pub n: u32,
}

pub struct Bvh {
    pub nodes: Vec<Node>,
    pub order: Vec<u32>,
    pub tris: Vec<[[f32; 3]; 3]>,
    pub bounds: Aabb,
}

const NB: usize = 16;

fn build(prims: &mut [u32], base: u32, tb: &[Aabb], tc: &[[f32; 3]]) -> Vec<Node> {
    let mut b = Aabb::empty();
    let mut cb = Aabb::empty();
    for &p in prims.iter() {
        b.merge(&tb[p as usize]);
        cb.grow(tc[p as usize]);
    }
    let n = prims.len();
    let leaf = |b: &Aabb| vec![Node { bmin: b.min, bmax: b.max, a: base, n: n as u32 }];
    if n <= 2 {
        return leaf(&b);
    }
    let ext = [cb.max[0] - cb.min[0], cb.max[1] - cb.min[1], cb.max[2] - cb.min[2]];
    let axis = if ext[0] >= ext[1] && ext[0] >= ext[2] {
        0
    } else if ext[1] >= ext[2] {
        1
    } else {
        2
    };

    let mut mid;
    if ext[axis] <= 1e-9 {
        if n <= 8 {
            return leaf(&b);
        }
        mid = n / 2;
    } else {
        let mut counts = [0usize; NB];
        let mut bb = [Aabb::empty(); NB];
        let scale = NB as f32 / ext[axis];
        let bin_of = |c: f32| (((c - cb.min[axis]) * scale) as usize).min(NB - 1);
        for &p in prims.iter() {
            let k = bin_of(tc[p as usize][axis]);
            counts[k] += 1;
            bb[k].merge(&tb[p as usize]);
        }
        let mut r_area = [0f32; NB];
        let mut r_cnt = [0usize; NB];
        let mut acc = Aabb::empty();
        let mut c = 0usize;
        for i in (1..NB).rev() {
            acc.merge(&bb[i]);
            c += counts[i];
            r_area[i] = acc.area();
            r_cnt[i] = c;
        }
        let parent = b.area().max(1e-12);
        let mut best = f32::INFINITY;
        let mut best_split = 0usize;
        let mut lacc = Aabb::empty();
        let mut lc = 0usize;
        for i in 0..NB - 1 {
            lacc.merge(&bb[i]);
            lc += counts[i];
            if lc == 0 || r_cnt[i + 1] == 0 {
                continue;
            }
            let cost = 1.0 + (lacc.area() * lc as f32 + r_area[i + 1] * r_cnt[i + 1] as f32) / parent;
            if cost < best {
                best = cost;
                best_split = i + 1;
            }
        }
        if best_split == 0 || (n <= 6 && best >= n as f32) {
            return leaf(&b);
        }
        let mut i = 0usize;
        let mut j = n;
        while i < j {
            if bin_of(tc[prims[i] as usize][axis]) < best_split {
                i += 1;
            } else {
                j -= 1;
                prims.swap(i, j);
            }
        }
        mid = i;
    }
    if mid == 0 || mid == n {
        mid = n / 2;
    }
    let (l, r) = prims.split_at_mut(mid);
    let rbase = base + mid as u32;
    let (ln, rn) = if n > 4096 {
        rayon::join(|| build(l, base, tb, tc), || build(r, rbase, tb, tc))
    } else {
        (build(l, base, tb, tc), build(r, rbase, tb, tc))
    };
    let mut out = Vec::with_capacity(1 + ln.len() + rn.len());
    let right_idx = 1 + ln.len() as u32;
    out.push(Node { bmin: b.min, bmax: b.max, a: right_idx, n: 0 });
    for mut nd in ln {
        if nd.n == 0 {
            nd.a += 1;
        }
        out.push(nd);
    }
    for mut nd in rn {
        if nd.n == 0 {
            nd.a += right_idx;
        }
        out.push(nd);
    }
    out
}

impl Bvh {
    pub fn build(tris: Vec<[[f32; 3]; 3]>) -> Bvh {
        let mut tb = Vec::with_capacity(tris.len());
        let mut tc = Vec::with_capacity(tris.len());
        let mut bounds = Aabb::empty();
        for t in &tris {
            let mut b = Aabb::empty();
            for v in t {
                b.grow(*v);
            }
            tc.push([
                (b.min[0] + b.max[0]) * 0.5,
                (b.min[1] + b.max[1]) * 0.5,
                (b.min[2] + b.max[2]) * 0.5,
            ]);
            bounds.merge(&b);
            tb.push(b);
        }
        let mut order: Vec<u32> = (0..tris.len() as u32).collect();
        let nodes = if tris.is_empty() { Vec::new() } else { build(&mut order, 0, &tb, &tc) };
        Bvh { nodes, order, tris, bounds }
    }

    pub fn depth(&self) -> u32 {
        if self.nodes.is_empty() {
            return 0;
        }
        let mut best = 0u32;
        let mut stack = vec![(0u32, 1u32)];
        while let Some((i, d)) = stack.pop() {
            best = best.max(d);
            let n = &self.nodes[i as usize];
            if n.n == 0 {
                stack.push((i + 1, d + 1));
                stack.push((n.a, d + 1));
            }
        }
        best
    }

    /// Closest hit. Returns (t, triangle index in the original triangle array).
    pub fn closest(&self, o: [f32; 3], d: [f32; 3], tmax: f32) -> Option<(f32, u32)> {
        if self.nodes.is_empty() {
            return None;
        }
        let inv = [1.0 / d[0], 1.0 / d[1], 1.0 / d[2]];
        let mut best_t = tmax;
        let mut best: Option<u32> = None;
        let mut stack = [0u32; 128];
        let mut sp = 1usize;
        while sp > 0 {
            sp -= 1;
            let ni = stack[sp] as usize;
            let nd = &self.nodes[ni];
            let mut t0 = 0.0f32;
            let mut t1 = best_t;
            for k in 0..3 {
                let a = (nd.bmin[k] - o[k]) * inv[k];
                let b = (nd.bmax[k] - o[k]) * inv[k];
                let (lo, hi) = if a < b { (a, b) } else { (b, a) };
                if lo > t0 {
                    t0 = lo;
                }
                if hi < t1 {
                    t1 = hi;
                }
            }
            if t0 > t1 {
                continue;
            }
            if nd.n == 0 {
                stack[sp] = nd.a; // right, popped last
                stack[sp + 1] = ni as u32 + 1; // left, popped first
                sp += 2;
            } else {
                for i in nd.a..nd.a + nd.n {
                    let tri = self.order[i as usize];
                    if let Some(t) = ray_tri(o, d, &self.tris[tri as usize], best_t) {
                        best_t = t;
                        best = Some(tri);
                    }
                }
            }
        }
        best.map(|b| (best_t, b))
    }
}

pub fn ray_tri(o: [f32; 3], d: [f32; 3], t: &[[f32; 3]; 3], tmax: f32) -> Option<f32> {
    let e1 = [t[1][0] - t[0][0], t[1][1] - t[0][1], t[1][2] - t[0][2]];
    let e2 = [t[2][0] - t[0][0], t[2][1] - t[0][1], t[2][2] - t[0][2]];
    let p = [d[1] * e2[2] - d[2] * e2[1], d[2] * e2[0] - d[0] * e2[2], d[0] * e2[1] - d[1] * e2[0]];
    let det = e1[0] * p[0] + e1[1] * p[1] + e1[2] * p[2];
    if det.abs() < 1e-12 {
        return None;
    }
    let inv = 1.0 / det;
    let s = [o[0] - t[0][0], o[1] - t[0][1], o[2] - t[0][2]];
    let u = (s[0] * p[0] + s[1] * p[1] + s[2] * p[2]) * inv;
    if !(0.0..=1.0).contains(&u) {
        return None;
    }
    let q = [s[1] * e1[2] - s[2] * e1[1], s[2] * e1[0] - s[0] * e1[2], s[0] * e1[1] - s[1] * e1[0]];
    let v = (d[0] * q[0] + d[1] * q[1] + d[2] * q[2]) * inv;
    if v < 0.0 || u + v > 1.0 {
        return None;
    }
    let tt = (e2[0] * q[0] + e2[1] * q[1] + e2[2] * q[2]) * inv;
    if tt > 1e-6 && tt < tmax {
        Some(tt)
    } else {
        None
    }
}
