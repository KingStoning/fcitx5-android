#!/usr/bin/env python3
#
# SPDX-License-Identifier: LGPL-2.1-or-later
# SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
#
"""Deterministically augments a v2 (or existing v3) glide_flypy.bin to v3 with secondary word homophones.

Pure Python standard library (no numpy required). Re-running on an already-v3 model strips the
existing v3 suffix first so the output is completely idempotent.
"""
import argparse
import array
import collections
import io
import math
import os
import struct
import sys
import unicodedata
import zipfile
import zlib

from glide_model import COST_CLAMPED, COST_NONE, HEADER, MAGIC, VERSION

FILES = ['jichu', 'duoyin', 'diming', 'mingren', 'yiren', 'cuoyin']
FILE_FACTOR = {'diming': 0.3, 'mingren': 0.3, 'yiren': 0.2}
# Words that are much rarer than their homophones are the ones that need an auxiliary code: 消逝 has 0.7 % of the weight
# of 小时. A word that is missing here cannot be recognized with one at all.
MAX_PER_NODE = {2: 16, 3: 6, 4: 4}
HIGH_WEIGHT_2CHAR_CAP = 16
DEFAULT_MAX_HOMOPHONES = 200000
DEFAULT_MIN_WEIGHT = 60.0
DEFAULT_MIN_RATIO = 0.0003
HIGH_WEIGHT_THRESHOLD = 1500.0
HIGH_WEIGHT_MIN_RATIO = 0.0001

INITIALS = {'zh': 'v', 'ch': 'i', 'sh': 'u'}
FINALS = {
    'iu': 'q', 'ei': 'w', 'uan': 'r', 'van': 'r', 'ue': 't', 've': 't', 'un': 'y', 'vn': 'y', 'uo': 'o', 'ie': 'p',
    'ong': 's', 'iong': 's', 'ai': 'd', 'en': 'f', 'eng': 'g', 'ang': 'h', 'an': 'j', 'ing': 'k', 'uai': 'k',
    'iang': 'l', 'uang': 'l', 'ou': 'z', 'ia': 'x', 'ua': 'x', 'ao': 'c', 'ui': 'v', 'in': 'b', 'iao': 'n', 'ian': 'm',
}


def flypy(pinyin):
    """pinyin with tone marks -> two letters of 小鹤双拼, None for anything else"""
    p = unicodedata.normalize('NFD', pinyin).replace('u\u0308', 'v')
    p = ''.join(c for c in p if not unicodedata.combining(c))
    p = {'ng': 'eng', 'n': 'en', 'm': 'me'}.get(p, p)
    if not p or not all('a' <= c <= 'z' for c in p):
        return None
    if p == 'hm':
        return 'hm'
    if p[0] in 'aoe':
        if len(p) == 1:
            return p + p
        if len(p) == 2:
            return p
        final = FINALS.get(p)
        return final and p[0] + final
    n = 2 if p[:2] in INITIALS else 1
    initial, final = INITIALS.get(p[:n], p[0]), p[n:]
    if len(final) == 1:
        if final not in 'aeiouv':
            return None
    else:
        final = FINALS.get(final)
    return final and initial + final


def _pack_u32(values):
    arr = array.array('I', values)
    if sys.byteorder != 'little':
        arr.byteswap()
    return arr.tobytes()


def _quantize(cost, unit):
    q = int(math.floor(cost / unit + 0.5))
    return min(max(q, 0), COST_CLAMPED)


def _open_dict_lines(wanxiang_path, names):
    if os.path.isdir(wanxiang_path):
        found = {f: os.path.join(d, f) for d, _, files in sorted(os.walk(wanxiang_path)) for f in files if f in names}
        for name in names:
            with open(found[name], encoding='utf-8') as f:
                yield name, f
    elif zipfile.is_zipfile(wanxiang_path):
        with zipfile.ZipFile(wanxiang_path) as z:
            found = {os.path.basename(n): n for n in z.namelist()}
            for name in names:
                with z.open(found[name]) as f:
                    yield name, io.TextIOWrapper(f, 'utf-8')
    else:
        raise ValueError(f'unsupported wanxiang source: {wanxiang_path}')


