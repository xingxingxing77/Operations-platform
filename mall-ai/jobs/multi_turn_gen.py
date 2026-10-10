"""多轮指代标注集生成器 + 覆盖面探针（批289 · B6 的前置件，⛔ 零成本、零网络、零检索）。

**为什么要这一枚**（一手读数，2026-10-11 01:5x）：现成的 999 条标注集
（`bench/out/queries.json`，字段 `id/type/text/relevant/expectZero/sourceDocs`）里
**带指代或省略词的行数 = 0/999**，而且整张表**没有任何历史字段** ⇒ 纸面方案 §5 那一枪
（「999 条批量改写 ⇒ 改写集 vs 原话集」）**按现有集测不出 B6 到底修了什么**：
一句话本来就没有悬空指代，模型只会把它同义复述一遍，指标位移纯属噪声。
⇒ 先造一张**多轮**集（构造即标注），再谈钱。

三种正类 + 一种负类（负类是尺子的牙）：
- `anaphora` 「这个多少钱」／`cheaper` 「那有便宜点的吗」／`ellipsis` 「通勤的呢」 ⇒ 都要求上一轮画像里**有话题**；
- `cross-topic` 换题后仍带指代词 ⇒ **期望改写被丢弃**（话题指纹失效那条守卫），⛔ 不许拿旧话题去检索。

探针给两个读数：
① **案 C 命中率**（零 LLM 兜底能覆盖多少正类、以及它在负类上必须回空）；
② **词面闸代理**：同一条 case，把原话喂进 `has_evidence` 与把改写式喂进去，通过率差多少
   —— ⚠️ 这是**机理代理**（词面重叠），⛔ 不是 nDCG；真指标那一枪要 ES + ollama（免费，但不要钱），
   由 `jobs/bench_eval.py` 在下一批按这张表跑。
"""
from __future__ import annotations

import argparse
import json
import random
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.agents import shopping_guide                                # noqa: E402
from app.agents.query_rewrite import ANAPHORA, fallback_query          # noqa: E402

CORPUS = Path("bench/out/corpus.jsonl")
OUT_DEFAULT = Path("evals/multi_turn.json")
SCENES = ("通勤", "运动", "游戏", "办公", "跑步")
# 每种正类的说法模板 + 期望的 standalone 改写怎么拼（构造即标注：锚点就是这里定的）
KINDS = {
    "anaphora": ["这个多少钱", "这个怎么样", "它续航多久"],
    "cheaper": ["那有便宜点的吗", "有没有更便宜的", "太贵了 换个便宜的"],
    "ellipsis": ["通勤的呢", "跑步的呢", "游戏的呢"],
}
# 负类：上一轮画像是一类东西，本轮明显换了另一类 ⇒ 期望兜底**不**拿旧话题去补
CROSS_TEMPLATES = ["那这款手机多少钱", "换个笔记本电脑看看", "有没有好的平板推荐"]


def _scene_of(doc: dict, rng: random.Random) -> str:
    tokens = [t for t in str(doc.get("subTitle", "")).split() if t in SCENES]
    return (tokens or [rng.choice(SCENES)])[0]


