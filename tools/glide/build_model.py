#!/usr/bin/env python3
#
# SPDX-License-Identifier: LGPL-2.1-or-later
# SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
#
"""Builds glide_flypy.bin from the dictionaries of rime-wanxiang and the word list of jieba, see README.md"""
import argparse
import collections
import csv
import io
import json
import math
import os
import re
import tarfile
import unicodedata
import zipfile
import zlib

try:
    import numpy as np
except ImportError:
    np = None

from glide_model import Model, write_model

FILES = ['zi', 'jichu', 'duoyin', 'diming', 'mingren', 'yiren', 'cuoyin']
# names of places and people are rarer in messages than in the corpus of the dictionary
FILE_FACTOR = {'diming': 0.3, 'mingren': 0.3, 'yiren': 0.2}
MAX_SYLLABLES = 8

# Share of strokes with 1, 2, ... syllables
LENGTH_SHARE = {1: 0.33, 2: 0.42, 3: 0.17, 4: 0.075}
LONG_SHARE = 0.005
# How much of the probability of words with 1, 2, ... characters comes from jieba. Its counts repair words whose
# weight in the dictionary was lowered to steer the candidate order of Rime
JIEBA_SHARE = {1: 0.35, 2: 0.35, 3: 0.2, 4: 0.2}
# Both are closer to written than to spoken language. The rest of P comes from counts in conversations: dialogues have a
# few topics only, subtitles have all of them, but there phrases like 不知道 are not counted as such. What people say in
# TV dramas is closest to messages
DIALOGUE_SHARE = {1: 0.15, 2: 0.1, 3: 0.1, 4: 0.1}
SUBTITLE_SHARE = {1: 0.4, 2: 0.5, 3: 0.15, 4: 0.15}
DRAMA_SHARE = {1: 0.45, 2: 0.3, 3: 0.3, 4: 0.3}
# A stroke with several words costs this much more per additional word (used for pruning only)
WORD_PENALTY = 2.0

BIGRAM_PRIOR = 1e-3
BIGRAM_POWER = 0.8

# How often words with 1, 2, ... characters come next in running text, relative to LENGTH_SHARE: ln of a factor for one
# character, and for every further one. GlideParameters.nextWordCost and nextSyllableCost are the counterpart
RUNNING_FACTOR = 0.55
RUNNING_FACTOR_PER_CHARACTER = -0.5
# P(word | word before it) = max(count - PAIR_DISCOUNT, 0) / (count of the word before + PAIR_PRIOR) + the rest of P for
# the lower order: PHRASE_SHARE from pairs of words inside of dictionary entries, otherwise P(word)
PAIR_DISCOUNT = 0.9
PAIR_PRIOR = 5
PHRASE_SHARE = 0.17
# Observations that the average share of words at the end of a clause counts for
END_PRIOR = 5
# Weight of that share, the same as GlideParameters.endWeight
END_WEIGHT = 0.35
MAX_NEXT = 0xffff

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
    zi_readings = set()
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
            if kind == 'zi' or (kind == 'duoyin' and len(text) == 1 and (keys, text) not in zi_readings):
                # Rime only accepts the first two variants; split weight across variants to avoid double-counting
                variants = [code for code in syllables[0].partition(';')[2].split(',')[:2]
                            if 1 <= len(code) <= 2 and all('a' <= c <= 'z' for c in code)]
                if variants:
                    share = weight / len(variants)
                    for code in variants:
                        aux[keys, code, text] += share
                    if kind == 'zi':
                        zi_readings.add((keys, text))
            if kind != 'zi' and factor == 1.0:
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


def read_frequency_words(path):
    counts = {}
    with open(path, encoding='utf-8') as lines:
        for line in lines:
            fields = line.split()
            if len(fields) == 2:
                counts[fields[0]] = float(fields[1])
    return counts


def read_dialogues(path):
    """yields all messages of KdConv or CrossWOZ, path is the directory with their data"""
    for directory, _, files in sorted(os.walk(path)):
        for name in sorted(files):
            if not re.fullmatch(r'(train|dev|val|test)\.json(\.zip)?', name):
                continue
            file = os.path.join(directory, name)
            if name.endswith('.zip'):
                with zipfile.ZipFile(file) as z:
                    data = json.loads(z.read(name[:-4]))
            else:
                with open(file, encoding='utf-8') as f:
                    data = json.load(f)
            for dialogue in data.values() if isinstance(data, dict) else data:
                for message in dialogue['messages']:
                    yield message.get('message') or message['content']


def read_drama(path):
    """yields all utterances of CPED, path is the directory with its data"""
    for name, lines in open_text(path, ['train_split.csv', 'valid_split.csv', 'test_split.csv']):
        for row in csv.DictReader(lines):
            yield row['Utterance']


