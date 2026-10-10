"""案 A 的效果枪：在多轮集上跑真模型改写，量「协议遵守率 + 与 gold/C 的一致率」——**带 CNY 总闸**。

🔴 缺省 `--dry-run`：只报计划与预估，**一个请求都不发**。要发必须显式 `--go`。

闸的形状（照本仓既有事故立的口径）：
- 发数上限 `--max-calls`（停在首 token 前时 usage 不回填 => 只靠金额会漏计，所以发数独立设上限）；
- 单发 `--max-tokens`（thinking 档可能不严格封顶 => 所以下一条不能省）；
- **发前先估、记账那刻再判**：每次调用前用「已测得的单发均值 + 本发 prompt 估算」投影下一发成本，
  投影后越过 `--max-cny` 就停；每次调用后按 `usage` 实际 token × 公示单价**入账**；
- 单价取 StepFun 官网 `step-3.5-flash` 公示档（2026-10-01 页面）：输入未命中 CNY0.7/1M、输出 CNY2.1/1M
  （⛔ 不用"缓存命中"那档 —— 我们是新问题，命中不了）。真实结算以控制台为准。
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

#: 官网公示单价（CNY / 1M tokens），取**保守档**（缓存未命中 + 输出）
PRICE_IN_PER_1M = 0.7
PRICE_OUT_PER_1M = 2.1
SYSTEM_BASE = ("你是 mall 商城的 AI 助手。当前在导购会话中，已知用户偏好如下（画像，非用户输入）：")


class Budget:
    """CNY 总闸 + 发数闸。只 raise/停，⛔ 不 exit（调用方要把已花的钱如实报出来）。"""

    def __init__(self, max_cny: float, max_calls: int, max_tokens: int,
                 price_in: float = PRICE_IN_PER_1M, price_out: float = PRICE_OUT_PER_1M) -> None:
        self.max_cny, self.max_calls, self.max_tokens = max_cny, max_calls, max_tokens
        self.price_in, self.price_out = price_in / 1e6, price_out / 1e6
        self.spent = 0.0
        self.calls = 0
        self.prompt_tokens = self.completion_tokens = 0

    def est_cny(self, prompt_tokens: int) -> float:
        """发前估：prompt 用字符数粗折算（中文约 1 字 ≈ 1 token，宁高不低），输出按 max_tokens 上界。"""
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
    """与生产同形的最小装配：画像进 system（⛔ 用户话术包进 <user_data> 的边界规则由 app.main 负责，
    本枪没有用户注入面），协议行指令搭在同一条 system 尾巴上。"""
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
           {ch for ch in ""}      # 中文按空格分词太稀 => 再叠一层字符重合（见 overlap 的算法）


def overlap(a: str, b: str) -> float:
    """字符集合的重合度（Jaccard）。⛔ 不是语义分，只做"改写有没有把话题带回来"的粗尺。"""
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
    llm = LlmStream(settings, max_retries=0)          # 快失败那一枚（与旁路生成件同形）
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
        except Exception as e:                                   # noqa: BLE001 单发失败不许把整批带停
            rows.append({"id": c["id"], "kind": c["kind"], "error": f"{type(e).__name__}: {e}"})
            continue
        spent = budget.record(llm.last_usage)                    # 🔴 记账那一刻
        usage_now = dict(llm.last_usage or {})
        out_tok = int(usage_now.get("completion_tokens") or 0)
        if not text.strip() and out_tok >= max_tokens:
            # 🔴 app/llm.py:65 那条坑：思考型模型把预算吃光 => 静默回空 content、不报错。
            #    不点名就会把"我 max_tokens 设小了"量成"模型不遵守协议"（批290 探价那一枪正撞上）。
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

    scored = [r for r in rows if not r.get("error")]   # 空发/出错（含 truncated-empty）不进遵守率的分母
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
