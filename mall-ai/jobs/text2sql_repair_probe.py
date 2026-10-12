"""批310：真模型下 `text2sql` 形状修复轮的**实测枪**（补批309 那个 🟡）——**带 CNY 总闸**。

批314·TB4 扩展：逐发留观测（`{maxTokens, finish, outcome, usage, costCny}`）+ 每 plan 成本 +
**六栏汇总**（空正文率/形状成功率/截断率/重试成功率/平均成本/P95 成本）—— 四档预算对照用。
预登记：`evals/text2sql_budget_PREREG.md`（跑前落笔）；六栏定义与决策规则以那份为准。

判据与门槛**跑之前**已落笔在 `evals/text2sql_repair_PREREG.md`，⛔ 跑完不改。

🔴 本枪与离线判据的分工（⛔ 别拿它替代那 7 条）：
- 离线（批309，零花费）：证明**机制** —— 回灌的是"上次原输出 + 逐字段校验文案"、上限恰恰 1 发、
  畸形对象一个都没发给 Java。
- 本枪（真模型，花钱）：只补一条**离线证不了**的 —— **真模型拿到那句校验文案之后，到底会不会修**。
  这是模型的性质，用假 LLM 怎么测都测不出来。

两臂（见 PREREG）：
- 臂 A：10 条问法走**未改**的真 `plan()` ⇒ 自然首发畸形率（背景读数）。
- 臂 B：5 种现实畸形形态 × N 次 ⇒ **修复率**（本枪结论）。子类只替换**第一发**的输出，
  其后每一发与回灌消息的装配**全走真代码**。

用法（缺省 dry-run，零请求）：
    python jobs/text2sql_repair_probe.py                 # 只报计划与预估
    python jobs/text2sql_repair_probe.py --go            # 真发（仍受两道闸约束）
"""

from __future__ import annotations

import argparse
import asyncio
import json
import math
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.config import load_settings                                    # noqa: E402
from app.cost import LEDGER                                             # noqa: E402
from app.llm import LlmStream                                           # noqa: E402
from app.text2sql import (                                              # noqa: E402
    SYSTEM_PROMPT,
    PlannerUnavailable,
    QueryShapeInvalid,
    Text2SqlPlanner,
    parse_query_object,
)

#: 与 `nightly_rules.json` 同一份公示单价（CNY / 1M tokens，缓存未命中档）
PRICE_IN_PER_1M = 0.7
PRICE_OUT_PER_1M = 2.1

#: 臂 A 的问法：前 2 条 = `evals/nightly_structured.json` 的真 case（原文），后 8 条**本枪自拟**
#: （同域、商品/评价统计类；⛔ 不冒充既有语料，PREREG 已声明）。
QUESTIONS: tuple[str, ...] = (
    "帮我查一下上架商品里价格最高的 5 件商品的名字和价格",
    "看看每个商品的好评和差评各有多少条",
    "卖得最好的 5 个商品是什么",
    "库存少于 10 件的商品有哪些",
    "查一下价格在 100 到 500 之间的商品名字",
    "哪些商品的促销价比原价便宜最多",
    "上架了的商品里销量最低的是什么",
    "评价样本数最多的 3 个商品",
    "名字里带手机的商品有哪些，价格多少",
    "差评数比好评数还多的商品",
)

