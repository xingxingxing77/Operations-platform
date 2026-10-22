"""用真实模型测量 text2sql「形状修复轮」效果的探针脚本（带费用上限闸门）。

要回答的问题：本地形状校验失败后，会把"上次原输出 + 逐字段校验说明"回灌给模型再修一次。
机制本身（回灌内容、最多补 1 发、畸形对象不发给 Java）已由离线测试证明，零花费；
但「真实模型拿到校验说明之后到底会不会修」是模型的行为，用假 LLM 测不出来，只能真发请求。
本脚本只补这一条离线测试证不了的事实。

逐发记录观测（`{maxTokens, finish, outcome, usage, costCny}`）、每 plan 成本，并汇总六个指标
（空正文率/形状成功率/截断率/重试成功率/平均成本/P95 成本），用于不同预算档位的对比；
指标定义见 `evals/text2sql_budget_PREREG.md`，通过标准见 `evals/text2sql_repair_PREREG.md`
（两份都在跑之前写好，跑完不改）。

两臂设计：
- 臂 A：10 条问法走未修改的真 `plan()`，测量首发畸形率（背景数据）。
- 臂 B：多种现实中常见的畸形形态各试 N 次，测量修复率（本脚本的主要结论）。
  子类只替换第一发的输出，其后每一发与回灌消息的装配全走真代码。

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

#: 臂 A 的问法：前 2 条取自 `evals/nightly_structured.json` 的真实用例（原文），
#: 后 8 条为本脚本自拟（同为商品/评价统计类问法，不冒充既有语料，已在 PREREG 中声明）。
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

#: 臂 B 的畸形形态（模型真实会犯的错；`why` 字段进报告，便于读者判断"这条像不像真的"）。
#: S1~S5 是第一轮用的五种，原样保留以求前后对比可比；S6~S11 是第二轮新增的 6 种。
#: 选形约束：每一条都必须真的过不了本地形状校验（脚本里有断言验证这一点）；
#: 不选"本地能过、只有 Java 侧闸门会拒"的形状（如 `columns` 里混不存在的列）——
#: 那不是形状错误，修复轮不管它。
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

#: 臂 B 统一使用的问法（要能稳定引出合规对象，才看得到"修回来的那一发"的效果）
ARM_B_QUESTION = "卖得最好的 5 个商品是什么"


class _CountingPlanner(Text2SqlPlanner):
    """臂 A 用：统计 `_generate` 实际发了几发（真代码，一字不改），并逐发记录观测数据。

    观测行只记真发出的请求（臂 B 那条被本地替换的首发不算发出）：
    `maxTokens` 是这一发实际带的预算（截断重发时会被翻倍），由它才能看出
    "发到第几发时预算已经加过"。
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
            "finish": getattr(self._llm, "last_finish_reason", None),   # 记录结束原因，供截断率统计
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
    """臂 B 用：只把第一发换成给定的畸形串，其后每一发走真 `_generate`（真模型）。

    这样回灌的消息由真 `plan()` 装配（而不是本文件重写一遍装配逻辑），
    被测对象 = 真回灌装配 + 真模型回应，唯一被替换的是"模拟的首发失败"本身。

    注意：其后每一发必须走带观测的父类 `_CountingPlanner._generate`，
    不能直接调用 `Text2SqlPlanner._generate` —— 否则臂 B 的真实请求不会记进 `sends`，
    汇总指标的分母只剩臂 A，结果失真。
    """

    def __init__(self, *args, broken: str, **kwargs) -> None:
        super().__init__(*args, **kwargs)
        self._broken = broken

    async def _generate(self, messages: list[dict], *, max_tokens: int | None = None) -> str:
        if self.generates == 0:                     # 第一发：本地替换，计数但不记观测（没有真发出去）
            self.generates += 1
            return self._broken
        return await _CountingPlanner._generate(self, messages, max_tokens=max_tokens)


def prompt_chars_est(question: str, *, repair_extra: bool) -> float:
    """发前估用的 prompt 字符数（中文约 1 字 ≈ 1 token，宁高不低；回灌那一发要多带两段）。"""
    return len(SYSTEM_PROMPT) + len(question) + (600 if repair_extra else 0)


async def _guarded_plan(planner: Text2SqlPlanner, question: str, *, repair_extra: bool,
                        max_tokens: int) -> tuple[object | None, str, bool]:
    """发送前先过费用预算闸门，再走 plan()。返回 `(对象|None, 停止原因, 是否被闸门拦停)`。

    已知行为（本脚本不改生产代码）：`_generate` 用 `except Exception` 把内部收集的一切异常
    收敛成 `PlannerUnavailable`，所以费用闸门在生产代码内部触发时会被读成"模型不可用"。
    本脚本靠发送前调用 `allow_next()` 拿到真实的停止原因；下面捕获 `BudgetExceeded`
    的那一支只是兜住"先被记账闸门拦下"的情况。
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
    llm = LlmStream(settings, max_retries=0)         # 快失败配置（重试在脚本层控制）
    LEDGER.configure(max_cny=max_cny, max_calls_run=max_calls,
                     price_cny_per_1m_prompt=PRICE_IN_PER_1M,
                     price_cny_per_1m_completion=PRICE_OUT_PER_1M)

    arm_a: list[dict] = []
    for q in QUESTIONS:
        planner = _CountingPlanner(llm, max_tokens=max_tokens)
        spent_before = LEDGER.spent_cny
        try:
            obj, stop, gated = await _guarded_plan(planner, q, repair_extra=False, max_tokens=max_tokens)
        except Exception as e:                                          # noqa: BLE001 单次失败不停整批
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
        # 先在本地算出真实的校验文案（回灌给模型的就是它），顺带证明这条串确实不合规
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
    # 首发畸形看 `generates > 1`（说明修复轮真的跑过），不能看 `shapeOk` ——
    # 后者回答的是"最终是否合规"，修复成功之后它恒为 True；按 shapeOk 数会把畸形数成 0。
    a_bad = sum(1 for r in a_scored if int(r.get("generates") or 0) > 1)

    # —— 六栏汇总（定义见 evals/text2sql_budget_PREREG.md，跑前写好）——
    all_rows = [*arm_a, *arm_b]
    scorable = [r for r in all_rows if "error" not in r and "gateStopped" not in r]
    # 发级指标的分母 = 全部真发出的请求（含最终失败的 plan 的发）——
    # 只统计"计分 plan 的发"会把被空正文/截断打死的 plan 从分母里悄悄删掉（幸存者偏差）。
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
