//! texelrt-geom: helper process for the TexelRT NeoForge mod.
//!
//! The Java side extracts real block-model triangles per 16^3 section and streams them here
//! over stdin/stdout using a tiny framed binary protocol (little endian):
//!   frame = u32 type | u32 payload_len | payload
//!
//!   1 MESH   (java->rs)  i32 sx,sy,sz | u32 job | u32 nverts | nverts * Vertex(32 B)
//!   2 MESHED (rs->java)  u32 job | i32 sx,sy,sz | u32 nOpaque | u32 nCutout | u32 bvhNodes |
//!                        u32 bvhDepth | f32 bmin[3] | f32 bmax[3] | u32 micros | u32 droppedDegenerate |
//!                        u32 droppedDuplicate | (nOpaque+nCutout)*3 * Vertex
//!   3 CAST   (java->rs)  i32 sx,sy,sz | u32 job | u32 nrays | nrays * (f32 o[3], f32 d[3]) (section local)
//!   4 CASTED (rs->java)  u32 job | u32 nrays | nrays * (f32 t, u32 tri)   t < 0 => miss
//!   5 PING   (java->rs)  empty            6 PONG (rs->java) u32 version | u32 threads
//!   7 FORGET (java->rs)  i32 sx,sy,sz     0 SHUTDOWN
//!
//! Vertex = f32 x,y,z,u,v | u32 tint(ARGB) | u32 info | u32 pad.  info bit 8 = cutout (alpha tested).
//! Triangles are emitted opaque first, then cutout, so (geometry, primitive) on the GPU maps to
//! the same global triangle index used by CAST replies.

mod bvh;

use bvh::Bvh;
use std::collections::{HashMap, HashSet};
use std::io::{BufReader, BufWriter, Read, Write};
use std::sync::mpsc::{channel, Sender};
use std::sync::{Arc, Mutex};
use std::time::Instant;

const VERSION: u32 = 1;
const VSIZE: usize = 32;

type Key = (i32, i32, i32);
type Store = Arc<Mutex<HashMap<Key, Arc<Bvh>>>>;

fn rd_u32(b: &[u8], o: usize) -> u32 {
    u32::from_le_bytes([b[o], b[o + 1], b[o + 2], b[o + 3]])
}
fn rd_i32(b: &[u8], o: usize) -> i32 {
    rd_u32(b, o) as i32
}
fn rd_f32(b: &[u8], o: usize) -> f32 {
    f32::from_bits(rd_u32(b, o))
}

fn frame(ty: u32, payload: &[u8]) -> Vec<u8> {
    let mut v = Vec::with_capacity(8 + payload.len());
    v.extend_from_slice(&ty.to_le_bytes());
    v.extend_from_slice(&(payload.len() as u32).to_le_bytes());
    v.extend_from_slice(payload);
    v
}

