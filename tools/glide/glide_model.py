#!/usr/bin/env python3
#
# SPDX-License-Identifier: LGPL-2.1-or-later
# SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
#
"""Reader and writer of the glide typing model, see README.md"""
import argparse
import math
import struct
import sys

import numpy as np

MAGIC = 0x31444C47  # "GLD1"
VERSION = 2
HEADER = 64
COST_CLAMPED = 254
COST_NONE = 255
NO_LETTER = 255
DEFAULT_COST_UNIT = 0.08


def _letters(keys):
    return [ord(c) - 97 for c in keys]


def _quantize(cost, unit):
    q = int(math.floor(cost / unit + 0.5))
    return min(max(q, 0), COST_CLAMPED)


def _signed(costs, unit):
    return np.clip(np.floor(np.array(costs, dtype=np.float64) / unit + 0.5), -127, 127).astype('<i1').tobytes()


def write_model(path, words, syllables=None, bigram=None, aux=None, pairs=None, cost_unit=DEFAULT_COST_UNIT):
    """
    :param words: iterable of (keys, cost, text): letters a..z, -ln P, text to show. When keys repeat, the
        probabilities are added and the text with the lowest cost is kept
    :param syllables: iterable of two letter codes
    :param bigram: dict (previous, next) -> nats, or an array in the order of sorted(syllables)
    :param aux: iterable of (syllable, code, cost, char), code has one or two letters
    :param pairs: {letters of a word: (cost of all words after it that are not listed, cost if it is the last one,
        cost if it is not, {letters of the next word: cost})}: what is added to the cost of the words
    :return: size of the file in bytes
    """
    merged = {}
    for keys, cost, text in words:
        if not keys or not all('a' <= c <= 'z' for c in keys):
            raise ValueError(f'bad keys {keys!r}')
        old = merged.get(keys)
        if old is None:
            merged[keys] = (cost, cost, text)
        else:
            total = -math.log(math.exp(-old[0]) + math.exp(-cost))
            merged[keys] = (total, cost, text) if (cost, text) < (old[1], old[2]) else (total, old[1], old[2])
    keys_sorted = sorted(merged)

    child_mask = []
    node = {}
    costs = []
    text_len = []
    text = []
    # BFS order is the order by depth, then alphabetical
    level = ['']
    depth = 0
    alive = keys_sorted
    while level:
        masks = {}
        for k in alive:
            if len(k) > depth:
                p = k[:depth]
                masks[p] = masks.get(p, 0) | 1 << (ord(k[depth]) - 97)
        following = []
        for p in level:
            m = masks.get(p, 0)
            child_mask.append(m)
            w = merged.get(p)
            if w is None:
                costs.append(COST_NONE)
            else:
                units = w[2].encode('utf-16-le')
                if len(units) // 2 > 255:
                    raise ValueError(f'text of {p} is too long')
                node[p] = len(costs)
                costs.append(_quantize(w[0], cost_unit))
                text_len.append(len(units) // 2)
                text.append(units)
            for c in range(26):
                if m >> c & 1:
                    following.append(p + chr(97 + c))
        depth += 1
        alive = [k for k in alive if len(k) >= depth]
        level = following

    codes = sorted(set(syllables or ()))
    index = {c: i for i, c in enumerate(codes)}
    n = len(codes)
    table = np.zeros((n, n), dtype=np.float64)
    if bigram is not None:
        if isinstance(bigram, dict):
            for (a, b), v in bigram.items():
                table[index[a], index[b]] = v
        else:
            table[:] = bigram
    table = np.clip(np.floor(table / cost_unit + 0.5), -127, 127).astype('<i1')

    per_syllable = [[] for _ in codes]
    for syllable, code, cost, char in aux or ():
        if len(code) not in (1, 2) or len(char.encode('utf-16-le')) != 2:
            raise ValueError(f'bad aux entry {syllable} {code} {char}')
        a = _letters(code)
        per_syllable[index[syllable]].append((a[0], a[1] if len(a) > 1 else NO_LETTER, _quantize(cost, cost_unit), char))
    aux_start = [0]
    flat = []
    for entries in per_syllable:
        entries.sort()
        flat.extend(entries)
        aux_start.append(len(flat))
    if len(flat) > 0xffff:
        raise ValueError('too many aux entries')

    contexts = sorted((node[previous], cost, following) for previous, (*cost, following) in (pairs or {}).items())
    following_nodes = sorted({node[keys] for _, _, following in contexts for keys in following})
    if len(following_nodes) > 0xffff:
        raise ValueError('too many words in pairs')
    following_index = {i: position for position, i in enumerate(following_nodes)}
    pair_start = [0]
    pair_next = []
    pair_cost = []
    for _, _, following in contexts:
        for i, cost in sorted((following_index[node[keys]], cost) for keys, cost in following.items()):
            pair_next.append(i)
            pair_cost.append(cost)
        pair_start.append(len(pair_next))

    text_bytes = b''.join(text)
    header = struct.pack('<7If3I', MAGIC, VERSION, len(child_mask), len(text_len), len(text_bytes) // 2, n, len(flat),
                         cost_unit, len(contexts), len(following_nodes), len(pair_next))
    out = b''.join([
        header.ljust(HEADER, b'\0'),
        np.array(child_mask, dtype='<u4').tobytes(),
        np.array(costs, dtype='u1').tobytes(),
        np.array(text_len, dtype='u1').tobytes(),
        text_bytes,
        np.array([(ord(c[0]) - 97) * 26 + ord(c[1]) - 97 for c in codes], dtype='<u2').tobytes(),
        table.tobytes(),
        np.array(aux_start, dtype='<u2').tobytes(),
        np.array([e[0] for e in flat], dtype='u1').tobytes(),
        np.array([e[1] for e in flat], dtype='u1').tobytes(),
        np.array([e[2] for e in flat], dtype='u1').tobytes(),
        np.array([ord(e[3]) for e in flat], dtype='<u2').tobytes(),
        np.array([i for i, _, _ in contexts], dtype='<u4').tobytes(),
        *(_signed([cost[i] for _, cost, _ in contexts], cost_unit) for i in range(3)),
        np.array(pair_start if contexts else [], dtype='<u4').tobytes(),
        np.array(following_nodes, dtype='<u4').tobytes(),
        np.array(pair_next, dtype='<u2').tobytes(),
        _signed(pair_cost, cost_unit),
    ])
    with open(path, 'wb') as f:
        f.write(out)
    return len(out)


class Model:
    """Everything in a model file, for tools and tests"""

    def __init__(self, path):
        with open(path, 'rb') as f:
            data = f.read()
        magic, version, n, w, t, s, a, unit, contexts, following, pairs = struct.unpack_from('<7If3I', data, 0)
        if magic != MAGIC or not 1 <= version <= VERSION:
            raise ValueError('not a glide model')
        pos = HEADER

        def take(dtype, count):
            nonlocal pos
            array = np.frombuffer(data, dtype=dtype, count=count, offset=pos)
            pos += array.nbytes
            return array

        self.cost_unit = unit
        self.size = len(data)
        self.child_mask = take('<u4', n)
        self.cost = take('u1', n)
        self.text_len = take('u1', w)
        self.text = take('<u2', t)
        self.codes = [chr(97 + c // 26) + chr(97 + c % 26) for c in take('<u2', s).tolist()]
        self.bigram = take('i1', s * s).reshape(s, s)
        self.aux_start = take('<u2', s + 1)
        self.aux_a = take('u1', a)
        self.aux_b = take('u1', a)
        self.aux_cost = take('u1', a)
        self.aux_char = take('<u2', a)
        self.context = take('<u4', contexts)
        self.context_cost = take('i1', contexts)
        self.context_end = take('i1', contexts)
        self.context_more = take('i1', contexts)
        self.pair_start = take('<u4', contexts + 1 if contexts else 0)
        self.next = take('<u4', following)
        self.pair_next = take('<u2', pairs)
        self.pair_cost = take('i1', pairs)
        if pos != len(data):
            raise ValueError(f'{len(data) - pos} bytes left over')
        counts = np.array([m.bit_count() for m in self.child_mask.tolist()], dtype=np.int64)
        self.first_child = 1 + np.concatenate(([0], np.cumsum(counts)[:-1]))
        if int(counts.sum()) + 1 != n:
            raise ValueError('child masks do not match the number of nodes')
        self.word_index = np.cumsum(self.cost != COST_NONE) - 1
        if int(self.word_index[-1]) + 1 != w:
            raise ValueError('costs do not match the number of words')
        self.text_offset = np.concatenate(([0], np.cumsum(self.text_len.astype(np.int64))))
        if int(self.text_offset[-1]) != t:
            raise ValueError('text lengths do not match the text pool')
        self.code_index = {c: i for i, c in enumerate(self.codes)}

    def node(self, keys):
        """index of the node, -1 when there is none"""
        i = 0
        for c in _letters(keys):
            m = int(self.child_mask[i])
            if not m >> c & 1:
                return -1
            i = int(self.first_child[i]) + (m & (1 << c) - 1).bit_count()
        return i

    def lookup(self, keys):
        """(cost, text) or None"""
        i = self.node(keys)
        if i < 0 or self.cost[i] == COST_NONE:
            return None
        w = int(self.word_index[i])
        units = self.text[self.text_offset[w]:self.text_offset[w + 1]]
        return float(self.cost[i]) * self.cost_unit, units.tobytes().decode('utf-16-le')

    def words(self):
        """yields (keys, cost, text) in node order"""
        names = ['']
        for i in range(len(self.child_mask)):
            name = names[i]
            m = int(self.child_mask[i])
            for c in range(26):
                if m >> c & 1:
                    names.append(name + chr(97 + c))
            if self.cost[i] != COST_NONE:
                w = int(self.word_index[i])
                units = self.text[self.text_offset[w]:self.text_offset[w + 1]]
                yield name, float(self.cost[i]) * self.cost_unit, units.tobytes().decode('utf-16-le')

    def aux(self, syllable):
        """list of (code, cost, char), one letter codes after longer ones with the same letter"""
        s = self.code_index[syllable]
        result = []
        for i in range(int(self.aux_start[s]), int(self.aux_start[s + 1])):
            code = chr(97 + int(self.aux_a[i]))
            if self.aux_b[i] != NO_LETTER:
                code += chr(97 + int(self.aux_b[i]))
            result.append((code, float(self.aux_cost[i]) * self.cost_unit, chr(int(self.aux_char[i]))))
        return result

    def adjustment(self, previous, following):
        return float(self.bigram[self.code_index[previous], self.code_index[following]]) * self.cost_unit

    def _context(self, keys):
        """index of a word that has a list of following words, or None"""
        context = int(np.searchsorted(self.context, self.node(keys)))
        return context if context < len(self.context) and self.context[context] == self.node(keys) else None

    def end(self, keys):
        """(cost of a word at the end, cost of anything after it), None if there is no list for it"""
        context = self._context(keys)
        if context is None:
            return None
        return float(self.context_end[context]) * self.cost_unit, float(self.context_more[context]) * self.cost_unit

    def pair(self, previous, following):
        """(cost of a word after another one, True if it's listed), None if there is no list for the previous one"""
        context = self._context(previous)
        if context is None:
            return None
        start, end = self.pair_start[context:context + 2].tolist()
        i = int(np.searchsorted(self.next, self.node(following)))
        if i < len(self.next) and self.next[i] == self.node(following):
            position = start + int(np.searchsorted(self.pair_next[start:end], i))
            if position < end and self.pair_next[position] == i:
                return float(self.pair_cost[position]) * self.cost_unit, True
        return float(self.context_cost[context]) * self.cost_unit, False


def main():
    parser = argparse.ArgumentParser(description='Show the content of a glide model')
    parser.add_argument('model')
    parser.add_argument('keys', nargs='*', help='codes to look up, `aa:` lists the aux codes of a syllable, '
                                                '`aa>bb` shows the bigram adjustment, `aabb+cc` a pair of words, '
                                                '`aabb+` a word at the end and before others')
    parser.add_argument('--dump', action='store_true', help='write all words as tab separated values')
    args = parser.parse_args()
    model = Model(args.model)
    if args.dump:
        for keys, cost, text in model.words():
            sys.stdout.write(f'{keys}\t{cost:.2f}\t{text}\n')
        return
    print(f'{model.size} bytes, {len(model.child_mask)} nodes, {len(model.text_len)} words, '
          f'{len(model.codes)} syllables, {len(model.aux_a)} aux codes, {len(model.pair_next)} pairs, '
          f'unit {model.cost_unit:.3f}')
    for keys in args.keys:
        if keys.endswith(':'):
            print(keys, ' '.join(f'{c}={t}({v:.1f})' for c, v, t in sorted(model.aux(keys[:-1]), key=lambda e: e[1])))
        elif '>' in keys:
            print(keys, f'{model.adjustment(*keys.split(">")):+.2f}')
        elif keys.endswith('+'):
            print(keys, model.end(keys[:-1]))
        elif '+' in keys:
            print(keys, model.pair(*keys.split('+')))
        else:
            found = model.lookup(keys)
            print(keys, 'no word' if found is None else f'{found[0]:.2f} {found[1]}')


if __name__ == '__main__':
    main()
