#!/usr/bin/env python3
"""s-0565: reconstruction nets scored in HISTORY (Artem, u-0120): how many frames does a model need to look as good as raw accumulation with 256 frames?
Data: ReconBench mode "hist" dumps (no adaptive sampling, no history cap) after 1..256 frames + long reference, mostly trial chambers.
  train_hist.py DUMPDIR OUTDIR --test tagA,tagB [--shipped recon_s0534/net_p24_net.npz] [--steps 6000]"""
import argparse, glob, os, json, time
import numpy as np, torch, torch.nn as nn, torch.nn.functional as F
A = argparse.ArgumentParser(); A.add_argument('dir'); A.add_argument('out'); A.add_argument('--test', required=True)
A.add_argument('--shipped', default='recon_s0534/net_p24_net.npz'); A.add_argument('--steps', type=int, default=6000); A.add_argument('--per', type=int, default=5000)
a = A.parse_args()
dev = 'cuda'; torch.manual_seed(1); np.random.seed(1)
os.makedirs(a.out, exist_ok=True)
P12 = [(1,0),(-1,0),(0,1),(0,-1),(1,1),(1,-1),(-1,1),(-1,-1),(2,0),(-2,0),(0,2),(0,-2)]
P20 = P12 + [(4,0),(-4,0),(0,4),(0,-4),(3,3),(3,-3),(-3,3),(-3,-3)]
P24 = [(x,y) for y in range(-2,3) for x in range(-2,3) if (x,y)!=(0,0)]
P28 = P24 + [(5,0),(-5,0),(0,5),(0,-5)]
PATS = {'p12':P12,'p20':P20,'p24':P24,'p28':P28}
REC = np.dtype([('key','<u4'),('kz','<u4'),('kw','<u4'),('pos','<f4',3),('face','<i4'),('n','<i4'),('rad','<f4',4),('nu2','<f4'),('stz','<u4'),('alb','<f4'),('pix','<i4')])
def load(f):
    raw = open(f,'rb').read(); hi = np.frombuffer(raw,'<i4',5); hf = np.frombuffer(raw,'<f4',11,20)
    r = np.frombuffer(raw, REC, offset=64); r = r[(r['kz'] & 16) != 0]
    cam = hi[2:5].astype(np.int64); sunC, sunD, fr = hf[0:3], hf[3:6], hf[6:9]; expo, T = float(hf[9]), float(hf[10])
    lvl = ((r['kw'] >> 4) & 15).astype(np.int64); TL = np.maximum(1, np.floor(T / (1 << lvl))).astype(np.int64)
    ax = (r['face'] // 2).astype(np.int64); wp = r['pos'].astype(np.float64) + fr
    tc = np.floor(wp * TL[:,None]).astype(np.int64) + cam[None,:] * TL[:,None]
    i = np.arange(len(r)); nf = np.floor(wp[i,ax] * T + 0.5).astype(np.int64) + cam[ax] * int(T)
    tc[i,ax] = np.where(lvl == 0, nf, np.floor(nf * TL / T + 0.5).astype(np.int64))
    ndl = np.maximum(((r['face'] % 2 == 0) * 2.0 - 1.0) * sunD[ax], 0)
    fc = r['face'].astype(np.int64) + 8 * lvl
    def pack(t, fc): return (((t[:,0] + (1<<19)) & 0xFFFFF) << 40) | (((t[:,1] + (1<<13)) & 0x3FFF) << 26) | (((t[:,2] + (1<<19)) & 0xFFFFF) << 6) | fc
    k = pack(tc, fc); a_ = np.where(ax == 0, 1, 0); b_ = np.where(ax == 2, 1, 2)
    return dict(k=k, tc=tc, fc=fc, a=a_, b=b_, pack=pack, rad=r['rad'].copy(), n=r['n'].astype(np.float32), nu2=np.nan_to_num(r['nu2']).astype(np.float32), alb=r['alb'].copy(),
                sun=(sunC[None,:] * ndl[:,None]).astype(np.float32), expo=expo, dist=np.linalg.norm(r['pos'],axis=1))
def build(fn, fr, pat, per):
    d, ref = load(fn), load(fr); o = np.argsort(ref['k']); rk = ref['k'][o]
    j = np.clip(np.searchsorted(rk, d['k']), 0, len(rk)-1); ok = np.nonzero((rk[j] == d['k']) & (d['n'] > 0))[0]
    if per and len(ok) > per: ok = np.random.choice(ok, per, replace=False)
    s = np.argsort(d['k']); sk = d['k'][s]; N = np.full((len(ok), len(pat)), -1, np.int64)
    for q,(dx,dy) in enumerate(pat):
        t = d['tc'][ok].copy(); i = np.arange(len(ok)); t[i, d['a'][ok]] += dx; t[i, d['b'][ok]] += dy
        k = d['pack'](t, d['fc'][ok]); m = np.clip(np.searchsorted(sk, k), 0, len(sk)-1); N[:,q] = np.where(sk[m] == k, s[m], -1)
    g = lambda x: torch.from_numpy(np.ascontiguousarray(x)).float()
    v = N >= 0; NN = np.where(v, N, 0)
    return dict(E0=g(d['rad'][ok]), n0=g(d['n'][ok]), v0=g(d['nu2'][ok]), E=g(d['rad'][NN]), n=g(d['n'][NN]), v=g(d['nu2'][NN]), m=torch.from_numpy(v & (d['n'][NN] > 0)),
                sun=g(d['sun'][ok]), alb=g(d['alb'][ok]), ref=g(ref['rad'][o][j[ok]]), expo=torch.full((len(ok),), d['expo']), dist=g(d['dist'][ok]))
def aces(x): return ((x*(2.51*x+0.03))/(x*(2.43*x+0.59)+0.14)).clamp(0,1)
def shown(E, b): return (aces(((E[...,:3] + b['sun']*E[...,3:4]) * b['alb'][:,None] * b['expo'][:,None]).clamp_min(0)) + 1e-5) ** (1/2.2)
def nl(E, sun): return (E[...,:3] + sun*E[...,3:4]) @ torch.tensor([.4,.4,.2], device=E.device)
EPS = 4e-4 / 0.8
def veff(v, n): return (v*n + 6) / (n + 6)
def feats(b, pat):
    l0 = nl(b['E0'], b['sun']) + EPS; l = nl(b['E'], b['sun'][:,None]) + EPS; ve0, ve = veff(b['v0'], b['n0']), veff(b['v'], b['n'])
    s0, s = ve0/b['n0'].clamp_min(1)*l0*l0, ve/b['n'].clamp_min(1)*l*l
    pr0, pr = b['n0']/ve0, b['n']/ve; r2 = torch.tensor([x*x+y*y for x,y in pat], device=l.device).float()
    return l0, l, s0, s, pr0, pr, r2
class Net(nn.Module):
    """tiny weight-predicting net: the same 2-layer MLP rates every neighbour; the answer is a weighted mean, so it can never invent light"""
    def __init__(s, pat, h):
        super().__init__(); s.pat = pat; s.a = nn.Linear(8, h); s.b = nn.Linear(h, h); s.c = nn.Linear(h, 1); s.o = nn.Linear(4, 1)
    def forward(s, b):
        l0, l, s0, sg, pr0, pr, r2 = feats(b, s.pat); m = b['m'].float(); w_ = pr*torch.exp(-r2*0.12)*m
        lg = (l0*pr0 + (l*w_).sum(1)) / (pr0 + w_.sum(1))                                       # noise-free guide: plain weighted mean of the neighbourhood
        sp = ((l-lg[:,None])**2*w_).sum(1) / w_.sum(1).clamp_min(1e-6)                          # spread around it
        L = lambda x: torch.log2(x.clamp_min(1e-6)); K = l.shape[1]; ex = lambda x: x[:,None].expand(-1,K)
        f = torch.stack([(L(l)-L(lg)[:,None]).clamp(-4,4)*.5, (L(l0)-L(lg)).clamp(-4,4)[:,None].expand(-1,K)*.5, L(pr)*.15, ex(L(pr0)*.15), r2.expand(len(l),-1)*.08,
                         ex((L(sp/(lg*lg)+1e-4)*.12)), ((l-l0[:,None])**2/(s0[:,None]+sg+1e-4*lg[:,None]**2)).log1p()*.4, (b['E'][...,3]-b['E0'][:,None,3])*1.0], -1)
        w = torch.exp(s.c(F.relu(s.b(F.relu(s.a(f)))))[...,0].clamp(-12,12)) * pr * m
        f0 = torch.stack([(L(l0)-L(lg)).clamp(-4,4)*.5, L(pr0)*.15, L(sp/(lg*lg)+1e-4)*.12, (L(l0)-L(lg)).abs().clamp(0,4)*.5], -1); w0 = pr0 * torch.exp(s.o(f0)[...,0].clamp(-12,12))
        return (b['E0']*w0[:,None] + (b['E']*w[...,None]).sum(1)) / (w0 + w.sum(1)).clamp_min(1e-9)[:,None]

P32 = P24 + [(5,0),(-5,0),(0,5),(0,-5),(4,4),(4,-4),(-4,4),(-4,-4)]
FR = [1,2,4,8,16,32,64,128,256]
test = [t for t in a.test.split(',') if t]
tags = sorted({os.path.basename(f)[:-len('_ref.bin')] for f in glob.glob(a.dir + '/*_ref.bin')})
assert all(t in tags for t in test), (test, tags)
def data(pat):
    tr, te = [], {}
    for t in tags:
        for fr in FR:
            f = f'{a.dir}/{t}_hist_f{fr}.bin'
            if not os.path.exists(f): continue
            d = build(f, f'{a.dir}/{t}_ref.bin', pat, 0 if t in test else a.per)
            if not len(d['n0']): continue
            if t in test: te[(t, fr)] = d
            else: tr.append(d)
    T = {k: torch.cat([d[k] for d in tr]) for k in tr[0]}
    return T, te
def mse(m, d):
    e = c = 0
    with torch.no_grad():
        for i in range(0, len(d['n0']), 60000):
            b = {k: v[i:i+60000].to(dev) for k, v in d.items()}
            e += ((shown(m(b), b) - shown(b['ref'], b))**2).mean(-1).sum().item(); c += len(b['n0'])
    return e / c
def curve(m, te):      # mean PSNR over held-out views, per frame count
    return [float(np.mean([-10*np.log10(max(mse(m, te[(t, fr)]), 1e-9)) for t in test if (t, fr) in te])) for fr in FR]
x = np.log2(FR)
def frames_to_reach(c, target):      # first history (log-interpolated) at which the curve reaches the target PSNR
    if c[0] >= target: return float(FR[0])
    for i in range(1, len(FR)):
        if c[i] >= target: return float(2 ** (x[i-1] + (x[i] - x[i-1]) * (target - c[i-1]) / max(c[i] - c[i-1], 1e-9)))
    return None
results = {}
def report(name, c):
    base = results['raw'][-1] if 'raw' in results else c[-1]
    results[name] = c
    need = frames_to_reach(c, base)
    eq = []
    for i in range(len(FR)):
        k = frames_to_reach(results['raw'], c[i]); eq.append('>256' if k is None else '%.0f' % k)
    print(f'{name:14s} PSNR ' + ' '.join('%5.2f' % v for v in c) + f' | frames to match raw-256 ({base:.2f} dB): ' + ('not reached' if need is None else '%.1f (%.1fx less history)' % (need, 256 / need))
          + ' | worth raw history: ' + ' '.join(eq), flush=True)
def train(name, pat, h, T, te, init=None):
    torch.manual_seed(1); m = Net(pat, h).to(dev)
    if init: m.load_state_dict(init)
    opt = torch.optim.Adam(m.parameters(), 0.004); sch = torch.optim.lr_scheduler.CosineAnnealingLR(opt, a.steps, 0.004*0.03)
    G = {k: v.to(dev) for k, v in T.items()}; n = len(G['n0']); t0 = time.time()
    for it in range(a.steps):
        i = torch.randint(0, n, (12288,), device=dev); b = {k: v[i] for k, v in G.items()}
        loss = ((shown(m(b), b) - shown(b['ref'], b))**2).mean(); opt.zero_grad(); loss.backward(); nn.utils.clip_grad_norm_(m.parameters(), 1.0); opt.step(); sch.step()
    del G; torch.cuda.empty_cache()
    np.savez(f'{a.out}/{name}.npz', **{k: v.detach().cpu().numpy() for k, v in m.state_dict().items()})
    report(name, curve(m, te)); print('   trained in %.0fs' % (time.time() - t0), flush=True)
    return m
print('views', len(tags), 'held out', test, '| history (frames):', FR)
T, te = data(P24); print('train texels', len(T['n0']), 'test texels per view', [len(te[(t, FR[-1])]['n0']) for t in test])
report('raw', curve(lambda b: b['E0'], te))
ship = {k: torch.from_numpy(v) for k, v in np.load(a.shipped).items()}
sm = Net(P24, 8).to(dev); sm.load_state_dict(ship); report('shipped', curve(sm, te))
train('h8_trial', P24, 8, T, te, init=ship)
train('h16_trial', P24, 16, T, te)
del T, te
T, te = data(P32); train('h16_p32', P32, 16, T, te)
json.dump({'frames': FR, 'curves': results, 'test': test}, open(a.out + '/results.json', 'w'))