/// Returns (response payload, bvh) for a MESH request.
fn mesh(payload: &[u8]) -> Option<(Vec<u8>, Key, Bvh)> {
    if payload.len() < 20 {
        return None;
    }
    let key = (rd_i32(payload, 0), rd_i32(payload, 4), rd_i32(payload, 8));
    let job = rd_u32(payload, 12);
    let nverts = rd_u32(payload, 16) as usize;
    if nverts % 3 != 0 || payload.len() != 20 + nverts * VSIZE {
        eprintln!("mesh: bad payload (nverts={}, len={})", nverts, payload.len());
        return None;
    }
    let t0 = Instant::now();
    let ntri = nverts / 3;
    let vert = |i: usize| -> &[u8] { &payload[20 + i * VSIZE..20 + (i + 1) * VSIZE] };

    let mut opaque: Vec<usize> = Vec::new();
    let mut cutout: Vec<usize> = Vec::new();
    let mut seen: HashSet<[i32; 9]> = HashSet::with_capacity(ntri);
    let (mut degenerate, mut duplicate) = (0u32, 0u32);
    for t in 0..ntri {
        let mut p = [[0f32; 3]; 3];
        let mut finite = true;
        for k in 0..3 {
            let v = vert(t * 3 + k);
            for a in 0..3 {
                p[k][a] = rd_f32(v, a * 4);
                finite &= p[k][a].is_finite();
            }
        }
        if !finite {
            degenerate += 1;
            continue;
        }
        let e1 = [p[1][0] - p[0][0], p[1][1] - p[0][1], p[1][2] - p[0][2]];
        let e2 = [p[2][0] - p[0][0], p[2][1] - p[0][1], p[2][2] - p[0][2]];
        let c = [e1[1] * e2[2] - e1[2] * e2[1], e1[2] * e2[0] - e1[0] * e2[2], e1[0] * e2[1] - e1[1] * e2[0]];
        if c[0] * c[0] + c[1] * c[1] + c[2] * c[2] < 1e-12 {
            degenerate += 1;
            continue;
        }
        // duplicate = same 3 corner positions in any order (z-fighting double faces)
        let mut q = [[0i32; 3]; 3];
        for k in 0..3 {
            for a in 0..3 {
                q[k][a] = (p[k][a] * 4096.0).round() as i32;
            }
        }
        q.sort();
        let key9 = [q[0][0], q[0][1], q[0][2], q[1][0], q[1][1], q[1][2], q[2][0], q[2][1], q[2][2]];
        if !seen.insert(key9) {
            duplicate += 1;
            continue;
        }
        let info = rd_u32(vert(t * 3), 24);
        if info & 0x100 != 0 {
            cutout.push(t);
        } else {
            opaque.push(t);
        }
    }

    let mut out = Vec::with_capacity(64 + (opaque.len() + cutout.len()) * 3 * VSIZE);
    let mut tris: Vec<[[f32; 3]; 3]> = Vec::with_capacity(opaque.len() + cutout.len());
    let mut body = Vec::with_capacity((opaque.len() + cutout.len()) * 3 * VSIZE);
    for &t in opaque.iter().chain(cutout.iter()) {
        let mut p = [[0f32; 3]; 3];
        for k in 0..3 {
            let v = vert(t * 3 + k);
            body.extend_from_slice(v);
            for a in 0..3 {
                p[k][a] = rd_f32(v, a * 4);
            }
        }
        tris.push(p);
    }
    let bvh = Bvh::build(tris);
    let micros = t0.elapsed().as_micros().min(u32::MAX as u128) as u32;

    out.extend_from_slice(&job.to_le_bytes());
    out.extend_from_slice(&key.0.to_le_bytes());
    out.extend_from_slice(&key.1.to_le_bytes());
    out.extend_from_slice(&key.2.to_le_bytes());
    out.extend_from_slice(&(opaque.len() as u32).to_le_bytes());
    out.extend_from_slice(&(cutout.len() as u32).to_le_bytes());
    out.extend_from_slice(&(bvh.nodes.len() as u32).to_le_bytes());
    out.extend_from_slice(&bvh.depth().to_le_bytes());
    for a in 0..3 {
        out.extend_from_slice(&bvh.bounds.min[a].to_le_bytes());
    }
    for a in 0..3 {
        out.extend_from_slice(&bvh.bounds.max[a].to_le_bytes());
    }
    out.extend_from_slice(&micros.to_le_bytes());
    out.extend_from_slice(&degenerate.to_le_bytes());
    out.extend_from_slice(&duplicate.to_le_bytes());
    out.extend_from_slice(&body);
    Some((out, key, bvh))
}

fn cast(payload: &[u8], store: &Store) -> Vec<u8> {
    let key = (rd_i32(payload, 0), rd_i32(payload, 4), rd_i32(payload, 8));
    let job = rd_u32(payload, 12);
    let n = rd_u32(payload, 16) as usize;
    let bvh = store.lock().unwrap().get(&key).cloned();
    let mut out = Vec::with_capacity(8 + n * 8);
    out.extend_from_slice(&job.to_le_bytes());
    out.extend_from_slice(&(n as u32).to_le_bytes());
    for i in 0..n {
        let o = 20 + i * 24;
        let org = [rd_f32(payload, o), rd_f32(payload, o + 4), rd_f32(payload, o + 8)];
        let dir = [rd_f32(payload, o + 12), rd_f32(payload, o + 16), rd_f32(payload, o + 20)];
        let hit = bvh.as_ref().and_then(|b| b.closest(org, dir, f32::INFINITY));
        match hit {
            Some((t, tri)) => {
                out.extend_from_slice(&t.to_le_bytes());
                out.extend_from_slice(&tri.to_le_bytes());
            }
            None => {
                out.extend_from_slice(&(-1.0f32).to_le_bytes());
                out.extend_from_slice(&u32::MAX.to_le_bytes());
            }
        }
    }
    out
}

fn threads_from_env() -> usize {
    std::env::var("TEXELRT_THREADS")
        .ok()
        .and_then(|s| s.parse().ok())
        .filter(|&n: &usize| n > 0)
        .unwrap_or_else(|| {
            let c = std::thread::available_parallelism().map(|n| n.get()).unwrap_or(4);
            c.saturating_sub(2).max(1)
        })
}

