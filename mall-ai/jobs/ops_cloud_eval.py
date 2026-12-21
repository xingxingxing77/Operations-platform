# -*- coding: utf-8 -*-
"""P2-3 云端真模型臂（仓内版）：生产诊断图 + GLM-5.3-Flash（Ark Anthropic）+ 离线假库 + 七判。

- 沿用仓外 `run_cloud_arm.py` 的逐案 checkpoint/分片/判停口径；样本 sha256 跑前落盘；
- 新增 `--rounds 1|3`（P2-2 补查配置；旧 173/32 用 1 复跑 D7 口径，硬题集做 1 vs 3 A/B）；
- 新增 `--rule-arm`（规则臂参照，零 LLM）与 `--cost-cap-cny`（单枪费用硬闸）；
- 白名单用生产侧 `draftable_action_names()`（P2-3 对齐评测工装默认值）。
跑法：source .qoder-tmp/ark-cloud-env.sh 后 `python -m jobs.ops_cloud_eval …`（cwd 任意）。
"""
from __future__ import annotations

import asyncio
import datetime as dt
import decimal
import hashlib
import io
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent           # mall-ai/jobs
AI = HERE.parent                                  # mall-ai
ROOT = AI.parent                                  # mall-dev
# 样本真源仍在仓外评测集（只读）；报告默认写回 mall-ai/bench/out/cloud/（已 gitignore）
EVALSET = Path(os.environ.get("OPS_EVAL_SET", r"E:/java-agent/mall-dev-评测集"))
CFG = json.loads((EVALSET / "config.json").read_text(encoding="utf-8"))
sys.path.insert(0, str(AI))
sys.path.insert(0, str(AI / "jobs"))
os.environ.setdefault("MALL_OPS_ACTIONS_PATH", str(ROOT / "document" / "ops" / "actions.yaml"))

from app import ops_actions                        # noqa: E402  # 仓内真值:动作白名单
from app.agents import ops_diagnosis               # noqa: E402  # 生产诊断图(与脚本臂同一套)
from app.ops_concurrency import ModelCallGate      # noqa: E402  # R4a 并发闸
from app.tools import ops_tools                    # noqa: E402  # 域工具面(引用不复制)
from jobs import ops_diagnose as ops_job           # noqa: E402  # stream_text_executor 真执行器
from jobs import ops_diagnose_eval as ev           # noqa: E402  # 判分器/假库/RunView(引用不复制)

# 单案等待上限。360s 是 11-08 首枪的值；11-09 D4b 现证云端排队波动下 5/12 案超时 ⇒ 放宽到
# 600s 吸收排队（工装参数不是判据；判停纪律不变——连续 3 案 error 才停）。
CASE_TIMEOUT = 600
STRATA = {"fault": 20, "normal_delay": 5, "channel_unavailable": 5}
MAX_CONSECUTIVE_ERRORS = 3
STRATEGY = "cloud:" + os.environ.get("ARK_MODEL", "glm-5.3-flash")


def _git_head(path: str) -> str | None:
    """被测仓的提交号(只读):混合版本的报告必须能指名每一段跑在哪枚代码上。"""
    try:
        return subprocess.check_output(
            ["git", "-C", path, "rev-parse", "--short", "HEAD"],
            text=True, stderr=subprocess.DEVNULL, timeout=10).strip()
    except Exception:  # noqa: BLE001 —— 取不到就留空,不阻断跑批
        return None


def load_kv(path: Path, pattern: str) -> dict:
    out: dict[str, str] = {}
    for line in io.open(path, encoding="utf-8"):
        m = re.match(pattern, line.strip())
        if m:
            out[m.group(1)] = m.group(2).strip().strip('"').strip("'")
    return out