def generate(corpus_path: Path, n: int, seed: int) -> list[dict]:
    """构造即标注。⛔ 不猜品类、⛔ 不让模型参与 —— 锚点由这里定义，所以每条都自带真值。"""
    docs = [json.loads(line) for line in corpus_path.read_text(encoding="utf-8").splitlines() if line.strip()]
    by_cat: dict[str, list[dict]] = {}
    for d in docs:
        by_cat.setdefault(str(d.get("categoryName") or ""), []).append(d)
    cats = sorted(c for c in by_cat if c)
    rng = random.Random(seed)
    cases: list[dict] = []
    kinds = list(KINDS)
    for i in range(n):
        kind = kinds[i % len(kinds)]
        cat = rng.choice(cats)
        pool = sorted(by_cat[cat], key=lambda d: -int(d.get("sale") or 0))[:50]
        anchor = pool[i % len(pool)]
        scene = _scene_of(anchor, rng)
        # C 案的产物形状固定为「类目 场景 原话」——锚点在这里定，所以下游不需要模型参与
        utter = rng.choice(KINDS[kind])
        profile = {"category": cat, "scene": scene, "budget": 500}
        if kind == "ellipsis":
            # 「通勤的呢」：本轮要的**场景写在话里**、类目在画像里 ⇒ 锚点的场景取话里那个（⛔ 不是画像里旧的）
            wanted = utter.split("的呢")[0]
            profile["scene"] = rng.choice([sc for sc in SCENES if sc != wanted])
            gold = f"{cat} {wanted} {utter}"
        else:
            gold = f"{cat} {scene} {utter}"
        cases.append({
            "id": f"{kind}-{i + 1}",
            "kind": kind,
            "prevProfile": profile,
            "utterance": utter,
            "goldRewrite": gold,
            # 标注 = 锚点所在的类目+场景全池（同 corpus_gen 的「集合型档 = 同词面全池」口径）
            "relevant": {str(d["id"]): (3 if d["id"] == anchor["id"] else 2) for d in pool},
            "expectDropped": False,
        })
    # 负类：画像里是 A 类、本轮话术**明确点到 B 类** ⇒ 兜底若拿 A 去补就是错的（本集的牙）。
    # 🔴 模板的类目必须**抽得出来且与 A 不同**：第一版随机配 ⇒ 偶尔画像与话里同类（那不算换题，
    #    补它是对的），于是"负类全丢"这条判据被夹具自己污染（批289 现证 2 条）。
    neg_pool = [(t, str((shopping_guide.extract(t) or {}).get("category") or "")) for t in CROSS_TEMPLATES]
    neg_pool = [(t, c) for t, c in neg_pool if c]
    assert neg_pool, "换题模板一个类目都抽不出来，负类档就没法构造"
    for j in range(max(4, n // 5)):
        cat_a = rng.choice(cats)
        options = [(t, c) for t, c in neg_pool if c != cat_a]
        assert options, cat_a
        utter_neg, _cat_b = rng.choice(options)
        cases.append({
            "id": f"cross-topic-{j + 1}",
            "kind": "cross-topic",
            "prevProfile": {"category": cat_a, "scene": "通勤", "budget": 500},
            "utterance": utter_neg,
            "goldRewrite": "",                        # 期望：**没有**可用改写（换题即丢）
            "relevant": {},
            "expectDropped": True,
        })
    rng.shuffle(cases)
    return cases


def probe(cases: list[dict]) -> dict:
    """①案 C 覆盖面 ②词面闸代理。全部离线，⛔ 不发检索、不发模型。"""
    pos = [c for c in cases if not c["expectDropped"]]
    neg = [c for c in cases if c["expectDropped"]]
    # 与生产同一道守卫：conflict = 只从这句话抽出来的类目（`cs.py:shop_node` 就是这么传的）
    def _c(c):
        said = str((shopping_guide.extract(c["utterance"]) or {}).get("category") or "")
        return fallback_query(c["utterance"], c["prevProfile"], conflict=said)

    hits = [c for c in pos if _c(c) == c["goldRewrite"]]
    neg_kept = [c for c in neg if _c(c)]
    return {
        "cases": len(cases), "positive": len(pos), "negative": len(neg),
        "cHitRate": round(len(hits) / len(pos), 4) if pos else None,
        "cHitsByKind": {k: sum(1 for c in hits if c["kind"] == k) for k in sorted(KINDS)},
        "negativeNotDropped": len(neg_kept),              # 期望 0：换题的负类必须被丢掉
        "note": "② 词面闸代理需要真检索（下一批按这张表跑 bench_eval），本函数只给①与负类守卫",
    }


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--n", type=int, default=60, help="正类条数（负类按 n/5 自动追加，最少 4）")
    ap.add_argument("--seed", type=int, default=20261011)
    ap.add_argument("--corpus", default=str(CORPUS))
    ap.add_argument("--out", default=str(OUT_DEFAULT))
    ap.add_argument("--print-probe", action="store_true")
    args = ap.parse_args(argv)
    cases = generate(Path(args.corpus), args.n, args.seed)
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps({"version": 1, "seed": args.seed, "note":
                               "构造即标注的多轮指代集（批289）；字段含义见 jobs/multi_turn_gen.py 文档串",
                               "cases": cases}, ensure_ascii=False, indent=1), encoding="utf-8")
    rep = probe(cases)
    print("写出", out, "条数=", len(cases), "| 案 C 命中率=", rep["cHitRate"],
          "| 正类=", rep["positive"], "负类=", rep["negative"], "| 负类未被丢=", rep["negativeNotDropped"],
          "| 逐类命中=", rep["cHitsByKind"])
    if args.print_probe:
        print(json.dumps(rep, ensure_ascii=False, indent=1))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
