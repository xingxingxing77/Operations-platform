"""批289 · 多轮标注集 + 案 C 覆盖面 + 换题守卫的判据（全离线，零检索、零模型、零网络）。

⚠️ 口径要说在前面：`cHitRate` 是在**构造即标注**的集上量的，锚点与本件的输出形状同源 ⇒
它证明的是"C 覆盖了自己设计要覆盖的每一种形状、并且不误伤换题"，⛔ **不等于**"改写质量 100%"。
真指标那一枪要拿这张表的 `relevant` 池去跑检索（`jobs/bench_eval.py`，要 ES + ollama，不要钱），留下一批。
"""
import json
from pathlib import Path

import pytest

from app.agents import shopping_guide as sg
from app.agents.query_rewrite import ANAPHORA, fallback_query
from jobs.multi_turn_gen import generate, probe

ROOT = Path(__file__).resolve().parents[1]
CORPUS = ROOT / "bench" / "out" / "corpus.jsonl"
QUERIES999 = ROOT / "bench" / "out" / "queries.json"


@pytest.fixture(scope="module")
def cases():
    return generate(CORPUS, n=40, seed=20261011)


def test_every_positive_case_is_actually_an_anaphora_or_ellipsis_shape(cases):
    """集子必须真的装了"要靠上下文才能懂"的句子 —— 否则整张表是空跑的。"""
    pos = [c for c in cases if not c["expectDropped"]]
    assert pos, cases[:1]
    for c in pos:
        t = c["utterance"]
        ok = any(a in t for a in ANAPHORA) or (t.endswith("的呢") and t[:-2] in sg.SCENE_WORDS)
        assert ok, c
        assert c["goldRewrite"].startswith(f"{c['prevProfile']['category']} "), c
        assert c["relevant"], c                                   # 没有标注池的行不许进集


def test_scene_ellipsis_anchor_takes_the_scene_from_the_utterance(cases):
    """「通勤的呢」：场景取话里那个、类目取画像那个 ⇒ 锚点⛔ 不许用画像里的旧场景（第一版就是这么错的）。"""
    ell = [c for c in cases if c["kind"] == "ellipsis"]
    assert ell
    for c in ell:
        wanted = c["utterance"].split("的呢")[0]
        assert c["goldRewrite"].startswith(f"{c['prevProfile']['category']} {wanted} "), c


def test_cross_topic_negatives_are_all_dropped(cases):
    """换题守卫（批289 现证的缺陷形状）：话里点了另一类东西 ⇒ 兜底必须回空，⛔ 不许拿旧话题去补。"""
    neg = [c for c in cases if c["expectDropped"]]
    assert len(neg) >= 4, neg
    polluted = [c for c in neg
                if fallback_query(c["utterance"], c["prevProfile"],
                                  conflict=str((sg.extract(c["utterance"]) or {}).get("category") or ""))]
    assert polluted == [], polluted


def test_guard_has_teeth_positive_control_in_the_same_test():
    """同一条测试里配对侧：类目一致时必须照补（否则上面那条"全丢"可能只是函数恒回空）。"""
    profile = {"category": "耳机", "scene": "跑步"}
    assert fallback_query("这个多少钱", profile, conflict="耳机") == "耳机 跑步 这个多少钱"
    assert fallback_query("这个多少钱", profile, conflict="手机") == ""
    assert fallback_query("这个多少钱", {}) == ""                  # 画像没话题 ⇒ 不编
    assert fallback_query("通勤的呢", {"scene": "通勤"}) == ""      # 只有场景没类目 ⇒ 不编


def test_probe_reports_full_coverage_and_zero_pollution(cases):
    rep = probe(cases)
    assert rep["cHitRate"] == 1.0, rep                            # 构造集上的形状覆盖（见文件头口径）
    assert rep["negativeNotDropped"] == 0, rep
    assert set(rep["cHitsByKind"]) == {"anaphora", "cheaper", "ellipsis"}
    assert all(v > 0 for v in rep["cHitsByKind"].values()), rep


@pytest.mark.skipif(not QUERIES999.exists(), reason="999 条集是生成物，不在磁盘上就不量这一条")
def test_the_existing_999_set_cannot_measure_query_rewrite():
    """🔴 把"现有集测不出 B6"钉成回归防线。

    一手读数（2026-10-11 01:5x）：999 条里带指代/省略词的行 = **0**，且整表字段只有
    `id/type/text/relevant/expectZero/sourceDocs` —— **没有任何历史字段**。
    ⇒ 谁将来写"B6 效果已在 999 条集上验证"，这一条要先红给他看。
    """
    data = json.loads(QUERIES999.read_text(encoding="utf-8"))
    cs = data["cases"]
    assert len(cs) == 999, len(cs)
    texts = [str(c.get("text", "")) for c in cs]
    assert sum(1 for t in texts if any(a in t for a in ANAPHORA)) == 0
    assert not any(k for c in cs for k in c if any(s in k.lower() for s in
               ("hist", "turn", "prev", "context", "dialog")))
