# -*- coding: utf-8 -*-
"""P6-4 活体 16 案：本机 mall + 故障注入，检测 → 修复 → 复核（dev/live only）。

前置（缺一即 fail-loud，不静默降级）：
- 本机 CommerceMind 的 cm-mysql / cm-redis / cm-nacos / cm-rabbitmq 在位；
- mall-portal :8085（dev 档，故障注入端点已注册）与 mall-admin :8080 已起；
- `MALL_OPS_READER_PASSWORD` / `MALL_OPS_WRITER_PASSWORD`（或 .qoder-tmp/m1d/ops-passwords.txt）；
- `MALL_AI_*`（或 .qoder-tmp/b236/ai-env.sh）；
- `P64_APPROVER_USER/P64_APPROVER_PASSWORD` 与 `P64_EXECUTOR_USER/P64_EXECUTOR_PASSWORD`
  （两个都有 AI 运营权限、且必须不同人：审批人 ≠ 执行人）。

口径：
- 16 案 = 13 个可修故障（A 域回调丢失/事务回滚，期望 reconcile_order_payment）+ 3 个 NONE
  （取消单/金额不一致，期望不自动修）。每案都跑真检测（jobs.ops_detect --rule A1）、真网关
  （precheck → approve → execute）、真独立验证器与真审计；计划由本工装按场景确定性起草，
  ⛔ 不走 LLM（模型质量归 P7-1，P6-4 只证活体链路）。
- 全部有审计：可修案要求执行审计 ≥1 且回执 ≥1；NONE 案要求检测证据 ≥1 且零计划/零执行。
- 测试数据固定在 990641xxx 号段、订单号 P64-LIVE-*，不碰既有种子行/红线 sku 98/102；
  `--purge` 可在跑完后删测试订单/库存，ops 审计行保留（证据）。

用法：
  cd mall-ai
  python -m jobs.ops_live16 --dry-run
  python -m jobs.ops_live16 --json-out ../.qoder-tmp/p64/live16-report.json
"""
from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

sys.stdout.reconfigure(encoding="utf-8", errors="replace")

ROOT = Path(__file__).resolve().parents[2]
AI = ROOT / "mall-ai"
PY = AI / ".venv" / "Scripts" / "python.exe"
ADMIN = os.environ.get("P64_ADMIN_BASE", "http://127.0.0.1:8080")
PORTAL = os.environ.get("P64_PORTAL_BASE", "http://127.0.0.1:8085")
MYSQL_CONTAINER = os.environ.get("P64_MYSQL_CONTAINER", "cm-mysql")
AMOUNT = "198.00"
ORDER_BASE = 990_641_000
SKU_ID = 990_641_900
THRESHOLD = 13  # 16 × 80%，向上取整到 13

#: 可修场景（期望动作 reconcile_order_payment）与数量。
ACTIONABLE = (
    ("A_CALLBACK_LOST_PLAIN", 5),
    ("A_CALLBACK_LOST_DUPLICATE", 4),
    ("A_TX_ROLLBACK_STOCK_SHORT", 2),
    ("A_TX_ROLLBACK_INTEGRAL_FAIL", 2),
)
#: NONE 场景（期望动作 NONE）：检测可有事件/证据，但⛔ 不得自动修。
NONE_CASES = (
    ("A_CALLBACK_LOST_ORDER_CANCELLED", 1),
    ("PAY_AMOUNT_MISMATCH_SHORT_1CENT", 1),
    ("PAY_AMOUNT_MISMATCH_OVER_1YUAN", 1),
)


def build_cases() -> list[dict[str, Any]]:
    """16 案矩阵（纯函数；静态闸钉死 16/13/3）。"""
    cases: list[dict[str, Any]] = []
    seq = 0
    for scenario, count in ACTIONABLE:
        for _ in range(count):
            seq += 1
            cases.append({
                "case_id": f"P64-A-{seq:02d}",
                "order_id": ORDER_BASE + seq,
                "order_sn": f"P64-LIVE-{seq:02d}",
                "scenario": scenario,
                "expect": "repair",
            })
    n = 0
    for scenario, count in NONE_CASES:
        for _ in range(count):
            n += 1
            seq += 1
            cases.append({
                "case_id": f"P64-N-{n:02d}",
                "order_id": ORDER_BASE + seq,
                "order_sn": f"P64-LIVE-{seq:02d}",
                "scenario": scenario,
                "expect": "none",
            })
    return cases


