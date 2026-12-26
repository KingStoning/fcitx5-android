#!/usr/bin/env python3
#
# SPDX-License-Identifier: LGPL-2.1-or-later
# SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
#
"""Builds glide_flypy.bin from the dictionaries of rime-wanxiang and the word list of jieba, see README.md"""
import argparse
import collections
import io
import math
import os
import tarfile
import unicodedata
import zipfile
import zlib

import numpy as np

from glide_model import Model, write_model

FILES = ['zi', 'jichu', 'duoyin', 'diming', 'mingren', 'yiren', 'cuoyin']
# names of places and people are rarer in messages than in the corpus of the dictionary
FILE_FACTOR = {'diming': 0.3, 'mingren': 0.3, 'yiren': 0.2}
MAX_SYLLABLES = 8

# Share of strokes with 1, 2, ... syllables
LENGTH_SHARE = {1: 0.25, 2: 0.45, 3: 0.20, 4: 0.09}
LONG_SHARE = 0.01
# How much of the probability of words with 1, 2, ... characters comes from jieba. Its counts repair words whose
# weight in the dictionary was lowered to steer the candidate order of Rime
JIEBA_SHARE = {1: 0.35, 2: 0.35, 3: 0.2, 4: 0.2}
# Both sources are closer to written than to spoken language. These words are still 3 to 60 times too rare or too
# frequent after blending, compared with film subtitles and two dialogue corpora; factors rounded by hand
SPOKEN_FACTOR = {
    20: '谢谢 客气 抱歉 知道 你好 没事',
    10: '吗 帮 电话 告诉 我要 多久 什么 去过 哪儿 那儿',
    5: '你 我 很 玩 哦 呀 钱 哪里 不错 听说 喜欢 明天 哪个 看看',
    3: '啊 找 哪 想 呢 那 没 真是 这么 怎么 我们 多少 时候 这里 那里 不用 找到 觉得 一下 名字 最好 清楚',
    0.3: '中 与 后 为',
    0.15: '得 再',
}
SPOKEN = {word: factor for factor, words in SPOKEN_FACTOR.items() for word in words.split()}
# A stroke with several words costs this much more per additional word (used for pruning only)
WORD_PENALTY = 2.0

BIGRAM_PRIOR = 1e-3
BIGRAM_POWER = 0.8

TONES = {c: base for base, chars in {
    'a': 'āáǎà', 'e': 'ēéěè', 'i': 'īíǐì', 'o': 'ōóǒò', 'u': 'ūúǔù', 'v': 'üǖǘǚǜ', 'n': 'ńňǹ', 'm': 'ḿ'
}.items() for c in chars}
INITIALS = {'zh': 'v', 'ch': 'i', 'sh': 'u'}
FINALS = {
    'iu': 'q', 'ei': 'w', 'uan': 'r', 'van': 'r', 'ue': 't', 've': 't', 'un': 'y', 'vn': 'y', 'uo': 'o', 'ie': 'p',
    'ong': 's', 'iong': 's', 'ai': 'd', 'en': 'f', 'eng': 'g', 'ang': 'h', 'an': 'j', 'ing': 'k', 'uai': 'k',
    'iang': 'l', 'uang': 'l', 'ou': 'z', 'ia': 'x', 'ua': 'x', 'ao': 'c', 'ui': 'v', 'in': 'b', 'iao': 'n', 'ian': 'm',
}


def flypy(pinyin):
    """pinyin with tone marks -> two letters of 小鹤双拼, None for anything else"""
    p = ''.join(TONES.get(c, c) for c in pinyin if not unicodedata.combining(c))
    p = {'ng': 'eng', 'n': 'en', 'm': 'me'}.get(p, p)
    if not p or not all('a' <= c <= 'z' for c in p):
        return None
    if p[0] in 'aoe':
        if len(p) == 1:
            return p + p
        if len(p) == 2:
            return p
        final = FINALS.get(p)
        return final and p[0] + final
    n = 2 if p[:2] in INITIALS else 1
    initial, final = INITIALS.get(p[:n], p[0]), p[n:]
    if len(final) != 1:
        final = FINALS.get(final)
    return final and initial + final


