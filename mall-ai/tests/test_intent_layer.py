"""Wave A / A1 的判据：问法集（量具）+ 分层兜底（改动）。

四条主轴，逐条对着 AGENTS.md §6 的四条硬规矩：
  ① **量具自己要先绿**：三档 `tier` 的定义不是模板写法自证，而是拿 `classify(layered=False)` 反查的；
  ② **阳性对照**：`keyword`/`misroute` 两档在分层前后**逐字不变**（第二层只在整表落空时才跑）；
  ③ **变异证明**：两道闸各有一发"摘掉就红"的判据（`test_mutation_*`），外加一发摘掉整层的；
  ④ **棘轮**：条数只许涨、仓里那份文件必须能被生成器逐字重生成（防手改语料凑绿）。
"""

from __future__ import annotations

import ast
import json
from pathlib import Path

import pytest

from app.agents import cs, intent_nn
from app.agents.cs import (
    INTENT_CHITCHAT,
    INTENT_MARKETING,
    INTENT_ORDER,
    INTENT_POLICY,
    INTENT_PRODUCT,
    RULES,
    classify,
)
from jobs.intent_set_gen import (
    FREE_TIER,
    HOLDOUT_TIER,
    KEYWORD_TIER,
    MISROUTE_TIER,
    VALID_INTENTS,
    gen_cases,
    self_check,
)

AI_ROOT = Path(__file__).resolve().parents[1]
SET_PATH = AI_ROOT / "evals" / "intent_set.json"
NN_PATH = AI_ROOT / "app" / "agents" / "intent_nn.py"
BLIND_TIERS = (FREE_TIER, HOLDOUT_TIER)


@pytest.fixture(scope="module")
def doc() -> dict:
    return json.loads(SET_PATH.read_text(encoding="utf-8"))


@pytest.fixture(scope="module")
def cases(doc: dict) -> list[dict]:
    return doc["cases"]


def _code_only(source: str) -> str:
    """去掉注释行，只留代码（文档里**讲**到某个出口是允许的，代码里出现才算破口径）。"""
    return "\n".join(line for line in source.splitlines() if not line.lstrip().startswith("#"))


# ---------- ① 量具：档位定义 / 可复现 / 棘轮 ----------

def test_tier_definitions_are_verified_against_the_fast_path(cases: list[dict]) -> None:
    """三档的定义由**实测反查**（不是模板写法自证）：`free`/`holdout` 必须整表落空、`keyword` 必须命中且给对。"""
    assert self_check(cases)
    for case in cases:
        intent, rule = classify(case["text"], layered=False)
        if case["tier"] in BLIND_TIERS:
            assert (intent, rule) == (INTENT_CHITCHAT, "default"), f"盲区档却命中了 fast-path：{case['text']}"
        elif case["tier"] == KEYWORD_TIER:
            assert rule != "default" and intent == case["expect"], case["text"]


def test_shipped_corpus_is_reproducible_byte_for_byte(doc: dict, cases: list[dict]) -> None:
    """⛔ 语料不许手改：仓里那一份必须能被生成器逐字段重生成（同 seed 同顺序）。"""
    regen, dup = gen_cases(doc["seed"])
    assert dup == doc["dedupDropped"]
    assert [c["id"] for c in regen] == [c["id"] for c in cases]
    assert [c["text"] for c in regen] == [c["text"] for c in cases]
    assert [c["expect"] for c in regen] == [c["expect"] for c in cases]
    assert [c["tier"] for c in regen] == [c["tier"] for c in cases]


def test_the_set_is_big_and_covers_every_intent_blind_spot(cases: list[dict]) -> None:
    assert len(cases) >= 2000, "A1 的前置是「≥2 千条问法集」"
    blind_by_intent = dict.fromkeys(VALID_INTENTS, 0)
    for case in cases:
        if case["tier"] in BLIND_TIERS:
            blind_by_intent[case["expect"]] += 1
    for intent, n in blind_by_intent.items():
        assert n >= 4, f"{intent} 的盲区档只有 {n} 条，那一档的读数是噪声"
    holdout = [c for c in cases if c["tier"] == HOLDOUT_TIER]
    assert len(holdout) >= 25, "同集外的手写对照档太薄 ⇒ 选型就还是 in-sample"