#: 臂 B 的畸形形态（模型真实会犯的滑手；`why` 进报告，便于读者判"这条像不像真的"）。
#: 🔴 **S1~S5 = 第一轮（批310）那五种，原样保留以求可比**；S6~S11 是第二轮（RAG3）新加的 6 种。
#: ⛔ 选型纪律：**每一条都必须真的过不了本地形状校验**（探针里有断言），⛔ 不选"本地能过、只有 Java 闸门会拒"
#: 的形状（如 `columns` 里混不存在的列）—— 那不是形状错，修复轮不该管它。
BROKEN_SHAPES: tuple[tuple[str, str, str], ...] = (
    ("S1", '{"view":"v_ai_product_overview"}', "缺 columns（只给了 view）"),
    ("S2", '{"view":"v_ai_product_overview","columns":["product_id"],"limit":0}', "limit 越下界"),
    ("S3", '{"view":"v_ai_product_overview","columns":["product_id"],"limit":5,'
           '"sql":"SELECT * FROM pms_product"}', "多带一个 sql 键（extra=forbid）"),
    ("S4", '{"view":"v_ai_product_overview","columns":["product_id"],'
           '"filters":[{"col":"publish_status","op":"in","value":"1,2"}],"limit":5}',
     "op=in 的 value 带成逗号串（应为数组）"),
    ("S5", '{"view":"v_ai_product_overview","columns":["product_id"],'
           '"orderBy":[{"col":"price","dir":"desc; drop"}],"limit":5}', "orderBy.dir 写了自由文本"),
    ("S6", '{"view":"v_ai_product_overview","limit":0}',
     "多字段同时错（缺 columns 且 limit 越界）—— 考「修复后整体合规」，不是只改一处"),
    ("S7", '{"view":"","columns":["product_id"],"limit":5}', "view 是空串（知道要有 view 但没想清）"),
    ("S8", '{"view":"v_ai_product_overview","columns":["product_id"],'
           '"filters":[{"col":"price","op":"ge","value":1},{"col":"price","op":"le","value":9},'
           '{"col":"stock","op":"ge","value":1},{"col":"stock","op":"le","value":9},'
           '{"col":"sale","op":"ge","value":1},{"col":"sale","op":"le","value":9},'
           '{"col":"publish_status","op":"eq","value":1},{"col":"delete_status","op":"eq","value":0},'
           '{"col":"price","op":"gt","value":0}],"limit":5}',
     "filters 给了 9 条（上界 8）—— 模型把一堆条件逐条塞进去"),
    ("S9", '{"view":"v_ai_product_overview","columns":"product_id","limit":5}',
     "columns 写成字符串而不是数组（形状理解错）"),
    ("S10", '{"view":"v_ai_product_overview","columns":["product_id"],'
            '"orderBy":[{"col":"price","dir":"降序"}],"limit":5}', "orderBy.dir 写中文「降序」"),
    ("S11", "我建议查商品概览视图，取 product_id 这一列，限制 5 条。", "整段输出是散文，一个 JSON 都没有"),
)

#: 臂 B 用哪条问法（要能稳定引出合规对象，才看得到"修回来的那一发"好不好）
ARM_B_QUESTION = "卖得最好的 5 个商品是什么"


class _CountingPlanner(Text2SqlPlanner):
    """臂 A 用：只数 `_generate` 发了几发（真代码，一字不改）+ **逐发留一份观测**（TB4 六栏的原料）。

    观测行只记**真发出的**（臂 B 那条被替换的首发不算发）：`maxTokens` 是这一发实际带的预算
    （A 类截断重发时会被 TB3 翻倍）⇒ 由它才能看出"发到第几发时预算已经加过"。
    """

    def __init__(self, *args, **kwargs) -> None:
        super().__init__(*args, **kwargs)
        self.generates = 0
        self.sends: list[dict] = []

    def _note(self, *, budget: int | None, outcome: str) -> None:
        usage = getattr(self._llm, "last_usage", None) or {}
        pt = usage.get("prompt_tokens")
        ct = usage.get("completion_tokens")
        self.sends.append({
            "maxTokens": budget,
            "finish": getattr(self._llm, "last_finish_reason", None),   # TB3 的观测位
            "outcome": outcome,
            "promptTokens": pt,
            "completionTokens": ct,
            "costCny": None if pt is None else round(
                (pt * PRICE_IN_PER_1M + (ct or 0) * PRICE_OUT_PER_1M) / 1e6, 6),
        })

    async def _generate(self, messages: list[dict], *, max_tokens: int | None = None) -> str:
        self.generates += 1
        budget = max_tokens if max_tokens is not None else self._max_tokens
        try:
            raw = await super()._generate(messages, max_tokens=max_tokens)
        except PlannerUnavailable as e:
            self._note(budget=budget, outcome=f"error:{e}")
            raise
        self._note(budget=budget, outcome="ok")
        return raw


