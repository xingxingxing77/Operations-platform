# -*- coding: utf-8 -*-
"""监督者的测试（`jobs/ops_supervisor.py`）——无外部服务档，子进程全用 dummy 脚本。

覆盖四条性质：
1. 子进程自行退出后监督者自动拉起（重启计数 ≥1、状态文件里 alive 回真）；
2. 连续崩溃按指数退避且封顶（快档 base=0.5/cap=2.0，第 3 次死亡起退避到帽）；
3. 优雅停止：子进程被终止、状态文件写 stopped 记录、自身与子作业心跳 disable；
4. 心跳存储抛异常不断看护（fail-open：拉起/停止照常走完）。

夹具：`tests/supervisor_dummy_child.py` 按 `--lifetime` 秒退出（0 = 长睡等被杀）；
监督者在后台线程跑 `run()`——非主线程注册不了信号（ValueError，代码已护栏静默跳过），
停止统一走 `request_stop()`，与停止文件/信号同一出口。
"""

from __future__ import annotations

import json
import sys
import threading
import time
from pathlib import Path

from jobs.ops_supervisor import SUPERVISOR_JOB_ID, ChildSpec, Supervisor

DUMMY = Path(__file__).resolve().parent / "supervisor_dummy_child.py"


def _read_state(state_dir: Path) -> dict:
    return json.loads((state_dir / "supervisor-state.json").read_text(encoding="utf-8"))


def _wait_until(fn, timeout: float) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if fn():
                return True
        except (OSError, json.JSONDecodeError, KeyError):
            pass  # 状态文件还没写出/写一半，继续等
        time.sleep(0.05)
    return False


def _run_in_thread(sup: Supervisor) -> threading.Thread:
    thread = threading.Thread(target=sup.run, daemon=True)
    thread.start()
    return thread


def test_child_exit_is_restarted(tmp_path):
    """性质 1：dummy 活 1 秒自退，监督者应在一轮内发现并重新拉起（首拉后 restarts≥1 且 alive）。"""
    sup = Supervisor(
        [ChildSpec("dummy", cmd=(sys.executable, str(DUMMY), "--lifetime", "1.0"))],
        state_dir=tmp_path, poll_interval=0.2, stability_window=0.0)
    thread = _run_in_thread(sup)
    try:
        def _restarted_and_alive():
            state = _read_state(tmp_path)["children"]["dummy"]
            return state["restarts"] >= 1 and state["alive"]
        assert _wait_until(_restarted_and_alive, timeout=15), _read_state(tmp_path)
    finally:
        sup.request_stop("test")
        thread.join(timeout=10)
    assert not thread.is_alive()


def test_backoff_grows_and_caps(tmp_path):
    """性质 2：dummy 每 0.25 秒自退一次，退避 0.5→1.0→2.0 翻倍并在帽 2.0 封顶。"""
    sup = Supervisor(
        [ChildSpec("dummy", cmd=(sys.executable, str(DUMMY), "--lifetime", "0.25"))],
        state_dir=tmp_path, poll_interval=0.1,
        base_backoff=0.5, max_backoff=2.0, stability_window=10 ** 9)
    thread = _run_in_thread(sup)
    try:
        assert _wait_until(
            lambda: _read_state(tmp_path)["children"]["dummy"]["restarts"] >= 3, timeout=25)
        state = _read_state(tmp_path)["children"]["dummy"]
        # 第 3 次死亡起退避已到帽：base*2^(k-1) 在 k=3 时 = 0.5*4 = 2.0 = cap
        assert state["backoff_s"] == 2.0
        assert state["last_exit_code"] == 0
    finally:
        sup.request_stop("test")
        thread.join(timeout=10)


def test_graceful_stop_terminates_and_records(tmp_path):
    """性质 3：长睡 dummy 被优雅停终止；状态文件写 stopped 记录；心跳逐 job disable。"""
    calls: list[str] = []

    class _Health:
        def mark_started(self, *a, **k):
            calls.append("started")

        def mark_heartbeat(self, *a, **k):
            calls.append("hb")

        def disable(self, job_id):
            calls.append(f"disable:{job_id}")

    sup = Supervisor(
        [ChildSpec("dummy", cmd=(sys.executable, str(DUMMY), "--lifetime", "0"), job_id="dummy")],
        state_dir=tmp_path, poll_interval=0.2, stop_grace=1.0,
        health=_Health(), instance_id="t-sup")
    thread = _run_in_thread(sup)
    assert _wait_until(lambda: _read_state(tmp_path)["children"]["dummy"]["alive"], timeout=15)
    sup.request_stop("test")
    thread.join(timeout=15)
    assert not thread.is_alive()

    state = _read_state(tmp_path)
    assert state["stopped"]["reason"] == "test"
    assert state["children"]["dummy"]["alive"] is False
    assert state["children"]["dummy"]["pid"] is None or not state["children"]["dummy"]["alive"]
    assert "started" in calls and "hb" in calls
    assert "disable:dummy" in calls
    assert f"disable:{SUPERVISOR_JOB_ID}" in calls


def test_health_failure_does_not_stop_supervision(tmp_path):
    """性质 4：心跳存储全程抛异常，看护照常拉起与优雅停（fail-open）。"""

    class _BrokenHealth:
        def mark_started(self, *a, **k):
            raise RuntimeError("db down")

        def mark_heartbeat(self, *a, **k):
            raise RuntimeError("db down")

        def disable(self, *a, **k):
            raise RuntimeError("db down")

    sup = Supervisor(
        [ChildSpec("dummy", cmd=(sys.executable, str(DUMMY), "--lifetime", "0.8"))],
        state_dir=tmp_path, poll_interval=0.2, health=_BrokenHealth())
    thread = _run_in_thread(sup)
    try:
        assert _wait_until(
            lambda: _read_state(tmp_path)["children"]["dummy"]["restarts"] >= 1, timeout=15)
    finally:
        sup.request_stop("test")
        thread.join(timeout=15)
    assert not thread.is_alive()
    assert _read_state(tmp_path)["stopped"]["reason"] == "test"