fn selftest() -> i32 {
    // xorshift rng
    let mut s = 0x9E3779B97F4A7C15u64;
    let mut rnd = move || {
        s ^= s << 13;
        s ^= s >> 7;
        s ^= s << 17;
        (s >> 40) as f32 / (1u64 << 24) as f32
    };
    let mut tris = Vec::new();
    for _ in 0..20000 {
        let c = [rnd() * 16.0, rnd() * 16.0, rnd() * 16.0];
        let mut t = [[0f32; 3]; 3];
        for k in 0..3 {
            for a in 0..3 {
                t[k][a] = c[a] + (rnd() - 0.5) * 1.5;
            }
        }
        tris.push(t);
    }
    let t0 = Instant::now();
    let bvh = Bvh::build(tris.clone());
    let build_ms = t0.elapsed().as_secs_f64() * 1e3;
    let mut bad = 0;
    let mut hits = 0;
    for _ in 0..5000 {
        let o = [rnd() * 16.0, rnd() * 16.0, rnd() * 16.0];
        let mut d = [rnd() - 0.5, rnd() - 0.5, rnd() - 0.5];
        let l = (d[0] * d[0] + d[1] * d[1] + d[2] * d[2]).sqrt().max(1e-6);
        d = [d[0] / l, d[1] / l, d[2] / l];
        let mut best = f32::INFINITY;
        for t in &tris {
            if let Some(tt) = bvh::ray_tri(o, d, t, best) {
                best = tt;
            }
        }
        let got = bvh.closest(o, d, f32::INFINITY);
        match (best.is_finite(), got) {
            (false, None) => {}
            (true, Some((t, _))) if (t - best).abs() < 1e-4 => hits += 1,
            _ => bad += 1,
        }
    }
    println!(
        "selftest: tris=20000 nodes={} depth={} build={:.2}ms hits={} mismatches={} threads={}",
        bvh.nodes.len(),
        bvh.depth(),
        build_ms,
        hits,
        bad,
        rayon::current_num_threads()
    );
    if bad == 0 && hits > 100 {
        0
    } else {
        1
    }
}

fn main() {
    let threads = threads_from_env();
    rayon::ThreadPoolBuilder::new().num_threads(threads).build_global().ok();
    if std::env::args().any(|a| a == "--selftest") {
        std::process::exit(selftest());
    }

    let (tx, rx) = channel::<Vec<u8>>();
    let writer = std::thread::spawn(move || {
        let mut out = BufWriter::new(std::io::stdout().lock());
        while let Ok(buf) = rx.recv() {
            if out.write_all(&buf).is_err() || out.flush().is_err() {
                break;
            }
        }
    });

    let store: Store = Arc::new(Mutex::new(HashMap::new()));
    let mut input = BufReader::with_capacity(1 << 20, std::io::stdin().lock());
    loop {
        let mut hdr = [0u8; 8];
        if input.read_exact(&mut hdr).is_err() {
            break;
        }
        let ty = rd_u32(&hdr, 0);
        let len = rd_u32(&hdr, 4) as usize;
        let mut payload = vec![0u8; len];
        if input.read_exact(&mut payload).is_err() {
            break;
        }
        let tx: Sender<Vec<u8>> = tx.clone();
        match ty {
            0 => break,
            1 => {
                let store = store.clone();
                rayon::spawn(move || {
                    if let Some((resp, key, bvh)) = mesh(&payload) {
                        store.lock().unwrap().insert(key, Arc::new(bvh));
                        let _ = tx.send(frame(2, &resp));
                    }
                });
            }
            3 => {
                let store = store.clone();
                rayon::spawn(move || {
                    if payload.len() >= 20 {
                        let _ = tx.send(frame(4, &cast(&payload, &store)));
                    }
                });
            }
            5 => {
                let mut p = Vec::new();
                p.extend_from_slice(&VERSION.to_le_bytes());
                p.extend_from_slice(&(rayon::current_num_threads() as u32).to_le_bytes());
                let _ = tx.send(frame(6, &p));
            }
            7 => {
                if payload.len() >= 12 {
                    let key = (rd_i32(&payload, 0), rd_i32(&payload, 4), rd_i32(&payload, 8));
                    store.lock().unwrap().remove(&key);
                }
            }
            _ => eprintln!("unknown frame type {}", ty),
        }
    }
    drop(tx);
    let _ = writer.join();
}