class _FirstShotBroken(_CountingPlanner):
    """臂 B 用：**只**把第一发换成给定的畸形串；其后每一发走真 `_generate`（真模型）。

    🔴 这是本枪能做到的最强形状：回灌的消息由**真 `plan()`** 装配（不是本文件重写一遍），
    ⇒ 被测物 = 真回灌装配 + 真模型回应；唯一被替换的是"模拟的首发失败"本身。

    ⚠️ TB4 修正（工装缺陷，现成教训）：其后每一发必须走 **`_CountingPlanner._generate`**（带观测的父类），
    ⛔ 不能直穿 `Text2SqlPlanner._generate` —— 首跑就是直穿，臂 B 的真发全没进 `sends`，
    六栏的分母只剩臂 A（11 vs 实发 35）⇒ 那一枪作废重跑。
    """

    def __init__(self, *args, broken: str, **kwargs) -> None:
        super().__init__(*args, **kwargs)
        self._broken = broken

    async def _generate(self, messages: list[dict], *, max_tokens: int | None = None) -> str:
        if self.generates == 0:                     # 第一发：本地替换 ⇒ 数一发、⛔ 不记观测（没真发出去）
            self.generates += 1
            return self._broken
        return await _CountingPlanner._generate(self, messages, max_tokens=max_tokens)


def prompt_chars_est(question: str, *, repair_extra: bool) -> float:
    """发前估用的 prompt 字符数（中文约 1 字 ≈ 1 token，宁高不低；回灌那一发要多带两段）。"""
    return len(SYSTEM_PROMPT) + len(question) + (600 if repair_extra else 0)


async def _guarded_plan(planner: Text2SqlPlanner, question: str, *, repair_extra: bool,
                        max_tokens: int) -> tuple[object | None, str, bool]:
    """发前过闸 → 走 plan()。返回 `(对象|None, 停因, 是否闸停)`。

    ⚠️ 已知口径（本批⚪ 观察、⛔ 未改生产码）：`_generate` 用 `except Exception` 把 `_collect` 里的
    一切收敛成 `PlannerUnavailable` ⇒ 钱闸在**生产代码内部**触发时会被读成"模型不可用"。
    本枪靠**发前 `allow_next()`** 拿真停因；下面那半只是兜住"万一先被记账闸拦下"。
    """
    ok, reason = LEDGER.allow_next(prompt_chars_est(question, repair_extra=repair_extra),
                                   max_tokens)
    if not ok:
        return None, reason, True
    try:
        return await planner.plan(question), "", False
    except PlannerUnavailable as e:
        if str(e) == "BudgetExceeded":
            return None, "记账闸（生产代码内部）拦下", True
        raise
    except QueryShapeInvalid:
        return None, "shape", False


