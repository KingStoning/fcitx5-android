# Language data of glide typing

`app/src/main/res/raw/glide_flypy.bin` holds the words that glide typing can recognize: their 小鹤双拼 (flypy) letters,
how likely they are, which words and syllables follow each other, the 墨奇 auxiliary codes, and secondary homophones
for ambiguous multi-syllable words. `build_model.py` needs Python 3.10 or later and numpy; `glide_model.py`,
`augment_v3.py`, and `test_model.py` use only the Python standard library. The same input gives the same bytes.

## Rebuild

1. `rime-wanxiang-moqi-fuzhu.zip` of [rime-wanxiang](https://github.com/amzxyz/rime-wanxiang/releases) 18.4.2,
   sha256 `e6ff620d5d886bea5fd1b0a0229b2b19b16eb138ea4edb663e3fb4c1d01b6777`
2. `pip download --no-deps --no-binary :all: jieba==0.42.1`,
   sha256 `055ca12f62674fafed09427f176506079bc135638a14e23e25be909131928db2`
3. Conversations: [KdConv](https://github.com/thu-coai/KdConv) at `653db76432de09a004ba708a68f8bbd5500e6bec`,
   [CrossWOZ](https://github.com/thu-coai/CrossWOZ) at `df82c9fdff91b9b130f2d6b89110d3870ba6260e`
4. Dialogues of TV dramas: [CPED](https://github.com/scutcyr/CPED) at `1e4b81c28a123f22387e06664f37e5dc9322380f`
5. `content/2018/zh_cn/zh_cn_full.txt` of [FrequencyWords](https://github.com/hermitdave/FrequencyWords),
   sha256 `0a34556e278008539273e07bda10baca9e2b9637cff2ff3ca9cd93782571abbd`
6. Build and test (takes three minutes):

```
python3 build_model.py rime-wanxiang-moqi-fuzhu.zip jieba-0.42.1.tar.gz ../../app/src/main/res/raw/glide_flypy.bin \
    --dialogues KdConv/data CrossWOZ/data/crosswoz --drama CPED/data/CPED --subtitles zh_cn_full.txt
python3 test_model.py
```

To upgrade an existing v2 `glide_flypy.bin` to v3 (or regenerate the v3 homophone table idempotently) without rebuilding
the full model from all corpora:

```
python3 augment_v3.py ../../app/src/main/res/raw/glide_flypy.bin rime-wanxiang-moqi-fuzhu.zip
python3 test_model.py
```

`python3 glide_model.py <file> nihc uijm ni: 'wo>jt' ni+ii gf+` looks up a word (with any secondary homophones), the
auxiliary codes of a syllable, what a syllable or word costs after another one, and a word as the last one and before
others. `--dump` lists all words. `write_model()` in the same file writes a model of any vocabulary with the letters a-z.

## How the data is made

- Words of 1 to 8 syllables from the dictionaries `zi jichu duoyin diming mingren yiren cuoyin`. The mapping to flypy
  gives the same result as the spelling algebra of the schema (`/pro/小鹤双拼`) for all 1592 syllables (tones counted
  separately) of the dictionaries. Alternative spellings (`ad` for `ai`, `jv` for `ju`) are left out.
- The cost of a code is -ln P of all its homophones together. P is the weight in the dictionary blended with the word
  counts of jieba (35 % for 1 and 2 characters, 20 % for 3 and 4), because some weights in the dictionary are lowered
  to steer the order of candidates in Rime. The share of each word length is fixed.
- Conversations make up for both being closer to written language. 45 % of P for words of 1 character and 30 % for
  words of 2 to 4 come from CPED, 22, 35, 10 and 10 % from film subtitles (FrequencyWords), about 5 % from KdConv and
  CrossWOZ: how often a dictionary entry is found between two word boundaries. That counts 不知道 or 怎么样, too, which
  are glided at once but are no words for a segmenter.
- 700000 codes are kept: those that save most compared with composing them from two shorter words.
- Pairs of words, for glides like 你吃了吗 and for the text before a glide: counts in CPED with absolute discounting,
  blended with pairs inside of dictionary entries. Everything else is as likely as anywhere in running text, where words
  are shorter on average than those that are glided one by one. The 400000 pairs that matter most are kept.
- How often the words are the last ones of a clause in CPED: 了 or 吗 often are, 跟 or 很 hardly ever. Used for the end of
  glides with several words, and for entries like 不跟 when they are counted.
- Bigram of syllables, for pairs of words that are not listed: word boundaries inside of the 3 and 4 character entries
  of the dictionary, smoothed, normalized per row.
- Auxiliary codes: the first two variants of a character, as in Rime. Square root of the weights, because these codes
  are typed when the wanted character is not the first candidate.

## Sources and licences

Because of FrequencyWords, `glide_flypy.bin` as a whole is licensed under
[CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). It is data that the app only reads. Without
`--subtitles` the script makes a file that is free of this condition, but recognizes less.

- Dictionaries of 万象拼音 (rime-wanxiang) by amzxyz, <https://github.com/amzxyz/rime-wanxiang>,
  [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Changes: converted to flypy, reduced, reweighted.
  The grammar model of the same author (`wanxiang-lts-zh-hans.gram`) is not used here.
- [FrequencyWords](https://github.com/hermitdave/FrequencyWords) by Hermit Dave, made from
  [OpenSubtitles 2018](https://opus.nlpl.eu/OpenSubtitles2018.php), CC BY-SA 4.0. Changes: only words of the dictionary
  above, converted to flypy, mixed with the other sources.
- Counts of words and pairs of words in [CPED](https://github.com/scutcyr/CPED) (Chen et al., 2022),
  [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0). No text of it is in the file.
- Word counts of [KdConv](https://github.com/thu-coai/KdConv) (Zhou et al., 2020) and
  [CrossWOZ](https://github.com/thu-coai/CrossWOZ) (Zhu et al., 2020), both
  [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0). No text of them is in the file.
- Word list of [jieba](https://github.com/fxsjy/jieba), MIT License:

> Copyright (c) 2013 Sun Junyi
>
> Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
> documentation files (the "Software"), to deal in the Software without restriction, including without limitation the
> rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit
> persons to whom the Software is furnished to do so, subject to the following conditions:
>
> The above copyright notice and this permission notice shall be included in all copies or substantial portions of the
> Software.
>
> THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE
> WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
> COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR
> OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

## Reranker

`app/src/main/res/raw/glide_reranker.bin` (format version 3) corrects the costs of the 16 best results of the decoder. For
each of them it sees 42 numbers, see `GlideNeuralReranker`, `GlideDecoder.applyNeuralReranker` and `GlideMatcher.signs`, next
to those of the two best ones. `train_reranker.py` trains version 2 from lists of candidates, on a GPU if there is one. It replaces
`colab_wanxiang_gpu_trainer.py`, which writes version 1.

- 480,000 simulated glides: clauses of CPED, KdConv, CrossWOZ and of the sample texts in rime-wanxiang-data, and words
  drawn from `glide_flypy.bin`, a third to a half of them with auxiliary codes. Clauses are left out if the grammar model
  finds a homophone much more likely than a word, because that is often a typo. No text of them is in the app.
- The points of two thirds of the traces are timed as touch screens deliver them, some of them late or unsteady. Without
  that, the network relies on an even pace: it was worse than none when events came late.
- The traces have hesitations and different fingers. They are simulated, so the parameters that describe the shape of real
  traces were not changed.
- More text did not help version 2 any further. The network now also reads 22 numbers for every key (`GlideMatcher.keySigns`):
  where the finger was, turns, rests and the ways to and from the key. `train_key_reranker.py` trains it, and
  `export_reranker.py` writes the file, format version 3.
- That made simulated traces easy to tell apart from what a hand does, so traces are put together from strokes of a real thumb,
  recorded by the app (`GlideRecorder`) and cut in the middle between two keys: what happens at the keys is as recorded.
  Training stops when recorded glides of words that it has not seen get worse, long before simulated ones do.
- Records that are far off the wanted keys were left out or weigh less: they are slips, not errors of the decoder. The
  records are private and not here.
- The other parameters in `GlideParameters` were found with an evolution strategy (CMA-ES) that runs the decoder itself.

## File format, version 3

Little-endian. A cost is `round(-ln P / costUnit)`.

```
header, 64 bytes, rest zero
  0 u32 magic "GLD1"     4 u32 version 3
  8 u32 N  trie nodes   12 u32 W  words      16 u32 T  UTF-16 units of text
 20 u32 S  syllables    24 u32 A  aux codes  28 f32 costUnit
 32 u32 C  words that are the first ones of pairs, or 0 without pairs
 36 u32 M  words that are the second ones    40 u32 Q  pairs
 44 u32 H  secondary word homophones         48 u32 HT UTF-16 units of homophone text
sections without padding
 childMask u32[N]   bit c: the node has a child for the letter 'a'+c
 cost      u8[N]    254 = clamped, 255 = no word ends here
 textLen   u8[W]    UTF-16 units, in node order
 text      u16[T]   the most frequent word of each code
 sylCode   u16[S]   first*26+second, ascending
 bigram    i8[S*S]  added to the cost of a word: row = syllable before it, column = its first syllable
 auxStart  u16[S+1] range of the aux codes of a syllable
 auxA u8[A], auxB u8[A] (255 = one letter only), auxCost u8[A], auxChar u16[A]
 context     u32[C]   nodes of the first words, ascending
 contextCost i8[C]    added to the cost of any word after them that has no pair
 contextEnd  i8[C]    cost if nothing follows, compared with other words
 contextMore i8[C]    cost if anything follows
 pairStart   u32[C+1] range of the pairs of a first word. Missing if C = 0
 next        u32[M]   nodes of the second words, ascending
 pairNext    u16[Q]   index in next, ascending for each first word
 pairCost    i8[Q]    added to the cost of the second word, instead of contextCost and bigram
 homNode     u32[H]   trie nodes of secondary homophones, non-decreasing (missing if H = 0)
 homDelta    u8[H]    relative cost penalty above wordCost(node): round(max(0, -ln(P_hom / P_primary)) / costUnit)
 homLen      u8[H]    UTF-16 units of each secondary homophone (2..4)
 homText     u16[HT]  UTF-16-LE characters of secondary homophones
```

Version 1 had no pairs or word homophones; version 2 had no word homophones (bytes 44..51 are zero). Nodes are in
breadth-first order and children ascend by letter, so the first child of node i is 1 + the number of bits set in
childMask[0..i-1].
