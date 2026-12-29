#!/usr/bin/env python3
#
# SPDX-License-Identifier: LGPL-2.1-or-later
# SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
#
"""Trains the network of version 3, which also reads what the finger did at every key. Needs a GPU, a T4 is enough.

Input, little-endian, repeated for each trace: i32 category + (weight in % << 8), i32 count, count * (i32 is right,
f32 cost, f32[42] features), count * (i32 number of keys, i8[keys * 22] GlideMatcher.keySigns * 31.75, padded to 4 bytes).
Four kinds of files: simulated traces, traces put together from recorded strokes, the same with the last key repeated as an
auxiliary letter, and recorded glides with small variations. --dev name:file: a name that begins with "real" decides when to
stop, so give it recorded glides of words that are in no other file. What is good for simulated traces only is worth
nothing: a network that was trained longer had 95 % there and nothing gained for real ones.

The result is a checkpoint, export_reranker.py makes the file for the app.
"""
import argparse,copy,gzip,struct,time,numpy as np,torch,torch.nn.functional as F
CAT=['plain1','plain2','plain3-4','plain5-7','char1','char2','word1','word2','inner1','inner2','sent1','sent2']
SHARE=[.20,.20,.16,.10,.09,.10,.05,.04,.02,.02,.06,.04]
K,F0,D,NK,MAGIC=16,42,22,16,0x4E524C47
def load(path,dev,limit=0):
    b=(gzip.open(path,'rb') if path.endswith('.gz') else open(path,'rb')).read(); d=np.frombuffer(b,'<i4'); fl=np.frombuffer(b,'<f4'); by=np.frombuffer(b,'i1')
    W=F0+2; p=0; n=len(d); pos=[]; kp=[]; kn=[]; kc=[]
    dl=memoryview(b).cast('i')
    while p<n:
        c=dl[p+1]; pos.append(p); p+=2+c*W; r=[0]*K; q=[0]*K
        for k in range(c):
            m=dl[p]; p+=1; r[k]=m; q[k]=p*4; p+=(m*D+3)//4
        kc.append(r); kp.append(q)
        if limit and len(pos)>=limit: break
    pos=np.array(pos); cnt=np.minimum(d[pos+1],K); m=len(pos); kc=np.array(kc,np.int64); kp=np.array(kp,np.int64)
    X=np.zeros((m,K,F0),np.float16); C=np.full((m,K),1e4,np.float32); L=np.zeros((m,K),bool)
    for k in range(K):
        s=np.nonzero(cnt>k)[0]; q=pos[s]+2+k*W; L[s,k]=d[q]>0; C[s,k]=fl[q+1]
        for i in range(0,len(s),200000): X[s[i:i+200000],k]=np.clip(fl[q[i:i+200000,None]+2+np.arange(F0)],-6e4,6e4)
    # all keys of all candidates behind each other
    tot=kc.sum(); start=np.concatenate([[0],np.cumsum(kc.reshape(-1))[:-1]]).reshape(m,K); keys=np.empty((tot,D),np.int8); src=kp.reshape(-1); num=kc.reshape(-1); st=start.reshape(-1)
    for j in range(NK):
        s=np.nonzero(num>j)[0]
        for i in range(0,len(s),1000000): keys[st[s[i:i+1000000]]+j]=by[src[s[i:i+1000000],None]+j*D+np.arange(D)]
    c=d[pos]; w=(c>>8)/100.; w[w==0]=1
    return [torch.from_numpy(a).to(dev) for a in (X,C,L,(c&255).astype(np.int64),w.astype(np.float32),keys,start.astype(np.int64),kc.astype(np.uint8))]
