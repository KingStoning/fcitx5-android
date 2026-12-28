#!/usr/bin/env python3
# SPDX-License-Identifier: LGPL-2.1-or-later
# SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
"""
Two-Stage Batched PyTorch CUDA GPU Joint Optimizer for Wanxiang + Moqi Glide Typing.

Stage 1 — 256-Restart Batched CUDA Joint Parameter Optimization (18 GlideParameters):
  Optimizes 18 continuous GlideParameters (including compoundAuxRelief &
  auxOneBeforeNextWordExtra) simultaneously on CUDA GPU using ListNet Softmax +
  Annealed Pairwise Margin Hinge + Augmented-Lagrangian Track-1 Pure-Flypy Firewall
  and 5-Fold Lexical-Group-Stratified Cross-Validation.

Stage 2 — 5-Fold x 5-Seed (25 Fused CUDA Models -> 5 Fold-Averaged Ensemble)
  Residual Neural Lattice Reranker (28 -> 96 -> 48 -> 1 SiLU MLP):
  Re-ranks Stage-1 top-16 candidate lattices on GPU with bit-for-bit feature parity
  against `GlideNeuralReranker.computeFeatures`, selects `blendWeight` on 100%
  Out-Of-Fold unseen words under the strict Track-1 firewall, and exports
  `glide_reranker.bin` ("GLRN" little-endian binary) with round-trip verification.
"""

from __future__ import annotations

import argparse
import gzip
import json
import math
import os
import struct
import subprocess
import time
from dataclasses import dataclass
from typing import Any, Dict, List, Optional, Tuple

import torch
import torch.nn.functional as F

HOMOPHONE_GRAMMAR_WEIGHT = 0.70
COMPOUND_GRAM_BLEND = 0.45
INVALID_COST = 1.0e9
RERANK_K = 16
FEATURE_DIM = 28
RERANK_MAGIC = 0x4E524C47  # "GLRN" little-endian
RERANK_VERSION = 1


@dataclass(frozen=True)
class ParamSpec:
    name: str
    lo: float
    hi: float
    kind: str  # "abs", "delta", or "scale"
    target_field: str


PARAM_SPECS: List[ParamSpec] = [
    ParamSpec("matchLanguageWeight", 0.65, 1.05, "abs", "matchLanguageWeight"),
    ParamSpec("restScale", 0.75, 1.35, "scale", "auxRestWeight"),
    ParamSpec("auxAfterSyllableDelta", -0.45, 0.45, "delta", "auxAfterSyllableCost"),
    ParamSpec("auxAfterWordDelta", -0.50, 0.50, "delta", "auxAfterWordCost"),
    ParamSpec("auxInWordVerifiedDelta", -0.55, 0.55, "delta", "auxInWordVerifiedCost"),
    ParamSpec("auxBeforeNextWordDelta", -0.60, 0.80, "delta", "auxBeforeNextWordCost"),
    ParamSpec("auxOneBeforeNextWordDelta", -0.80, 1.50, "delta", "auxOneBeforeNextWordExtra"),
    ParamSpec("auxOneLetterDelta", -0.25, 0.25, "delta", "auxOneLetterCost"),
    ParamSpec("grammarNeutral2", 9.50, 12.20, "abs", "grammarNeutral2"),
    ParamSpec("grammarNeutral3", 13.00, 15.50, "abs", "grammarNeutral3"),
    ParamSpec("grammarNeutral4", 15.80, 18.50, "abs", "grammarNeutral4"),
    ParamSpec("grammarNeutral5", 18.50, 21.50, "abs", "grammarNeutral5"),
    ParamSpec("grammarSlope", 0.20, 0.48, "abs", "grammarSlope"),
    ParamSpec("grammarMissingCost", 0.75, 1.55, "abs", "grammarMissingCost"),
    ParamSpec("compoundBridgeWeight", 0.15, 0.75, "abs", "compoundBridgeWeight"),
    ParamSpec("compoundBridgeCap", 0.60, 2.10, "abs", "compoundBridgeCap"),
    ParamSpec("compoundAuxRelief", 0.00, 2.20, "abs", "compoundAuxRelief"),
    ParamSpec("temperature", 0.75, 1.20, "abs", "temperature"),
]

PARAM_INDEX: Dict[str, int] = {spec.name: idx for idx, spec in enumerate(PARAM_SPECS)}

DEFAULT_BASE_PARAMS: Dict[str, float] = {
    "languageWeight": 1.00,
    "matchLanguageWeight": 0.80,
    "auxRestWeight": 4.50,
    "auxEchoEndRestWeight": 4.35,
    "auxAfterSyllableCost": 2.55,
    "auxAfterWordCost": 3.10,
    "auxInWordVerifiedCost": 2.90,
    "auxBeforeNextWordCost": 2.35,
    "auxOneBeforeNextWordExtra": 1.15,
    "auxOneLetterCost": 0.05,
    "grammarNeutral2": 10.60,
    "grammarNeutral3": 14.20,
    "grammarNeutral4": 17.10,
    "grammarNeutral5": 19.80,
    "grammarSlope": 0.32,
    "grammarMissingCost": 1.15,
    "compoundBridgeWeight": 0.42,
    "compoundBridgeCap": 1.45,
    "compoundAuxRelief": 1.10,
    "temperature": 0.97,
}


def print_hardware_diagnostics(require_gpu: bool, allow_cpu: bool) -> Tuple[torch.device, Dict[str, Any]]:
    cuda_avail = torch.cuda.is_available()
    info: Dict[str, Any] = {
        "torch_version": torch.__version__,
        "cuda_available": cuda_avail,
        "cuda_version": torch.version.cuda,
        "device_name": "CPU",
        "vram_gb": 0.0,
        "compute_capability": None,
        "nvidia_smi": "",
    }
    print("=" * 92)
    print("  WANXIANG + MOQI GLIDE TWO-STAGE GPU OPTIMIZER — HARDWARE DIAGNOSTICS")
    print("=" * 92)
    print(f"  PyTorch version     : {torch.__version__}")
    print(f"  CUDA available      : {cuda_avail} (CUDA runtime: {torch.version.cuda})")

    if cuda_avail:
        props = torch.cuda.get_device_properties(0)
        vram_gb = props.total_memory / (1024.0 ** 3)
        info["device_name"] = torch.cuda.get_device_name(0)
        info["vram_gb"] = round(vram_gb, 2)
        info["compute_capability"] = f"{props.major}.{props.minor}"
        print(f"  GPU device [0]      : {info['device_name']}")
        print(f"  Total VRAM          : {vram_gb:.2f} GB (SMs={props.multi_processor_count}, CC={props.major}.{props.minor})")
        try:
            smi = subprocess.check_output(
                ["nvidia-smi", "--query-gpu=name,driver_version,memory.total,memory.free,utilization.gpu", "--format=csv,noheader"],
                text=True,
                stderr=subprocess.STDOUT,
                timeout=10,
            ).strip()
            info["nvidia_smi"] = smi
            print(f"  nvidia-smi summary  : {smi}")
        except Exception as exc:
            info["nvidia_smi"] = f"unavailable ({exc})"

    if require_gpu:
        assert cuda_avail, "CUDA GPU required (--require-gpu was passed), but torch.cuda.is_available() is False!"
    if not cuda_avail and not allow_cpu:
        raise RuntimeError("No CUDA GPU detected. Pass --require-gpu on Colab GPU or --allow-cpu for local smoke tests.")

    device = torch.device("cuda:0" if cuda_avail else "cpu")
    print(f"  Active Torch Device : {device}")
    print("=" * 92, flush=True)
    return device, info


def assign_stratified_folds(records: List[Dict[str, Any]], num_folds: int = 5) -> torch.Tensor:
    groups_by_track: Dict[int, List[str]] = {}
    group_to_fold: Dict[str, int] = {}
    for r in records:
        t = int(r["track"])
        g = str(r.get("itemGroup") or f"t{t}:{r.get('targetKeys', '')}")
        groups_by_track.setdefault(t, []).append(g)
    for t, g_list in groups_by_track.items():
        uniq = sorted(set(g_list))
        for idx, g in enumerate(uniq):
            group_to_fold[g] = (idx + t) % num_folds
    folds = [
        group_to_fold[str(r.get("itemGroup") or f"t{int(r['track'])}:{r.get('targetKeys', '')}")]
        for r in records
    ]
    return torch.tensor(folds, dtype=torch.long)