def segment(text, jieba, log_total):
    """most likely words, the same as jieba.cut(text, HMM=False)"""
    n = len(text)
    best = [(0.0, 0)] * (n + 1)
    for start in range(n - 1, -1, -1):
        best[start] = max((math.log(jieba.get(text[start:end]) or 1.0) - log_total + best[end][0], end)
                          for end in range(start + 1, min(n, start + 16) + 1)
                          if end == start + 1 or jieba.get(text[start:end]))
    start = 0
    while start < n:
        yield text[start:best[start][1]]
        start = best[start][1]


def count_units(messages, words, jieba, max_length=5):
    """
    How often each of the words is found between two word boundaries. People may well glide a phrase like 不知道 at once,
    which is an entry of the dictionary, but not a word for jieba. It counts less if its last word is one that people
    seldom stop at: 不跟

    :return: {text: count}, {(word for jieba, text that follows it): count},
        {word for jieba: count if anything follows}, {word for jieba: count if nothing follows}
    """
    known = {text for text, _ in words}
    log_total = math.log(sum(jieba.values()))
    counts = collections.Counter()
    pairs = collections.Counter()
    followed = collections.Counter()
    ended = collections.Counter()
    phrases = collections.Counter()
    for clause, repeated in collections.Counter(
            clause for message in messages for clause in re.findall('[\u4e00-\u9fff]+', message)).items():
        parts = list(segment(clause, jieba, log_total))
        ended[parts[-1]] += repeated
        for i in range(len(parts)):
            text = ''
            if i:
                followed[parts[i - 1]] += repeated
            for part in parts[i:]:
                text += part
                if len(text) > max_length:
                    break
                if text in known:
                    if text == part:
                        counts[text] += repeated
                    else:
                        phrases[text, part] += repeated
                    if i:
                        pairs[parts[i - 1], text] += repeated
    share = sum(ended.values()) / (sum(ended.values()) + sum(followed.values()))
    for (text, last), count in phrases.items():
        counts[text] += count * (share_of_ends(ended[last], followed[last], share) / share) ** END_WEIGHT
    return counts, pairs, followed, ended


def share_of_ends(ended, followed, average):
    """how often nothing follows a word that was counted so many times at the end and before others"""
    return (ended + END_PRIOR * average) / (ended + followed + END_PRIOR)


def phrase_pairs(words, jieba, max_length=5):
    """The same pairs as in count_units() inside of the entries of the dictionary, with their weight"""
    weights = collections.Counter()
    for (text, _), weight in words.items():
        weights[text] += weight
    log_total = math.log(sum(jieba.values()))
    pairs = collections.Counter()
    for text, weight in weights.items():
        if not 2 <= len(text) <= max_length:
            continue
        parts = list(segment(text, jieba, log_total))
        start = 0
        for i in range(1, len(parts)):
            start += len(parts[i - 1])
            following = ''
            for part in parts[i:]:
                following += part
                if following in weights:
                    pairs[parts[i - 1], following] += weight
    return pairs


def probabilities(words, jieba, conversations=()):
    """
    :param conversations: list of (counts, share for each word length)
    :return: {(text, keys): P}
    """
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
        raw[text, keys] = p
    raw = normalize(raw)
    for counts, shares in conversations:
        spoken = normalize({(text, keys): counts.get(text, 0.0) * w / per_text[text] for (text, keys), w in words.items()})
        for key in raw:
            share = shares.get(len(key[0]), 0.0)
            raw[key] = (1 - share) * raw[key] + share * spoken[key]
    long_total = sum(total[n] for n in total if n not in LENGTH_SHARE)
    return {(text, keys): p * (LENGTH_SHARE.get(len(text)) or LONG_SHARE * total[len(text)] / long_total)
            for (text, keys), p in raw.items()}


def normalize(weights):
    """makes the words of each length add up to 1"""
    mass = collections.Counter()
    for (text, _), w in weights.items():
        mass[len(text)] += w
    return {key: w / (mass[len(key[0])] or 1.0) for key, w in weights.items()}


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


