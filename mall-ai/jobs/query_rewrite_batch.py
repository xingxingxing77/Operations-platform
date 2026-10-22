"""查询改写（搭车方案）的实测脚本：在多轮测试集上调用真实模型生成改写，
统计「输出协议遵守率 + 与 gold/兜底改写的一致率」，带人民币总预算闸门。

缺省是 `--dry-run`：只打印计划与成本预估，不发送任何请求；要真实发送必须显式加 `--go`。

闸门的设计：
- 调用次数上限 `--max-calls`：请求停在首 token 之前时 usage 不回填，只按金额会计漏，
  所以次数单独设一道上限；
- 单次 `--max-tokens` 上限（推理型模型的输出量可能不严格封顶，所以下一条不能省）；
- 发前先估、记账时再判：每次调用前用"已测得的单发均值 + 本次 prompt 估算"投影下一发的成本，
  投影值越过 `--max-cny` 就停；每次调用后按 usage 的实际 token 数乘公示单价入账；
- 单价取 StepFun 官网 `step-3.5-flash` 公示档（2026-10-01 页面）：输入未命中缓存
  CNY 0.7/1M、输出 CNY 2.1/1M（都是新问题，命中不了缓存档）。实际结算以控制台为准。
"""
from __future__ import annotations

import argparse
import asyncio
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.agents import query_rewrite as qr                                  # noqa: E402
from app.agents.query_rewrite import REWRITE_INSTRUCTION                    # noqa: E402
from app.config import load_settings                                        # noqa: E402
from app.llm import LlmStream                                               # noqa: E402

#: 官网公示单价（CNY / 1M tokens），取保守档（缓存未命中 + 输出）
PRICE_IN_PER_1M = 0.7
PRICE_OUT_PER_1M = 2.1
SYSTEM_BASE = ("你是 mall 商城的 AI 助手。当前在导购会话中，已知用户偏好如下（画像，非用户输入）：")


class Budget:
    """CNY 总预算闸 + 调用次数闸。只做拦截判断，不直接退出进程 —— 调用方要把已花的钱如实报出来。"""

    def __init__(self, max_cny: float, max_calls: int, max_tokens: int,
                 price_in: float = PRICE_IN_PER_1M, price_out: float = PRICE_OUT_PER_1M) -> None:
        self.max_cny, self.max_calls, self.max_tokens = max_cny, max_calls, max_tokens
        self.price_in, self.price_out = price_in / 1e6, price_out / 1e6
        self.spent = 0.0
        self.calls = 0
        self.prompt_tokens = self.completion_tokens = 0

    def est_cny(self, prompt_tokens: int) -> float:
        """发送前估算：prompt 用字符数粗折算（中文约 1 字 ≈ 1 token，宁高不低），输出按 max_tokens 上界计。"""
        return prompt_tokens * self.price_in + self.max_tokens * self.price_out

    def allow_next(self, prompt_tokens: int) -> tuple[bool, str]:
        if self.calls >= self.max_calls:
            return False, f"发数已达上限 {self.max_calls}（已花 CNY{self.spent:.4f}）=> 停"
        projected = self.spent + self.est_cny(prompt_tokens)
        if projected > self.max_cny:
            return False, (f"投影成本 CNY{projected:.4f} > 上限 CNY{self.max_cny:.2f}"
                           f"（已花 CNY{self.spent:.4f}）=> 停")
        return True, ""

    def record(self, usage: dict | None) -> float:
        u = usage or {}
        p = int(u.get("prompt_tokens") or 0)
        c = int(u.get("completion_tokens") or 0)
        delta = p * self.price_in + c * self.price_out
        self.calls += 1
        self.spent += delta
        self.prompt_tokens += p
        self.completion_tokens += c
        return delta