class Net(torch.nn.Module):
    def __init__(s,m,h1,h2,mean,inv,p1=48,p2=32,ctx=2,md=4.,usekeys=True):
        super().__init__(); s.md=md; s.ctx=ctx; s.uk=usekeys; s.p2=p2; own=F0+(2*p2 if usekeys else 0); d=own*(1+ctx); s.register_buffer('mean',mean); s.register_buffer('inv_std',inv)
        L=[('w1','b1',d,h1),('w2','b2',h1,h2),('w3','b3',h2,1)]+([('k1','c1',D,p1),('k2','c2',p1,p2)] if usekeys else [])
        for w,b,i,o in L: s.register_parameter(w,torch.nn.Parameter(torch.randn(m,i,o)*((2/i)**.5 if w!='w3' else .01))); s.register_parameter(b,torch.nn.Parameter(torch.zeros(m,1,o)))
    def forward(s,x,keys=None,mask=None):
        m,n,k,_=x.shape; x=(x-s.mean)*s.inv_std
        if s.uk:
            # keys [m,n,k,NK,D]
            h=keys.reshape(m,-1,D); h=F.silu(torch.baddbmm(s.c1,h,s.k1)); h=F.silu(torch.baddbmm(s.c2,h,s.k2)).view(m,n,k,-1,s.p2); q=mask.unsqueeze(-1)
            su=(h*q).sum(3)/4; mx=(h-1e3*(1-q)).amax(3).clamp(min=-1); x=torch.cat([x,su,mx],-1)
        x=torch.cat([x]+[x[...,i:i+1,:].expand_as(x) for i in range(s.ctx)],-1); h=x.reshape(m,n*k,-1)
        h=F.silu(torch.baddbmm(s.b1,h,s.w1)); h=F.silu(torch.baddbmm(s.b2,h,s.w2)); h=torch.baddbmm(s.b3,h,s.w3)
        return (s.md*torch.tanh(h/s.md)).view(m,n,k)