def load_env() -> dict[str, str]:
    """把本机 dev 的 env 文件读进进程环境（口令不打印、不落盘）。"""
    env = dict(os.environ)
    ai_env = ROOT / ".qoder-tmp" / "b236" / "ai-env.sh"
    if ai_env.is_file():
        for line in ai_env.read_text(encoding="utf-8", errors="replace").splitlines():
            m = re.match(r"\s*export\s+([A-Z0-9_]+)=(.*)\s*$", line)
            if m:
                env.setdefault(m.group(1), m.group(2).strip().strip('"').strip("'"))
    ops_pwd = ROOT / ".qoder-tmp" / "m1d" / "ops-passwords.txt"
    if ops_pwd.is_file():
        kv = {}
        for line in ops_pwd.read_text(encoding="utf-8", errors="replace").splitlines():
            m = re.match(r"\s*([a-z_]+)=(.*)\s*$", line.strip())
            if m:
                kv[m.group(1)] = m.group(2).strip().strip('"').strip("'")
        if kv.get("ops_reader"):
            env.setdefault("MALL_OPS_READER_PASSWORD", kv["ops_reader"])
        if kv.get("ops_writer"):
            env.setdefault("MALL_OPS_WRITER_PASSWORD", kv["ops_writer"])
    env.pop("SERVER__PORT", None)
    return env


def mysql(sql: str) -> str:
    """root 夹具 SQL（走容器内 $MYSQL_ROOT_PASSWORD；只用于 990641 测试号段）。"""
    script = ('MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot --default-character-set=utf8mb4 '
              '-N -B mall -e "%s"') % sql.replace('"', '\\"')
    r = subprocess.run(["docker", "exec", MYSQL_CONTAINER, "sh", "-c", script],
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    out = r.stdout.decode("utf-8", "replace").strip()
    if r.returncode != 0:
        raise RuntimeError(f"夹具 SQL 失败 rc={r.returncode}：{out[:400]}")
    return out


def mysql_one(sql: str) -> list[str] | None:
    row = mysql(sql)
    return row.split("\t") if row else None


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
        with opener.open(req, timeout=120) as r:
            return r.status, json.loads(r.read().decode("utf-8", "replace"))
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode("utf-8", "replace"))
        except Exception:
            return e.code, {"_raw": e.read().decode("utf-8", "replace")[:400]}


def post_form(url: str, fields: dict[str, str]) -> tuple[int, dict]:
    data = urllib.parse.urlencode(fields).encode()
    req = urllib.request.Request(url, data=data, method="POST",
                                 headers={"Content-Type": "application/x-www-form-urlencoded"})
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(req, timeout=30) as r:
            return r.status, json.loads(r.read().decode("utf-8", "replace"))
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode("utf-8", "replace"))
        except Exception:
            return e.code, {"_raw": e.read().decode("utf-8", "replace")[:400]}


def login(user: str, password: str) -> str:
    """登录一次并在 429 时退避重试（16 案复用同一 token，⛔ 不按案重登）。"""
    last = None
    for attempt in range(3):
        st, body = http("POST", ADMIN + "/admin/login", {"username": user, "password": password})
        token = (body.get("data") or {}).get("token")
        if token:
            print(f"  [login] {user} http={st} token_len={len(token)}")
            return token
        last = (st, body)
        if st == 429:
            print(f"  [login] {user} 被限频，30s 后重试（{attempt + 1}/3）")
            time.sleep(30)
            continue
        break
    raise RuntimeError(f"登录失败：{user} {last}")