def test_ids_texts_are_unique_and_expectations_are_in_lawful_intents(cases: list[dict]) -> None:
    assert len({c["id"] for c in cases}) == len(cases)
    assert len({c["text"] for c in cases}) == len(cases), "同句数两遍会歪曲切片"
    assert {c["expect"] for c in cases} <= VALID_INTENTS


# ---------- ② 结构：分层不许长出第二处意图判定 ----------

def test_nn_module_has_no_classifier_and_no_thresholds() -> None:
    """判据⑥ 的结构面（走 AST，⛔ 不搞"源码里不许出现某个词"那种误伤文档的扫描）。"""
    source = NN_PATH.read_text(encoding="utf-8")
    tree = ast.parse(source)
    funcs = {n.name for n in ast.walk(tree) if isinstance(n, ast.FunctionDef)}
    assert "classify" not in funcs, "近邻档里长出了第二个分类器"
    imported = {(n.module or "") for n in ast.walk(tree) if isinstance(n, ast.ImportFrom)}
    imported |= {a.name for n in ast.walk(tree) if isinstance(n, ast.Import) for a in n.names}
    assert not any(m.endswith("agents.cs") for m in imported), f"反向依赖分类器：{imported}"
    assigned = {t.id for n in ast.walk(tree) if isinstance(n, ast.Assign)
                for t in n.targets if isinstance(t, ast.Name)}
    assert not any(("MIN_" in name) or ("THRESH" in name) for name in assigned), \
        f"闸门常量落在了近邻档（决策必须只在 `classify`）：{sorted(assigned)}"
    strings = {n.value for n in ast.walk(tree) if isinstance(n, ast.Constant) and isinstance(n.value, str)}
    assert "default" not in strings, "近邻档不许自己造出口"
    assert INTENT_CHITCHAT not in strings, "近邻档的锚点/出口里出现了闲聊"


def test_nn_never_offers_the_chitchat_exit(cases: list[dict]) -> None:
    """行为面（比源码扫描有用）：跑遍全集的候选里，⛔ 不许出现闲聊 —— 兜不住就回 `default`，不是回闲聊。"""
    offered = {intent for case in cases for intent, _c, _o in intent_nn.score(case["text"])}
    assert offered == set(intent_nn.ANCHORS), f"候选意图集漂了：{offered}"
    assert INTENT_CHITCHAT not in offered
    assert set(intent_nn.ANCHORS) == {INTENT_ORDER, INTENT_POLICY, INTENT_PRODUCT, INTENT_MARKETING}


def test_anchor_labels_are_a_subset_of_the_rule_table_intents() -> None:
    assert set(intent_nn.ANCHORS) <= {rule.intent for rule in RULES}


# ---------- ③ 阳性对照：分层不许动 fast-path ----------

def test_layer_never_changes_a_fast_path_answer(cases: list[dict]) -> None:
    """`keyword` + `misroute` 两档前后**逐字相同** —— 第二层只在整表落空时才跑。"""
    for case in cases:
        if case["tier"] not in (KEYWORD_TIER, MISROUTE_TIER):
            continue
        assert classify(case["text"]) == classify(case["text"], layered=False), case["text"]


def test_turning_the_layer_off_reproduces_the_pre_batch_behavior_exactly(cases: list[dict]) -> None:
    """改前档 = 只跑规则表 ⇒ 命中条数必须正好等于 `keyword`+`misroute` 两档的条数（一条不多一条不少）。"""
    before = [classify(c["text"], layered=False) for c in cases]
    pinned = sum(1 for c in cases if c["tier"] in (KEYWORD_TIER, MISROUTE_TIER))
    assert sum(1 for r in before if r[1] != "default") == pinned
    assert all(r == (INTENT_CHITCHAT, "default") for c, r in zip(cases, before) if c["tier"] in BLIND_TIERS)


# ---------- ④ 后读数：覆盖涨、精度不塌、误伤为零（下限低于现测，留的是余量） ----------

def _fired_rows(cases: list[dict]) -> list[dict]:
    rows = []
    for case in cases:
        if case["tier"] not in BLIND_TIERS:
            continue
        after = classify(case["text"])
        if after[1] != "default":
            rows.append({"case": case, "after": after})
    return rows