def build_messages(case: dict) -> list[dict]:
    """按生产链路的最小形状装配：画像进 system；把用户话术包进 <user_data> 的边界规则由 app.main
    负责，本脚本没有用户注入面；改写协议指令附在同一条 system 末尾。"""
    p = case["prevProfile"]
    grounding = f"类目={p.get('category') or '未知'}；场景={p.get('scene') or '未知'}；预算={p.get('budget') or '未定'}"
    return [{"role": "system", "content": f"{SYSTEM_BASE} {grounding}{REWRITE_INSTRUCTION}"},
            {"role": "user", "content": case["utterance"]}]


def parse_rewrite(text: str) -> tuple[str, bool]:
    """有协议行取协议行；没有就把首行当候选并记 `protocolHit=False`（遵守率的分母靠它）。"""
    s = text.strip()
    if qr.REWRITE_OPEN in s and qr.REWRITE_CLOSE in s:
        a = s.index(qr.REWRITE_OPEN) + len(qr.REWRITE_OPEN)
        b = s.index(qr.REWRITE_CLOSE)
        if b > a:
            return s[a:b].strip(), True
    return s.splitlines()[0].strip() if s else "", False


def tokens_of(a: str, b: str) -> set[str]:
    return {w for w in (a.replace("，", " ").replace("、", " ").split()) if w} | \
           {ch for ch in ""}      # 中文按空格分词太稀疏，重合度实际由下面的 overlap 用字符集合计算


def overlap(a: str, b: str) -> float:
    """两个字符串字符集合的重合度（Jaccard 相似度）。不是语义评分，只用来粗判"改写有没有把话题带回来"。"""
    sa, sb = set(a), set(b)
    if not sa or not sb:
        return 0.0
    return round(len(sa & sb) / len(sa | sb), 4)