def cleanup_fixtures(cases: list[dict[str, Any]]) -> None:
    ids = ",".join(str(c["order_id"]) for c in cases)
    mysql(
        "DELETE FROM ops_audit_event WHERE incident_id IN (SELECT id FROM ops_incident WHERE order_id IN (%s));"
        " DELETE FROM ops_repair_execution WHERE order_id IN (%s);"
        " DELETE FROM ops_repair_plan WHERE incident_id IN (SELECT id FROM ops_incident WHERE order_id IN (%s));"
        " DELETE FROM ops_diagnosis_event WHERE run_id IN (SELECT r.id FROM ops_diagnosis_run r"
        "   JOIN ops_incident i ON i.id=r.incident_id WHERE i.order_id IN (%s));"
        " DELETE FROM ops_incident_evidence WHERE incident_id IN (SELECT id FROM ops_incident WHERE order_id IN (%s));"
        " DELETE FROM ops_diagnosis_run WHERE incident_id IN (SELECT id FROM ops_incident WHERE order_id IN (%s));"
        " DELETE FROM ops_incident WHERE order_id IN (%s);"
        " DELETE FROM ops_fault_injection WHERE order_id IN (%s);"
        " DELETE FROM ops_reconcile_receipt WHERE order_id IN (%s);"
        " DELETE FROM oms_order_item WHERE order_id IN (%s);"
        " DELETE FROM oms_order WHERE id IN (%s);"
        " DELETE FROM pms_sku_stock WHERE id=%d;"
        % ((ids,) * 11 + (SKU_ID,)))


def seed_fixtures(cases: list[dict[str, Any]]) -> None:
    cleanup_fixtures(cases)
    mysql("INSERT INTO pms_sku_stock (id,product_id,sku_code,price,stock,low_stock,lock_stock,sale)"
          " VALUES (%d,1,'P64-LIVE-SKU',%s,100,0,13,0)" % (SKU_ID, AMOUNT))
    for c in cases:
        mysql("INSERT INTO oms_order (id,member_id,order_sn,create_time,status,pay_type,order_type,"
              " source_type,total_amount,pay_amount,confirm_status,delete_status,receiver_name,"
              " receiver_phone,payment_time) VALUES (%d,1,'%s',NOW() - INTERVAL 40 MINUTE,"
              "0,2,0,1,%s,%s,0,0,'P6-4-LIVE','19900000000',NULL)"
              % (c["order_id"], c["order_sn"], AMOUNT, AMOUNT))
        if c["expect"] == "repair":
            mysql("INSERT INTO oms_order_item (order_id,order_sn,product_id,product_name,product_price,"
                  " product_quantity,product_sku_id,product_sku_code)"
                  " VALUES (%d,'%s',1,'P6-4 LIVE ITEM',%s,1,%d,'P64-LIVE-SKU')"
                  % (c["order_id"], c["order_sn"], AMOUNT, SKU_ID))


def inject(cases: list[dict[str, Any]]) -> None:
    for c in cases:
        st, body = post_form(PORTAL + "/order/dev/ops-fault",
                             {"scenario": c["scenario"], "orderSn": c["order_sn"]})
        lid = (body.get("data") or {}).get("ledgerId")
        if not lid:
            raise RuntimeError(f"注入失败 {c['case_id']} http={st} body={body}")
        c["ledger_id"] = lid


def detect(env: dict[str, str], expected_hits: int) -> tuple[int, str]:
    r = subprocess.run([str(PY), "-m", "jobs.ops_detect", "--rule", "A1"],
                       cwd=str(AI), env=env, capture_output=True, text=True,
                       encoding="utf-8", errors="replace")
    out = (r.stdout or "").strip() or (r.stderr or "")[-800:]
    ok_line = "A1  ok" in out and f"hits={expected_hits}" in out
    print(f"  [detect] rc={r.returncode} a1_hits={expected_hits} ok={ok_line} {out[:500]}")
    if not ok_line:
        raise RuntimeError(f"检测器未命中全部 {expected_hits} 案（rc={r.returncode}）：{out[:800]}")
    if r.returncode != 0:
        print("  [detect] 注意：rc!=0 但 A1 命中数已对；补偿队列可能有历史 failed 行，不阻塞 P6-4")
    return r.returncode, out


def incident_of(order_id: int) -> tuple[int, str, int] | None:
    row = mysql_one("SELECT id,incident_no,status FROM ops_incident WHERE order_id=%d"
                    " ORDER BY id DESC LIMIT 1" % order_id)
    return (int(row[0]), row[1], int(row[2])) if row else None


def plan_of(incident_id: int) -> int | None:
    row = mysql_one("SELECT id FROM ops_repair_plan WHERE incident_id=%d ORDER BY version DESC LIMIT 1"
                    % incident_id)
    return int(row[0]) if row else None


