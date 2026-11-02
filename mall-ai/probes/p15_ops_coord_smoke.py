"""p15 — MallOps 协调器夜间冒烟的**单发真调用**（2026-11-01 批⑦ 的活体读数把手）。

闸：总量 1 发 / `max_tokens=320` / 发完即判退出（不存在第二发路径）；**只读**：不连 ops 库。
判据 = `jobs/nightly_eval.check_ops_coordinator` 同一缝（可解析 TaskPlan + 分派校验不降级 +
派齐 expectDomains）——夜间冒烟与探针共用同一判据，读数可直接互相对账。
记账走 `collect_and_record`（capability=ops_coordinator，进成本账可查）。

前置（手动档，用完停净）：`docker compose -f document/docker/docker-compose-commerce-mind.yml up -d nacos`
用法：`source .qoder-tmp/b236/ai-env.sh && PYTHONPATH=. .venv/Scripts/python.exe probes/p15_ops_coord_smoke.py [case_id]`（`PYTHONPATH=.` 必需：脚本目录在 `probes/`，否则 `import app` 失败）
"""
from __future__ import annotations

import asyncio
import sys

MAX_TOKENS = 320


async def main() -> int:
    from app.agents.ops_diagnosis import COORDINATOR_SYSTEM, _llm_messages
    from app.config import load_settings
    from app.llm import LlmStream
    from jobs.nightly_eval import check_ops_coordinator, collect_and_record, load_structured_cases

    cases = [c for c in load_structured_cases("evals/nightly_structured.json")
             if c.capability == "ops_coordinator"]
    if not cases:
        print("语料里没有 ops_coordinator 案（evals/nightly_structured.json）")
        return 3
    want = sys.argv[1] if len(sys.argv) > 1 else None
    case = next((c for c in cases if c.id == want), cases[0])

    settings = load_settings()
    print(f"base_url 已配置={bool(settings.llm_base_url)} model={settings.llm_model} "
          f"apiKeyLength={len(settings.llm_api_key or '')}（值不打印）")
    llm = LlmStream(settings)
    text = await collect_and_record(
        llm, _llm_messages(COORDINATOR_SYSTEM, case.prompt), MAX_TOKENS, "ops_coordinator")
    ok, why = check_ops_coordinator(case, text)
    print(f"case={case.id} ok={ok} detail={why}")
    print(f"reply[:200]: {text[:200]}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