def word_pairs(spoken, followed, ended, phrases, probability, codes, max_pairs):
    """
    :param spoken: pairs of words in conversations and their count, see count_units()
    :param phrases: pairs of words in the dictionary and their weight
    :return: {previous code: (cost of all words without own entry, cost of nothing after it, cost of anything after it,
        {code: cost})}. Costs are added to the one in codes
    """
    reading = {}
    for (text, keys), p in probability.items():
        if keys in codes and (text not in reading or (-p, keys) < reading[text]):
            reading[text] = (-p, keys)

    def by_code(pairs):
        rows = collections.defaultdict(collections.Counter)
        for (previous, text), count in pairs.items():
            if previous in reading and text in reading:
                rows[reading[previous][1]][reading[text][1]] += count
        return rows

    spoken = by_code(spoken)
    phrases = by_code(phrases)
    def count_by_code(counts):
        result = collections.Counter()
        for text, count in counts.items():
            if text in reading:
                result[reading[text][1]] += count
        return result

    total = count_by_code(followed)
    ends = count_by_code(ended)
    average = sum(ends.values()) / (sum(ends.values()) + sum(total.values()))
    running_raw = {
        keys: math.exp(-cost + RUNNING_FACTOR + RUNNING_FACTOR_PER_CHARACTER * (len(keys) // 2 - 1))
        for keys, (cost, _) in codes.items()
    }
    running_total = sum(running_raw.values()) or 1.0
    running_prob = {keys: value / running_total for keys, value in running_raw.items()}
    ranked = []
    rest = {}
    for previous in sorted(spoken.keys() | phrases.keys()):
        row = spoken.get(previous, {})
        phrase_row = phrases.get(previous, {})
        phrase_total = sum(phrase_row.values())
        share = PHRASE_SHARE if phrase_total else 0.0
        lower = min((PAIR_DISCOUNT * len(row) + PAIR_PRIOR) / (total[previous] + PAIR_PRIOR), 1.0)
        rest[previous] = -math.log(lower * (1 - share))
        for keys in sorted(row.keys() | phrase_row.keys()):
            running = running_prob[keys]
            p = lower * (1 - share) * running
            if share:
                p += lower * share * phrase_row.get(keys, 0.0) / phrase_total
            p += max(row.get(keys, 0) - PAIR_DISCOUNT, 0.0) / (total[previous] + PAIR_PRIOR)
            cost = -math.log(p / running)
            if cost < rest[previous]:
                ranked.append((-math.exp(-codes[previous][0]) * p * (rest[previous] - cost), previous, keys, cost))
    ranked.sort()
    result = {}
    following = set()
    count = 0
    for _, previous, keys, cost in ranked:
        if count == max_pairs:
            break
        if keys not in following:
            if len(following) == MAX_NEXT:
                continue
            following.add(keys)
        if previous not in result:
            p = share_of_ends(ends[previous], total[previous], average)
            result[previous] = (rest[previous], -math.log(p / average), -math.log((1 - p) / (1 - average)), {})
        result[previous][-1][keys] = cost
        count += 1
    return result


def aux_entries(aux, syllables, min_weight=5.0, primary=None):
    """Square root (power 0.50), matching the binary contract exp(-2 * auxCost) ~ W"""
    del primary
    grouped = collections.defaultdict(lambda: collections.defaultdict(list))
    for (syllable, code, char), weight in aux.items():
        if syllable in syllables and weight > 0:
            grouped[syllable][code].append((weight, char))
    for syllable, codes in sorted(grouped.items()):
        entries = []
        for code, chars in sorted(codes.items()):
            raw = sum(w for w, _ in chars)
            if raw < min_weight:
                continue
            best_char = min(chars, key=lambda item: (-item[0], item[1]))[1]
            entries.append((code, math.sqrt(raw), best_char))
        if not entries:
            continue
        total = sum(entry[1] for entry in entries)
        for code, score, char in entries:
            yield syllable, code, -math.log(score / total), char


HOMOPHONE_MAX_PER_NODE = {2: 4, 3: 2, 4: 2}
HOMOPHONE_HIGH_2CHAR_CAP = 8
DEFAULT_MAX_HOMOPHONES = 30000
HOMOPHONE_MIN_WEIGHT = 150.0
HOMOPHONE_MIN_RATIO = 0.01
HOMOPHONE_HIGH_WEIGHT = 1500.0
HOMOPHONE_HIGH_MIN_RATIO = 0.0015


def word_homophones(probability, codes, max_homophones=DEFAULT_MAX_HOMOPHONES, min_ratio=HOMOPHONE_MIN_RATIO,
                    dict_weights=None, min_weight=HOMOPHONE_MIN_WEIGHT):
    """Selects top secondary homophones (keys, delta_cost, text) for ambiguous 2..4 char words."""
    grouped = collections.defaultdict(dict)
    for (text, keys), p in probability.items():
        if keys in codes and 2 <= len(text) <= 4 and p > 0:
            grouped[keys][text] = grouped[keys].get(text, 0.0) + p
    candidates = []
    for keys, dist in grouped.items():
        wcost, primary = codes[keys]
        nchars = len(primary)
        if not 2 <= nchars <= 4:
            continue
        primary_p = dist.get(primary, 0.0)
        total_p = sum(dist.values())
        if total_p <= 0.0:
            continue
        ref_p = primary_p if primary_p > 0.0 else max(dist.values())
        secondary = []
        for txt, p in dist.items():
            if txt == primary or len(txt) != nchars:
                continue
            if dict_weights is not None and dict_weights.get((txt, keys), 0.0) < min_weight:
                continue
            secondary.append((p, txt))
        if not secondary:
            continue
        secondary.sort(key=lambda item: (-item[0], item[1]))
        base_cap = HOMOPHONE_MAX_PER_NODE[nchars]
        kept = 0
        for p, txt in secondary:
            is_high = dict_weights is not None and dict_weights.get((txt, keys), 0.0) >= HOMOPHONE_HIGH_WEIGHT
            cap = HOMOPHONE_HIGH_2CHAR_CAP if (nchars == 2 and is_high) else base_cap
            if kept >= cap:
                break
            req_ratio = min(min_ratio, HOMOPHONE_HIGH_MIN_RATIO) if is_high else min_ratio
            ratio = p / ref_p
            if ratio < req_ratio:
                if not is_high:
                    break
                continue
            eff_p = math.exp(-wcost) * (p / total_p)
            delta = max(0.0, -math.log(ratio))
            candidates.append((eff_p, keys, delta, txt))
            kept += 1
    candidates.sort(key=lambda item: (-item[0], item[1], item[3]))
    return [(keys, delta, txt) for _, keys, delta, txt in candidates[:max_homophones]]


def build(wanxiang, jieba, dialogues, subtitles, drama, path, count, max_pairs,
          max_homophones=DEFAULT_MAX_HOMOPHONES):
    if np is None:
        raise RuntimeError('numpy is required to run build_model.py')
    words, aux, phrases = read_wanxiang(wanxiang)
    jieba = read_jieba(jieba)
    conversations = []
    if dialogues:
        messages = (message for directory in dialogues for message in read_dialogues(directory))
        conversations.append((count_units(messages, words, jieba)[0], DIALOGUE_SHARE))
    if subtitles:
        conversations.append((read_frequency_words(subtitles), SUBTITLE_SHARE))
    pairs, followed, ended = {}, {}, {}
    if drama:
        counts, pairs, followed, ended = count_units(read_drama(drama), words, jieba)
        conversations.append((counts, DRAMA_SHARE))
    probability = probabilities(words, jieba, conversations)
    codes = prune(merge_codes(probability), count)
    syllables = sorted({k[i:i + 2] for k in codes for i in range(0, len(k), 2)} | {k[1][i:i + 2] for k in phrases
                                                                                  for i in range(0, len(k[1]), 2)})
    first = np.zeros(len(syllables))
    index = {s: i for i, s in enumerate(syllables)}
    for keys, (cost, _) in codes.items():
        first[index[keys[:2]]] += math.exp(-cost)
    ratio = bigram_ratio(phrases, probability, syllables, first / first.sum())
    pairs = word_pairs(pairs, followed, ended, phrase_pairs(words, jieba), probability, codes, max_pairs)
    primary = {k: t for k, (_, t) in codes.items() if len(k) == 2}
    homophones = word_homophones(probability, codes, max_homophones=max_homophones, dict_weights=words)
    size = write_model(path + '.tmp', [(k, c, t) for k, (c, t) in codes.items()], syllables, -np.log(ratio),
                       aux_entries(aux, set(syllables), primary=primary), pairs, homophones=homophones)
    os.replace(path + '.tmp', path)
    model = Model(path)
    with open(path, 'rb') as f:
        deflated = len(zlib.compress(f.read(), 9))
    lengths = collections.Counter(len(k) // 2 for k in codes)
    print(f'{size} bytes, {deflated} deflated, {len(model.child_mask)} nodes, {len(codes)} codes '
          f'{dict(sorted(lengths.items()))}, {len(syllables)} syllables, {len(model.aux_a)} aux codes, '
          f'{len(model.pair_next)} pairs of {len(model.context)} and {len(model.next)} words, '
          f'{len(model.hom_node)} homophones')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('wanxiang', help='rime-wanxiang-moqi-fuzhu.zip or its extracted directory')
    parser.add_argument('jieba', help='jieba-0.42.1.tar.gz or its dict.txt')
    parser.add_argument('output')
    parser.add_argument('--dialogues', nargs='*', default=[], help='data directories of KdConv and CrossWOZ')
    parser.add_argument('--subtitles', help='zh_cn_full.txt of FrequencyWords 2018')
    parser.add_argument('--drama', help='data directory of CPED')
    parser.add_argument('--count', type=int, default=700000, help='number of codes')
    parser.add_argument('--pairs', type=int, default=400000, help='number of pairs of words')
    parser.add_argument('--homophones', type=int, default=DEFAULT_MAX_HOMOPHONES,
                        help='number of secondary word homophones')
    args = parser.parse_args()
    build(args.wanxiang, args.jieba, args.dialogues, args.subtitles, args.drama, args.output,
          args.count, args.pairs, args.homophones)


if __name__ == '__main__':
    main()