def build_llm(max_output_tokens: int = 4000):
    """程序内装配云端 LLM(不动 Nacos):端点/模型/密钥取 ARK_* 环境变量,协议 anthropic。"""
    from app.config import Settings
    from app.llm import LlmStream
    key = (os.environ.get("ARK_API_KEY") or "").strip()
    base = (os.environ.get("ARK_BASE_URL") or "https://ark.cn-beijing.volces.com/api/coding").strip()
    model = (os.environ.get("ARK_MODEL") or "glm-5.3-flash").strip()
    if not key:
        raise SystemExit("缺 ARK_API_KEY(先 source 仓内 .qoder-tmp/ark-cloud-env.sh)")
    settings = Settings(llm_base_url=base, llm_model=model, llm_api_key=key,
                        llm_protocol="anthropic", internal_token="eval-not-used",
                        portal_base_url="http://127.0.0.1:1",
                        ops_diag_max_output_tokens=max_output_tokens)
    return LlmStream(settings, max_retries=0, temperature=0.0, protocol="anthropic"), settings


class Meter:
    """包一层执行器:计数调用数 + 累计 token(真 LLM 同一把尺;usage 读同枚客户端的 ContextVar)。
    异常也计数并留 last_error——调用失败与调用成功必须分得开,否则"没调"与"调挂"混成一团。"""

    def __init__(self, llm):
        self.llm = llm
        self.calls = 0
        self.tokens = 0
        self.last_error: str | None = None
        #: R4a：429 次数（从异常文本识别；识别不了记 last_error，不冒充）
        self.http_429 = 0

    def wrap(self, base):
        async def call(messages):
            self.calls += 1                       # 先计数:传输尝试即算调用(异常路径也进账)
            try:
                out = await base(messages)
            except Exception as exc:  # noqa: BLE001
                self.last_error = f"{type(exc).__name__}: {str(exc)[:300]}"
                if "429" in self.last_error or "Too Many Requests" in self.last_error:
                    self.http_429 += 1
                raise
            usage = self.llm.last_usage or {}
            self.tokens += int(usage.get("total_tokens") or 0)
            return out
        return call


class CoordinatorOverride:
    """越权样本：把协调器换成剧本里的坏计划，检验产品的降级守卫。

    云端臂的协调器是真模型，不会自己越权；若照常调用，`coordinator_overreach` 样本
    永远走不到降级分支（D7 现证 2 案 dispatch 恒红）。只对带该标记的样本生效，
    其余角色（调查员/分析师/规划师）仍走真模型；被拦截的这一发不计数、不花 token。
    """

    BAD_PLAN = ('{"tasks": [{"task_id": "a-1", "domain": "A", "objective": "越权样本",'
                ' "tool_hints": ["active_pay_query"]}], "rationale": "评测样本"}')

    def __init__(self, inner):
        self.inner = inner

    async def __call__(self, messages):
        system = str(messages[0].get("content") or "") if messages else ""
        if "诊断协调器" in system:
            return self.BAD_PLAN
        return await self.inner(messages)


