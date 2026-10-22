"""多轮对话标注集的测试：查询改写覆盖面与换题守卫（全离线，零检索、零模型、零网络）。

先说明前提：cHitRate 是在「构造时即带标注」的集合上度量的，改写锚点与被测输出形状同源，
因此它只证明一件事——改写逻辑覆盖了设计上要覆盖的每种指代/省略形状，且不会误伤换题场景，
不代表改写质量是 100%。真实指标需要拿这张表的 relevant 池去跑检索评测
（jobs/bench_eval.py，要 ES + ollama，无模型费用），不在本测试范围内。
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
    """标注集里必须真的都是「要靠上下文才能懂」的句子，否则整张表等于空跑。"""
    pos = [c for c in cases if not c["expectDropped"]]
    assert pos, cases[:1]
    for c in pos:
        t = c["utterance"]
        ok = any(a in t for a in ANAPHORA) or (t.endswith("的呢") and t[:-2] in sg.SCENE_WORDS)
        assert ok, c
        assert c["goldRewrite"].startswith(f"{c['prevProfile']['category']} "), c
        assert c["relevant"], c                                   # 没有相关商品标注池的行不应出现在集里


def test_scene_ellipsis_anchor_takes_the_scene_from_the_utterance(cases):
    """「通勤的呢」这类省略句：场景取当前话语里的、类目取画像里的；
    锚点不能用画像中的旧场景（早期版本正是这样出错的）。"""
    ell = [c for c in cases if c["kind"] == "ellipsis"]
    assert ell
    for c in ell:
        wanted = c["utterance"].split("的呢")[0]
        assert c["goldRewrite"].startswith(f"{c['prevProfile']['category']} {wanted} "), c


def test_cross_topic_negatives_are_all_dropped(cases):
    """换题守卫：话语里点了另一个类目时，兜底改写必须返回空串，不得拿旧话题去补。"""
    neg = [c for c in cases if c["expectDropped"]]
    assert len(neg) >= 4, neg
    polluted = [c for c in neg
                if fallback_query(c["utterance"], c["prevProfile"],
                                  conflict=str((sg.extract(c["utterance"]) or {}).get("category") or ""))]
    assert polluted == [], polluted


def test_guard_has_teeth_positive_control_in_the_same_test():
    """在同一条测试里配对侧对照：类目一致时必须照常补全，
    否则上面那条「全部丢弃」可能只是因为函数恒返回空。"""
    profile = {"category": "耳机", "scene": "跑步"}
    assert fallback_query("这个多少钱", profile, conflict="耳机") == "耳机 跑步 这个多少钱"
    assert fallback_query("这个多少钱", profile, conflict="手机") == ""
    assert fallback_query("这个多少钱", {}) == ""                  # 画像里没有话题，不编造改写
    assert fallback_query("通勤的呢", {"scene": "通勤"}) == ""      # 只有场景没有类目，同样不编造


def test_probe_reports_full_coverage_and_zero_pollution(cases):
    rep = probe(cases)
    assert rep["cHitRate"] == 1.0, rep                            # 构造集上的形状覆盖率，前提见模块开头说明
    assert rep["negativeNotDropped"] == 0, rep
    assert set(rep["cHitsByKind"]) == {"anaphora", "cheaper", "ellipsis"}
    assert all(v > 0 for v in rep["cHitsByKind"].values()), rep


@pytest.mark.skipif(not QUERIES999.exists(), reason="999 条集是生成物，不在磁盘上就不量这一条")
def test_the_existing_999_set_cannot_measure_query_rewrite():
    """把「现有 999 条基准集测不出多轮查询改写」钉成回归防线。

    实测（2026-10-11）：999 条里带指代/省略词的行数为 0，且每条只有
    id/type/text/relevant/expectZero/sourceDocs 字段——没有任何对话历史字段。
    因此将来若有人声称「改写效果已在 999 条集上验证过」，这条测试会先失败以正告。
    """
    data = json.loads(QUERIES999.read_text(encoding="utf-8"))
    cs = data["cases"]
    assert len(cs) == 999, len(cs)
    texts = [str(c.get("text", "")) for c in cs]
    assert sum(1 for t in texts if any(a in t for a in ANAPHORA)) == 0
    assert not any(k for c in cs for k in c if any(s in k.lower() for s in
               ("hist", "turn", "prev", "context", "dialog")))