def parse_v2_base(data):
    """Parses header and v2 body bytes (stripping any existing v3 suffix) and reconstructs trie words."""
    if len(data) < HEADER:
        raise ValueError('model header truncated')
    (magic, version, n, w, t, s, a, unit,
     contexts, following, pairs, homs, hom_t) = struct.unpack_from('<7If5I', data, 0)
    if magic != MAGIC or not 1 <= version <= VERSION:
        raise ValueError(f'unsupported glide model magic/version: {magic:#x} v{version}')
    pair_starts = contexts + 1 if contexts else 0
    v2_body_size = (
        5 * n + w + 2 * t +
        2 * s + s * s + 2 * (s + 1) + 5 * a +
        7 * contexts + 4 * pair_starts + 4 * following + 3 * pairs
    )
    expected_total = HEADER + v2_body_size + 6 * homs + 2 * hom_t
    if len(data) != expected_total:
        raise ValueError(f'unexpected model size {len(data)} (expected {expected_total})')

    v2_body = data[HEADER:HEADER + v2_body_size]

    # Reconstruct trie keys -> (node_index, word_cost, primary_text)
    pos = HEADER
    child_mask = array.array('I')
    child_mask.frombytes(data[pos:pos + 4 * n])
    if sys.byteorder != 'little':
        child_mask.byteswap()
    pos += 4 * n
    cost = data[pos:pos + n]
    pos += n
    text_len = data[pos:pos + w]
    pos += w
    text_raw = data[pos:pos + 2 * t]

    names = [''] * n
    next_idx = 1
    words_by_keys = {}
    word_idx = 0
    text_pos = 0
    for i in range(n):
        name = names[i]
        m = child_mask[i]
        if m:
            for c in range(26):
                if (m >> c) & 1:
                    names[next_idx] = name + chr(97 + c)
                    next_idx += 1
        if cost[i] != COST_NONE:
            tl = text_len[word_idx]
            txt = text_raw[text_pos:text_pos + 2 * tl].decode('utf-16-le')
            text_pos += 2 * tl
            word_idx += 1
            words_by_keys[name] = (i, cost[i] * unit, txt)

    if next_idx != n or word_idx != w or text_pos != 2 * t:
        raise ValueError('corrupt trie or text table in base model')

    header_fields = (n, w, t, s, a, unit, contexts, following, pairs)
    return header_fields, v2_body, words_by_keys


def read_wanxiang_multisyllable(wanxiang_path, valid_keys):
    """Reads 2..4 char word weights from rime-wanxiang dicts for keys present in valid_keys."""
    dict_words = collections.defaultdict(lambda: collections.defaultdict(float))
    names = [f'{kind}.pro.dict.yaml' for kind in FILES]
    for name, lines in _open_dict_lines(wanxiang_path, names):
        kind = name.split('.')[0]
        factor = FILE_FACTOR.get(kind, 1.0)
        for line in lines:
            if line.startswith('#'):
                continue
            fields = line.rstrip('\n').split('\t')
            if len(fields) < 3:
                continue
            text = fields[0]
            nchars = len(text)
            if not 2 <= nchars <= 4 or max(text) > '\uffff':
                continue
            syllables = fields[1].split(' ')
            if len(syllables) != nchars:
                continue
            try:
                weight = float(fields[2])
            except ValueError:
                continue
            if weight <= 0:
                continue
            codes = [flypy(s.partition(';')[0]) for s in syllables]
            if None in codes:
                continue
            keys = ''.join(codes)
            if keys in valid_keys:
                dict_words[keys][text] += weight * factor
    return dict_words


