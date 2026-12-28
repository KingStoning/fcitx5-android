#!/usr/bin/env python3
#
# SPDX-License-Identifier: LGPL-2.1-or-later
# SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
#
"""Self-test: python3 test_model.py [glide_flypy.bin]"""
import math
import os
import struct
import sys
import tempfile

from build_model import flypy
from glide_model import Model, write_model

PINYIN = {
    'nǐ': 'ni', 'hǎo': 'hc', 'shuāng': 'ul', 'zhuī': 'vv', 'chī': 'ii', 'xióng': 'xs', 'lüè': 'lt', 'nǚ': 'nv',
    'jú': 'ju', 'quán': 'qr', 'yuè': 'yt', 'guāi': 'gk', 'míng': 'mk', 'ài': 'ai', 'áng': 'ah', 'a': 'aa',
    'èr': 'er', 'ń': 'en', 'ńg': 'eg', 'ō': 'oo', 'dià': 'dx', 'huà': 'hx', 'wǒ': 'wo', 'sī;': None, '': None,
}

SHIPPED_TARGETS = [
    ('xtxi', '学习'), ('uijm', '事件'), ('uijm', '时间'), ('uijm', '实践'),
    ('tade', '她的'), ('tade', '它的'), ('tamf', '它们'), ('nage', '哪个'),
    ('viui', '知识'), ('vidc', '指导'), ('uiji', '实际'), ('jiui', '及时'),
    ('lmjp', '链接'), ('rfwu', '人物'), ('jkdm', '经典'), ('yixx', '以下'),
    ('yiww', '一位'), ('gszo', '工作'), ('keyi', '可以'), ('qiui', '其实'),
    ('dedc', '得到'), ('hdzi', '孩子'),
]


def close(a, b, unit):
    assert abs(a - b) <= unit / 2 + 1e-6, (a, b)


def round_trip():
    words = [('nihc', 5.0, '你好'), ('ni', 2.0, '你'), ('nihc', 6.0, '拟好'), ('a', 1.0, 'a'), ('zz', 99.0, '𠮷')]
    bigram = {('ni', 'hc'): -1.5, ('hc', 'ni'): 30.0}
    aux = [('ni', 'rx', 0.5, '你'), ('ni', 'r', 2.0, '伱'), ('hc', 'nz', 0.1, '好')]
    pairs = {'nihc': (0.4, 1.2, -0.2, {'zz': -2.0, 'ni': 1.0}), 'ni': (0.8, 0.0, 0.0, {'zz': 0.0})}
    homophones = [('nihc', 1.2, '拟好'), ('nihc', 0.4, '泥蒿')]
    fd, path = tempfile.mkstemp()
    os.close(fd)
    try:
        write_model(path, words, ['ni', 'hc'], bigram, aux, pairs, homophones)
        with open(path, 'rb') as f:
            first = f.read()
        write_model(path, words[::-1], ['hc', 'ni'], bigram, aux[::-1],
                    dict(sorted(pairs.items())), homophones[::-1])
        with open(path, 'rb') as f:
            assert f.read() == first, 'the order of the input changes the file'
        m = Model(path)
        assert m.version == 3
        assert [w[0] for w in m.words()] == ['a', 'ni', 'zz', 'nihc']
        cost, text = m.lookup('nihc')
        assert text == '你好'
        close(cost, -math.log(math.exp(-5) + math.exp(-6)), m.cost_unit)
        assert m.lookup('zz')[1] == '𠮷' and m.cost[m.node('zz')] == 254
        assert m.lookup('nih') is None and m.node('nih') > 0 and m.node('b') == -1
        close(m.adjustment('ni', 'hc'), -1.5, m.cost_unit)
        close(m.adjustment('hc', 'ni'), 127 * m.cost_unit, m.cost_unit)
        assert [(c, t) for c, _, t in m.aux('ni')] == [('rx', '你'), ('r', '伱')]
        for previous, following, cost, listed in (('nihc', 'zz', -2.0, True), ('nihc', 'ni', 1.0, True),
                                                  ('nihc', 'a', 0.4, False), ('ni', 'ni', 0.8, False)):
            close(m.pair(previous, following)[0], cost, m.cost_unit)
            assert m.pair(previous, following)[1] == listed, (previous, following)
        assert m.pair('zz', 'ni') is None
        close(m.end('nihc')[0], 1.2, m.cost_unit)
        close(m.end('nihc')[1], -0.2, m.cost_unit)
        assert m.end('zz') is None
        homs = m.homophones('nihc')
        assert [t for _, t in homs] == ['泥蒿', '拟好'], homs
        close(homs[0][0], 0.4, m.cost_unit)
        close(homs[1][0], 1.2, m.cost_unit)
        assert m.homophones('ni') == []
        # v2 backward compatibility (version=2, H=0, HT=0)
        write_model(path, [('hello', 3.0, 'hello')])
        with open(path, 'rb') as f:
            raw = bytearray(f.read())
        struct.pack_into('<I', raw, 4, 2)
        with open(path, 'wb') as f:
            f.write(raw)
        m2 = Model(path)
        assert m2.version == 2 and m2.lookup('hello')[1] == 'hello' and m2.homophones('hello') == []
    finally:
        os.remove(path)