def load_lattice_dataset(path: str, device: torch.device) -> Tuple[Dict[str, Any], Dict[str, torch.Tensor], List[str]]:
    t0 = time.perf_counter()
    opener = gzip.open if path.endswith(".gz") else open
    meta_info: Dict[str, Any] = {}
    records: List[Dict[str, Any]] = []

    with opener(path, "rt", encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            obj = json.loads(line)
            if obj.get("meta"):
                meta_info = obj
                continue
            cands = obj.get("candidates")
            if not cands:
                continue
            records.append(obj)

    if not records:
        raise ValueError(f"No trace records found in {path}")

    base_params = dict(DEFAULT_BASE_PARAMS)
    if "baseParams" in meta_info:
        for k, v in meta_info["baseParams"].items():
            base_params[k] = float(v)

    n_traces = len(records)
    max_k = max(len(r["candidates"]) for r in records)
    max_b = max(
        1,
        max((len(c.get("gramBoundaries") or []) for r in records for c in r["candidates"]), default=0),
    )
    max_h = max(
        1,
        max(
            (
                len(gb["opts"]) if isinstance(gb, dict) else 1
                for r in records
                for c in r["candidates"]
                for gb in (c.get("gramBoundaries") or [])
            ),
            default=1,
        ),
    )

    subtrack_names = sorted({str(r.get("subtrack", "unknown")) for r in records})
    subtrack_to_id = {s: idx for idx, s in enumerate(subtrack_names)}

    track_t = torch.zeros(n_traces, dtype=torch.long)
    subtrack_t = torch.zeros(n_traces, dtype=torch.long)
    finger_t = torch.zeros(n_traces, dtype=torch.long)
    fold_t = assign_stratified_folds(records, num_folds=5)
    has_pause_t = torch.zeros(n_traces, dtype=torch.bool)
    has_prev_ctx_t = torch.zeros(n_traces, dtype=torch.bool)
    use_gram_t = torch.zeros(n_traces, dtype=torch.bool)
    is_adapted_t = torch.zeros(n_traces, dtype=torch.bool)
    is_thumb_t = torch.zeros(n_traces, dtype=torch.bool)
    user_aux_cost_t = torch.zeros(n_traces, dtype=torch.float32)
    trace_ln_speed_t = torch.zeros(n_traces, dtype=torch.float32)
    valid_pool_size_t = torch.zeros(n_traces, dtype=torch.float32)

    valid_mask = torch.zeros((n_traces, max_k), dtype=torch.bool)
    exact_keys = torch.zeros((n_traces, max_k), dtype=torch.bool)
    exact_text = torch.zeros((n_traces, max_k), dtype=torch.bool)
    has_aux = torch.zeros((n_traces, max_k), dtype=torch.bool)

    base_cost = torch.full((n_traces, max_k), INVALID_COST, dtype=torch.float32)
    shape_cost = torch.zeros((n_traces, max_k), dtype=torch.float32)
    rest_075 = torch.zeros((n_traces, max_k), dtype=torch.float32)
    rest_base = torch.zeros((n_traces, max_k), dtype=torch.float32)
    rest_135 = torch.zeros((n_traces, max_k), dtype=torch.float32)
    search_lang = torch.zeros((n_traces, max_k), dtype=torch.float32)

    key_len = torch.zeros((n_traces, max_k), dtype=torch.float32)
    char_len = torch.zeros((n_traces, max_k), dtype=torch.float32)
    word_cnt = torch.ones((n_traces, max_k), dtype=torch.float32)

    aux1_cnt = torch.zeros((n_traces, max_k), dtype=torch.float32)
    aux2_cnt = torch.zeros((n_traces, max_k), dtype=torch.float32)
    aux_syl_cnt = torch.zeros((n_traces, max_k), dtype=torch.float32)
    aux_word_cnt = torch.zeros((n_traces, max_k), dtype=torch.float32)
    aux_inline_cnt = torch.zeros((n_traces, max_k), dtype=torch.float32)
    aux_next_cnt = torch.zeros((n_traces, max_k), dtype=torch.float32)
    aux_one_next_cnt = torch.zeros((n_traces, max_k), dtype=torch.float32)
    unscored_gram = torch.zeros((n_traces, max_k), dtype=torch.float32)

    bound_active = torch.zeros((n_traces, max_k, max_b), dtype=torch.bool)
    bound_cs = torch.zeros((n_traces, max_k, max_b), dtype=torch.float32)
    bound_ac = torch.zeros((n_traces, max_k, max_b), dtype=torch.float32)
    opt_active = torch.zeros((n_traces, max_k, max_b, max_h), dtype=torch.bool)
    opt_weight = torch.zeros((n_traces, max_k, max_b, max_h), dtype=torch.float32)
    opt_len = torch.zeros((n_traces, max_k, max_b, max_h), dtype=torch.long)
    opt_full = torch.zeros((n_traces, max_k, max_b, max_h), dtype=torch.float32)
    opt_hom_delta = torch.zeros((n_traces, max_k, max_b, max_h), dtype=torch.float32)

    for i, r in enumerate(records):
        track_t[i] = int(r["track"])
        subtrack_t[i] = subtrack_to_id[str(r.get("subtrack", "unknown"))]
        finger_t[i] = int(r.get("finger", 0))
        has_pause_t[i] = bool(r.get("hasPause", False))
        has_prev_ctx_t[i] = bool(r.get("hasPrevContext", r.get("hasCtx", False)))
        use_gram_t[i] = bool(r.get("useGram", len(r["candidates"][0].get("gramBoundaries", [])) > 0))
        is_adapted_t[i] = bool(r.get("isAdapted", False))
        is_thumb_t[i] = bool(r.get("isThumb", False))
        user_aux_cost_t[i] = float(r.get("userAuxCost", 0.0))
        trace_ln_speed_t[i] = float(r.get("traceLnSpeed", 0.0))

        cands = r["candidates"][:max_k]
        valid_pool_size_t[i] = float(r.get("validPoolSize", len(cands)))
        for k, c in enumerate(cands):
            valid_mask[i, k] = True
            exact_keys[i, k] = bool(c.get("isExactKeys", False))
            exact_text[i, k] = bool(c.get("isExactText", False))
            has_aux[i, k] = bool(c.get("hasAux", False))

            shape_c = float(c.get("shapeCost", 0.0))
            r_base = float(c.get("restCostBase", 0.0))
            s_lang = float(c.get("searchLangBase", 0.0))
            fallback_bc = shape_c + r_base + s_lang * (base_params["matchLanguageWeight"] / base_params["languageWeight"])
            base_cost[i, k] = float(c.get("baseCost", fallback_bc))
            shape_cost[i, k] = shape_c

            rest_075[i, k] = float(c.get("restCost075", r_base * 0.75))
            rest_base[i, k] = r_base
            rest_135[i, k] = float(c.get("restCost135", r_base * 1.35))
            search_lang[i, k] = s_lang

            key_len[i, k] = float(c.get("keyLen", len(str(c.get("keys", "")))))
            char_len[i, k] = float(c.get("charLen", len(str(c.get("text", "")))))
            word_cnt[i, k] = float(c.get("wordCount", 1))

            aux1_cnt[i, k] = float(c.get("aux1Count", 0))
            aux2_cnt[i, k] = float(c.get("aux2Count", 0))
            aux_syl_cnt[i, k] = float(
                c.get(
                    "auxAfterSylCount",
                    c.get("aux1Count", 0) + c.get("aux2Count", 0) - c.get("wordFinalAuxCount", 0) - c.get("inlineAuxCount", 0),
                )
            )
            aux_word_cnt[i, k] = float(c.get("wordFinalAuxCount", 0))
            aux_inline_cnt[i, k] = float(c.get("inlineAuxCount", 0))
            aux_next_cnt[i, k] = float(c.get("auxBeforeNextWordCount", 0))
            aux_one_next_cnt[i, k] = float(c.get("auxOneBeforeNextWordCount", 0))
            unscored_gram[i, k] = float(c.get("unscoredGramBoundaries", 0))

            gbs = c.get("gramBoundaries") or []
            for b_idx, gb in enumerate(gbs[:max_b]):
                bound_active[i, k, b_idx] = True
                if isinstance(gb, dict):
                    bound_cs[i, k, b_idx] = float(gb.get("cs", gb.get("compoundSaving", 0.0)))
                    bound_ac[i, k, b_idx] = float(gb.get("ac", gb.get("auxCompFlag", 0)))
                    opts = gb.get("opts") or []
                else:
                    bound_cs[i, k, b_idx] = float(gb[4]) if len(gb) >= 5 else 0.0
                    bound_ac[i, k, b_idx] = 0.0
                    opts = [gb[:4]]
                if not opts:
                    opt_active[i, k, b_idx, 0] = True
                for h_idx, opt in enumerate(opts[:max_h]):
                    opt_active[i, k, b_idx, h_idx] = True
                    opt_weight[i, k, b_idx, h_idx] = float(opt[0])
                    opt_len[i, k, b_idx, h_idx] = int(opt[1])
                    opt_full[i, k, b_idx, h_idx] = 1.0 if bool(opt[2]) else 0.0
                    opt_hom_delta[i, k, b_idx, h_idx] = float(opt[3])

    tensors = {
        "track": track_t.to(device),
        "subtrack": subtrack_t.to(device),
        "finger": finger_t.to(device),
        "fold": fold_t.to(device),
        "has_pause": has_pause_t.to(device),
        "has_prev_ctx": has_prev_ctx_t.to(device),
        "use_gram": use_gram_t.to(device),
        "is_adapted": is_adapted_t.to(device),
        "is_thumb": is_thumb_t.to(device),
        "user_aux_cost": user_aux_cost_t.to(device),
        "trace_ln_speed": trace_ln_speed_t.to(device),
        "valid_pool_size": valid_pool_size_t.to(device),
        "valid_mask": valid_mask.to(device),
        "exact_keys": exact_keys.to(device),
        "exact_text": exact_text.to(device),
        "has_aux": has_aux.to(device),
        "base_cost": base_cost.to(device),
        "shape_cost": shape_cost.to(device),
        "rest_075": rest_075.to(device),
        "rest_base": rest_base.to(device),
        "rest_135": rest_135.to(device),
        "search_lang": search_lang.to(device),
        "key_len": key_len.to(device),
        "char_len": char_len.to(device),
        "word_cnt": word_cnt.to(device),
        "aux1_cnt": aux1_cnt.to(device),
        "aux2_cnt": aux2_cnt.to(device),
        "aux_syl_cnt": aux_syl_cnt.to(device),
        "aux_word_cnt": aux_word_cnt.to(device),
        "aux_inline_cnt": aux_inline_cnt.to(device),
        "aux_next_cnt": aux_next_cnt.to(device),
        "aux_one_next_cnt": aux_one_next_cnt.to(device),
        "unscored_gram": unscored_gram.to(device),
        "bound_active": bound_active.to(device),
        "bound_cs": bound_cs.to(device),
        "bound_ac": bound_ac.to(device),
        "opt_active": opt_active.to(device),
        "opt_weight": opt_weight.to(device),
        "opt_len": opt_len.to(device),
        "opt_full": opt_full.to(device),
        "opt_hom_delta": opt_hom_delta.to(device),
    }

    dt = time.perf_counter() - t0
    total_hyps = int(valid_mask.sum().item())
    print(
        f"  Loaded {n_traces:,} Dev lattices ({total_hyps:,} hypotheses, "
        f"shape=[N={n_traces}, K={max_k}, B={max_b}, H={max_h}]) onto {device} in {dt:.2f}s",
        flush=True,
    )
    meta_out = {"raw_meta": meta_info, "base_params": base_params, "total_hypotheses": total_hyps}
    return meta_out, tensors, subtrack_names


def build_base_theta(base_params: Dict[str, float], device: torch.device) -> torch.Tensor:
    vals: List[float] = []
    for spec in PARAM_SPECS:
        if spec.kind == "delta":
            v = 0.0
        elif spec.kind == "scale":
            v = 1.0
        else:
            v = float(base_params.get(spec.target_field, DEFAULT_BASE_PARAMS[spec.target_field]))
        vals.append(min(max(v, spec.lo + 1e-4), spec.hi - 1e-4))
    return torch.tensor(vals, dtype=torch.float32, device=device)


class BatchedLatticeCostModel:
    """Evaluates `[R, N, K]` candidate costs across `R` parameter vectors in fused CUDA kernels."""

    def __init__(self, tensors: Dict[str, torch.Tensor], base_params: Dict[str, float], device: torch.device):
        self.t = tensors
        self.base_params = base_params
        self.device = device
        self.lang_w_denom = float(base_params.get("languageWeight", 1.0))
        self.base_mlw = float(base_params.get("matchLanguageWeight", 0.80))
        self.base_missing = float(base_params.get("grammarMissingCost", 1.15))
        self.base_theta = build_base_theta(base_params, device)

        # Precompute baseline grammar + bridge totals once for exact residual reconstruction
        with torch.no_grad():
            g0, b0 = self._eval_gram_and_bridge_components(self.base_theta.unsqueeze(0))
            self.base_gram_total = g0[0]       # [N, K]
            self.base_bridge_total = b0[0]     # [N, K]

    def _eval_gram_and_bridge_components(self, theta: torch.Tensor) -> Tuple[torch.Tensor, torch.Tensor]:
        """Returns (gram_cost [R, N, K], bridge_applied [R, N, K])."""
        t = self.t
        n2 = theta[:, PARAM_INDEX["grammarNeutral2"]].view(-1, 1, 1, 1, 1)
        n3 = theta[:, PARAM_INDEX["grammarNeutral3"]].view(-1, 1, 1, 1, 1)
        n4 = theta[:, PARAM_INDEX["grammarNeutral4"]].view(-1, 1, 1, 1, 1)
        n5 = theta[:, PARAM_INDEX["grammarNeutral5"]].view(-1, 1, 1, 1, 1)
        slope = theta[:, PARAM_INDEX["grammarSlope"]].view(-1, 1, 1, 1, 1)
        miss = theta[:, PARAM_INDEX["grammarMissingCost"]].view(-1, 1, 1, 1, 1)
        cb_w = theta[:, PARAM_INDEX["compoundBridgeWeight"]].view(-1, 1, 1, 1)
        cb_cap = theta[:, PARAM_INDEX["compoundBridgeCap"]].view(-1, 1, 1, 1)
        cb_rel = theta[:, PARAM_INDEX["compoundAuxRelief"]].view(-1, 1, 1, 1)

        olen = t["opt_len"].unsqueeze(0)
        ow = t["opt_weight"].unsqueeze(0)
        ofull = t["opt_full"].unsqueeze(0)
        ohom = t["opt_hom_delta"].unsqueeze(0)
        oact = t["opt_active"].unsqueeze(0)

        neutral = torch.where(
            olen <= 2, n2, torch.where(olen == 3, n3, torch.where(olen == 4, n4, n5))
        )
        raw = (neutral - ow) * slope
        adj = ofull * raw + (1.0 - ofull) * (0.5 * raw + 0.5 * miss)
        gm = torch.where(ow <= 0.0, miss, torch.minimum(adj, miss))
        cand_score = gm + ohom * HOMOPHONE_GRAMMAR_WEIGHT
        cand_score = torch.where(oact, cand_score, torch.full_like(cand_score, 1.0e6))
        best_b = cand_score.min(dim=-1).values  # [R, N, K, B]

        b_act = t["bound_active"].unsqueeze(0)
        best_b = torch.where(b_act, best_b, torch.zeros_like(best_b))
        gram_sum = best_b.sum(dim=-1) + t["unscored_gram"].unsqueeze(0) * miss.squeeze(-1).squeeze(-1)

        cs = t["bound_cs"].unsqueeze(0)
        ac = t["bound_ac"].unsqueeze(0)
        eff_cs = torch.where(cs > 0.0, cs + ac * cb_rel, torch.zeros_like(cs))
        bridge = torch.clamp(eff_cs * cb_w, min=torch.zeros_like(cb_cap), max=cb_cap)
        is_miss = (best_b >= (miss.squeeze(-1) - 1.0e-5)).to(bridge.dtype)
        bridge_applied = torch.where(
            b_act & (eff_cs > 0.0),
            bridge * (is_miss + (1.0 - is_miss) * COMPOUND_GRAM_BLEND),
            torch.zeros_like(bridge),
        )
        return gram_sum, bridge_applied.sum(dim=-1)

    def eval_costs_and_components(self, theta: torch.Tensor) -> Tuple[torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor]:
        """Returns (total_cost, rest_cost, gram_cost, bridge_applied) each of shape [R, N, K]."""
        t = self.t
        mlw = theta[:, PARAM_INDEX["matchLanguageWeight"]].view(-1, 1, 1)
        rscale = theta[:, PARAM_INDEX["restScale"]].view(-1, 1, 1)
        d_syl = theta[:, PARAM_INDEX["auxAfterSyllableDelta"]].view(-1, 1, 1)
        d_word = theta[:, PARAM_INDEX["auxAfterWordDelta"]].view(-1, 1, 1)
        d_inw = theta[:, PARAM_INDEX["auxInWordVerifiedDelta"]].view(-1, 1, 1)
        d_next = theta[:, PARAM_INDEX["auxBeforeNextWordDelta"]].view(-1, 1, 1)
        d_one_next = theta[:, PARAM_INDEX["auxOneBeforeNextWordDelta"]].view(-1, 1, 1)
        d_one = theta[:, PARAM_INDEX["auxOneLetterDelta"]].view(-1, 1, 1)

        # Piecewise linear interpolation of restCost across [0.75, 1.00, 1.35]
        r075 = t["rest_075"].unsqueeze(0)
        r100 = t["rest_base"].unsqueeze(0)
        r135 = t["rest_135"].unsqueeze(0)
        t_lo = (rscale - 0.75) / 0.25
        t_hi = (rscale - 1.00) / 0.35
        rest_new = torch.where(rscale <= 1.0, r075 + t_lo * (r100 - r075), r100 + t_hi * (r135 - r100))
        d_rest = rest_new - r100

        mlw_ratio = mlw / self.lang_w_denom
        d_lang = (mlw - self.base_mlw) / self.lang_w_denom * t["search_lang"].unsqueeze(0)
        d_aux = mlw_ratio * (
            d_syl * t["aux_syl_cnt"].unsqueeze(0)
            + d_word * t["aux_word_cnt"].unsqueeze(0)
            + d_inw * t["aux_inline_cnt"].unsqueeze(0)
            + d_next * t["aux_next_cnt"].unsqueeze(0)
            + d_one_next * t["aux_one_next_cnt"].unsqueeze(0)
            + d_one * t["aux1_cnt"].unsqueeze(0)
        )

        gram_new, bridge_new = self._eval_gram_and_bridge_components(theta)
        d_gram = (gram_new - self.base_gram_total.unsqueeze(0)) - (bridge_new - self.base_bridge_total.unsqueeze(0))

        total = t["base_cost"].unsqueeze(0) + d_rest + d_lang + d_aux + d_gram
        total = torch.where(t["valid_mask"].unsqueeze(0), total, torch.full_like(total, INVALID_COST))
        return total, rest_new, gram_new, bridge_new

    def eval_costs(self, theta: torch.Tensor) -> torch.Tensor:
        return self.eval_costs_and_components(theta)[0]


def theta_to_glide_params(theta_row: torch.Tensor, base_params: Dict[str, float]) -> Dict[str, float]:
    vals = theta_row.detach().cpu().tolist()
    out: Dict[str, float] = {}
    mlw = vals[PARAM_INDEX["matchLanguageWeight"]]
    rscale = vals[PARAM_INDEX["restScale"]]
    out["matchLanguageWeight"] = round(mlw, 4)
    out["auxRestWeight"] = round(base_params["auxRestWeight"] * rscale, 4)
    out["auxEchoEndRestWeight"] = round(base_params["auxEchoEndRestWeight"] * rscale, 4)
    out["auxAfterSyllableCost"] = round(base_params["auxAfterSyllableCost"] + vals[PARAM_INDEX["auxAfterSyllableDelta"]], 4)
    out["auxAfterWordCost"] = round(base_params["auxAfterWordCost"] + vals[PARAM_INDEX["auxAfterWordDelta"]], 4)
    out["auxInWordVerifiedCost"] = round(base_params["auxInWordVerifiedCost"] + vals[PARAM_INDEX["auxInWordVerifiedDelta"]], 4)
    out["auxBeforeNextWordCost"] = round(base_params["auxBeforeNextWordCost"] + vals[PARAM_INDEX["auxBeforeNextWordDelta"]], 4)
    out["auxOneBeforeNextWordExtra"] = round(base_params["auxOneBeforeNextWordExtra"] + vals[PARAM_INDEX["auxOneBeforeNextWordDelta"]], 4)
    out["auxOneLetterCost"] = round(max(0.0, base_params["auxOneLetterCost"] + vals[PARAM_INDEX["auxOneLetterDelta"]]), 4)
    out["grammarNeutral2"] = round(vals[PARAM_INDEX["grammarNeutral2"]], 4)
    out["grammarNeutral3"] = round(vals[PARAM_INDEX["grammarNeutral3"]], 4)
    out["grammarNeutral4"] = round(vals[PARAM_INDEX["grammarNeutral4"]], 4)
    out["grammarNeutral5"] = round(vals[PARAM_INDEX["grammarNeutral5"]], 4)
    out["grammarSlope"] = round(vals[PARAM_INDEX["grammarSlope"]], 4)
    out["grammarMissingCost"] = round(vals[PARAM_INDEX["grammarMissingCost"]], 4)
    out["compoundBridgeWeight"] = round(vals[PARAM_INDEX["compoundBridgeWeight"]], 4)
    out["compoundBridgeCap"] = round(vals[PARAM_INDEX["compoundBridgeCap"]], 4)
    out["compoundAuxRelief"] = round(vals[PARAM_INDEX["compoundAuxRelief"]], 4)
    out["temperature"] = round(vals[PARAM_INDEX["temperature"]], 4)
    return out


def compute_metrics_for_costs(
    costs_nk: torch.Tensor,
    tensors: Dict[str, torch.Tensor],
    mask: Optional[torch.Tensor] = None,
) -> Dict[str, float]:
    """Compute exact per-track and per-finger Top-1 / Top-4 / FP-Aux metrics for `[N, K]` costs."""
    if mask is not None:
        costs = costs_nk[mask]
        exact_k = tensors["exact_keys"][mask]
        has_aux = tensors["has_aux"][mask]
        track = tensors["track"][mask]
        finger = tensors["finger"][mask]
    else:
        costs = costs_nk
        exact_k = tensors["exact_keys"]
        has_aux = tensors["has_aux"]
        track = tensors["track"]
        finger = tensors["finger"]

    top1_idx = costs.argmin(dim=-1)  # [M]
    ar = torch.arange(costs.shape[0], device=costs.device)
    top1_hit = exact_k[ar, top1_idx].float()
    top1_aux = has_aux[ar, top1_idx].float()

    top4_idx = costs.topk(min(4, costs.shape[1]), dim=-1, largest=False).indices
    top4_hit = exact_k.gather(1, top4_idx).any(dim=-1).float()

    def pct(cond: torch.Tensor, vals: torch.Tensor) -> float:
        cnt = int(cond.sum().item())
        return round(100.0 * float(vals[cond].mean().item()), 2) if cnt > 0 else 0.0

    t1 = track == 1
    t2 = track == 2
    t3 = track == 3
    t4 = track == 4
    aux_all = track >= 2

    return {
        "overall_top1": round(100.0 * float(top1_hit.mean().item()), 2),
        "overall_top4": round(100.0 * float(top4_hit.mean().item()), 2),
        "track1_top1": pct(t1, top1_hit),
        "track1_fp_aux_pct": pct(t1, top1_aux),
        "track2_top1": pct(t2, top1_hit),
        "track3_top1": pct(t3, top1_hit),
        "track4_top1": pct(t4, top1_hit),
        "aux_tracks_top1": pct(aux_all, top1_hit),
        "finger_a_top1": pct(finger == 0, top1_hit),
        "finger_b_top1": pct(finger == 1, top1_hit),
        "finger_c_top1": pct(finger == 2, top1_hit),
    }


def stage1_optimize(
    model: BatchedLatticeCostModel,
    tensors: Dict[str, torch.Tensor],
    epochs: int,
    restarts: int,
    lr: float,
    seed: int,
    chunk_size: int = 32,
) -> Tuple[torch.Tensor, List[Dict[str, Any]], Dict[str, Any]]:
    device = model.device
    lo = torch.tensor([s.lo for s in PARAM_SPECS], dtype=torch.float32, device=device)
    hi = torch.tensor([s.hi for s in PARAM_SPECS], dtype=torch.float32, device=device)
    span = hi - lo

    base_theta = model.base_theta
    base_u = torch.logit(((base_theta - lo) / span).clamp(1e-4, 1.0 - 1e-4))

    g = torch.Generator(device=device)
    g.manual_seed(seed)

    # Diverse multi-start initialization: restart 0 = exact baseline, others Latin/Gaussian spread
    u_init = base_u.unsqueeze(0).repeat(restarts, 1)
    if restarts > 1:
        noise = torch.randn((restarts - 1, len(PARAM_SPECS)), generator=g, device=device) * 0.55
        # Half restarts wider exploration
        half = (restarts - 1) // 2
        noise[half:] *= 1.8
        u_init[1:] = (u_init[1:] + noise).clamp(-3.0, 3.0)

    u_param = torch.nn.Parameter(u_init.clone())
    opt = torch.optim.AdamW([u_param], lr=lr, weight_decay=1e-4)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=max(1, epochs), eta_min=lr * 0.04)

    valid = tensors["valid_mask"]
    exact_k = tensors["exact_keys"]
    has_aux = tensors["has_aux"]
    track = tensors["track"]
    t1_mask = track == 1
    aux_mask = track >= 2

    has_target = exact_k.any(dim=-1)  # [N]
    # Trace weights: balance Tracks 2/3/4 while guarding Track 1
    w_trace = torch.where(
        track == 1,
        torch.full_like(track, 1.35, dtype=torch.float32),
        torch.where(track == 4, torch.full_like(track, 1.45, dtype=torch.float32), torch.full_like(track, 1.25, dtype=torch.float32)),
    )
    w_trace = w_trace * has_target.float()
    w_sum = w_trace.sum().clamp_min(1.0)

    t1_float = (t1_mask & has_target).float()
    t1_denom = t1_float.sum().clamp_min(1.0)

    with torch.no_grad():
        base_costs = model.eval_costs(base_theta.unsqueeze(0))[0]
        base_metrics = compute_metrics_for_costs(base_costs, tensors)

    history: List[Dict[str, Any]] = []
    log_every = max(1, epochs // 12)
    t_start = time.perf_counter()

    for ep in range(1, epochs + 1):
        frac = (ep - 1) / max(1, epochs - 1)
        tau = 0.50 * ((0.06 / 0.50) ** frac)
        opt.zero_grad(set_to_none=True)

        loss_per_r = torch.zeros(restarts, dtype=torch.float32, device=device)

        for c0 in range(0, restarts, chunk_size):
            c1 = min(restarts, c0 + chunk_size)
            th = lo + span * torch.sigmoid(u_param[c0:c1])  # [C, P]
            prox_c = 0.0025 * (((th - base_theta.unsqueeze(0)) / span.unsqueeze(0)) ** 2).sum(dim=-1)
            costs = model.eval_costs(th)  # [C, N, K]
            temp = th[:, PARAM_INDEX["temperature"]].view(-1, 1, 1)

            # 1. ListNet Softmax NLL
            logits = -costs / temp
            logits = torch.where(valid.unsqueeze(0), logits, torch.full_like(logits, -1.0e9))
            log_probs = F.log_softmax(logits, dim=-1)
            tgt_log_probs = torch.where(exact_k.unsqueeze(0), log_probs, torch.full_like(log_probs, -1.0e9))
            nll = -torch.logsumexp(tgt_log_probs, dim=-1)  # [C, N]
            nll = torch.where(has_target.unsqueeze(0), nll, torch.zeros_like(nll))

            # 2. Annealed Pairwise Margin Hinge
            tgt_costs = torch.where(exact_k.unsqueeze(0), costs, torch.full_like(costs, 1.0e6)).min(dim=-1).values
            wrong_mask = valid.unsqueeze(0) & (~exact_k.unsqueeze(0))
            wrong_costs = torch.where(wrong_mask, costs, torch.full_like(costs, 1.0e6)).min(dim=-1).values
            margin_loss = F.softplus((tgt_costs - wrong_costs + 0.35) / tau) * tau
            margin_loss = torch.where(has_target.unsqueeze(0), margin_loss, torch.zeros_like(margin_loss))

            # 3. Track-1 Pure-Flypy Augmented-Lagrangian Firewall (penalize any Track-1 margin drop or FP-Aux)
            aux_wrong = valid.unsqueeze(0) & has_aux.unsqueeze(0) & (~exact_k.unsqueeze(0))
            aux_wrong_min = torch.where(aux_wrong, costs, torch.full_like(costs, 1.0e6)).min(dim=-1).values
            fp_aux_pen = F.softplus((tgt_costs - aux_wrong_min + 0.45) / tau) * tau
            fp_aux_pen = torch.where(aux_wrong.any(dim=-1), fp_aux_pen, torch.zeros_like(fp_aux_pen))
            t1_firewall = (
                (2.2 * margin_loss + 2.8 * fp_aux_pen) * t1_float.unsqueeze(0)
            ).sum(dim=-1) / t1_denom

            main_loss = ((0.55 * nll + 0.45 * margin_loss) * w_trace.unsqueeze(0)).sum(dim=-1) / w_sum
            chunk_loss = main_loss + t1_firewall + prox_c
            chunk_loss.sum().backward()
            loss_per_r[c0:c1] = chunk_loss.detach()

        torch.nn.utils.clip_grad_norm_([u_param], 5.0)
        opt.step()
        sched.step()

        if ep == 1 or ep % log_every == 0 or ep == epochs:
            with torch.no_grad():
                best_r = int(loss_per_r.argmin().item())
                th_best = (lo + span * torch.sigmoid(u_param[best_r])).unsqueeze(0)
                m_best = compute_metrics_for_costs(model.eval_costs(th_best)[0], tensors)
                row = {
                    "epoch": ep,
                    "tau": round(tau, 4),
                    "best_loss": round(float(loss_per_r[best_r].item()), 5),
                    "mean_loss": round(float(loss_per_r.mean().item()), 5),
                    "track1_top1": m_best["track1_top1"],
                    "track1_fp_aux_pct": m_best["track1_fp_aux_pct"],
                    "track2_top1": m_best["track2_top1"],
                    "track3_top1": m_best["track3_top1"],
                    "track4_top1": m_best["track4_top1"],
                    "overall_top1": m_best["overall_top1"],
                }
                history.append(row)
                print(
                    f"  [Stage1 {ep:4d}/{epochs}] tau={tau:.3f} | loss={row['best_loss']:.4f} (mean={row['mean_loss']:.4f}) | "
                    f"T1={row['track1_top1']:.2f}% (FP={row['track1_fp_aux_pct']:.2f}%) | "
                    f"T2={row['track2_top1']:.2f}% | T3={row['track3_top1']:.2f}% | T4={row['track4_top1']:.2f}% | All={row['overall_top1']:.2f}%",
                    flush=True,
                )

    # 5-Fold Stratified Lexical-Group Cross-Validation selection across all restarts + baseline
    with torch.no_grad():
        cand_thetas = torch.cat([base_theta.unsqueeze(0), lo + span * torch.sigmoid(u_param)], dim=0)  # [R+1, P]
        folds = tensors["fold"]
        n_pool = cand_thetas.shape[0]
        feasible_count = 0
        best_idx = 0
        best_score = -1.0e9
        best_oof_stats: Dict[str, float] = {}

        base_t1 = base_metrics["track1_top1"]
        base_fp = base_metrics["track1_fp_aux_pct"]

        for r in range(n_pool):
            c_nk = model.eval_costs(cand_thetas[r : r + 1])[0]
            full_m = compute_metrics_for_costs(c_nk, tensors)
            # Strict firewall: Track 1 Top-1 >= baseline - 0.05% AND FP-Aux <= baseline + 0.05%
            feasible = (full_m["track1_top1"] >= base_t1 - 0.05) and (full_m["track1_fp_aux_pct"] <= base_fp + 0.05)
            if feasible:
                feasible_count += 1
            # Compute mean across 5 folds
            f_all, f_t1, f_aux = [], [], []
            for f in range(5):
                fm = compute_metrics_for_costs(c_nk, tensors, mask=(folds == f))
                f_all.append(fm["overall_top1"])
                f_t1.append(fm["track1_top1"])
                f_aux.append(fm["aux_tracks_top1"])
            mean_all = sum(f_all) / 5.0
            mean_t1 = sum(f_t1) / 5.0
            mean_aux = sum(f_aux) / 5.0
            score = (mean_aux + 0.35 * mean_all) if feasible else (-1000.0 + mean_all)
            if score > best_score:
                best_score = score
                best_idx = r
                best_oof_stats = {
                    "mean_oof_overall_top1": round(mean_all, 2),
                    "mean_oof_track1_top1": round(mean_t1, 2),
                    "mean_oof_aux_tracks_top1": round(mean_aux, 2),
                }

        best_theta = cand_thetas[best_idx].clone()
        cv_summary = {
            "selected_source": "baseline" if best_idx == 0 else f"restart_{best_idx - 1}",
            "feasible_candidates_out_of_pool": f"{feasible_count}/{n_pool}",
            "stage1_seconds": round(time.perf_counter() - t_start, 2),
            "hypotheses_evaluated": int(restarts * epochs * int(valid.sum().item())),
            **best_oof_stats,
        }
    return best_theta, history, cv_summary


def build_reranker_features_gpu(
    model: BatchedLatticeCostModel,
    best_theta: torch.Tensor,
    tensors: Dict[str, torch.Tensor],
) -> Tuple[torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor]:
    """
    Re-sorts each trace by Stage-1 optimal linear cost, takes top-16 candidates, and builds
    the exact 28-feature tensor `[N, 16, 28]` matching `GlideNeuralReranker.computeFeatures`
    line-for-line!

    Returns:
      feats:      [N, 16, 28] float32
      s1_costs:   [N, 16]     float32 (Stage-1 linear costs)
      s1_valid:   [N, 16]     bool
      s1_exact:   [N, 16]     bool
      s1_has_aux: [N, 16]     bool
    """
    with torch.no_grad():
        costs_all, rest_all, gram_all, bridge_all = model.eval_costs_and_components(best_theta.unsqueeze(0))
        c0 = costs_all[0]       # [N, K]
        r0 = rest_all[0]        # [N, K]
        g0 = gram_all[0]        # [N, K]
        b0 = bridge_all[0]      # [N, K]

        N, K = c0.shape
        K16 = min(RERANK_K, K)
        # Sort by Stage-1 linear cost ascending
        order = torch.argsort(c0, dim=-1)[:, :K16]  # [N, K16]

        def gather2(x: torch.Tensor) -> torch.Tensor:
            return x.gather(1, order)

        lin = gather2(c0)
        valid = gather2(tensors["valid_mask"])
        exact = gather2(tensors["exact_keys"])
        has_aux = gather2(tensors["has_aux"])
        shape = gather2(tensors["shape_cost"])
        rest = gather2(r0)
        slang = gather2(tensors["search_lang"])
        gram = gather2(g0)
        bridge = gather2(b0)
        klen = gather2(tensors["key_len"])
        clen = gather2(tensors["char_len"])
        wcnt = gather2(tensors["word_cnt"])
        a1 = gather2(tensors["aux1_cnt"])
        a2 = gather2(tensors["aux2_cnt"])
        asyl = gather2(tensors["aux_syl_cnt"])
        aword = gather2(tensors["aux_word_cnt"])
        ainl = gather2(tensors["aux_inline_cnt"])
        anext = gather2(tensors["aux_next_cnt"])

        pool_size = valid.sum(dim=-1, keepdim=True).clamp_min(1).float()  # [N, 1]
        rank_in_pool = torch.arange(K16, device=c0.device, dtype=torch.float32).unsqueeze(0).expand(N, K16)
        best_lin = lin[:, :1]  # [N, 1]
        best_klen = klen[:, :1]  # [N, 1]

        pure_costs = torch.where(valid & (~has_aux), lin, torch.full_like(lin, float("inf")))
        best_pure = pure_costs.min(dim=-1, keepdim=True).values
        has_pure = torch.isfinite(best_pure)

        aux_costs = torch.where(valid & has_aux, lin, torch.full_like(lin, float("inf")))
        best_aux = aux_costs.min(dim=-1, keepdim=True).values
        has_aux_any = torch.isfinite(best_aux)

        valid_shape = torch.where(valid, shape, torch.full_like(shape, float("inf")))
        best_shape = valid_shape.min(dim=-1, keepdim=True).values

        is_thumb = tensors["is_thumb"].float().unsqueeze(1).expand(N, K16)
        is_adapted = tensors["is_adapted"].float().unsqueeze(1).expand(N, K16)
        user_aux = tensors["user_aux_cost"].unsqueeze(1).expand(N, K16)
        has_prev = tensors["has_prev_ctx"].float().unsqueeze(1).expand(N, K16)
        ln_speed = tensors["trace_ln_speed"].unsqueeze(1).expand(N, K16)

        f = torch.zeros((N, K16, FEATURE_DIM), dtype=torch.float32, device=c0.device)
        f[:, :, 0] = (lin - best_lin).clamp(0.0, 15.0)
        f[:, :, 1] = (rank_in_pool / (pool_size - 1.0).clamp_min(1.0)).clamp(0.0, 1.0)
        f[:, :, 2] = torch.where(has_pure, lin - best_pure, torch.zeros_like(lin)).clamp(-10.0, 10.0)
        f[:, :, 3] = torch.where(has_aux_any, lin - best_aux, torch.zeros_like(lin)).clamp(-10.0, 10.0)
        f[:, :, 4] = (shape - best_shape).clamp(-8.0, 12.0)
        f[:, :, 5] = (shape / klen.clamp_min(1.0)).clamp(0.0, 8.0)
        f[:, :, 6] = rest.clamp(-6.0, 6.0)
        f[:, :, 7] = (rest < -0.05).float()
        f[:, :, 8] = (slang / clen.clamp_min(1.0)).clamp(0.0, 12.0)
        f[:, :, 9] = gram.clamp(-5.0, 5.0)
        f[:, :, 10] = bridge.clamp(0.0, 3.0)
        f[:, :, 11] = (klen - best_klen).clamp(-6.0, 6.0)
        f[:, :, 12] = torch.log1p(klen.clamp_min(0.0))
        f[:, :, 13] = wcnt.clamp(1.0, 6.0)
        f[:, :, 14] = (clen - wcnt).clamp(0.0, 6.0)
        f[:, :, 15] = has_aux.float()
        f[:, :, 16] = a1.clamp(0.0, 3.0)
        f[:, :, 17] = a2.clamp(0.0, 3.0)
        f[:, :, 18] = asyl.clamp(0.0, 3.0)
        f[:, :, 19] = aword.clamp(0.0, 3.0)
        f[:, :, 20] = ainl.clamp(0.0, 3.0)
        f[:, :, 21] = anext.clamp(0.0, 3.0)
        f[:, :, 22] = is_thumb
        f[:, :, 23] = is_adapted
        f[:, :, 24] = user_aux.clamp(-2.0, 2.0)
        f[:, :, 25] = has_prev
        f[:, :, 26] = ln_speed.clamp(-1.5, 1.5)
        f[:, :, 27] = (has_aux & (rest >= -0.05) & (~tensors["has_prev_ctx"].unsqueeze(1)) & (~tensors["is_adapted"].unsqueeze(1))).float()

        f = torch.where(valid.unsqueeze(-1), f, torch.zeros_like(f))
        return f, lin, valid, exact, has_aux


def write_reranker_binary(
    path: str,
    num_models: int,
    h1: int,
    h2: int,
    max_delta: float,
    blend_weight: float,
    feat_mean: Optional[torch.Tensor],
    feat_inv_std: Optional[torch.Tensor],
    w1: Optional[torch.Tensor],
    b1: Optional[torch.Tensor],
    w2: Optional[torch.Tensor],
    b2: Optional[torch.Tensor],
    w3: Optional[torch.Tensor],
    b3: Optional[torch.Tensor],
) -> int:
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "wb") as fp:
        fp.write(
            struct.pack(
                "<6i2f",
                RERANK_MAGIC,
                RERANK_VERSION,
                int(num_models),
                FEATURE_DIM,
                int(h1),
                int(h2),
                float(max_delta),
                float(blend_weight),
            )
        )
        if num_models > 0:
            assert feat_mean is not None and feat_inv_std is not None
            assert w1 is not None and b1 is not None and w2 is not None and b2 is not None and w3 is not None and b3 is not None
            fp.write(struct.pack(f"<{FEATURE_DIM}f", *feat_mean.detach().cpu().float().tolist()))
            fp.write(struct.pack(f"<{FEATURE_DIM}f", *feat_inv_std.detach().cpu().float().tolist()))
            for m in range(num_models):
                fp.write(struct.pack(f"<{h1 * FEATURE_DIM}f", *w1[m].detach().cpu().float().reshape(-1).tolist()))
                fp.write(struct.pack(f"<{h1}f", *b1[m].detach().cpu().float().reshape(-1).tolist()))
                fp.write(struct.pack(f"<{h2 * h1}f", *w2[m].detach().cpu().float().reshape(-1).tolist()))
                fp.write(struct.pack(f"<{h2}f", *b2[m].detach().cpu().float().reshape(-1).tolist()))
                fp.write(struct.pack(f"<{h2}f", *w3[m].detach().cpu().float().reshape(-1).tolist()))
                fp.write(struct.pack("<f", float(b3[m].detach().cpu().item())))
    return os.path.getsize(path)