def select_homophones(words_by_keys, dict_words, unit, max_homophones=DEFAULT_MAX_HOMOPHONES,
                      min_ratio=DEFAULT_MIN_RATIO, min_weight=DEFAULT_MIN_WEIGHT):
    """Selects top secondary homophones for ambiguous 2..4 char trie words.

    Returns list of (node_index, q_delta, text, units_bytes) sorted by node_index ascending,
    and within each node by (q_delta, -weight, text) so highest-frequency homophone comes first.
    """
    candidates = []
    for keys, weights in dict_words.items():
        node_i, wcost, primary = words_by_keys[keys]
        nchars = len(primary)
        if not 2 <= nchars <= 4:
            continue
        primary_w = weights.get(primary, 0.0)
        total_w = sum(weights.values())
        if total_w <= 0.0:
            continue
        ref_w = primary_w if primary_w > 0.0 else max(weights.values())
        secondary = [
            (w, txt) for txt, w in weights.items()
            if txt != primary and len(txt) == nchars and w >= min_weight
        ]
        if not secondary:
            continue
        secondary.sort(key=lambda item: (-item[0], item[1]))
        base_cap = MAX_PER_NODE[nchars]
        kept = 0
        for w, txt in secondary:
            is_high = w >= HIGH_WEIGHT_THRESHOLD
            cap = HIGH_WEIGHT_2CHAR_CAP if (nchars == 2 and is_high) else base_cap
            if kept >= cap:
                break
            req_ratio = min(min_ratio, HIGH_WEIGHT_MIN_RATIO) if is_high else min_ratio
            ratio = w / ref_w
            if ratio < req_ratio:
                if not is_high:
                    break
                continue
            eff_p = math.exp(-wcost) * (w / total_w)
            delta = max(0.0, -math.log(ratio))
            candidates.append((eff_p, node_i, delta, w, txt))
            kept += 1

    candidates.sort(key=lambda item: (-item[0], item[1], item[4]))
    selected = candidates[:max_homophones]
    entries = []
    for _, node_i, delta, w, txt in selected:
        units = txt.encode('utf-16-le')
        q_delta = _quantize(delta, unit)
        entries.append((node_i, q_delta, -w, txt, units))
    entries.sort()
    return [(ni, qd, txt, units) for ni, qd, _, txt, units in entries]


def augment(model_path, wanxiang_path, output_path=None, max_homophones=DEFAULT_MAX_HOMOPHONES,
            min_ratio=DEFAULT_MIN_RATIO, min_weight=DEFAULT_MIN_WEIGHT):
    """Augments model_path (v2 or v3) to v3 and writes atomically to output_path (default: model_path)."""
    out_path = output_path or model_path
    with open(model_path, 'rb') as f:
        data = f.read()

    (n, w, t, s, a, unit, contexts, following, pairs), v2_body, words_by_keys = parse_v2_base(data)
    valid_keys = {k for k, (_, _, txt) in words_by_keys.items() if 2 <= len(txt) <= 4}
    dict_words = read_wanxiang_multisyllable(wanxiang_path, valid_keys)
    entries = select_homophones(
        words_by_keys, dict_words, unit,
        max_homophones=max_homophones, min_ratio=min_ratio, min_weight=min_weight,
    )

    hom_text_bytes = b''.join(e[3] for e in entries)
    header = struct.pack(
        '<7If5I',
        MAGIC, VERSION, n, w, t, s, a, unit, contexts, following, pairs,
        len(entries), len(hom_text_bytes) // 2,
    ).ljust(HEADER, b'\0')

    v3_suffix = b''.join([
        _pack_u32(e[0] for e in entries),
        bytes(e[1] for e in entries),
        bytes(len(e[3]) // 2 for e in entries),
        hom_text_bytes,
    ])
    out = header + v2_body + v3_suffix

    tmp_path = out_path + '.tmp'
    with open(tmp_path, 'wb') as f:
        f.write(out)
    os.replace(tmp_path, out_path)

    deflated = len(zlib.compress(out, 9))
    by_len = collections.Counter(len(e[2]) for e in entries)
    print(f'{out_path}: {len(out)} bytes ({len(v3_suffix)} v3 bytes), {deflated} deflated, '
          f'{len(entries)} homophones ({len(hom_text_bytes) // 2} UTF-16 units) {dict(sorted(by_len.items()))}')
    return len(out), len(entries)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('model', help='existing v2 or v3 glide_flypy.bin')
    parser.add_argument('wanxiang', help='rime-wanxiang-moqi-fuzhu.zip or extracted directory')
    parser.add_argument('output', nargs='?', help='output path (defaults to updating model in place)')
    parser.add_argument('--max-homophones', type=int, default=DEFAULT_MAX_HOMOPHONES,
                        help=f'maximum secondary homophone entries (default: {DEFAULT_MAX_HOMOPHONES})')
    parser.add_argument('--min-ratio', type=float, default=DEFAULT_MIN_RATIO,
                        help=f'minimum secondary/primary weight ratio (default: {DEFAULT_MIN_RATIO})')
    parser.add_argument('--min-weight', type=float, default=DEFAULT_MIN_WEIGHT,
                        help=f'minimum Wanxiang dictionary weight (default: {DEFAULT_MIN_WEIGHT})')
    args = parser.parse_args()
    augment(args.model, args.wanxiang, args.output, args.max_homophones, args.min_ratio, args.min_weight)


if __name__ == '__main__':
    main()
