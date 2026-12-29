#!/usr/bin/env python3
#
# SPDX-License-Identifier: LGPL-2.1-or-later
# SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
#
"""export_reranker.py checkpoint glide_reranker.bin: version 3 of the file, see GlideNeuralReranker.loadWithKeys"""
import torch,struct,sys,numpy as np
q=torch.load(sys.argv[1],map_location='cpu'); s={k:v.float().numpy().astype('<f4') for k,v in q['sd'].items()}
m,d,h1=s['w1'].shape; h2=s['w2'].shape[2]; _,D,p1=s['k1'].shape; p2=s['k2'].shape[2]; own=42+2*p2; assert d%own==0
o=struct.pack('<6I2f4I',0x4E524C47,3,m,42,h1,h2,4.,1.,D,p1,p2,d//own)+s['mean'].tobytes()+s['inv_std'].tobytes()
for i in range(m):
    for w,b in(('k1','c1'),('k2','c2'),('w1','b1'),('w2','b2'),('w3','b3')): o+=np.ascontiguousarray(s[w][i].T).tobytes()+s[b][i].tobytes()
open(sys.argv[2],'wb').write(o); print(sys.argv[2],len(o)>>10,'KB')
