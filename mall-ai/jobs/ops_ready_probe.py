# -*- coding: utf-8 -*-
"""A-P6 `/ready` 独立探测器。

为什么单独一枚进程：`/ready` 回答"mall-ai 现在能不能干活"，如果由 web 进程自己报，
进程卡死/退出时没人报警。本进程每 10 秒打一次 `/ready`，把结果写进
`ops_job_heartbeat`（`ops_ready_probe`）；`jobs/ops_health.py` 照旧每 15 秒巡检，
连续失败 3 次就按现有系统类 incident 告警（策略见 `app/ops_health.py`）。

纪律：
- ⛔ 不编造成功：只有 HTTP 200 且响应体 `code=200` 才算 ready；
- ⛔ 不吞异常：连不上/超时/5xx 都按失败记，并写短错误码；
- 本进程自己不写心跳就退出（`--write` 关闭时只打印，便于手工排查）。
"""

from __future__ import annotations

import argparse
import json
import logging
import os
import signal
import threading
import urllib.error
import urllib.request

from app import db_ops

LOGGER = logging.getLogger("mall-ai.ops_ready_probe")
DEFAULT_URL = "http://127.0.0.1:8000/ready"
DEFAULT_INTERVAL_SECONDS = 10
DEFAULT_TIMEOUT_SECONDS = 3.0
JOB_ID = "ops_ready_probe"
INSTANCE_ID = f"ready-probe-{os.getpid()}"


def probe(url: str = DEFAULT_URL, timeout: float = DEFAULT_TIMEOUT_SECONDS) -> tuple[bool, str | None]:
    """打一次 `/ready`；返回 `(ok, error_code)`。⛔ 不把"连不上"当成 ready。"""
    # 本机常带 HTTP(S)_PROXY；探测目标是回环地址，必须绕开代理（否则会转投代理拿 502）。
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    request = urllib.request.Request(url, headers={"Accept": "application/json"})
    try:
        with opener.open(request, timeout=timeout) as resp:
            status = int(getattr(resp, "status", 200))
            raw = resp.read()
        if status != 200:
            return False, f"http-{status}"
        try:
            body = json.loads(raw or b"{}")
        except (TypeError, ValueError):
            return False, "bad-shape"
        code = body.get("code") if isinstance(body, dict) else None
        if code != 200:
            return False, f"code-{code}"
        return True, None
    except urllib.error.HTTPError as exc:
        # AG-P2 §5.4：503 时读响应体 data.reasons[0] 作为 error_code（区分 registry_degraded /
        # registry_unavailable）；读不到或非字符串就退回 http-<status>。
        try:
            raw = exc.read()
            body = json.loads(raw or b"{}")
            reasons = ((body or {}).get("data") or {}).get("reasons") if isinstance(body, dict) else None
            if isinstance(reasons, list) and reasons and isinstance(reasons[0], str) and reasons[0].strip():
                return False, reasons[0].strip()
        except Exception:  # noqa: BLE001 —— 响应体坏形状不掩盖 HTTP 码
            pass
        return False, f"http-{exc.code}"
    except urllib.error.URLError as exc:
        reason = getattr(exc, "reason", None)
        if isinstance(reason, TimeoutError):
            return False, "timeout"
        return False, "unreachable"
    except TimeoutError:
        return False, "timeout"
    except Exception as exc:  # noqa: BLE001 探测失败一律收敛成短码，不向外抛
        return False, type(exc).__name__


class _HeartbeatWriter:
    """把探测结果写进 `ops_job_heartbeat`；连接坏了就下轮重连，⛔ 不把写失败当探测成功。"""

    def __init__(self, write: bool) -> None:
        self.write = write
        self._conn = None
        self._store = None

    def _ensure(self) -> db_ops.JobHealthStore | None:
        if not self.write:
            return None
        if self._store is not None:
            return self._store
        from app.config import load_settings

        settings = load_settings()
        cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                       database=settings.ops_db_name)
        self._conn = db_ops.open_writer(cfg)
        self._store = db_ops.JobHealthStore(self._conn)
        return self._store

    def record(self, ok: bool, error_code: str | None) -> None:
        store = self._ensure()
        if store is None:
            return
        try:
            if ok:
                store.mark_success(JOB_ID, INSTANCE_ID)
            else:
                store.mark_failure(JOB_ID, INSTANCE_ID, error_code or "not-ready")
        except Exception as exc:  # noqa: BLE001 心跳写失败只记日志，下轮重连
            LOGGER.warning("心跳写入失败（下轮重连）：%s: %s", type(exc).__name__, exc)
            self.close()

    def close(self) -> None:
        try:
            if self._conn is not None:
                self._conn.close()
        except Exception:  # noqa: BLE001
            pass
        self._conn = None
        self._store = None


def run_once(*, url: str, timeout: float, write: bool, writer: _HeartbeatWriter | None = None) -> int:
    ok, error_code = probe(url, timeout)
    (writer or _HeartbeatWriter(write)).record(ok, error_code)
    payload = {"job_id": JOB_ID, "instance_id": INSTANCE_ID, "ready": ok,
               "error_code": error_code, "url": url}
    print(json.dumps(payload, ensure_ascii=False))
    return 0 if ok else 1


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(name)s %(levelname)s %(message)s")
    parser = argparse.ArgumentParser(prog="jobs.ops_ready_probe",
                                     description="A-P6 /ready 独立探测器")
    parser.add_argument("--once", action="store_true", help="只探一次后退出（默认）")
    parser.add_argument("--loop", action="store_true", help="常驻探测")
    parser.add_argument("--interval", type=int, default=DEFAULT_INTERVAL_SECONDS,
                        help="探测间隔秒（缺省 10）")
    parser.add_argument("--timeout", type=float, default=DEFAULT_TIMEOUT_SECONDS,
                        help="单次探测超时秒（缺省 3）")
    parser.add_argument("--url", default=DEFAULT_URL, help="/ready 地址")
    parser.add_argument("--write", action="store_true", help="把结果写进 ops_job_heartbeat")
    args = parser.parse_args(argv)

    if not args.loop:
        return run_once(url=args.url, timeout=args.timeout, write=args.write)

    interval = max(1, int(args.interval))
    stop = threading.Event()
    writer = _HeartbeatWriter(args.write)

    def _on_signal(signum, _frame):
        LOGGER.info("收到信号 %s，本轮结束后退出", signum)
        stop.set()

    for sig in (signal.SIGINT, signal.SIGTERM,
                *((signal.SIGBREAK,) if hasattr(signal, "SIGBREAK") else ())):
        try:
            signal.signal(sig, _on_signal)
        except ValueError:
            pass  # 非主线程（pytest 里）注册不了信号；停止走 stop 事件

    while not stop.is_set():
        run_once(url=args.url, timeout=args.timeout, write=args.write, writer=writer)
        stop.wait(interval)
    writer.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