def open_text(path, names):
    """yields (name, lines) of the wanted files in a directory, zip or tar"""
    if os.path.isdir(path):
        found = {f: os.path.join(d, f) for d, _, files in sorted(os.walk(path)) for f in files if f in names}
        for name in names:
            with open(found[name], encoding='utf-8') as f:
                yield name, f
    elif zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as z:
            found = {os.path.basename(n): n for n in z.namelist()}
            for name in names:
                with z.open(found[name]) as f:
                    yield name, io.TextIOWrapper(f, 'utf-8')
    elif tarfile.is_tarfile(path):
        with tarfile.open(path) as t:
            for name in names:
                member = min(n for n in t.getnames() if n.endswith('/jieba/' + name))
                yield name, io.TextIOWrapper(t.extractfile(member), 'utf-8')
    else:
        with open(path, encoding='utf-8') as f:
            yield names[0], f


def read_wanxiang(path):
    """-> {(text, keys): weight}, {(syllable, aux code, character): weight}, phrases for the bigram"""
    words = collections.defaultdict(float)
    aux = collections.defaultdict(float)
    phrases = {}
    for name, lines in open_text(path, [f'{n}.pro.dict.yaml' for n in FILES]):
        kind = name.split('.')[0]
        factor = FILE_FACTOR.get(kind, 1.0)
        for line in lines:
            fields = line.rstrip('\n').split('\t')
            if line.startswith('#') or len(fields) < 3:
                continue
            text = fields[0]
            syllables = fields[1].split(' ')
            if len(text) != len(syllables) or len(text) > MAX_SYLLABLES or max(text) > '\uffff':
                continue
            try:
                weight = float(fields[2])
            except ValueError:
                continue
            codes = [flypy(s.partition(';')[0]) for s in syllables]
            if weight <= 0 or None in codes:
                continue
            keys = ''.join(codes)
            if keys == 'eg':
                # 嗯 read as ng, everybody types `en`
                weight *= 0.05
            words[text, keys] += weight * factor
            if kind == 'zi':
                # Rime only accepts the first two variants
                for code in syllables[0].partition(';')[2].split(',')[:2]:
                    if 1 <= len(code) <= 2 and all('a' <= c <= 'z' for c in code):
                        aux[keys, code, text] += weight
            elif factor == 1.0:
                phrases[text, keys] = max(phrases.get((text, keys), 0.0), weight)
    return words, aux, phrases


def read_jieba(path):
    counts = {}
    for _, lines in open_text(path, ['dict.txt']):
        for line in lines:
            fields = line.split()
            if len(fields) >= 2:
                counts[fields[0]] = float(fields[1])
    return counts


def probabilities(words, jieba):
    """-> {(text, keys): P}"""
    per_text = collections.defaultdict(float)
    for (text, _), w in words.items():
        per_text[text] += w
    total = collections.Counter()
    total_jieba = collections.Counter()
    for text, w in per_text.items():
        total[len(text)] += w
        total_jieba[len(text)] += jieba.get(text, 0.0)
    raw = {}
    for (text, keys), w in words.items():
        n = len(text)
        share = JIEBA_SHARE.get(n, 0.0)
        p = (1 - share) * w / total[n]
        if share:
            p += share * jieba.get(text, 0.0) * w / per_text[text] / total_jieba[n]
        raw[text, keys] = p * SPOKEN.get(text, 1.0)
    mass = collections.Counter()
    for (text, _), p in raw.items():
        mass[len(text)] += p
    long_total = sum(total[n] for n in total if n not in LENGTH_SHARE)
    return {
        (text, keys): p / mass[len(text)] *
        (LENGTH_SHARE.get(len(text)) or LONG_SHARE * total[len(text)] / long_total)
        for (text, keys), p in raw.items()
    }


def merge_codes(probability):
    """-> {keys: (cost, text)}"""
    total = collections.defaultdict(float)
    best = {}
    for (text, keys), p in probability.items():
        total[keys] += p
        if keys not in best or (-p, text) < best[keys]:
            best[keys] = (-p, text)
    return {k: (-math.log(p), best[k][1]) for k, p in total.items()}


def prune(codes, count):
    """Keeps the codes that save most compared with a stroke composed of two shorter words"""
    ranked = []
    kept = {}
    for keys, (cost, text) in codes.items():
        if len(keys) == 2:
            kept[keys] = (cost, text)
            continue
        composed = min((codes[keys[:i]][0] + codes[keys[i:]][0]
                        for i in range(2, len(keys), 2) if keys[:i] in codes and keys[i:] in codes), default=40.0)
        # two words that are found on their own are still harder to decode
        gain = max(composed + WORD_PENALTY + 1.0 - cost, 0.2)
        ranked.append((-math.exp(-cost) * gain, keys))
    ranked.sort()
    for _, keys in ranked[:max(count - len(kept), 0)]:
        kept[keys] = codes[keys]
    return kept


