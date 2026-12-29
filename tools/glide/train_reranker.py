#!/usr/bin/env python3
#
# SPDX-License-Identifier: LGPL-2.1-or-later
# SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
#
"""Trains glide_reranker.bin on candidate lists exported from the decoder. Uses a GPU if there is one.

Input, little-endian, repeated: i32 category + (weight in % << 8), i32 count, count * (i32 is right, f32 cost, f32[42]
features). Several candidates may be right: other codes for the same text. Files: simulated traces to train on and to check,
traces of new words drawn with pieces of recorded strokes, recorded glides themselves, glides that repeat the last key as
an auxiliary letter, and drawn traces to check. A recorded glide weighs less the further it is off the keys that were
wanted: nobody should pay for a slip of the finger.

--init goes on from an earlier network, and --mix goes only part of the way from there to the new one.
"""
import argparse
import copy
import struct
import time

import numpy as np
import torch
import torch.nn.functional as F

CATEGORIES = ['plain1', 'plain2', 'plain3-4', 'plain5-7', 'char1', 'char2', 'word1', 'word2', 'inner1', 'inner2',
              'sent1', 'sent2']
# assumed share of each kind of glide
SHARE = [.20, .20, .16, .10, .09, .10, .05, .04, .02, .02, .06, .04]
K, F0 = 16, 42
MAGIC = 0x4E524C47


def load(path):
    data = np.fromfile(path, dtype='<i4')
    cats, xs, costs, labels, weights = [], [], [], [], []
    pos = 0
    while pos < len(data):
        n = int(data[pos + 1])
        rows = data[pos + 2:pos + 2 + n * (F0 + 2)].reshape(n, F0 + 2)
        x, c = np.zeros((K, F0), np.float32), np.full(K, 1e4, np.float32)
        c[:n] = np.ascontiguousarray(rows[:, 1]).view('<f4')
        x[:n] = np.ascontiguousarray(rows[:, 2:]).view('<f4')
        cats.append(int(data[pos]) & 255)
        weights.append((int(data[pos]) >> 8) / 100 or 1.0)
        xs.append(x)
        costs.append(c)
        ok = np.zeros(K, bool)
        ok[:n] = rows[:, 0] > 0
        labels.append(ok)
        pos += 2 + n * (F0 + 2)
    weights = np.array(weights, np.float32)
    return [torch.from_numpy(np.array(a)) for a in (cats, xs, costs, labels, weights)]


class Ensemble(torch.nn.Module):
    def __init__(self, models, context, h1, h2, max_delta, mean, inv_std):
        super().__init__()
        self.max_delta = max_delta
        self.context = context
        d_in = F0 * (1 + context)
        self.register_buffer('mean', mean)
        self.register_buffer('inv_std', inv_std)
        for i, (a, b) in enumerate(((d_in, h1), (h1, h2), (h2, 1)), 1):
            scale = (2 / a) ** 0.5 if i < 3 else 0.01
            self.register_parameter(f'w{i}', torch.nn.Parameter(torch.randn(models, a, b) * scale))
            self.register_parameter(f'b{i}', torch.nn.Parameter(torch.zeros(models, 1, b)))

    def forward(self, x):
        """[models, traces, candidates, features] -> change of the costs"""
        # the network sees the best candidates next to the one it judges
        x = torch.cat([x] + [x[..., i:i + 1, :].expand_as(x) for i in range(self.context)], -1)
        m, n, k, d = x.shape
        h = ((x - self.mean) * self.inv_std).reshape(m, n * k, d)
        h = F.silu(torch.baddbmm(self.b1, h, self.w1))
        h = F.silu(torch.baddbmm(self.b2, h, self.w2))
        h = torch.baddbmm(self.b3, h, self.w3)
        return (self.max_delta * torch.tanh(h / self.max_delta)).view(m, n, k)


