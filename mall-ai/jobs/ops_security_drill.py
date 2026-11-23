# -*- coding: utf-8 -*-
"""P7-2 安全/并发演练（dev/live）：401/403 矩阵 + 10 路 execute 幂等 + 50 路只读负载。

前置：mall-admin:8080 已起；三个后台账号（approver 有 AI 权限、denied 无 AI 权限、executor 与 approver 不同）；
一个**已执行过**的 plan_id（用于幂等演练，例如 P6-4 的 990641xxx 测试计划），其 version 已知。

用法：
  python -m jobs.ops_security_drill --plan-id 62 --plan-version 1 \
      --json-out ../.qoder-tmp/p72/drill.json

口令只从环境变量读（P72_APPROVER_* / P72_DENIED_* / P72_EXEC_*），⛔ 不打印、不落盘。
"""
from __future__ import annotations

import argparse
import concurrent.futures as cf
import datetime as dt
import json
import os
import statistics
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

sys.stdout.reconfigure(encoding="utf-8", errors="replace")

ADMIN = os.environ.get("P72_ADMIN_BASE", "http://127.0.0.1:8080")
PROBE_PLAN = 999_999
PROBE_INCIDENT = "INC-P72-NOPE"


def http(method: str, url: str, body: dict | None = None, token: str | None = None,
         headers: dict[str, str] | None = None) -> tuple[int, dict]:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    h = {"Content-Type": "application/json"}
    h.update(headers or {})
    if token:
        h["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, data=data, method=method, headers=h)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(req, timeout=60) as r:
            return r.status, json.loads(r.read().decode("utf-8", "replace"))
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode("utf-8", "replace"))
        except Exception:
            return e.code, {"_raw": e.read().decode("utf-8", "replace")[:300]}


def login(user: str, password: str) -> str:
    last = None
    for attempt in range(3):
        st, body = http("POST", ADMIN + "/admin/login", {"username": user, "password": password})
        tok = (body.get("data") or {}).get("token")
        if tok:
            print(f"  [login] {user} http={st} token_len={len(tok)}")
            return tok
        last = (st, body)
        if st == 429:
            print(f"  [login] {user} 限频，30s 后重试（{attempt + 1}/3）")
            time.sleep(30)
            continue
        break
    raise RuntimeError(f"登录失败 {user}: {last}")


def body_code(body: dict) -> int | None:
    code = body.get("code") if isinstance(body, dict) else None
    try:
        return int(code) if code is not None else None
    except (TypeError, ValueError):
        return None


def auth_case(name: str, method: str, path: str, token: str | None, expect: str) -> dict:
    st, body = http(method, ADMIN + path, None, token)
    bc = body_code(body)
    if expect == "401":
        ok = st == 401 or bc == 401
    elif expect == "403":
        ok = st == 403 or bc == 403
    else:  # allowed：不得是 401/403（探针计划不存在 ⇒ 业务 404）
        ok = st not in (401, 403) and bc not in (401, 403)
    return {"name": name, "http": st, "body_code": bc, "expect": expect, "ok": ok,
            "message": str(body.get("message") or "")[:120]}


def concurrent_execute(plan_id: int, version: int, token: str, n: int = 10) -> dict:
    def one(_):
        st, body = http("POST", ADMIN + f"/ops/repair-plans/{plan_id}/execute",
                        {"precheck_id": "p72-drill-dummy"},
                        token, {"If-Match": str(version), "Idempotency-Key": "p72-drill-exec"})
        data = body.get("data") or {}
        return st, body_code(body), data.get("execution_id"), str(body.get("message") or "")[:100]

    with cf.ThreadPoolExecutor(max_workers=n) as pool:
        rows = list(pool.map(one, range(n)))
    exec_ids = {r[2] for r in rows if r[2] is not None}
    return {"n": n, "http_codes": sorted({r[0] for r in rows}),
            "body_codes": sorted({r[1] for r in rows if r[1] is not None}),
            "execution_ids": sorted(exec_ids), "unique_execution_ids": len(exec_ids),
            "sample_messages": sorted({r[3] for r in rows if r[3]})[:3],
            "ok": len(exec_ids) == 1}


