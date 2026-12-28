#!/usr/bin/env python3
#
# SPDX-License-Identifier: LGPL-2.1-or-later
# SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
#
"""Reader and writer of the glide typing model, see README.md"""
import argparse
import array
import bisect
import math
import struct
import sys

MAGIC = 0x31444C47  # "GLD1"
VERSION = 3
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


def _pack_array(typecode, values):
    arr = array.array(typecode, values)
    if sys.byteorder != 'little' and arr.itemsize > 1:
        arr.byteswap()
    return arr.tobytes()


def _signed(costs, unit):
    return _pack_array('b', (min(max(int(math.floor(c / unit + 0.5)), -127), 127) for c in costs))


def write_model(path, words, syllables=None, bigram=None, aux=None, pairs=None, homophones=None,
                cost_unit=DEFAULT_COST_UNIT):
    """
    :param words: iterable of (keys, cost, text): letters a..z, -ln P, text to show. When keys repeat, the
        probabilities are added and the text with the lowest cost is kept
    :param syllables: iterable of two letter codes
    :param bigram: dict (previous, next) -> nats, or a 2D array in the order of sorted(syllables)
    :param aux: iterable of (syllable, code, cost, char), code has one or two letters
    :param pairs: {letters of a word: (cost of all words after it that are not listed, cost if it is the last one,
        cost if it is not, {letters of the next word: cost})}: what is added to the cost of the words
    :param homophones: iterable of (keys, delta_cost, text) for secondary homophones of multi-syllable words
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
    table = [0.0] * (n * n)
    if bigram is not None:
        if isinstance(bigram, dict):
            for (a, b), v in bigram.items():
                table[index[a] * n + index[b]] = float(v)
        else:
            for r, row in enumerate(bigram):
                base = r * n
                for c, v in enumerate(row):
                    table[base + c] = float(v)
    bigram_bytes = _signed(table, cost_unit)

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

    hom_best = {}
    for keys, delta_cost, htext in homophones or ():
        if keys not in node:
            raise ValueError(f'homophone keys {keys!r} not in vocabulary')
        units = htext.encode('utf-16-le')
        if not 1 <= len(units) // 2 <= 255:
            raise ValueError(f'bad homophone text {htext!r}')
        ni = node[keys]
        key = (ni, htext)
        if key not in hom_best or delta_cost < hom_best[key][0]:
            hom_best[key] = (delta_cost, units)
    hom_entries = sorted(
        (ni, _quantize(delta, cost_unit), delta, htext, units)
        for (ni, htext), (delta, units) in hom_best.items()
    )
    hom_text_bytes = b''.join(e[4] for e in hom_entries)

    text_bytes = b''.join(text)
    header = struct.pack(
        '<7If5I',
        MAGIC, VERSION, len(child_mask), len(text_len), len(text_bytes) // 2, n, len(flat),
        cost_unit, len(contexts), len(following_nodes), len(pair_next),
        len(hom_entries), len(hom_text_bytes) // 2,
    )
    out = b''.join([
        header.ljust(HEADER, b'\0'),
        _pack_array('I', child_mask),
        bytes(costs),
        bytes(text_len),
        text_bytes,
        _pack_array('H', [(ord(c[0]) - 97) * 26 + ord(c[1]) - 97 for c in codes]),
        bigram_bytes,
        _pack_array('H', aux_start),
        bytes(e[0] for e in flat),
        bytes(e[1] for e in flat),
        bytes(e[2] for e in flat),
        _pack_array('H', [ord(e[3]) for e in flat]),
        _pack_array('I', [i for i, _, _ in contexts]),
        *(_signed([cost[i] for _, cost, _ in contexts], cost_unit) for i in range(3)),
        _pack_array('I', pair_start if contexts else []),
        _pack_array('I', following_nodes),
        _pack_array('H', pair_next),
        _signed(pair_cost, cost_unit),
        _pack_array('I', [e[0] for e in hom_entries]),
        bytes(e[1] for e in hom_entries),
        bytes(len(e[4]) // 2 for e in hom_entries),
        hom_text_bytes,
    ])
    with open(path, 'wb') as f:
        f.write(out)
    return len(out)


class Model:
    """Everything in a model file, for tools and tests"""

    def __init__(self, path):
        with open(path, 'rb') as f:
            data = f.read()
        (magic, version, n, w, t, s, a, unit,
         contexts, following, pairs, homs, hom_t) = struct.unpack_from('<7If5I', data, 0)
        if magic != MAGIC or not 1 <= version <= VERSION:
            raise ValueError('not a glide model')
        if version < 3 and (homs != 0 or hom_t != 0):
            raise ValueError('word homophones require version 3')
        view = memoryview(data)
        pos = HEADER

        def take(typecode, count):
            nonlocal pos
            arr = array.array(typecode)
            nbytes = count * arr.itemsize
            if pos + nbytes > len(data):
                raise ValueError('truncated model file')
            arr.frombytes(view[pos:pos + nbytes])
            if sys.byteorder != 'little' and arr.itemsize > 1:
                arr.byteswap()
            pos += nbytes
            return arr

        self.version = version
        self.cost_unit = unit
        self.size = len(data)
        self.child_mask = take('I', n)
        self.cost = take('B', n)
        self.text_len = take('B', w)
        self.text = take('H', t)
        self.codes = [chr(97 + c // 26) + chr(97 + c % 26) for c in take('H', s)]
        bigram_flat = take('b', s * s)
        self.bigram = [bigram_flat[i * s:(i + 1) * s] for i in range(s)]
        self.aux_start = take('H', s + 1)
        self.aux_a = take('B', a)
        self.aux_b = take('B', a)
        self.aux_cost = take('B', a)
        self.aux_char = take('H', a)
        self.context = take('I', contexts)
        self.context_cost = take('b', contexts)
        self.context_end = take('b', contexts)
        self.context_more = take('b', contexts)
        self.pair_start = take('I', contexts + 1 if contexts else 0)
        self.next = take('I', following)
        self.pair_next = take('H', pairs)
        self.pair_cost = take('b', pairs)
        self.hom_node = take('I', homs)
        self.hom_delta = take('B', homs)
        self.hom_len = take('B', homs)
        self.hom_text = take('H', hom_t)
        if pos != len(data):
            raise ValueError(f'{len(data) - pos} bytes left over')

        first_child = array.array('I', [0]) * n
        next_child = 1
        word_index = array.array('i', [-1]) * n
        words_seen = 0
        for i in range(n):
            if next_child <= i:
                raise ValueError(f'node {i} has no parent')
            first_child[i] = next_child
            next_child += self.child_mask[i].bit_count()
            if self.cost[i] != COST_NONE:
                word_index[i] = words_seen
                words_seen += 1
        if next_child != n:
            raise ValueError('child masks do not match the number of nodes')
        if words_seen != w:
            raise ValueError('costs do not match the number of words')
        self.first_child = first_child
        self.word_index = word_index

        text_offset = array.array('I', [0]) * (w + 1)
        units = 0
        for i, length in enumerate(self.text_len):
            text_offset[i] = units
            units += length
        text_offset[w] = units
        if units != t:
            raise ValueError('text lengths do not match the text pool')
        self.text_offset = text_offset

        hom_offset = array.array('I', [0]) * (homs + 1)
        h_units = 0
        for i in range(homs):
            ni = self.hom_node[i]
            if i > 0 and ni < self.hom_node[i - 1]:
                raise ValueError('homophone nodes are not ascending')
            if ni >= n or self.cost[ni] == COST_NONE:
                raise ValueError(f'bad homophone node {ni}')
            hl = self.hom_len[i]
            if hl == 0:
                raise ValueError('empty homophone text')
            hom_offset[i] = h_units
            h_units += hl
        hom_offset[homs] = h_units
        if h_units != hom_t:
            raise ValueError('homophone lengths do not match homophone text pool')
        self.hom_text_offset = hom_offset

        self.code_index = {c: i for i, c in enumerate(self.codes)}

    def _decode_utf16(self, arr, start, end):
        sub = arr[start:end]
        if sys.byteorder != 'little':
            sub.byteswap()
        return sub.tobytes().decode('utf-16-le')

    def node(self, keys):
        """index of the node, -1 when there is none"""
        i = 0
        for c in _letters(keys):
            m = self.child_mask[i]
            if not m >> c & 1:
                return -1
            i = self.first_child[i] + (m & (1 << c) - 1).bit_count()
        return i

    def lookup(self, keys):
        """(cost, text) or None"""
        i = self.node(keys)
        if i < 0 or self.cost[i] == COST_NONE:
            return None
        w = self.word_index[i]
        return self.cost[i] * self.cost_unit, self._decode_utf16(self.text, self.text_offset[w], self.text_offset[w + 1])

    def homophones(self, keys):
        """list of (delta_cost, text) for secondary homophones of keys"""
        ni = self.node(keys)
        if ni < 0 or not self.hom_node:
            return []
        lo = bisect.bisect_left(self.hom_node, ni)
        result = []
        while lo < len(self.hom_node) and self.hom_node[lo] == ni:
            txt = self._decode_utf16(self.hom_text, self.hom_text_offset[lo], self.hom_text_offset[lo + 1])
            result.append((self.hom_delta[lo] * self.cost_unit, txt))
            lo += 1
        return result

    def words(self):
        """yields (keys, cost, text) in node order"""
        names = ['']
        for i in range(len(self.child_mask)):
            name = names[i]
            m = self.child_mask[i]
            for c in range(26):
                if m >> c & 1:
                    names.append(name + chr(97 + c))
            if self.cost[i] != COST_NONE:
                w = self.word_index[i]
                txt = self._decode_utf16(self.text, self.text_offset[w], self.text_offset[w + 1])
                yield name, self.cost[i] * self.cost_unit, txt

    def aux(self, syllable):
        """list of (code, cost, char), one letter codes after longer ones with the same letter"""
        s = self.code_index[syllable]
        result = []
        for i in range(self.aux_start[s], self.aux_start[s + 1]):
            code = chr(97 + self.aux_a[i])
            if self.aux_b[i] != NO_LETTER:
                code += chr(97 + self.aux_b[i])
            result.append((code, self.aux_cost[i] * self.cost_unit, chr(self.aux_char[i])))
        return result

    def adjustment(self, previous, following):
        return self.bigram[self.code_index[previous]][self.code_index[following]] * self.cost_unit

    def _context(self, keys):
        """index of a word that has a list of following words, or None"""
        ni = self.node(keys)
        if ni < 0:
            return None
        context = bisect.bisect_left(self.context, ni)
        return context if context < len(self.context) and self.context[context] == ni else None

    def end(self, keys):
        """(cost of a word at the end, cost of anything after it), None if there is no list for it"""
        context = self._context(keys)
        if context is None:
            return None
        return self.context_end[context] * self.cost_unit, self.context_more[context] * self.cost_unit

    def pair(self, previous, following):
        """(cost of a word after another one, True if it's listed), None if there is no list for the previous one"""
        context = self._context(previous)
        if context is None:
            return None
        start = self.pair_start[context]
        end = self.pair_start[context + 1]
        ni = self.node(following)
        i = bisect.bisect_left(self.next, ni) if ni >= 0 else len(self.next)
        if i < len(self.next) and self.next[i] == ni:
            position = bisect.bisect_left(self.pair_next, i, start, end)
            if position < end and self.pair_next[position] == i:
                return self.pair_cost[position] * self.cost_unit, True
        return self.context_cost[context] * self.cost_unit, False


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
    print(f'{model.size} bytes (v{model.version}), {len(model.child_mask)} nodes, {len(model.text_len)} words, '
          f'{len(model.codes)} syllables, {len(model.aux_a)} aux codes, {len(model.pair_next)} pairs, '
          f'{len(model.hom_node)} homophones, unit {model.cost_unit:.3f}')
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
            if found is None:
                print(keys, 'no word')
            else:
                homs = model.homophones(keys)
                extra = ' [' + ' '.join(f'{t}(+{d:.2f})' for d, t in homs) + ']' if homs else ''
                print(keys, f'{found[0]:.2f} {found[1]}{extra}')


if __name__ == '__main__':
    main()