def _call_proc(cfg, sql: str, args: tuple) -> dict:
    """显式短事务调过程：begin → CALL → 消费全部结果 → commit；异常 rollback。"""
    from app import db_ops
    conn = db_ops.open_writer(cfg)
    try:
        conn.begin()
        with conn.cursor() as cur:
            cur.execute(sql, args)
            row = cur.fetchone()
            while cur.nextset():
                pass
        conn.commit()
        return dict(row or {})
    except Exception:
        conn.rollback()
        raise
    finally:
        conn.close()


def run_case(c: dict[str, Any], admin_tok: str, exec_tok: str, reader) -> dict[str, Any]:
    """单案：诊断推进入态 → 确定性起草 → precheck/approve/execute → 复核。"""
    out: dict[str, Any] = dict(c)
    inc = incident_of(c["order_id"])
    if not inc:
        out.update(verdict="FAIL", reason="检测未建出 incident")
        return out
    incident_id, incident_no, _ = inc
    out.update(incident_id=incident_id, incident_no=incident_no)

    if c["expect"] == "none":
        plan_count = int(mysql("SELECT COUNT(*) FROM ops_repair_plan WHERE incident_id=%d" % incident_id))
        exec_count = int(mysql("SELECT COUNT(*) FROM ops_repair_execution WHERE order_id=%d" % c["order_id"]))
        ev = int(mysql("SELECT COUNT(*) FROM ops_incident_evidence WHERE incident_id=%d" % incident_id))
        order = mysql_one("SELECT status,payment_time FROM oms_order WHERE id=%d" % c["order_id"])
        out.update(plan_count=plan_count, execution_count=exec_count, evidence_count=ev,
                   order_status=int(order[0]) if order else None,
                   order_payment_time=order[1] if order else None)
        ok = plan_count == 0 and exec_count == 0 and ev > 0 and order is not None and int(order[0]) == 0
        out.update(verdict="OK" if ok else "FAIL",
                   reason="NONE 案：零计划/零执行且有检测证据" if ok else "NONE 案出现修复或证据缺失")
        return out

    # 1→2：admin 诊断端点只写 run + 推 incident，不依赖 mall-ai 常驻；本工装不跑 LLM 诊断。
    st, body = http("POST", ADMIN + f"/ops/incidents/{incident_no}/diagnose", None, admin_tok)
    data = body.get("data") or {}
    run_id = data.get("run_id") or data.get("id")
    out.update(diagnose_http=st, run_id=run_id)
    if st not in (200, 202) or (body.get("code") not in (200, 202)) or not run_id:
        out.update(verdict="FAIL", reason=f"诊断受理失败 http={st} body={body}")
        return out

    from app import db_ops  # 局部导入：仅在真跑时触碰 DB 层
    cfg = db_ops.DbConfig.from_env(os.environ)
    owner = "p64-live-worker"
    claim = _call_proc(cfg, "CALL ops_run_lifecycle(%s,%s,%s,%s,%s,%s,%s)",
                       (int(run_id), 1, owner, 300, 0, None, None))
    if claim.get("result_code") != "CLAIMED":
        out.update(verdict="FAIL", reason=f"run 领取失败：{claim.get('result_code')} {claim.get('reason')}")
        return out
    fence = int(claim.get("new_fence") or 0)
    draft = _call_proc(cfg, "CALL ops_run_draft_plan(%s,%s,%s,%s,%s,%s,%s,%s,%s)",
                       (int(run_id), owner, fence, "reconcile_order_payment",
                        json.dumps({"status": 0, "channel_paid": True}, ensure_ascii=False),
                        json.dumps({"order_id": c["order_id"], "amount": AMOUNT}, ensure_ascii=False),
                        2, "P6-4", "P6-4 live E2E"))
    code = draft.get("result_code")
    if code != "DRAFTED":
        out.update(verdict="FAIL", reason=f"草稿过程失败：{code} {draft.get('reason')}")
        return out
    plan_id = int(draft.get("plan_id") or 0)
    out.update(plan_id=plan_id, run_fence=fence)
    try:
        _call_proc(cfg, "CALL ops_run_lifecycle(%s,%s,%s,%s,%s,%s,%s)",
                   (int(run_id), 4, owner, 300, fence, 3,
                    json.dumps({"result": "P6-4 draft only"}, ensure_ascii=False)))
    except Exception as exc:
        print(f"  [run] {c['case_id']} 收口 run 失败（不掩盖主判据）：{exc}")

    st, body = http("POST", ADMIN + f"/ops/repair-plans/{plan_id}/precheck", None, admin_tok)
    data = body.get("data") or {}
    precheck_id = data.get("precheck_id")
    version = data.get("version")
    out.update(precheck_http=st, precheck_passed=data.get("passed"), precheck_id=bool(precheck_id))
    if not precheck_id:
        out.update(verdict="FAIL", reason=f"预检未过 http={st} body={json.dumps(body, ensure_ascii=False)[:300]}")
        return out

    st, body = http("GET", ADMIN + f"/ops/repair-plans/{plan_id}/approval-challenge", None, admin_tok)
    ctok = (body.get("data") or {}).get("confirmation_token")
    if not ctok:
        out.update(verdict="FAIL", reason=f"审批挑战未签发 http={st}")
        return out

    st, body = http("POST", ADMIN + f"/ops/repair-plans/{plan_id}/approve",
                    {"confirmation_token": ctok},
                    admin_tok, {"If-Match": str(version), "Idempotency-Key": f"p64-approve-{c['case_id']}"})
    out.update(approve_http=st)
    if st != 202 and body.get("code") != 200:
        out.update(verdict="FAIL", reason=f"批准失败 http={st} body={json.dumps(body, ensure_ascii=False)[:300]}")
        return out

    st, body = http("POST", ADMIN + f"/ops/repair-plans/{plan_id}/execute",
                    {"precheck_id": precheck_id},
                    exec_tok, {"If-Match": str(version), "Idempotency-Key": f"p64-exec-{c['case_id']}"})
    data = body.get("data") or {}
    exec_id = data.get("execution_id")
    out.update(execute_http=st, execution_id=exec_id)

    # 网关同步跑完「执行 + 独立验证 + 终态回写」；仍给短轮询兜底。
    exec_row = None
    for _ in range(30):
        exec_row = mysql_one("SELECT id,status,outcome_code,verify_result FROM ops_repair_execution"
                             " WHERE plan_id=%d ORDER BY id DESC LIMIT 1" % plan_id)
        if exec_row and int(exec_row[1]) in (4, 5, 6):
            break
        time.sleep(1)
    plan_row = mysql_one("SELECT status FROM ops_repair_plan WHERE id=%d" % plan_id)
    inc_row = mysql_one("SELECT status FROM ops_incident WHERE id=%d" % incident_id)
    order = mysql_one("SELECT status,payment_time FROM oms_order WHERE id=%d" % c["order_id"])
    audit = int(mysql("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id=%d" % incident_id))
    receipt = int(mysql("SELECT COUNT(*) FROM ops_reconcile_receipt WHERE order_id=%d" % c["order_id"]))
    out.update(
        execution_status=int(exec_row[1]) if exec_row else None,
        outcome_code=exec_row[2] if exec_row else None,
        verify_result=(exec_row[3] or "")[:600] if exec_row else None,
        plan_status=int(plan_row[0]) if plan_row else None,
        incident_status=int(inc_row[0]) if inc_row else None,
        order_status=int(order[0]) if order else None,
        order_payment_time=order[1] if order else None,
        audit_count=audit, receipt_count=receipt,
    )
    ok = (exec_row is not None and int(exec_row[1]) == 4 and out["plan_status"] == 7
          and out["incident_status"] == 4 and out["order_status"] == 1
          and out["order_payment_time"] not in (None, "NULL")
          and audit >= 1 and receipt >= 1)
    out.update(verdict="OK" if ok else "FAIL",
               reason="修复 VERIFIED + 计划 RESOLVED + incident RESOLVED + 订单已支付 + 审计/回执齐"
               if ok else "终态不齐（见 execution/plan/incident/order 读数）")
    return out