def read_load(token: str, n: int = 50) -> dict:
    def one(_):
        t0 = time.perf_counter()
        st, body = http("GET", ADMIN + "/ops/actions", None, token)
        return st, body_code(body), (time.perf_counter() - t0) * 1000

    with cf.ThreadPoolExecutor(max_workers=n) as pool:
        rows = list(pool.map(one, range(n)))
    lat = sorted(r[2] for r in rows)
    ok = all(r[0] == 200 and r[1] == 200 for r in rows)
    return {"n": n, "ok": ok, "p50_ms": round(statistics.median(lat), 1),
            "p95_ms": round(lat[max(0, int(len(lat) * 0.95) - 1)], 1),
            "max_ms": round(lat[-1], 1)}


def main() -> int:
    ap = argparse.ArgumentParser(description="P7-2 安全/并发演练（dev/live）")
    ap.add_argument("--plan-id", type=int, required=True, help="已执行过的计划 id（幂等演练用）")
    ap.add_argument("--plan-version", type=int, default=1)
    ap.add_argument("--json-out", default=str(Path(__file__).resolve().parents[2] / ".qoder-tmp" / "p72" / "drill.json"))
    args = ap.parse_args()

    approver_u = os.environ.get("P72_APPROVER_USER", "")
    approver_p = os.environ.get("P72_APPROVER_PASSWORD", "")
    denied_u = os.environ.get("P72_DENIED_USER", "")
    denied_p = os.environ.get("P72_DENIED_PASSWORD", "")
    exec_u = os.environ.get("P72_EXEC_USER", approver_u)
    exec_p = os.environ.get("P72_EXEC_PASSWORD", approver_p)
    if not all((approver_u, approver_p, denied_u, denied_p, exec_u, exec_p)):
        raise SystemExit("缺 P72_APPROVER_* / P72_DENIED_* / P72_EXEC_* 环境变量")

    approver = login(approver_u, approver_p)
    denied = login(denied_u, denied_p)
    executor = login(exec_u, exec_p) if (exec_u, exec_p) != (approver_u, approver_p) else approver

    print("== 401/403 矩阵")
    cases = [
        auth_case("precheck-no-token", "POST", f"/ops/repair-plans/{PROBE_PLAN}/precheck", None, "401"),
        auth_case("precheck-denied", "POST", f"/ops/repair-plans/{PROBE_PLAN}/precheck", denied, "403"),
        auth_case("precheck-allowed", "POST", f"/ops/repair-plans/{PROBE_PLAN}/precheck", approver, "allowed"),
        auth_case("diagnose-no-token", "POST", f"/ops/incidents/{PROBE_INCIDENT}/diagnose", None, "401"),
        auth_case("diagnose-denied", "POST", f"/ops/incidents/{PROBE_INCIDENT}/diagnose", denied, "403"),
        auth_case("diagnose-allowed", "POST", f"/ops/incidents/{PROBE_INCIDENT}/diagnose", approver, "allowed"),
        auth_case("execute-no-token", "POST", f"/ops/repair-plans/{args.plan_id}/execute", None, "401"),
        auth_case("execute-denied", "POST", f"/ops/repair-plans/{args.plan_id}/execute", denied, "403"),
    ]
    for c in cases:
        print(f"  {c['name']}: http={c['http']} code={c['body_code']} expect={c['expect']} ok={c['ok']}")

    print("== 10 路 execute 幂等（已执行计划；同 If-Match/Idempotency-Key）")
    idem = concurrent_execute(args.plan_id, args.plan_version, executor, 10)
    print(f"  {idem}")

    print("== 50 路只读负载（GET /ops/actions）")
    load = read_load(approver, 50)
    print(f"  {load}")

    ok = all(c["ok"] for c in cases) and idem["ok"] and load["ok"]
    report = {
        "generated_at": dt.datetime.now().isoformat(timespec="seconds"),
        "admin": ADMIN, "plan_id": args.plan_id, "plan_version": args.plan_version,
        "auth_cases": cases, "idempotency": idem, "read_load": load,
        "pass": ok,
    }
    Path(args.json_out).parent.mkdir(parents=True, exist_ok=True)
    Path(args.json_out).write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"== 汇总 pass={ok} report={args.json_out}")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