def bigram_ratio(phrases, probability, syllables, first):
    """P(next syllable | previous one) / P(next syllable) over word boundaries inside of 3 and 4 character entries"""
    cost = {k: -math.log(p) for k, p in probability.items() if len(k[0]) <= 3 and k in phrases or len(k[0]) == 1}
    index = {s: i for i, s in enumerate(syllables)}
    joint = np.zeros((len(syllables), len(syllables)))
    for (text, keys), weight in sorted(phrases.items()):
        n = len(text)
        if n not in (3, 4):
            continue
        best = [(0.0, 0)] + [(math.inf, 0)] * n
        for end in range(1, n + 1):
            for start in range(max(0, end - 3), end):
                if end - start < n:
                    c = best[start][0] + cost.get((text[start:end], keys[2 * start:2 * end]), math.inf)
                    if c < best[end][0]:
                        best[end] = (c, start)
        if best[n][0] == math.inf:
            continue
        cut = best[n][1]
        while cut:
            joint[index[keys[2 * cut - 2:2 * cut]], index[keys[2 * cut:2 * cut + 2]]] += weight
            cut = best[cut][1]
    joint /= joint.sum()
    marginal = joint.sum(0) + 1e-9
    marginal /= marginal.sum()
    ratio = (joint + BIGRAM_PRIOR * marginal) / (joint.sum(1, keepdims=True) + BIGRAM_PRIOR) / marginal
    ratio **= BIGRAM_POWER
    return ratio / (ratio * first).sum(1, keepdims=True)


def aux_entries(aux, syllables, min_weight=5.0):
    """Square root, because aux codes are typed when the wanted character is not the first candidate"""
    grouped = collections.defaultdict(lambda: collections.defaultdict(list))
    for (syllable, code, char), weight in aux.items():
        if weight >= min_weight and syllable in syllables:
            grouped[syllable][code].append((-math.sqrt(weight), char))
    for syllable, codes in sorted(grouped.items()):
        total = -sum(w for chars in codes.values() for w, _ in chars)
        for code, chars in sorted(codes.items()):
            yield syllable, code, -math.log(-sum(w for w, _ in chars) / total), min(chars)[1]


def build(wanxiang, jieba, path, count):
    words, aux, phrases = read_wanxiang(wanxiang)
    probability = probabilities(words, read_jieba(jieba))
    codes = prune(merge_codes(probability), count)
    syllables = sorted({k[i:i + 2] for k in codes for i in range(0, len(k), 2)} | {k[1][i:i + 2] for k in phrases
                                                                                  for i in range(0, len(k[1]), 2)})
    first = np.zeros(len(syllables))
    index = {s: i for i, s in enumerate(syllables)}
    for keys, (cost, _) in codes.items():
        first[index[keys[:2]]] += math.exp(-cost)
    ratio = bigram_ratio(phrases, probability, syllables, first / first.sum())
    size = write_model(path + '.tmp', [(k, c, t) for k, (c, t) in codes.items()], syllables, -np.log(ratio),
                       aux_entries(aux, set(syllables)))
    os.replace(path + '.tmp', path)
    model = Model(path)
    with open(path, 'rb') as f:
        deflated = len(zlib.compress(f.read(), 9))
    lengths = collections.Counter(len(k) // 2 for k in codes)
    print(f'{size} bytes, {deflated} deflated, {len(model.child_mask)} nodes, {len(codes)} codes '
          f'{dict(sorted(lengths.items()))}, {len(syllables)} syllables, {len(model.aux_a)} aux codes')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('wanxiang', help='rime-wanxiang-moqi-fuzhu.zip or its extracted directory')
    parser.add_argument('jieba', help='jieba-0.42.1.tar.gz or its dict.txt')
    parser.add_argument('output')
    parser.add_argument('--count', type=int, default=300000, help='number of codes')
    args = parser.parse_args()
    build(args.wanxiang, args.jieba, args.output, args.count)


if __name__ == '__main__':
    main()