def shipped(path):
    m = Model(path)
    for keys, text in {'nihc': '你好', 'womf': '我们', 'vidc': '知道', 'de': '的', 'ui': '是', 'mktm': '明天'}.items():
        assert m.lookup(keys)[1] == text, (keys, m.lookup(keys))
    for syllable, code, char in (('ni', 'rx', '你'), ('de', 'bu', '的'), ('ui', 'oz', '是')):
        assert min(m.aux(syllable), key=lambda e: e[1])[::2] == (code, char), syllable
    for previous, following in (('ni', 'ii'), ('ii', 'le'), ('le', 'ma'), ('ui', 'ufme'), ('wo', 'zd'), ('vidc', 'le')):
        cost, listed = m.pair(previous, following)
        assert listed and cost < 0, (previous, following)
    for last, others in (('le', 'zd'), ('ma', 'bu'), ('ba', 'gf')):
        assert m.end(last)[0] < 0 < m.end(others)[0] and m.end(last)[1] > 0 > m.end(others)[1], (last, others)
    total = 0.0
    first = [0.0] * len(m.codes)
    for keys, cost, text in m.words():
        assert len(keys) == 2 * len(text), keys
        assert all(keys[i:i + 2] in m.code_index for i in range(0, len(keys), 2)), keys
        total += math.exp(-cost)
        first[m.code_index[keys[:2]]] += math.exp(-cost)
    assert 0.8 < total <= 1.03, total
    for i, previous in enumerate(m.codes):
        row = sum(p * math.exp(-m.cost_unit * int(b)) for p, b in zip(first, m.bigram[i])) / total
        assert 0.95 < row < 1.05, (previous, row)
    syl_chars = {}
    for s, syllable in enumerate(m.codes):
        aux = m.aux(syllable)
        assert not aux or 0.9 < sum(math.exp(-c) for _, c, _ in aux) < 1.1, syllable
        for e in range(m.aux_start[s] + 1, m.aux_start[s + 1]):
            assert m.aux_a[e - 1] <= m.aux_a[e], (syllable, e)
        syl_chars[syllable] = {ch for _, _, ch in aux}
    if m.version >= 3:
        assert len(m.hom_node) >= 20000, len(m.hom_node)
        for keys, target in SHIPPED_TARGETS:
            found = m.lookup(keys)
            assert found is not None, (keys, target)
            homs = {txt for _, txt in m.homophones(keys)}
            assert found[1] == target or target in homs, (keys, target, found[1], homs)
            for idx, ch in enumerate(target):
                syl = keys[2 * idx:2 * idx + 2]
                assert ch in syl_chars[syl], (keys, target, syl, ch)
    print(f'{path}: v{m.version}, {len(m.hom_node)} homophones, words add up to {total:.3f}')


def main():
    for pinyin, code in PINYIN.items():
        assert flypy(pinyin) == code, (pinyin, flypy(pinyin))
    round_trip()
    default = os.path.join(os.path.dirname(os.path.abspath(__file__)), '../../app/src/main/res/raw/glide_flypy.bin')
    shipped(sys.argv[1] if len(sys.argv) > 1 else default)
    print('ok')


if __name__ == '__main__':
    main()