def verify_reranker_roundtrip(path: str, sample_feats: torch.Tensor, expected_scores: torch.Tensor) -> Tuple[bool, float]:
    with open(path, "rb") as fp:
        data = fp.read()
    magic, ver, num_models, fdim, h1, h2, max_delta, blend_w = struct.unpack_from("<6i2f", data, 0)
    if magic != RERANK_MAGIC or ver != RERANK_VERSION or fdim != FEATURE_DIM:
        return False, float("inf")
    if num_models == 0 or blend_w <= 0.0:
        return True, 0.0
    off = 32
    fmean = torch.tensor(struct.unpack_from(f"<{fdim}f", data, off), dtype=torch.float32)
    off += 4 * fdim
    finv = torch.tensor(struct.unpack_from(f"<{fdim}f", data, off), dtype=torch.float32)
    off += 4 * fdim
    w1s, b1s, w2s, b2s, w3s, b3s = [], [], [], [], [], []
    for _ in range(num_models):
        w1s.append(torch.tensor(struct.unpack_from(f"<{h1 * fdim}f", data, off), dtype=torch.float32).view(h1, fdim))
        off += 4 * h1 * fdim
        b1s.append(torch.tensor(struct.unpack_from(f"<{h1}f", data, off), dtype=torch.float32))
        off += 4 * h1
        w2s.append(torch.tensor(struct.unpack_from(f"<{h2 * h1}f", data, off), dtype=torch.float32).view(h2, h1))
        off += 4 * h2 * h1
        b2s.append(torch.tensor(struct.unpack_from(f"<{h2}f", data, off), dtype=torch.float32))
        off += 4 * h2
        w3s.append(torch.tensor(struct.unpack_from(f"<{h2}f", data, off), dtype=torch.float32))
        off += 4 * h2
        b3s.append(struct.unpack_from("<f", data, off)[0])
        off += 4

    x = (sample_feats.detach().cpu() - fmean) * finv
    acc = torch.zeros(x.shape[0], dtype=torch.float32)
    for m in range(num_models):
        z1 = F.silu(x @ w1s[m].t() + b1s[m])
        z2 = F.silu(z1 @ w2s[m].t() + b2s[m])
        raw = z2 @ w3s[m] + b3s[m]
        acc += max_delta * torch.tanh(raw / max_delta)
    pred = blend_w * (acc / num_models)
    diff = float((pred - expected_scores.detach().cpu()).abs().max().item())
    return (diff < 1e-4 and off == len(data)), diff