async def run(*, go: bool, max_cny: float, max_calls: int, max_tokens: int, trials: int,
              out_path: Path) -> int:
    plan_calls = len(QUESTIONS) + len(BROKEN_SHAPES) * trials
    print(f"计划：臂 A {len(QUESTIONS)} 个 plan + 臂 B {len(BROKEN_SHAPES)} 形态 × {trials} 次 "
          f"= {plan_calls} 个 plan（臂 B 的首发是**本地替换**的、⛔ 不算发）｜"
          f"TB3 分流后每 plan 最多 2 真发 ⇒ 发数上限 **{2 * plan_calls}**")
    print(f"单发 max_tokens={max_tokens} | 闸：CNY{max_cny:.2f} / {max_calls} 发 | "
          f"单价 in CNY{PRICE_IN_PER_1M}/1M out CNY{PRICE_OUT_PER_1M}/1M")
    if not go:
        print("DRY-RUN => 零请求发出。要跑加 --go（仍受上面两道闸约束）。")
        return 0

    settings = load_settings()
    llm = LlmStream(settings, max_retries=0)         # 快失败那一枚（与旁路生成件同形）
    LEDGER.configure(max_cny=max_cny, max_calls_run=max_calls,
                     price_cny_per_1m_prompt=PRICE_IN_PER_1M,
                     price_cny_per_1m_completion=PRICE_OUT_PER_1M)

    arm_a: list[dict] = []
    for q in QUESTIONS:
        planner = _CountingPlanner(llm, max_tokens=max_tokens)
        spent_before = LEDGER.spent_cny
        try:
            obj, stop, gated = await _guarded_plan(planner, q, repair_extra=False, max_tokens=max_tokens)
        except Exception as e:                                          # noqa: BLE001 单发失败不带停整批
            arm_a.append({"question": q, "error": f"{type(e).__name__}: {e}", "generates": planner.generates,
                          "sends": planner.sends, "costCny": round(LEDGER.spent_cny - spent_before, 6)})
            print(f"  [A] {q[:16]:<16} 环境失败 {type(e).__name__}")
            continue
        if gated:
            print(f"  [A] 闸停：{stop}")
            arm_a.append({"question": q, "gateStopped": stop, "generates": planner.generates,
                          "sends": planner.sends, "costCny": round(LEDGER.spent_cny - spent_before, 6)})
            break
        row = {"question": q, "shapeOk": obj is not None, "generates": planner.generates,
               "firstShotMalformed": planner.generates > 1,
               "view": getattr(obj, "view", None), "reason": stop,
               "sends": planner.sends, "costCny": round(LEDGER.spent_cny - spent_before, 6)}
        arm_a.append(row)
        print(f"  [A] {q[:16]:<16} 首发合规={row['shapeOk']} 发数={row['generates']} 花费=CNY{LEDGER.spent_cny:.5f}")

    arm_b: list[dict] = []
    for shape_id, broken, why in BROKEN_SHAPES:
        # 先本地算出**真**校验文案（回灌用的就是它），顺带证明这条串确实不合规
        try:
            parse_query_object(broken)
            raise AssertionError(f"{shape_id} 竟然通过了本地校验 —— 夹具坏了，本枪作废")
        except QueryShapeInvalid as e:
            validator_sentence = str(e)
        for trial in range(1, trials + 1):
            planner = _FirstShotBroken(llm, max_tokens=max_tokens, broken=broken)
            spent_before = LEDGER.spent_cny
            try:
                obj, stop, gated = await _guarded_plan(planner, ARM_B_QUESTION, repair_extra=True,
                                                      max_tokens=max_tokens)
            except Exception as e:                                      # noqa: BLE001
                arm_b.append({"shape": shape_id, "trial": trial, "why": why,
                              "validatorSaid": validator_sentence,
                              "error": f"{type(e).__name__}: {e}", "generates": planner.generates,
                              "sends": planner.sends, "costCny": round(LEDGER.spent_cny - spent_before, 6)})
                print(f"  [B] {shape_id}#{trial} 环境失败 {type(e).__name__}")
                continue
            if gated:
                print(f"  [B] 闸停：{stop}")
                arm_b.append({"shape": shape_id, "trial": trial, "gateStopped": stop,
                              "generates": planner.generates,
                              "sends": planner.sends, "costCny": round(LEDGER.spent_cny - spent_before, 6)})
                break
            arm_b.append({"shape": shape_id, "trial": trial, "why": why,
                          "validatorSaid": validator_sentence, "repaired": obj is not None,
                          "generates": planner.generates,
                          "sends": planner.sends, "costCny": round(LEDGER.spent_cny - spent_before, 6),
                          "finalObject": obj.model_dump(by_alias=True) if obj is not None else None})
            print(f"  [B] {shape_id}#{trial} 修回={obj is not None} 发数={planner.generates} "
                  f"累计 CNY{LEDGER.spent_cny:.5f}")

    scored = [r for r in arm_b if "error" not in r and "gateStopped" not in r]
    repaired = sum(1 for r in scored if r.get("repaired"))
    rate = round(repaired / max(1, len(scored)), 4)
    a_scored = [r for r in arm_a if "error" not in r and "gateStopped" not in r]
    # 🔴 首发畸形看 `generates > 1`（= 修复轮真跑过），⛔ **不是**看 `shapeOk` —— 后者答的是
    #    "**最终**是否合规"，修复成功之后它恒 True。第一版就按 shapeOk 数，把 10 条里那条
    #    真畸形数成了 0（本枪首刷现证并把这一格更正）。
    a_bad = sum(1 for r in a_scored if int(r.get("generates") or 0) > 1)

    # —— TB4 六栏（定义逐字照 evals/text2sql_budget_PREREG.md，跑前已落笔）——
    all_rows = [*arm_a, *arm_b]
    scorable = [r for r in all_rows if "error" not in r and "gateStopped" not in r]
    # 🔴 发级指标的分母 = **全部真发**（含失败 plan 的发）—— 只算"计分 plan 的发"会悄悄把
    #    "把 plan 打死的空正文/截断"从分母删掉（幸存者偏差；本枪首刷现证过一版，见日志）。
    all_sends = [s for r in all_rows for s in r.get("sends", [])]
    finished = [s for s in all_sends if s["finish"] is not None]
    plans_ok = sum(1 for r in scorable if r.get("shapeOk") or r.get("repaired"))
    retried = [r for r in all_rows if len(r.get("sends", [])) >= 2]
    retried_ok = sum(1 for r in retried if r.get("shapeOk") or r.get("repaired"))
    planner_fail = [r for r in all_rows if str(r.get("error", "")).startswith("PlannerUnavailable")]

    def _p95(values: list[float]) -> float | None:
        if not values:
            return None
        xs = sorted(values)
        return round(xs[min(len(xs), math.ceil(0.95 * len(xs))) - 1], 6)

    tb4 = {
        "maxTokens": max_tokens,
        "plans": len(all_rows), "plansScored": len(scorable), "sends": len(all_sends),
        "emptyRate": round(sum(1 for s in all_sends if s["outcome"].startswith("error:empty-generation"))
                           / max(1, len(all_sends)), 4),
        "shapeSuccessRate": round(plans_ok / max(1, len(scorable)), 4),
        "truncationRate": round(sum(1 for s in finished if s["finish"] == "length")
                                / max(1, len(finished)), 4),
        "retriedPlans": len(retried),
        "retrySuccessRate": round(retried_ok / len(retried), 4) if retried else None,
        "plannerFailureRate": round(len(planner_fail) / max(1, len(all_rows)), 4),
        "avgCostCnyPerPlan": round(sum(r.get("costCny") or 0 for r in scorable) / max(1, len(scorable)), 6),
        "p95CostCnyPerPlan": _p95([r.get("costCny") or 0 for r in scorable]),
    }

    rep = {
        "prereg": "evals/text2sql_repair_PREREG.md",
        "armA": {"questions": len(QUESTIONS), "scored": len(a_scored), "firstShotMalformed": a_bad,
                 "malformedRate": round(a_bad / max(1, len(a_scored)), 4), "rows": arm_a},
        "armB": {"shapes": len(BROKEN_SHAPES), "trials": trials, "scored": len(scored),
                 "repaired": repaired, "repairRate": rate,
                 "failedShapes": sorted({r["shape"] for r in scored if not r.get("repaired")}),
                 "rows": arm_b},
        "envFailures": sum(1 for r in [*arm_a, *arm_b] if "error" in r),
        "gateStops": [r.get("gateStopped") for r in [*arm_a, *arm_b] if r.get("gateStopped")],
        "calls": LEDGER.total_calls(), "spentCny": round(LEDGER.spent_cny, 5),
        "ledger": LEDGER.snapshot(),
        "priceAssumed": {"inPer1M": PRICE_IN_PER_1M, "outPer1M": PRICE_OUT_PER_1M,
                         "source": "nightly_rules.json（= 平台公示页 2026-10-01 缓存未命中档）"},
        "tb4": tb4,
    }
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(rep, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"\n臂A：首发畸形 {a_bad}/{len(a_scored)} = {rep['armA']['malformedRate']}")
    if scored:
        print(f"臂B：修回 {repaired}/{len(scored)} = **{rate}**"
              f"{'  修不好的形态：' + ','.join(rep['armB']['failedShapes']) if rep['armB']['failedShapes'] else ''}")
    print(f"TB4[{max_tokens}] 六栏：空正文率={tb4['emptyRate']} 形状成功率={tb4['shapeSuccessRate']} "
          f"截断率={tb4['truncationRate']} 重试成功率={tb4['retrySuccessRate']}"
          f"（{len(retried)} 个 plan 触发过重试） 平均成本=CNY{tb4['avgCostCnyPerPlan']}/plan "
          f"P95=CNY{tb4['p95CostCnyPerPlan']}/plan ｜ planner 终态失败率={tb4['plannerFailureRate']}")
    print(f"花费：CNY{LEDGER.spent_cny:.5f}（上限 CNY{max_cny:.2f}）发数 {LEDGER.total_calls()}"
          f" 环境失败 {rep['envFailures']} ｜写出 {out_path}")
    return 0


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--out", default="bench/out/text2sql_repair_live.json")
    ap.add_argument("--max-cny", type=float, default=0.5)
    ap.add_argument("--max-calls", type=int, default=30)
    ap.add_argument("--max-tokens", type=int, default=1200)
    ap.add_argument("--trials", type=int, default=2)
    ap.add_argument("--go", action="store_true", help="不加这个开关 => 零请求")
    args = ap.parse_args(argv)
    return asyncio.run(run(go=args.go, max_cny=args.max_cny, max_calls=args.max_calls,
                           max_tokens=args.max_tokens, trials=args.trials, out_path=Path(args.out)))


if __name__ == "__main__":
    raise SystemExit(main())