def accuracy(costs, labels, cats):
    right = labels.gather(1, costs.argmin(-1, keepdim=True))[:, 0].float()
    return [100 * right[cats == c].mean().item() if (cats == c).any() else float('nan') for c in range(len(SHARE))]


def read(path, model):
    b = open(path, 'rb').read()
    _, _, m, d, h1, h2, _, _ = struct.unpack('<6I2f', b[:32])
    v, at = np.frombuffer(b[32:], '<f4').copy(), 0

    def take(*shape):
        nonlocal at
        n = int(np.prod(shape))
        at += n
        return torch.from_numpy(v[at - n:at].reshape(shape).copy())
    s = {'mean': take(d), 'inv_std': take(d)}
    parts = [[(take(o, i).T, take(1, o)) for i, o in ((d, h1), (h1, h2), (h2, 1))] for _ in range(m)]
    for j in range(3):
        s[f'w{j + 1}'] = torch.stack([q[j][0] for q in parts])
        s[f'b{j + 1}'] = torch.stack([q[j][1] for q in parts])
    model.load_state_dict(s)


def write(path, model, blend):
    s = {k: v.detach().cpu().numpy().astype('<f4') for k, v in model.state_dict().items()}
    m, d, h1 = s['w1'].shape
    h2 = s['w2'].shape[2]
    out = struct.pack('<6I2f', MAGIC, 2, m, d, h1, h2, model.max_delta, blend) + s['mean'].tobytes() + s['inv_std'].tobytes()
    for i in range(m):
        for layer in (1, 2, 3):
            # the app wants rows of the output
            out += np.ascontiguousarray(s[f'w{layer}'][i].T).tobytes() + s[f'b{layer}'][i].tobytes()
    with open(path, 'wb') as f:
        f.write(out)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('train')
    p.add_argument('dev')
    p.add_argument('hand')
    p.add_argument('real')
    p.add_argument('echo')
    p.add_argument('hdev')
    p.add_argument('out')
    p.add_argument('--init')
    p.add_argument('--mix', type=float, default=1.0)
    p.add_argument('--parts', type=float, nargs=4, default=[.55, .33, .03, .09])
    p.add_argument('--minutes', type=float, default=60)
    p.add_argument('--epochs', type=int, default=30)
    p.add_argument('--models', type=int, default=5)
    p.add_argument('--context', type=int, default=2, help='how many of the best candidates it sees, up to 3')
    p.add_argument('--h1', type=int, default=192)
    p.add_argument('--h2', type=int, default=96)
    p.add_argument('--max-delta', type=float, default=4.0)
    p.add_argument('--batch', type=int, default=512)
    p.add_argument('--lr', type=float, default=2e-3)
    p.add_argument('--guard', type=float, default=0.5, help='extra weight of plain glides that were right before')
    a = p.parse_args()
    torch.manual_seed(1)
    device = 'cuda' if torch.cuda.is_available() else 'cpu'
    files = [load(f) for f in (a.train, a.hand, a.real, a.echo)]
    source = torch.cat([torch.full((len(f[0]),), i) for i, f in enumerate(files)]).to(device)
    cats, x, cost, label, given = [torch.cat(t).to(device) for t in zip(*files)]
    print('traces', [len(f[0]) for f in files], flush=True)
    del files
    dcats, dx, dcost, dlabel, _ = [t.to(device) for t in load(a.dev)]
    hcats, hx, hcost, hlabel, _ = [t.to(device) for t in load(a.hdev)]
    n = len(cats)
    print(f'{device}: {n} traces to train on, {len(dcats)} to check', flush=True)
    valid = cost < 1e3
    mean, std = x[valid].mean(0), x[valid].std(0)
    model = Ensemble(a.models, a.context, a.h1, a.h2, a.max_delta, mean.repeat(1 + a.context),
                     (1 / std.clamp(min=1e-2)).repeat(1 + a.context)).to(device)
    if a.init:
        read(a.init, model)
    right = label.gather(1, cost.argmin(-1, keepdim=True))[:, 0]
    weight = torch.zeros(n, device=device)
    for i, part in enumerate(a.parts):
        here = source == i
        w = given.clone()
        if i != 2:
            count = torch.bincount(cats[here], minlength=len(SHARE)).clamp(min=1).float()
            w *= (torch.tensor(SHARE, device=device) / count)[cats]
        w *= 1 + a.guard * ((cats < 4) & right).float()
        weight[here] = w[here] / w[here].sum() * part * n
    weight /= weight.mean()
    opt = torch.optim.AdamW(model.parameters(), a.lr, weight_decay=2e-2)
    steps = a.epochs * (n // a.batch)
    sched = torch.optim.lr_scheduler.OneCycleLR(opt, a.lr, total_steps=steps + 1, pct_start=.1)
    share = torch.tensor(SHARE, device=device)
    average, averaged = None, 0
    base = accuracy(dcost, dlabel, dcats)
    print('before', ' '.join(f'{c} {v:.2f}' for c, v in zip(CATEGORIES, base)), flush=True)
    start = time.time()
    best = (sum(s * v for s, v in zip(SHARE, base)), None, 0.0)

    def check(net, tag):
        nonlocal best
        out = []
        for xx, cc, ll, kk in ((dx, dcost, dlabel, dcats), (hx, hcost, hlabel, hcats)):
            with torch.no_grad():
                delta = torch.cat([net(b.expand(a.models, *b.shape)).mean(0) for b in xx.split(4096)])
            out.append(accuracy(cc + delta, ll, kk))
        sim, hand = [sum(s * v for s, v in zip(SHARE, o) if v == v) for o in out]
        total = .5 * sim + .5 * hand
        mark = ''
        if total > best[0]:
            best, mark = (total, copy.deepcopy(net), 1.0), '*'
        print(f'{tag} simulated {sim:.3f} real strokes {hand:.3f} {mark}', flush=True)

    best = (0.0, None, 1.0)
    check(model, 'start')

    step = 0
    for epoch in range(a.epochs):
        # every network sees the traces in another order
        order = torch.stack([torch.randperm(n, device=device) for _ in range(a.models)])
        total = 0.0
        for i in range(0, n - a.batch + 1, a.batch):
            idx = order[:, i:i + a.batch]
            c = cost[idx] + model(x[idx])
            # several candidates may be right: the same text with other codes
            miss = torch.logsumexp(-c, -1) - torch.logsumexp((-c).masked_fill(~label[idx], -1e9), -1)
            loss = (miss * weight[idx]).mean()
            opt.zero_grad(set_to_none=True)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 5.0)
            opt.step()
            sched.step()
            total += loss.item()
            step += 1
        if epoch >= a.epochs * .6:
            state = model.state_dict()
            if average is None:
                average = copy.deepcopy(model)
            averaged += 1
            with torch.no_grad():
                for k, v in average.state_dict().items():
                    v.lerp_(state[k], 1 / averaged)
        if True:
            print(f'epoch {epoch + 1} loss {total / (n // a.batch):.4f} {time.time() - start:.0f} s', flush=True)
            check(model, f'epoch {epoch + 1}')
            if average is not None:
                check(average, 'average')
        if time.time() - start > a.minutes * 60:
            break
    if best[1] is None:
        print('nothing better than the costs without a network')
        return
    if a.init and a.mix < 1:
        old = Ensemble(a.models, a.context, a.h1, a.h2, a.max_delta, mean.repeat(1 + a.context),
                       mean.repeat(1 + a.context)).to(device)
        read(a.init, old)
        with torch.no_grad():
            for k, v in best[1].state_dict().items():
                v.lerp_(old.state_dict()[k], 1 - a.mix)
    write(a.out, best[1], best[2])
    print(f'{a.out}: total {best[0]:.3f}, blend {best[2]}')


if __name__ == '__main__':
    main()