async def run(limit: int, max_cny: float, max_calls: int, max_tokens: int,
              go: bool, cases_path: Path, out_path: Path) -> int:
    cases = json.loads(cases_path.read_text(encoding="utf-8"))["cases"]
    pos = [c for c in cases if not c["expectDropped"]][:limit]
    neg = [c for c in cases if c["expectDropped"]]
    budget = Budget(max_cny=max_cny, max_calls=max_calls, max_tokens=max_tokens)

    est = sum(budget.est_cny(len("".join(m["content"] for m in build_messages(c)))) for c in pos)
    print(f"计划：正类 {len(pos)} 发（负类 {len(neg)} 条不发，它们是尺子）| "
          f"单发 max_tokens={max_tokens} | 预估总成本 CNY{est:.4f} | 上限 CNY{max_cny:.2f} / {max_calls} 发")
    if not go:
        print("DRY-RUN => 零请求发出。要跑加 --go（仍受上面两道闸约束）。")
        return 0

    settings = load_settings()
    llm = LlmStream(settings, max_retries=0)          # 不重试：单发失败就快速返回（与生产旁路生成的配置一致）
    rows, stopped = [], ""
    for c in pos:
        msgs = build_messages(c)
        est_this = budget.est_cny(sum(len(m["content"]) for m in msgs))
        ok, reason = budget.allow_next(sum(len(m["content"]) for m in msgs))
        if not ok:
            stopped = reason
            break
        text = ""
        try:
            async for piece in llm.stream_text(msgs, max_tokens=max_tokens):
                text += piece
        except Exception as e:                                   # noqa: BLE001 单发失败不中断整批
            rows.append({"id": c["id"], "kind": c["kind"], "error": f"{type(e).__name__}: {e}"})
            continue
        spent = budget.record(llm.last_usage)                    # 按实际 usage 入账的时刻
        usage_now = dict(llm.last_usage or {})
        out_tok = int(usage_now.get("completion_tokens") or 0)
        if not text.strip() and out_tok >= max_tokens:
            # 已知坑（app/llm.py）：思考型模型把输出预算吃光时会静默返回空 content、不报错。
            #    不单独标记的话，就会把"max_tokens 设小了"误判成"模型不遵守协议"（实测踩过）。
            rows.append({"id": c["id"], "kind": c["kind"], "error": "truncated-empty",
                         "usage": usage_now, "callCny": round(spent, 5)})
            print(f"  {c['id']:<16} [truncated-empty] 推理吃光 max_tokens={max_tokens} => 正文空")
            continue
        rewrite, protocol_hit = parse_rewrite(text)
        c_out = qr.fallback_query(c["utterance"], c["prevProfile"])
        rows.append({"id": c["id"], "kind": c["kind"], "utterance": c["utterance"],
                     "gold": c["goldRewrite"], "cQuery": c_out, "aQuery": rewrite,
                     "protocolHit": protocol_hit,
                     "aEqGold": rewrite == c["goldRewrite"], "aEqC": rewrite == c_out,
                     "overlapGold": overlap(rewrite, c["goldRewrite"]),
                     "usage": dict(llm.last_usage or {}), "callCny": round(spent, 5),
                     "cumCny": round(budget.spent, 5)})
        print(f"  {c['id']:<16} CNY{spent:.5f} 累计 CNY{budget.spent:.4f} 协议={protocol_hit} "
              f"=gold={rows[-1]['aEqGold']} =C={rows[-1]['aEqC']} 重合={rows[-1]['overlapGold']}")

    scored = [r for r in rows if not r.get("error")]   # 空响应/出错（含 truncated-empty）不进遵守率的分母
    hit = sum(1 for r in scored if r.get("protocolHit"))
    eqg = sum(1 for r in scored if r.get("aEqGold"))
    eqc = sum(1 for r in scored if r.get("aEqC"))
    err = sum(1 for r in rows if r.get("error"))
    mean_ov = round(sum(r.get("overlapGold", 0) for r in scored) / max(1, len(scored)), 4)
    rep = {"cases": len(pos), "attempted": len(rows), "scored": len(scored), "protocolHits": hit,
           "protocolHitRate": round(hit / max(1, len(scored)), 4),
           "aEqGold": eqg, "aEqC": eqc, "errors": err,
           "meanOverlapGold": mean_ov, "calls": budget.calls,
           "promptTokens": budget.prompt_tokens, "completionTokens": budget.completion_tokens,
           "spentCny": round(budget.spent, 5), "capCny": max_cny, "stoppedReason": stopped,
           "priceAssumed": {"inPer1M": PRICE_IN_PER_1M, "outPer1M": PRICE_OUT_PER_1M,
                            "source": "platform.stepfun.com 公示页（2026-10-01），取缓存未命中档"},
           "rows": rows}
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(rep, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"实测：发数={budget.calls} 协议命中={hit}/{len(rows)}={rep['protocolHitRate']} "
          f"=gold={eqg} =C={eqc} 平均与 gold 字符重合={mean_ov} 出错={err}")
    print(f"花费：CNY{budget.spent:.5f}（上限 CNY{max_cny:.2f}）token in/out={budget.prompt_tokens}/{budget.completion_tokens}"
          f"{'｜闸停:' + stopped if stopped else ''} ｜写出 {out_path}")
    return 0


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--cases", default="evals/multi_turn.json")
    ap.add_argument("--out", default="bench/out/query_rewrite_live.json")
    ap.add_argument("--limit", type=int, default=60)
    ap.add_argument("--max-cny", type=float, default=3.0, help="用户给的总闸（CNY）")
    ap.add_argument("--max-calls", type=int, default=60)
    ap.add_argument("--max-tokens", type=int, default=1200,
                    help="要留够推理 token 的空间：设小了会静默回空 content（app/llm.py:65 那条坑）")
    ap.add_argument("--go", action="store_true", help="不加这个开关 => 零请求")
    args = ap.parse_args(argv)
    return asyncio.run(run(args.limit, args.max_cny, args.max_calls, args.max_tokens,
                           args.go, Path(args.cases), Path(args.out)))


if __name__ == "__main__":
    raise SystemExit(main())
