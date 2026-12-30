#!/usr/bin/env python3
"""s-0534: does a small trained net reconstruct texel light better than a hand-written filter? (Artem's idea, measured instead of assumed.)
Data: ReconBench dumps (texel state after 1, 2, 4 ... 32 frames + converged reference of the same view). Every method gets the same inputs: the texel's own
history summary (mean light, sun visibility, relative variance, path count) and the same summary of its coplanar neighbours. Output: the texel's light now.
Error is measured on the displayed colour (albedo x light, exposure, ACES, gamma), i.e. as PSNR of what the player sees.
  train_recon.py DUMPDIR OUT.npz [--mode cells] [--test sceneA,sceneB] [--steps 4000]"""
import argparse, glob, os, sys, time
import numpy as np, torch, torch.nn as nn, torch.nn.functional as F
A = argparse.ArgumentParser(); A.add_argument('dir'); A.add_argument('out'); A.add_argument('--mode', default='cells'); A.add_argument('--test', default='')
A.add_argument('--steps', type=int, default=4000); A.add_argument('--hidden', type=int, default=8); A.add_argument('--per', type=int, default=60000); a = A.parse_args()
dev = 'cuda'; torch.manual_seed(1); np.random.seed(1)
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
class Hand(nn.Module):
    """the shipped GLSL filter; constants optionally fitted"""
    def __init__(s, pat, fit):
        super().__init__(); s.pat = pat; s.p = nn.Parameter(torch.tensor([0.18, 3.0, 0.01, 1.0]).log(), requires_grad=fit)
    def forward(s, b):
        l0, l, s0, sg, pr0, pr, r2 = feats(b, s.pat); k = s.p.exp()
        w = pr**k[3] * torch.exp(-r2*k[0] - (l-l0[:,None])**2 / (k[1]*(s0[:,None]+sg) + k[2]*l0[:,None]**2)) * b['m']; w0 = pr0**k[3]
        return (b['E0']*w0[:,None] + (b['E']*w[...,None]).sum(1)) / (w0 + w.sum(1))[:,None]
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
def psnr(m): return -10*np.log10(max(m,1e-9))
files = sorted(glob.glob(f'{a.dir}/*_{a.mode}_f*.bin')); scenes = sorted({os.path.basename(f).rsplit(f'_{a.mode}_f',1)[0] for f in files}); test = [s for s in a.test.split(',') if s]
print('scenes', scenes, 'held out', test)
res = {}; best = {}
for pn, pat in PATS.items():
    tr, te = [], {}
    for f in files:
        s, fr = os.path.basename(f)[:-4].rsplit(f'_{a.mode}_f',1); d = build(f, f'{a.dir}/{s}_ref.bin', pat, a.per)
        if s in test: te.setdefault(int(fr), []).append(d)
        else: tr.append(d)
    T = {k: torch.cat([d[k] for d in tr]).to(dev) for k in tr[0]}; V = {fr: {k: torch.cat([d[k] for d in ds]).to(dev) for k in ds[0]} for fr, ds in te.items()}; n = len(T['n0'])
    def ev(m):
        out = []
        with torch.no_grad():
            for fr in sorted(V):
                e = c = 0
                for i in range(0, len(V[fr]['n0']), 100000):
                    b = {k: v[i:i+100000] for k,v in V[fr].items()}; e += ((shown(m(b),b)-shown(b['ref'],b))**2).mean(-1).sum().item(); c += len(b['n0'])
                out.append(psnr(e/c))
        return out
    show = lambda nm, r: print(f'{pn} {nm:16s} held-out PSNR per frame {sorted(V)}: ' + ' '.join('%5.2f'%x for x in r) + '  mean %.2f' % np.mean(r), flush=True)
    if pn == 'p12': show('own samples', ev(lambda b: b['E0']))
    show('hand v1', ev(Hand(pat, False).to(dev)))
    for nm, m, lr in [('hand fitted', Hand(pat, True).to(dev), 0.02), (f'net h{a.hidden}', Net(pat, a.hidden).to(dev), 0.004)]:
        opt = torch.optim.Adam(m.parameters(), lr); st = a.steps if nm[0] == 'n' else a.steps//4; sch = torch.optim.lr_scheduler.CosineAnnealingLR(opt, st, lr*0.03); t0 = time.time()
        for it in range(st):
            i = torch.randint(0, n, (16384,), device=dev); b = {k: v[i] for k,v in T.items()}
            loss = ((shown(m(b),b) - shown(b['ref'],b))**2).mean(); opt.zero_grad(); loss.backward(); nn.utils.clip_grad_norm_(m.parameters(), 1.0); opt.step(); sch.step()
        r = ev(m); show(nm, r); np.savez(a.out.replace('.npz', f'_{pn}_{nm.split()[0]}.npz'), **{k: v.detach().cpu().numpy() for k,v in m.state_dict().items()})
        if nm[0] == 'h': print('   fitted constants', m.p.detach().exp().cpu().numpy().round(4), '%.0fs' % (time.time()-t0))
print('DONE')
