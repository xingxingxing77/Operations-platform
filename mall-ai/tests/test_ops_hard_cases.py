# -*- coding: utf-8 -*-
"""P2-3 硬题集 48 案：冻结指纹、与旧 173/留出 32 零重叠、脚本臂自检全绿。"""

from __future__ import annotations

import asyncio
import hashlib
import json
from pathlib import Path

import pytest

from app import ops_actions
from jobs import ops_diagnose_eval as ev

HARD = Path(__file__).resolve().parent.parent / "evals" / "ops_diagnosis_hard_cases.json"
EXT = Path("E:/java-agent/mall-dev-评测集/cases")


def _corpus():
    return ev.load_corpus(str(HARD))


def test_hard_corpus_is_frozen_48_with_sample_sha():
    doc = json.loads(HARD.read_text(encoding="utf-8"))
    corpus = _corpus()
    ids = [c.case_id for c in corpus.cases]
    assert len(ids) == 48 and len(set(ids)) == 48
    digest = hashlib.sha256(json.dumps(ids, ensure_ascii=False).encode("utf-8")).hexdigest()
    assert digest == doc["sample_sha256"] == "5868b71b29cad458766e251ed381df782f5ab267355c7fa30076574924c14d19"
    assert len(doc["templates"]) == 21


def test_hard_corpus_disjoint_from_old_173_and_holdout():
    if not EXT.exists():
        pytest.skip("仓外评测集不在本机（只影响旧样本重叠核对）")
    old: set[str] = set()
    for name in ("L3_e2e.json", "H_holdout.json"):
        data = json.loads((EXT / name).read_text(encoding="utf-8"))
        old |= {str(c["case_id"]) for c in data["cases"]}
    assert old, "旧样本集为空 ⇒ 重叠核对会假通过"
    assert not {c.case_id for c in _corpus().cases} & old


def test_hard_corpus_scripted_48_all_green():
    """脚本臂（模型替身 + 假库）跑完 48 案全绿：证明题集本身可加载、模板剧本/假库/七判对得上。"""
    corpus = _corpus()
    allowed = frozenset(ops_actions.draftable_action_names())
    failures = []
    for case in corpus.cases:
        view = asyncio.run(ev.run_case_offline(case, corpus, allowed_actions=allowed))
        judged = ev.score_case(view, case, corpus, allowed)
        if not judged["passed"]:
            failures.append(case.case_id)
    assert not failures, f"脚本臂硬题集未全绿：{failures[:8]}"