def stage2_train_neural_reranker(
    feats: torch.Tensor,
    s1_costs: torch.Tensor,
    s1_valid: torch.Tensor,
    s1_exact: torch.Tensor,
    s1_has_aux: torch.Tensor,
    tensors: Dict[str, torch.Tensor],
    nn_epochs: int,
    nn_seeds: int,
    h1: int,
    h2: int,
    reranker_bin: str,
    seed: int,
    max_delta: float = 1.65,
) -> Tuple[Dict[str, Any], List[Dict[str, Any]], Dict[str, float]]:
    """
    Trains `5 folds x nn_seeds` = M fused CUDA residual MLP rerankers simultaneously in
    batched 3D tensors (`[M, H1, 28]`, `[M, H2, H1]`, `[M, 1, H2]`), using mini-batches
    over `N` so GPU Tensor Cores run at peak throughput with < 2 GB VRAM.
    """
    device = feats.device
    N, K16, D = feats.shape
    num_folds = 5
    M = num_folds * nn_seeds
    folds = tensors["fold"]  # [N]
    track = tensors["track"]  # [N]
    t1_mask = track == 1
    has_target = s1_exact.any(dim=-1)

    # Compute normalization statistics on valid candidates
    flat_valid = feats[s1_valid]  # [V, 28]
    feat_mean = flat_valid.mean(dim=0)
    feat_std = flat_valid.std(dim=0).clamp_min(1e-3)
    feat_inv_std = 1.0 / feat_std
    x_norm = (feats - feat_mean.view(1, 1, D)) * feat_inv_std.view(1, 1, D)
    x_norm = torch.where(s1_valid.unsqueeze(-1), x_norm, torch.zeros_like(x_norm))

    # Stage-1 baseline metrics on top-16
    s1_tensors_16 = {
        "exact_keys": s1_exact,
        "has_aux": s1_has_aux,
        "track": track,
        "finger": tensors["finger"],
    }
    s1_metrics = compute_metrics_for_costs(s1_costs, s1_tensors_16)

    g = torch.Generator(device=device)
    g.manual_seed(seed + 777)

    W1 = torch.nn.Parameter(torch.randn((M, h1, D), generator=g, device=device) * math.sqrt(2.0 / D) * 0.5)
    B1 = torch.nn.Parameter(torch.zeros((M, h1), device=device))
    W2 = torch.nn.Parameter(torch.randn((M, h2, h1), generator=g, device=device) * math.sqrt(2.0 / h1) * 0.5)
    B2 = torch.nn.Parameter(torch.zeros((M, h2), device=device))
    W3 = torch.nn.Parameter(torch.randn((M, h2), generator=g, device=device) * 0.02)
    B3 = torch.nn.Parameter(torch.zeros((M,), device=device))

    # SWA buffers over final 25% epochs
    swa_start = max(1, int(nn_epochs * 0.75))
    swa_count = 0
    swa_W1 = torch.zeros_like(W1)
    swa_B1 = torch.zeros_like(B1)
    swa_W2 = torch.zeros_like(W2)
    swa_B2 = torch.zeros_like(B2)
    swa_W3 = torch.zeros_like(W3)
    swa_B3 = torch.zeros_like(B3)

    opt = torch.optim.AdamW([W1, B1, W2, B2, W3, B3], lr=2.5e-3, weight_decay=2.0e-2)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=max(1, nn_epochs), eta_min=1.5e-4)

    # Model m belongs to validation fold (m // nn_seeds); trains strictly on folds != val_fold
    model_val_fold = torch.tensor([m // nn_seeds for m in range(M)], dtype=torch.long, device=device)  # [M]

    def forward_batch(x_b: torch.Tensor, training: bool) -> torch.Tensor:
        # x_b: [B, K16, D] -> returns [M, B, K16]
        if training:
            x_in = x_b + torch.randn_like(x_b) * 0.05
        else:
            x_in = x_b
        z1 = torch.einsum("bkd,mhd->mbkh", x_in, W1) + B1[:, None, None, :]
        a1 = F.silu(z1)
        if training:
            a1 = F.dropout(a1, p=0.15, training=True)
        z2 = torch.einsum("mbkh,mqh->mbkq", a1, W2) + B2[:, None, None, :]
        a2 = F.silu(z2)
        if training:
            a2 = F.dropout(a2, p=0.15, training=True)
        raw = torch.einsum("mbkq,mq->mbk", a2, W3) + B3[:, None, None]
        return max_delta * torch.tanh(raw / max_delta)

    @torch.no_grad()
    def predict_oof(w1_e, b1_e, w2_e, b2_e, w3_e, b3_e, batch_sz: int = 2048) -> torch.Tensor:
        """Returns 100% Out-Of-Fold unseen-word residual delta `[N, K16]`."""
        oof = torch.zeros((N, K16), dtype=torch.float32, device=device)
        for s0 in range(0, N, batch_sz):
            s1 = min(N, s0 + batch_sz)
            xb = x_norm[s0:s1]
            fb = folds[s0:s1]  # [B]
            z1 = F.silu(torch.einsum("bkd,mhd->mbkh", xb, w1_e) + b1_e[:, None, None, :])
            z2 = F.silu(torch.einsum("mbkh,mqh->mbkq", z1, w2_e) + b2_e[:, None, None, :])
            raw = torch.einsum("mbkq,mq->mbk", z2, w3_e) + b3_e[:, None, None]
            delta = max_delta * torch.tanh(raw / max_delta)  # [M, B, K16]
            # Average strictly over the nn_seeds models whose val_fold == fb[b]
            delta_f = delta.view(num_folds, nn_seeds, s1 - s0, K16).mean(dim=1)  # [5, B, K16]
            idx_b = torch.arange(s1 - s0, device=device)
            oof[s0:s1] = delta_f[fb, idx_b]
        return torch.where(s1_valid, oof, torch.zeros_like(oof))

    batch_size = min(2048, N)
    s2_history: List[Dict[str, Any]] = []
    log_every = max(1, nn_epochs // 12)
    t_start = time.perf_counter()

    w_track_all = torch.where(
        track == 1,
        torch.full_like(track, 1.4, dtype=torch.float32),
        torch.where(track == 4, torch.full_like(track, 1.5, dtype=torch.float32), torch.full_like(track, 1.3, dtype=torch.float32)),
    ) * has_target.float()

    for ep in range(1, nn_epochs + 1):
        frac = (ep - 1) / max(1, nn_epochs - 1)
        tau = 0.45 * ((0.10 / 0.45) ** frac)
        perm = torch.randperm(N, generator=g, device=device)
        ep_loss_sum = 0.0
        n_batches = 0

        for s0 in range(0, N, batch_size):
            idx = perm[s0 : min(N, s0 + batch_size)]
            xb = x_norm[idx]
            cb = s1_costs[idx]
            vb = s1_valid[idx]
            eb = s1_exact[idx]
            ab = s1_has_aux[idx]
            fb = folds[idx]
            tb = t1_mask[idx]
            htb = has_target[idx]
            wb = w_track_all[idx]

            opt.zero_grad(set_to_none=True)
            delta = forward_batch(xb, training=True)  # [M, B, K16]
            delta = torch.where(vb.unsqueeze(0), delta, torch.zeros_like(delta))
            total = cb.unsqueeze(0) + delta  # [M, B, K16]

            # Mask strictly to training folds (fb != model_val_fold)
            train_m = (fb.unsqueeze(0) != model_val_fold.unsqueeze(1)).float() * wb.unsqueeze(0)  # [M, B]
            t1_m = (fb.unsqueeze(0) != model_val_fold.unsqueeze(1)).float() * (tb & htb).float().unsqueeze(0)

            logits = torch.where(vb.unsqueeze(0), -total, torch.full_like(total, -1.0e9))
            lp = F.log_softmax(logits, dim=-1)
            tgt_lp = torch.where(eb.unsqueeze(0), lp, torch.full_like(lp, -1.0e9))
            nll = -torch.logsumexp(tgt_lp, dim=-1)
            nll = torch.where(htb.unsqueeze(0), nll, torch.zeros_like(nll))

            tgt_c = torch.where(eb.unsqueeze(0), total, torch.full_like(total, 1.0e6)).min(dim=-1).values
            w_mask = vb.unsqueeze(0) & (~eb.unsqueeze(0))
            w_c = torch.where(w_mask, total, torch.full_like(total, 1.0e6)).min(dim=-1).values
            margin = F.softplus((tgt_c - w_c + 0.30) / tau) * tau

            # Hard Track-1 Pure-Flypy Firewall Penalty
            aux_w = vb.unsqueeze(0) & ab.unsqueeze(0) & (~eb.unsqueeze(0))
            aux_wc = torch.where(aux_w, total, torch.full_like(total, 1.0e6)).min(dim=-1).values
            fp_pen = torch.where(aux_w.any(dim=-1), F.softplus((tgt_c - aux_wc + 0.45) / tau) * tau, torch.zeros_like(tgt_c))
            # Also penalize positive neural boost to aux on Track 1
            t1_aux_boost = torch.where(aux_w, F.relu(-delta), torch.zeros_like(delta)).max(dim=-1).values

            loss_main = ((0.50 * nll + 0.50 * margin) * train_m).sum(dim=-1) / train_m.sum(dim=-1).clamp_min(1.0)
            loss_fw = ((2.5 * margin + 3.5 * fp_pen + 1.5 * t1_aux_boost) * t1_m).sum(dim=-1) / t1_m.sum(dim=-1).clamp_min(1.0)
            loss_l2_delta = 0.015 * (delta * delta * vb.float().unsqueeze(0)).mean(dim=(-1, -2))

            loss_vec = loss_main + loss_fw + loss_l2_delta
            loss_vec.sum().backward()
            torch.nn.utils.clip_grad_norm_([W1, B1, W2, B2, W3, B3], 3.0)
            opt.step()

            ep_loss_sum += float(loss_vec.mean().item())
            n_batches += 1

        sched.step()

        if ep >= swa_start:
            with torch.no_grad():
                swa_W1 += W1
                swa_B1 += B1
                swa_W2 += W2
                swa_B2 += B2
                swa_W3 += W3
                swa_B3 += B3
                swa_count += 1

        if ep == 1 or ep % log_every == 0 or ep == nn_epochs:
            oof_d = predict_oof(W1, B1, W2, B2, W3, B3)
            oof_m = compute_metrics_for_costs(s1_costs + 0.5 * oof_d, s1_tensors_16)
            row = {
                "epoch": ep,
                "train_loss": round(ep_loss_sum / max(1, n_batches), 5),
                "oof_track1_top1": oof_m["track1_top1"],
                "oof_track1_fp_aux_pct": oof_m["track1_fp_aux_pct"],
                "oof_aux_tracks_top1": oof_m["aux_tracks_top1"],
                "oof_overall_top1": oof_m["overall_top1"],
            }
            s2_history.append(row)
            print(
                f"  [Stage2 {ep:4d}/{nn_epochs}] loss={row['train_loss']:.4f} | "
                f"OOF T1={row['oof_track1_top1']:.2f}% (FP={row['oof_track1_fp_aux_pct']:.2f}%) | "
                f"OOF Aux={row['oof_aux_tracks_top1']:.2f}% | OOF All={row['oof_overall_top1']:.2f}%",
                flush=True,
            )

    # Finalize SWA weights
    with torch.no_grad():
        if swa_count > 0:
            fW1, fB1 = swa_W1 / swa_count, swa_B1 / swa_count
            fW2, fB2 = swa_W2 / swa_count, swa_B2 / swa_count
            fW3, fB3 = swa_W3 / swa_count, swa_B3 / swa_count
        else:
            fW1, fB1, fW2, fB2, fW3, fB3 = W1, B1, W2, B2, W3, B3

        oof_delta = predict_oof(fW1, fB1, fW2, fB2, fW3, fB3)

        # Sweep blendWeight on 100% Out-Of-Fold unseen words under strict Track-1 firewall
        sweep: List[Dict[str, Any]] = []
        best_bw = 0.0
        best_oof_m = s1_metrics
        best_obj = s1_metrics["aux_tracks_top1"] + 0.25 * s1_metrics["overall_top1"]

        for step in range(21):
            bw = round(step * 0.05, 2)
            m_bw = compute_metrics_for_costs(s1_costs + bw * oof_delta, s1_tensors_16)
            feasible = (
                m_bw["track1_top1"] >= s1_metrics["track1_top1"] - 0.05
                and m_bw["track1_fp_aux_pct"] <= s1_metrics["track1_fp_aux_pct"] + 0.05
            )
            sweep.append(
                {
                    "blend_weight": bw,
                    "feasible": feasible,
                    "oof_track1_top1": m_bw["track1_top1"],
                    "oof_track1_fp_aux_pct": m_bw["track1_fp_aux_pct"],
                    "oof_aux_tracks_top1": m_bw["aux_tracks_top1"],
                    "oof_overall_top1": m_bw["overall_top1"],
                }
            )
            obj = m_bw["aux_tracks_top1"] + 0.25 * m_bw["overall_top1"]
            if feasible and obj > best_obj + 1e-6:
                best_obj = obj
                best_bw = bw
                best_oof_m = m_bw

        # Export best seed per fold (5 diverse fold models) — NEVER average weights across different random seeds!
        # Select the best-performing seed within each fold on its own OOF fold!
        exp_w1, exp_b1, exp_w2, exp_b2, exp_w3, exp_b3 = [], [], [], [], [], []
        for f in range(num_folds):
            best_s = 0
            best_f_aux = -1.0
            f_mask = folds == f
            xb_f = x_norm[f_mask]
            cb_f = s1_costs[f_mask]
            vb_f = s1_valid[f_mask]
            f_tensors = {k: v[f_mask] for k, v in s1_tensors_16.items()}
            for s in range(nn_seeds):
                m_idx = f * nn_seeds + s
                z1 = F.silu(torch.einsum("bkd,hd->bkh", xb_f, fW1[m_idx]) + fB1[m_idx])
                z2 = F.silu(torch.einsum("bkh,qh->bkq", z1, fW2[m_idx]) + fB2[m_idx])
                raw = torch.einsum("bkq,q->bk", z2, fW3[m_idx]) + fB3[m_idx]
                d_f = torch.where(vb_f, max_delta * torch.tanh(raw / max_delta), torch.zeros_like(raw))
                mf = compute_metrics_for_costs(cb_f + max(best_bw, 0.25) * d_f, f_tensors, mask=None)
                if mf["aux_tracks_top1"] > best_f_aux:
                    best_f_aux = mf["aux_tracks_top1"]
                    best_s = s
            chosen = f * nn_seeds + best_s
            exp_w1.append(fW1[chosen])
            exp_b1.append(fB1[chosen])
            exp_w2.append(fW2[chosen])
            exp_b2.append(fB2[chosen])
            exp_w3.append(fW3[chosen])
            exp_b3.append(fB3[chosen])

        eW1 = torch.stack(exp_w1, dim=0)
        eB1 = torch.stack(exp_b1, dim=0)
        eW2 = torch.stack(exp_w2, dim=0)
        eB2 = torch.stack(exp_b2, dim=0)
        eW3 = torch.stack(exp_w3, dim=0)
        eB3 = torch.stack(exp_b3, dim=0)

        num_exported = num_folds if best_bw > 0.0 else 0
        bin_bytes = write_reranker_binary(
            reranker_bin,
            num_models=num_exported,
            h1=h1,
            h2=h2,
            max_delta=max_delta,
            blend_weight=best_bw,
            feat_mean=feat_mean,
            feat_inv_std=feat_inv_std,
            w1=eW1,
            b1=eB1,
            w2=eW2,
            b2=eB2,
            w3=eW3,
            b3=eB3,
        )

        # Round-trip verify on 64 sample candidates
        sample_f = feats[:4].reshape(-1, D)
        if num_exported > 0:
            sx = (sample_f - feat_mean) * feat_inv_std
            sz1 = F.silu(torch.einsum("bd,mhd->mbh", sx, eW1) + eB1[:, None, :])
            sz2 = F.silu(torch.einsum("mbh,mqh->mbq", sz1, eW2) + eB2[:, None, :])
            sraw = torch.einsum("mbq,mq->mb", sz2, eW3) + eB3[:, None]
            sexp = best_bw * (max_delta * torch.tanh(sraw / max_delta)).mean(dim=0)
        else:
            sexp = torch.zeros(sample_f.shape[0], device=device)
        rt_ok, rt_diff = verify_reranker_roundtrip(reranker_bin, sample_f, sexp)

        s2_meta = {
            "feature_dim": FEATURE_DIM,
            "h1": h1,
            "h2": h2,
            "max_delta": max_delta,
            "num_models_trained": M,
            "num_models_exported": num_exported,
            "optimal_blend_weight": best_bw,
            "blend_sweep": sweep,
            "binary_path": reranker_bin,
            "binary_size_bytes": bin_bytes,
            "magic_hex": f"0x{RERANK_MAGIC:08X}",
            "roundtrip_verified": rt_ok,
            "roundtrip_max_abs_diff": rt_diff,
            "stage2_seconds": round(time.perf_counter() - t_start, 2),
        }
    return s2_meta, s2_history, best_oof_m


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser(description="Two-Stage Wanxiang + Moqi Glide CUDA GPU Optimizer")
    p.add_argument("--data", type=str, default="/content/wanxiang_dev_lattices.jsonl.gz")
    p.add_argument("--out", type=str, default="/content/wanxiang_gpu_optimal_params.json")
    p.add_argument("--reranker-bin", type=str, default="/content/glide_reranker.bin")
    p.add_argument("--epochs", type=int, default=1200, help="Stage-1 epochs")
    p.add_argument("--restarts", type=int, default=256, help="Stage-1 parallel restarts")
    p.add_argument("--nn-epochs", type=int, default=1200, help="Stage-2 neural epochs")
    p.add_argument("--nn-seeds", type=int, default=5, help="Stage-2 seeds per fold (x5 folds)")
    p.add_argument("--h1", type=int, default=96, help="Stage-2 hidden layer 1 width")
    p.add_argument("--h2", type=int, default=48, help="Stage-2 hidden layer 2 width")
    p.add_argument("--lr", type=float, default=0.04, help="Stage-1 learning rate")
    p.add_argument("--seed", type=int, default=20261228)
    p.add_argument("--require-gpu", action="store_true")
    p.add_argument("--allow-cpu", action="store_true")
    return p.parse_args()


def main() -> None:
    args = parse_args()
    device, hw_info = print_hardware_diagnostics(args.require_gpu, args.allow_cpu)
    meta_out, tensors, subtracks = load_lattice_dataset(args.data, device)
    base_params = meta_out["base_params"]
    cost_model = BatchedLatticeCostModel(tensors, base_params, device)

    with torch.no_grad():
        base_costs = cost_model.eval_costs(cost_model.base_theta.unsqueeze(0))[0]
        base_metrics = compute_metrics_for_costs(base_costs, tensors)

    print(f"\n>>> STAGE 1: {args.restarts}-Restart x {args.epochs}-Epoch CUDA Joint Parameter Optimization (18 Params)", flush=True)
    best_theta, s1_hist, cv_summary = stage1_optimize(
        cost_model, tensors, epochs=args.epochs, restarts=args.restarts, lr=args.lr, seed=args.seed
    )
    with torch.no_grad():
        s1_costs_all = cost_model.eval_costs(best_theta.unsqueeze(0))[0]
        s1_metrics = compute_metrics_for_costs(s1_costs_all, tensors)
    opt_params = theta_to_glide_params(best_theta, base_params)

    print(
        f"\n>>> STAGE 2: 5-Fold x {args.nn_seeds}-Seed ({5 * args.nn_seeds} Fused CUDA Models, "
        f"28->{args.h1}->{args.h2}->1 SiLU MLP, {args.nn_epochs} epochs) Neural Lattice Reranker",
        flush=True,
    )
    feats, s1_costs16, s1_valid16, s1_exact16, s1_aux16 = build_reranker_features_gpu(cost_model, best_theta, tensors)
    s2_meta, s2_hist, s2_oof_metrics = stage2_train_neural_reranker(
        feats,
        s1_costs16,
        s1_valid16,
        s1_exact16,
        s1_aux16,
        tensors,
        nn_epochs=args.nn_epochs,
        nn_seeds=args.nn_seeds,
        h1=args.h1,
        h2=args.h2,
        reranker_bin=args.reranker_bin,
        seed=args.seed,
    )

    report = {
        "hardware": hw_info,
        "dataset": {
            "path": args.data,
            "num_traces": int(tensors["track"].shape[0]),
            "total_hypotheses": meta_out["total_hypotheses"],
            "subtracks": subtracks,
        },
        "five_fold_cv": cv_summary,
        "metrics_comparison": {
            "baseline": base_metrics,
            "stage1_linear_optimized": s1_metrics,
            "stage2_oof_reranked": s2_oof_metrics,
        },
        "optimized_glide_parameters": opt_params,
        "stage2_neural_reranker": s2_meta,
        "history": s1_hist,
        "stage2_history": s2_hist,
    }
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as fh:
        json.dump(report, fh, indent=2, ensure_ascii=False)

    print("\n" + "=" * 92)
    print(f"  TWO-STAGE GPU OPTIMIZATION COMPLETE on {hw_info['device_name']}")
    print(f"  Stage 1 ({cv_summary['stage1_seconds']}s): Dev Top-1 {base_metrics['overall_top1']:.2f}% -> {s1_metrics['overall_top1']:.2f}% | T1={s1_metrics['track1_top1']:.2f}% (FP={s1_metrics['track1_fp_aux_pct']:.2f}%) | Aux={s1_metrics['aux_tracks_top1']:.2f}%")
    print(f"  Stage 2 ({s2_meta['stage2_seconds']}s): OOF Top-1 {s1_metrics['overall_top1']:.2f}% -> {s2_oof_metrics['overall_top1']:.2f}% | OOF T1={s2_oof_metrics['track1_top1']:.2f}% (FP={s2_oof_metrics['track1_fp_aux_pct']:.2f}%) | OOF Aux={s2_oof_metrics['aux_tracks_top1']:.2f}% | blend={s2_meta['optimal_blend_weight']:.2f}")
    print(f"  Exported binary: {args.reranker_bin} ({s2_meta['binary_size_bytes']:,} bytes, roundtrip={s2_meta['roundtrip_verified']}, diff={s2_meta['roundtrip_max_abs_diff']:.2e})")
    print("=" * 92, flush=True)


if __name__ == "__main__":
    main()