def test_second_layer_covers_blind_spots_with_precision(cases: list[dict]) -> None:
    rows = _fired_rows(cases)
    precision = sum(1 for r in rows if r["after"][0] == r["case"]["expect"]) / len(rows)
    fp = sum(1 for r in rows if r["case"]["expect"] == INTENT_CHITCHAT)
    assert len(rows) >= 400, f"兜住 {len(rows)} 条，低于下限（覆盖率回退了）"
    assert precision >= 0.98, f"命中精度 {precision:.4f} 塌了（现测 1.0000，下限留的是余量）"
    assert fp == 0, f"把 {fp} 条闲聊兜成了可执行意图 —— ⛔ 不许用误伤换覆盖率"
    assert all(r["after"][1] == cs.RULE_NEAREST for r in rows), "兜住的条目必须都标着近邻档的命中名"


def test_bare_nouns_and_slot_values_stay_default() -> None:
    """形状约束的观测面：光秃秃的名词/槽位值归 `pending_topic` 管（与 golden set 那三条同族）。"""
    for text in ("耳机", "500 以内的", "你好呀", "T恤", "耐克", "纯棉"):
        assert classify(text) == (INTENT_CHITCHAT, "default"), text


def test_untranslatable_noise_does_not_route() -> None:
    """纯 ASCII / 纯符号的问法不许被词面档兜走（这一档没有分词器，⛔ 不许假装看懂英文）。"""
    for text in ("iphone 15 pro", "ok", "???", "hello there", "abc123"):
        assert classify(text) == (INTENT_CHITCHAT, "default"), text


# ---------- ⑤ 变异位：两道闸各摘一处 + 整层摘一次 ----------

@pytest.fixture
def gates():
    origin = (cs.NN_MIN_SCORE, cs.NN_MIN_MARGIN)
    yield cs
    cs.NN_MIN_SCORE, cs.NN_MIN_MARGIN = origin


def test_mutation_score_gate_has_teeth(gates, cases: list[dict]) -> None:
    """M1：余弦下限摘到 0 ⇒ 精度必须塌、闲聊必须被误伤（否则这道闸恒真，该删的是它而不是判据）。"""
    gates.NN_MIN_SCORE = 0.0
    rows = _fired_rows(cases)
    fp = sum(1 for r in rows if r["case"]["expect"] == INTENT_CHITCHAT)
    ok = sum(1 for r in rows if r["after"][0] == r["case"]["expect"])
    assert fp > 0, "摘掉余弦闸门后一条闲聊都没误伤 ⇒ 这道闸在当前取值下不起作用（要写进台账，别留着）"
    assert ok / len(rows) < 1.0, "摘掉余弦闸门后精度没塌 ⇒ 判据恒真"


def test_mutation_margin_gate_has_teeth(gates, cases: list[dict]) -> None:
    """M2：与第二名的余量摘到 0 ⇒ 兜住条数变多、精度下降（两个意图打平的歧义句会被最弱那条锚点带走）。"""
    shipped = len(_fired_rows(cases))
    gates.NN_MIN_MARGIN = 0.0
    rows = _fired_rows(cases)
    ok = sum(1 for r in rows if r["after"][0] == r["case"]["expect"])
    assert len(rows) > shipped, "余量闸门开关一次兜住条数相同 ⇒ 它在当前取值下不起作用"
    assert ok < len(rows), f"装上/摘掉余量闸门精度都是 {ok / len(rows):.4f} ⇒ 这道闸门是装饰"


def test_mutation_whole_layer_removed_falls_back_to_default(gates, cases: list[dict]) -> None:
    """M3：整层摘掉（`layered=False`）⇒ 盲区档全部回 `default`，兜住条数归零。"""
    rows = _fired_rows(cases)
    assert rows
    assert all(classify(r["case"]["text"], layered=False) == (INTENT_CHITCHAT, "default") for r in rows)


def test_mutation_anchor_table_emptied_kills_the_layer(cases: list[dict], monkeypatch) -> None:
    """M4：锚点清空 ⇒ 近邻档一条也兜不住（证明读数来自锚点表，不是别的什么兜底路径）。"""
    monkeypatch.setattr(intent_nn, "score", lambda text: ())
    assert _fired_rows(cases) == []