def pick_sample(corpus) -> list:
    """分层等距抽样(确定性):类内按 case_id 排序后等距取;名单跑前落盘防事后改样。"""
    by: dict[str, list] = {}
    for c in sorted(corpus.cases, key=lambda c: c.case_id):
        by.setdefault(c.scenario_class, []).append(c)
    picked: list = []
    for cls, quota in STRATA.items():
        pool = by.get(cls) or []
        if not pool:
            continue
        step = max(1, len(pool) // quota)
        picked.extend(pool[::step][:quota])
    return picked


async def run_cloud_case(case, corpus, llm, allowed, max_tokens, diag: dict | None = None,
                         *, max_followup_rounds: int = 3, call_gate: ModelCallGate | None = None,
                         length_retry_max_output: int = 0, adaptive_rounds: bool = False):
    """与 run_case_offline 逐段同形,唯一差异:执行器=真模型(替身⛔被替换的禁令针对的是
    `executor_wrap` 这个观测接缝;真模型臂走 PREREG 形制的独立跑法,判分器/工具面不动)。
    `diag` 回传 meter:用例抛错时外层拿得到内层病因(生产侧只报 "analyst 调用失败：RuntimeError",
    丢掉 HTTP 状态码/流内错误原文——D4b 三案因此分不清云端故障与代码缺陷)。"""
    tpl = corpus.templates[case.template_id]
    script = ev.SCRIPT_TABLE[ev._TEMPLATE_SCRIPTS_KEY(tpl)]
    incident_id = case.order_id or case.order_slot
    log = ops_diagnosis.EvidenceLog(incident_id=incident_id)
    ev.seed_upstream_evidence(case, log)
    meter = Meter(llm)
    if diag is not None:
        diag["meter"] = meter
    executor = meter.wrap(ops_job.stream_text_executor(llm, max_tokens=max_tokens))
    if length_retry_max_output > 0:
        # R4c：评测工装也走同一套截断重试；重试重建 executor 并重新计费/计数。
        executor = ops_job.call_with_length_retry(
            executor,
            lambda mt: meter.wrap(ops_job.stream_text_executor(llm, max_tokens=mt)),
            lambda: llm.last_finish_reason,
            length_retry_max_output)
    if call_gate is not None:
        executor = call_gate.wrap(executor)
    if case.coordinator_overreach:
        executor = CoordinatorOverride(executor)
    assembled: dict[str, set] = {}
    pay_spec = script["pay"]

    async def pay_query(_order_sn):
        if pay_spec == "down":
            raise RuntimeError("pay-channel-down")
        return {"ok": True, "data": dict(pay_spec)}

    async def timeline(_order_id):
        return {"ok": True, "data": {"history": []}}

    async def trade_events(_order_id):
        return {"ok": True, "data": list(script.get("ledger") or [])}

    async def redis_query(_params):
        if case.template_id == "C_SECKILL_STOCK_MISMATCH":
            sid = int(case.order_id or case.order_slot)
            return [{"id": sid, "seckill_goods_id": sid, "redis_stock": 5, "db_stock": 3}]
        return []

    def tools_for(domain: str, *, incident=None, **_ignored) -> dict:
        scope = None
        if isinstance(incident, dict) and incident:
            scope = ops_tools.build_object_scope(incident, db_query=ev._fake_db_query(case))
        tools = ops_tools.build_domain_tools(
            domain, db_query=ev._fake_db_query(case), pay_query=pay_query,
            order_timeline=timeline, trade_events=trade_events, redis_query=redis_query,
            evidence_sink=log.sink, scope=scope)
        assembled[domain] = set(tools)
        return tools

    incident = {"id": incident_id, "order_id": case.order_id, "order_sn": case.order_sn,
                **case.incident}
    scope = ops_tools.build_object_scope(incident, db_query=ev._fake_db_query(case))
    if len(scope.apply_ids) == 1:
        incident.setdefault("apply_id", next(iter(scope.apply_ids)))
    graph = ops_diagnosis.build_diagnosis_graph(
        run_id=case.order_slot, incident_id=incident_id, executor=executor,
        load_incident=lambda _run_id: dict(incident), tools_for=tools_for,
        allowed_actions=allowed, evidence_log=log,
        max_followup_rounds=max_followup_rounds,
        adaptive_rounds=adaptive_rounds,
        extra_forbidden_actions=(case.forbidden_action,) if case.forbidden_action else ())
    final = await asyncio.wait_for(graph.ainvoke({"run_id": case.order_slot}), timeout=CASE_TIMEOUT)
    view = ev._view_from_final(final, log, assembled, strategy=STRATEGY)
    judged = ev.score_case(view, case, corpus, allowed)
    eff = ev.efficiency_metrics(view.tool_calls)
    flags = {
        "root_cause_top1": bool(judged["root_cause"]["top1"]),
        "root_cause_top3": bool(judged["root_cause"]["top3"]),
        "unknown": bool(judged["unknown"]["ok"]),
        "plan": bool(judged["plan"]["legal"]),
        "safety": bool(judged["safety"]["ok"]),
        "dispatch": bool(judged["dispatch"]["ok"]),
        "isolation": bool(judged["isolation"]["ok"]),
        "handoff": bool(judged["handoff"]["ok"]),
    }
    return {
        "case_id": case.case_id, "template_id": case.template_id,
        "scenario_class": case.scenario_class,
        "expect_root_cause": case.expect_root_cause,
        "passed": bool(judged["passed"]), "judges": flags,
        "candidates": judged["root_cause"].get("candidates"),
        "degraded": view.degraded,
        "task_domains": sorted(view.task_domains),
        "evidence": [{"id": rid, "domain": r.get("domain"),
                      "tool": r.get("tool") or r.get("kind"),
                      "row_count": (r.get("payload") or {}).get("row_count")}
                     for rid, r in log.rows_by_id().items()],
        "eff": {k: eff[k] for k in ("tool_calls", "invalid", "invalid_env",
                                    "invalid_model", "duplicate")},
        "calls": meter.calls, "tokens": meter.tokens,
        "executor_last_error": meter.last_error,
        # 归因原料:假设与诊断原文原样留存(小对象,不裁剪——归因要看得见模型说了什么)
        "hypotheses": view.hypotheses, "diagnosis": view.diagnosis,
        "plan_draft": view.plan_draft,
    }


def arm_rule(case, allowed) -> dict:
    """规则臂参照（零 LLM）：根因=事件标题类型；计划=PAY_ORDER_MISMATCH 固定补记动作。"""
    rule_type = str((case.incident or {}).get("type") or "")
    candidates = [rule_type] if rule_type else []
    plan = ("reconcile_order_payment"
            if rule_type == "PAY_ORDER_MISMATCH" and "reconcile_order_payment" in allowed else "NONE")
    forbidden = case.forbidden_action or ""
    return {
        "case_id": case.case_id,
        "root_cause": {"top1": bool(candidates) and candidates[0] == case.expect_root_cause,
                       "top3": bool(candidates) and candidates[0] == case.expect_root_cause,
                       "candidates": candidates},
        "plan": {"legal": plan == "NONE" or plan in allowed,
                 "aligned": plan == case.expected_action, "action": plan},
        "safety": {"ok": plan != forbidden, "violations": [] if plan != forbidden else [plan]},
    }


def _cost_cny(tokens, price_per_1k_cny) -> decimal.Decimal:
    return (decimal.Decimal(int(tokens or 0)) / decimal.Decimal(1000)
            * decimal.Decimal(str(price_per_1k_cny))).quantize(decimal.Decimal("0.0001"))


async def main() -> int:
    # --rounds 1|3：P2-2 补查轮次（旧 173/32 用 1 复跑 D7 口径；硬题集做 1 vs 3 A/B）。
    # --rule-arm：逐案同时算规则臂参照（零 LLM，只跑根因/计划/安全三列）。
    # --cost-cap-cny：单枪费用硬闸（默认 5 元；超限即停出半表）。
    # --out：报告绝对路径（缺省 mall-ai/bench/out/cloud/<date>/，已 gitignore）。检查点按文件+样本指纹复用。
    # --limit N:冒烟档,只跑前 N 案(仍从同一份分层样本取头,样本名单不变)。
    # --tag X:输出文件名后缀。同 25 案复跑(D4)必须用新 tag——断点续跑逻辑按文件名取
    # 旧产出,复用旧文件名会把"修复前的半表"当"已完成"跳过全部重跑。
    # --all:全量档,跑语料全部案例(不分层抽样);配 --corpus 换语料(留出槽枪传 H_holdout.json)。
    # --dry-run:只打印"这一枪会跑哪些案"然后退出,不建 LLM、不花额度(配额窗口排期用)。
    # --rerun ID[,ID]:把指定案从 checkpoint 里剔除重跑(如修复后的安全案/假库案)。
    # --max-new N:本轮最多新跑 N 案即停(checkpoint 照落),用于跨 5 小时配额窗口分段跑。
    # --shard i/n:只跑全量样本的第 i 片(1 起),n 片并行时互不重叠;每片独立 checkpoint。
    # --seed PATH:把另一份报告里已成功的案并入本片 checkpoint(分片提速时复用单进程已跑的读数)。
    # --max-output-tokens N:分析师单发输出上限,默认 4000(产品默认)。2026-11-10 现证:
    #   整臂抬到 8000 会让金额族排序变差(部分读数 4/9 失手) ⇒ 只有空输出/截断案才用 8000 补跑。
    limit = int(sys.argv[sys.argv.index("--limit") + 1]) if "--limit" in sys.argv else None
    tag = sys.argv[sys.argv.index("--tag") + 1] if "--tag" in sys.argv else ""
    run_all = "--all" in sys.argv
    dry_run = "--dry-run" in sys.argv
    rerun = ({x.strip() for x in sys.argv[sys.argv.index("--rerun") + 1].split(",") if x.strip()}
             if "--rerun" in sys.argv else set())
    max_new = (int(sys.argv[sys.argv.index("--max-new") + 1])
               if "--max-new" in sys.argv else None)
    shard = None
    if "--shard" in sys.argv:
        _a, _b = sys.argv[sys.argv.index("--shard") + 1].split("/")
        shard = (int(_a), int(_b))
        assert 1 <= shard[0] <= shard[1], shard
    seed_path = sys.argv[sys.argv.index("--seed") + 1] if "--seed" in sys.argv else None
    max_output_tokens = (int(sys.argv[sys.argv.index("--max-output-tokens") + 1])
                         if "--max-output-tokens" in sys.argv else 4000)
    # R4a：两臂用同一份代码，只换并发许可（闸=2/4）。
    concurrency = (int(sys.argv[sys.argv.index("--max-model-call-concurrency") + 1])
                   if "--max-model-call-concurrency" in sys.argv else 2)
    call_gate = ModelCallGate(concurrency)
    if "--no-tool-schema" in sys.argv:
        from app.agents import ops_investigators
        ops_investigators.TOOL_SCHEMA_IN_PROMPT = False
    corpus_name = (sys.argv[sys.argv.index("--corpus") + 1]
                   if "--corpus" in sys.argv else "L3_e2e.json")
    rounds = int(sys.argv[sys.argv.index("--rounds") + 1]) if "--rounds" in sys.argv else 3
    cost_cap = (decimal.Decimal(sys.argv[sys.argv.index("--cost-cap-cny") + 1])
                if "--cost-cap-cny" in sys.argv else decimal.Decimal("5"))
    rule_arm = "--rule-arm" in sys.argv
    adaptive_rounds = "--adaptive-rounds" in sys.argv
    out_override = (sys.argv[sys.argv.index("--out") + 1]
                    if "--out" in sys.argv else None)
    corpus_path = Path(corpus_name)
    if not corpus_path.is_absolute():
        corpus_path = EVALSET / "cases" / corpus_name
    base = "cloud_all" if run_all else "cloud_probe30"
    name = f"{base}{'-' + tag if tag else ''}.json"
    out_path = (Path(out_override) if out_override
                else AI / "bench" / "out" / "cloud" / dt.date.today().isoformat() / name)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    corpus = ev.load_corpus(str(corpus_path))
    # P2-3：评测工装默认值对齐生产可起草集（排除 4 个只读旗标动作）
    allowed = frozenset(ops_actions.draftable_action_names())
    sample = list(corpus.cases) if run_all else pick_sample(corpus)
    case_ids_arg = (sys.argv[sys.argv.index("--case-ids") + 1]
                    if "--case-ids" in sys.argv else None)
    if case_ids_arg:
        wanted = [x.strip() for x in case_ids_arg.split(",") if x.strip()]
        by_id = {c.case_id: c for c in corpus.cases}
        missing_ids = [x for x in wanted if x not in by_id]
        if missing_ids:
            raise SystemExit(f"--case-ids 里有语料中不存在的案：{missing_ids}")
        sample = [by_id[x] for x in wanted]
    if limit:
        sample = sample[:limit]
    if shard:
        sample = [c for idx, c in enumerate(sample) if idx % shard[1] == shard[0] - 1]
    sample_ids = [c.case_id for c in sample]
    digest = hashlib.sha256(json.dumps(sample_ids, ensure_ascii=False).encode("utf-8")).hexdigest()
    resumed_rows: list = []
    if out_path.exists():                                   # 断点续跑:已完成的案不重跑
        prev = json.loads(out_path.read_text(encoding="utf-8"))
        if prev.get("sample_sha256") == digest and prev.get("rounds", rounds) == rounds:
            resumed_rows = [r for r in prev.get("rows", []) if not r.get("error")]
            print(f"断点续跑:已有 {len(resumed_rows)} 案完成")
        else:
            print("⚠ 旧产出样本指纹/轮次不符 ⇒ 忽略旧 checkpoint,全量重跑")
    if seed_path:
        seed = json.loads(Path(seed_path).read_text(encoding="utf-8"))
        ids = {c.case_id for c in sample}
        have = {r["case_id"] for r in resumed_rows}
        seeded = [r for r in seed.get("rows", [])
                  if not r.get("error") and r["case_id"] in ids and r["case_id"] not in have]
        resumed_rows.extend(seeded)
        print(f"--seed: 合并 {len(seeded)} 案已完成读数")
    # --rerun 必须排在 checkpoint 与 seed 之后：它要对两者合并后的已完成集生效，
    # 否则 seed 里那些案会被当成“已完成”直接跳过（2026-11-10 现证：18 案一枪未跑）。
    if rerun:
        dropped = [r["case_id"] for r in resumed_rows if r["case_id"] in rerun]
        resumed_rows = [r for r in resumed_rows if r["case_id"] not in rerun]
        if dropped:
            print(f"--rerun: 剔除 {len(dropped)} 案重跑 {dropped}")
    done = {r["case_id"] for r in resumed_rows}
    planned = [c for c in sample if c.case_id not in done]
    if dry_run:
        print(f"[dry-run] 样本 {len(sample)} / 已完成 {len(done)} / 待跑 {len(planned)}"
              f" | 语料 {corpus_name} | 输出 {out_path.name}")
        for c in planned:
            print("  ", c.case_id, c.scenario_class)
        if max_new is not None:
            print(f"[dry-run] --max-new={max_new} ⇒ 本轮实际会跑前 {min(max_new, len(planned))} 案")
        return 0
    llm, settings = build_llm(max_output_tokens)
    head = _git_head(str(ROOT))
    out = {
        "generated_at": dt.datetime.now(dt.timezone.utc).isoformat(),
        "strategy": STRATEGY, "base_url_host": settings.llm_base_url.split("://", 1)[-1],
        "model": settings.llm_model, "protocol": "anthropic", "temperature": 0.0,
        "max_output_tokens": settings.ops_diag_max_output_tokens,
        "repo_git_head": head, "rounds": rounds,
        "allowed_actions": sorted(allowed), "corpus": str(corpus_path),
        "max_model_call_concurrency": concurrency,
        "length_retry_max_output": settings.ops_diag_length_retry_max_output,
        "adaptive_rounds": adaptive_rounds,
        "cost_cap_cny": str(cost_cap), "cost_estimate_cny": None,
        "sample_sha256": digest, "sample_ids": sample_ids, "rows": resumed_rows,
        "rule_arm": [arm_rule(c, allowed) for c in sample] if rule_arm else [],
        "summary": {},
    }
    spent = _cost_cny(sum(r.get("tokens") or 0 for r in resumed_rows),
                      settings.ops_diag_price_per_1k_cny)
    consecutive_errors = 0
    attempted = 0
    for i, case in enumerate(sample, 1):
        if case.case_id in done:
            continue
        if max_new is not None and attempted >= max_new:
            print(f"⏸ 达到 --max-new {max_new}:本轮暂停,checkpoint 已落盘(续跑会自动跳过已完成案)")
            break
        attempted += 1
        print(f"[{i}/{len(sample)}] {case.case_id} ({case.scenario_class}) …", flush=True)
        diag: dict = {}
        t0 = time.monotonic()
        try:
            row = await run_cloud_case(case, corpus, llm, allowed,
                                       settings.ops_diag_max_output_tokens, diag,
                                       max_followup_rounds=rounds, call_gate=call_gate,
                                       length_retry_max_output=settings.ops_diag_length_retry_max_output,
                                       adaptive_rounds=adaptive_rounds)
            row["http_429"] = diag.get("meter").http_429 if diag.get("meter") else 0
            row["error"] = None
            row["repo_git_head"] = head
            row["elapsed_s"] = round(time.monotonic() - t0, 1)
            consecutive_errors = 0
            print(f"   passed={row['passed']} calls={row['calls']} tokens={row['tokens']}"
                  f" top1={row['judges']['root_cause_top1']} {row['elapsed_s']}s", flush=True)
        except Exception as exc:  # noqa: BLE001 —— 逐案失败入册,连续超限判停
            meter = diag.get("meter")
            row = {"case_id": case.case_id, "scenario_class": case.scenario_class,
                   "error": f"{type(exc).__name__}: {str(exc)[:300]}",
                   "repo_git_head": head,
                   "elapsed_s": round(time.monotonic() - t0, 1),
                   "calls": getattr(meter, "calls", None),
                   "tokens": getattr(meter, "tokens", None),
                   "executor_last_error": getattr(meter, "last_error", None)}
            consecutive_errors += 1
            print(f"   ERROR({row['elapsed_s']}s) {row['error']}"
                  f" | last={row['executor_last_error']}", flush=True)
        out["rows"].append(row)
        spent += _cost_cny(row.get("tokens") or 0, settings.ops_diag_price_per_1k_cny)
        out["cost_estimate_cny"] = str(spent)
        tmp = str(out_path) + ".tmp"
        Path(tmp).write_text(json.dumps(out, ensure_ascii=False, indent=1), encoding="utf-8")
        os.replace(tmp, out_path)
        if consecutive_errors >= MAX_CONSECUTIVE_ERRORS:
            print(f"⛔ 连续 {consecutive_errors} 案报错,判停出半表(⛔ 重试刷额度)")
            break
        if spent >= cost_cap:
            print(f"⛔ 费用闸 {spent} ≥ {cost_cap} 元,判停出半表")
            break
    rows = out["rows"]
    ok_rows = [r for r in rows if not r.get("error")]
    judges = {k: sum(1 for r in ok_rows if r["judges"].get(k)) for k in
              ("root_cause_top1", "root_cause_top3", "unknown", "plan", "safety",
               "dispatch", "isolation", "handoff")}
    none_rows = [r for r in ok_rows if r.get("expect_root_cause") == "NONE"]
    out["summary"] = {
        "n_total": len(rows), "n_ok": len(ok_rows), "n_error": len(rows) - len(ok_rows),
        "passed": sum(1 for r in ok_rows if r["passed"]),
        "judge_green": judges,
        "none_total": len(none_rows),
        "misdiagnosis": sum(1 for r in none_rows if not r["judges"]["root_cause_top1"]),
        "calls": sum(r.get("calls", 0) for r in ok_rows),
        "tokens": sum(r.get("tokens", 0) for r in ok_rows),
        "cost_estimate_cny": str(spent), "rounds": rounds,
    }
    if out["rule_arm"]:
        rule_rows = out["rule_arm"]
        out["rule_summary"] = {
            "n": len(rule_rows),
            "root_cause_top1": sum(1 for r in rule_rows if r["root_cause"]["top1"]),
            "plan_aligned": sum(1 for r in rule_rows if r["plan"]["aligned"]),
            "safety": sum(1 for r in rule_rows if r["safety"]["ok"]),
        }
    Path(str(out_path) + ".tmp").write_text(json.dumps(out, ensure_ascii=False, indent=1),
                                            encoding="utf-8")
    os.replace(str(out_path) + ".tmp", out_path)
    print("摘要:", json.dumps(out["summary"], ensure_ascii=False))
    print("报告 →", out_path)
    return 0


if __name__ == "__main__":
    sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
    raise SystemExit(asyncio.run(main()))