RN=[]
def main():
    p=argparse.ArgumentParser(); p.add_argument('out')
    for n in('sim','hand','echo','real','dev'): p.add_argument('--'+n,nargs='+',required=True)
    p.add_argument('--parts',type=float,nargs=4,default=[.5,.38,.08,.04]); p.add_argument('--h1',type=int,default=192); p.add_argument('--h2',type=int,default=96); p.add_argument('--p1',type=int,default=48); p.add_argument('--p2',type=int,default=32); p.add_argument('--models',type=int,default=5); p.add_argument('--nokeys',action='store_true')
    p.add_argument('--steps',type=int,default=30000); p.add_argument('--batch',type=int,default=512); p.add_argument('--lr',type=float,default=2e-3); p.add_argument('--wd',type=float,default=2e-2); p.add_argument('--guard',type=float,default=.5); p.add_argument('--noise',type=float,default=0.); p.add_argument('--drop',type=float,default=0.); p.add_argument('--stop',type=int,default=0); p.add_argument('--every',type=int,default=0); p.add_argument('--aux',type=float,default=1.); p.add_argument('--limit',type=int,default=0); a=p.parse_args()
    dev='cuda'; torch.manual_seed(1); T0=time.time(); share=torch.tensor(SHARE,device=dev); share[4:6]*=a.aux; parts=[]; w=[]
    for i,n in enumerate(('sim','hand','echo','real')):
        Q=[load(f,dev,a.limit) for f in getattr(a,n)]; off=0
        for q in Q: q[6]+=off; off+=len(q[5])
        Q=[torch.cat(t) for t in zip(*Q)]; X,C,L,c,g,_,_,_=Q; ww=g.clone()
        if n!='real': ww*=(share/torch.bincount(c,minlength=12).clamp(min=1))[c]
        right=L.gather(1,C.argmin(-1,keepdim=True))[:,0]; ww*=1+a.guard*((c<4)&right).float(); w.append(ww/ww.sum()*a.parts[i]); parts.append(Q); print(n,len(c),f'{time.time()-T0:.0f} s {torch.cuda.memory_allocated()>>20} MB',flush=True)
    off=0
    for q in parts: q[6]+=off; off+=len(q[5])
    X=torch.cat([q[0] for q in parts]);
    for q in parts: q[0]=None
    KEYS=torch.cat([q[5] for q in parts])
    for q in parts: q[5]=None
    C,L,ST,KN=[torch.cat([q[j] for q in parts]) for j in(1,2,6,7)]; del parts,Q; w=torch.cat(w); N=len(w); torch.cuda.empty_cache()
    devs=[(d.split(':')[0],load(d.split(':')[1],dev)) for d in a.dev]; ar=torch.arange(NK,device=dev)
    def fetch(keys,st,kn):
        mask=ar<kn.long().unsqueeze(-1); idx=(st.unsqueeze(-1)+ar).clamp(max=len(keys)-1); return keys[idx].float()/31.75*mask.unsqueeze(-1),mask.float()
    prob=w.sqrt(); prob/=prob.sum(); lw=w/prob; lw/=(lw*prob).sum(); cdf=prob.double().cumsum(0)
    sm=torch.randint(0,N,(200000,),device=dev); v=C[sm]<1e3; xs=X[sm].float()[v]; mean,std=xs.mean(0),xs.std(0); M=a.models
    net=Net(M,a.h1,a.h2,mean,1/std.clamp(min=1e-2),a.p1,a.p2,usekeys=not a.nokeys).to(dev); ema=copy.deepcopy(net)
    opt=torch.optim.AdamW(net.parameters(),a.lr,weight_decay=a.wd,fused=True); sch=torch.optim.lr_scheduler.OneCycleLR(opt,a.lr,total_steps=a.steps+1,pct_start=.08)
    def check(nn,tag):
        o=[]; tot=0; RN.clear()
        for name,(x,c,l,k,_,ky,st,kn) in devs:
            dl=[]
            with torch.no_grad():
                for i in range(0,len(x),1024):
                    kk,mm=fetch(ky,st[i:i+1024],kn[i:i+1024]); b=x[i:i+1024].float(); dl.append(nn(b.expand(M,*b.shape),kk.expand(M,*kk.shape),mm.expand(M,*mm.shape)).mean(0))
            e=c+torch.cat(dl)
            if name.startswith('real'):
                r=l.gather(1,e.argmin(-1,keepdim=True))[:,0].float(); nll=torch.logsumexp(-e,-1)-torch.logsumexp((-e).masked_fill(~l,-1e9),-1); g=_ ; g=g*(g>.35); v=100*(r*g).sum().item()/g.sum().item(); q=(nll.clamp(max=6)*g).sum().item()/g.sum().item(); o.append(f'{name} {v:.1f}/{q:.4f}'); RN.append(q); continue
            r=l.gather(1,(c+torch.cat(dl)).argmin(-1,keepdim=True))[:,0].float(); pres=[q for q in range(12) if (k==q).any()]; s=sum(SHARE[q] for q in pres); v=100*sum(SHARE[q]*r[k==q].mean().item() for q in pres)/s; o.append(f'{name} {v:.2f}'); tot+=v
        print(tag,' '.join(o),f'mean {tot/len(devs):.3f} | {time.time()-T0:.0f} s',flush=True); return -sum(RN)/len(RN) if RN else tot
    ks=KEYS[torch.randint(0,len(KEYS),(200000,),device=dev)].float()/31.75; KSTD=ks.std(0); KMEAN=ks.mean(0)
    check(net,'start'); run=0.; best=-1e9
    for st in range(1,a.steps+1):
        idx=torch.searchsorted(cdf,torch.rand(M*a.batch,device=dev,dtype=torch.double)*cdf[-1]).clamp(max=N-1).view(M,a.batch)
        kk,mm=fetch(KEYS,ST[idx],KN[idx]) if not a.nokeys else (None,None)
        xx=X[idx].float()
        if a.noise>0 and kk is not None:
            # the same finger for all candidates of a trace: an offset, and what differs from key to key
            z=torch.zeros_like(kk); z[...,:15]=a.noise*torch.randn(kk.shape[:-1]+(15,),device=dev)*(KSTD[:15]); kk=(kk+z)*mm.unsqueeze(-1)
        if a.drop>0:
            # sometimes one of the numbers is not there for the whole trace
            q=(torch.rand(M,a.batch,1,1,15,device=dev)<a.drop); mean_k=KMEAN[:15]; kk=torch.cat([torch.where(q,mean_k*mm.unsqueeze(-1),kk[...,:15]),kk[...,15:]],-1)
        c=C[idx]+net(xx,kk,mm); l=L[idx]; miss=torch.logsumexp(-c,-1)-torch.logsumexp((-c).masked_fill(~l,-1e9),-1); loss=(miss*lw[idx]).mean()*M
        opt.zero_grad(set_to_none=True); loss.backward(); torch.nn.utils.clip_grad_norm_(net.parameters(),5.*M**.5); opt.step(); sch.step()
        if st%10==0:
            run=loss.item()/M if run==0 else run*.98+.02*loss.item()/M
            with torch.no_grad():
                for q,r in zip(ema.parameters(),net.parameters()): q.lerp_(r,.01)
        if a.stop and st>=a.stop:
            check(ema,f'{st} loss {run:.4f} stop'); torch.save({'sd':{k:v.cpu() for k,v in ema.state_dict().items()},'a':vars(a)},a.out); print('done stopped',flush=True); return
        if st%(a.every or a.steps//20)==0:
            t=check(ema,f'{st} loss {run:.4f}')
            if t>best: best=t; torch.save({'sd':{k:v.half() if 0 else v.cpu() for k,v in ema.state_dict().items()},'a':vars(a)},a.out)
    print('done',a.out,best,flush=True)
main()