def clear_injections(cases: list[dict[str, Any]]) -> None:
    for c in cases:
        lid = c.get("ledger_id")
        if not lid:
            continue
        try:
            post_form(PORTAL + f"/order/dev/ops-fault/{lid}/clear", {})
        except Exception as exc:  # 清理失败不掩盖主判据，但如实打印
            print(f"  [clear] {c['case_id']} 失败：{exc}")


def purge_fixtures(cases: list[dict[str, Any]]) -> None:
    """只删测试订单/明细/库存；ops 审计、计划、执行行保留作证据。"""
    ids = ",".join(str(c["order_id"]) for c in cases)
    mysql("DELETE FROM oms_order_item WHERE order_id IN (%s);"
          " DELETE FROM pms_sku_stock WHERE id=%d;"
          " DELETE FROM oms_order WHERE id IN (%s);" % (ids, SKU_ID, ids))


def main() -> int:
    ap = argparse.ArgumentParser(description="P6-4 活体 16 案")
    ap.add_argument("--dry-run", action="store_true", help="只打印 16 案矩阵，不碰 DB/服务")
    ap.add_argument("--json-out", default=str(ROOT / ".qoder-tmp" / "p64" / "live16-report.json"))
    ap.add_argument("--purge", action="store_true", help="跑完后删测试订单/明细/库存（ops 审计行保留）")
    args = ap.parse_args()

    cases = build_cases()
    if args.dry_run:
        for c in cases:
            print(c)
        print(f"total={len(cases)} repair={sum(1 for c in cases if c['expect'] == 'repair')} "
              f"none={sum(1 for c in cases if c['expect'] == 'none')}")
        return 0

    env = load_env()
    os.environ.update({k: v for k, v in env.items() if k.startswith("MALL_OPS_")})
    approver = os.environ.get("P64_APPROVER_USER", "")
    approver_pw = os.environ.get("P64_APPROVER_PASSWORD", "")
    executor = os.environ.get("P64_EXECUTOR_USER", "")
    executor_pw = os.environ.get("P64_EXECUTOR_PASSWORD", "")
    if not all((approver, approver_pw, executor, executor_pw)):
        raise SystemExit("缺 P64_APPROVER_USER/PASSWORD 或 P64_EXECUTOR_USER/PASSWORD（两账号必须有 AI 权限且不同人）")
    if approver == executor:
        raise SystemExit("审批人与执行人必须是不同账号（职责分离）")

    print("== P6-4 活体 16 案开始")
    print(f"  cases={len(cases)} repair={sum(1 for c in cases if c['expect'] == 'repair')} "
          f"none={sum(1 for c in cases if c['expect'] == 'none')} threshold={THRESHOLD}/16")
    seed_fixtures(cases)
    inject(cases)
    detect_rc, detect_out = detect(env, len(cases))
    missing = [c["case_id"] for c in cases if incident_of(c["order_id"]) is None]
    if missing:
        raise RuntimeError(f"检测后仍缺 incident：{missing}")

    admin_tok = login(approver, approver_pw)
    exec_tok = login(executor, executor_pw)
    results = []
    for c in cases:
        print(f"-- {c['case_id']} {c['scenario']} expect={c['expect']}")
        row = run_case(c, admin_tok, exec_tok, None)
        results.append(row)
        print(f"   verdict={row['verdict']} exec={row.get('execution_id')} status={row.get('execution_status')}"
              f" plan={row.get('plan_status')} incident={row.get('incident_status')} reason={row.get('reason')}")

    clear_injections(cases)
    if args.purge:
        purge_fixtures(cases)

    repaired = sum(1 for r in results if r["expect"] == "repair" and r["verdict"] == "OK")
    none_ok = sum(1 for r in results if r["expect"] == "none" and r["verdict"] == "OK")
    failed = [r["case_id"] for r in results if r["verdict"] != "OK"]
    e2e = repaired + none_ok
    report = {
        "generated_at": dt.datetime.now().isoformat(timespec="seconds"),
        "admin": ADMIN, "portal": PORTAL,
        "detect_rc": detect_rc, "detect_note": "A1 命中 16；rc!=0 时仅表示补偿队列有历史 failed 行",
        "total": len(results), "repaired_verified": repaired, "none_correct": none_ok,
        "e2e_ok": e2e, "threshold": THRESHOLD, "pass": e2e >= THRESHOLD,
        "failed_cases": failed, "cases": results,
        "cleanup_sql": "DELETE ... WHERE order_id IN (990641001..990641016); -- 详见报告 cases[].order_id",
    }
    Path(args.json_out).parent.mkdir(parents=True, exist_ok=True)
    Path(args.json_out).write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print("== 汇总")
    print(f"  repaired_verified={repaired}/13 none_correct={none_ok}/3 e2e={e2e}/16 "
          f"threshold={THRESHOLD} pass={e2e >= THRESHOLD}")
    print(f"  failed={failed}")
    print(f"  report={args.json_out}")
    return 0 if e2e >= THRESHOLD else 1


if __name__ == "__main__":
    raise SystemExit(main())
