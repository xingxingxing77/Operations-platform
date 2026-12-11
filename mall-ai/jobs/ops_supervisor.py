# -*- coding: utf-8 -*-
"""MallOps 常驻进程监督者（P3-1）：把守护进程作为子进程拉起、看护、记录。

基本约束：
- 看护不依赖 DB：心跳写不进 `ops_job_heartbeat` 只记日志、照常拉起子进程——
  DB 挂了正是最需要有人盯着子进程的时候；
- 优雅停止三通道（SIGINT/SIGTERM/SIGBREAK、停止文件）都汇到同一出口：
  置停止事件 → 停看护循环 → 收子进程 → 写 stopped 记录。Windows 后台进程收不到
  Ctrl+C，外部运维与测试统一走停止文件；
- 优雅停止 = 先 CTRL_BREAK（Windows 进程组）/ `terminate()`，宽限期内不退再硬杀；
  随后对自身与各子作业 `disable()` 心跳——巡检对 enabled=0 不告警，
  计划内停不触发监控降级（未做 stop 记录的消失由巡检按 stale 告警）；
- 子进程崩溃重启按指数退避（基 2s、帽 60s），防「秒崩循环」打爆 CPU 与日志；
  子进程存活过稳定窗后连续崩溃计数归零；
- 急停/维护窗口（P3-3）：`<state-dir>/PAUSE` 文件在 = 看护暂停（死子进程不拉起、
  存活的不动）。内容空 = 纯急停；`until=<ISO时刻>` 或 `minutes=<n>` = 维护窗口
  （到点监督者自动删文件恢复）。窗口/急停期间子进程死亡的上报语义见 `MetaMonitor`。

用法：
  MALL_OPS_* python -m jobs.ops_supervisor                  # 默认四子进程（detect/worker/workflow/health）
  python -m jobs.ops_supervisor --no-health                 # 少起 health（如已独立部署）
  python -m jobs.ops_supervisor --state-dir <目录>          # 状态文件/子进程日志/停止文件都落这里
"""

from __future__ import annotations

import argparse
import json
import logging
import os
import signal
import subprocess
import sys
import threading
import time
from dataclasses import dataclass
from datetime import datetime as dt, timedelta
from pathlib import Path

LOGGER = logging.getLogger("mall-ai.ops_supervisor")

DEFAULT_POLL_INTERVAL_SECONDS = 5.0
MIN_POLL_INTERVAL_SECONDS = 1.0
# 退避起点。子进程首轮崩了只等 2 秒就重试（多数是瞬时抖动）；连续翻倍到帽 60 秒，
# 防止坏在启动路径上的子进程把重启循环打成 CPU/日志风暴。
DEFAULT_BASE_BACKOFF_SECONDS = 2.0
DEFAULT_MAX_BACKOFF_SECONDS = 60.0
# 稳定窗：子进程存活超过这个时长，连续崩溃计数归零（长稳后偶崩不该背上历史退避）。
DEFAULT_STABILITY_WINDOW_SECONDS = 90.0
# 优雅停的宽限：CTRL_BREAK/terminate 后子进程要在这么多秒内自己退完，超时才硬杀。
# detect/workflow 的单轮扫库可能要几十秒，给足余量；真超时的多半是卡死，硬杀不冤。
DEFAULT_STOP_GRACE_SECONDS = 10.0
DEFAULT_STATE_DIR = ".qoder-tmp/ops-supervisor"
STOP_FILE_NAME = "STOP"
PAUSE_FILE_NAME = "PAUSE"
SUPERVISOR_JOB_ID = "ops_supervisor"


class MetaMonitor:
    """元监控（P3-3）：监督者层的监控降级上报——事件 + 发件箱告警两件套。

    基本约束：
    - 降级判定在监督者轮内：纯急停压停期间子进程死亡、或连崩 ≥ `CRASH_LOOP_DEATHS`
      次（重启压不住）⇒ 上报；维护窗口内死亡 = 计划内停，⛔ 不上报（窗口的意义就是不闹）；
    - 事件走 `upsert_incident_with_evidence`（指纹 `system:monitor:<job>` 幂等，
      重复轮只累加 detect_count 不刷新事件行）+ 发件箱告警（`alert:system:monitor:<job>`
      同样幂等只入一次），两件套都交由调用方连接提交；
    - DB 不可达 = 只记 ERROR 日志（fail-open，看护照常）——监督者不因上报失败而停摆。
    """

    MONITOR_INCIDENT_TYPE = "OPS_MONITOR_DEGRADED"
    MONITOR_FINGERPRINT_PREFIX = "system:monitor:"
    MONITOR_DEDUP_PREFIX = "alert:system:monitor:"
    # 连崩多少次判「重启压不住」。取 3：首轮崩是抖动（退避 2s 重试），三连崩说明
    # 子进程坏在启动路径上，重启已无意义，该让人看了。
    CRASH_LOOP_DEATHS = 3

    def __init__(self, conn, *, outbox=None):
        # conn 为 None = 纯日志档（DB 不可达时的降级形态，照样可测试）
        self._conn = conn
        self._outbox = outbox

    def report_degradation(self, job: str, *, kind: str, detail: str) -> None:
        """上报一次监控降级（事件 + 告警；各自幂等）。DB 侧失败只记 ERROR，不抛。"""
        LOGGER.error("监控降级上报：job=%s kind=%s %s", job, kind, detail)
        if self._conn is None:
            return
        fingerprint = f"{self.MONITOR_FINGERPRINT_PREFIX}{job}"
        title = f"监控降级：{job}（{kind}）"
        try:
            from app import db_ops
            incident_id, created, _ = db_ops.upsert_incident_with_evidence(
                self._conn,
                fingerprint=fingerprint,
                incident_type=self.MONITOR_INCIDENT_TYPE,
                severity=2,
                title=title,
                evidences=((4, f"system-monitor:{job}:{kind}", {"kind": kind, "detail": detail}),))
        except Exception as exc:  # noqa: BLE001 —— 上报失败不阻塞看护
            LOGGER.error("监控降级事件写失败（不影响看护）：%s: %s", type(exc).__name__, exc)
            return
        if self._outbox is None:
            return
        try:
            self._outbox.enqueue(dedup_key=f"{self.MONITOR_DEDUP_PREFIX}{job}",
                                 alert_type="monitor_degraded",
                                 payload={"job": job, "kind": kind, "detail": detail,
                                          "incident_id": incident_id},
                                 incident_id=incident_id)
        except Exception as exc:  # noqa: BLE001
            LOGGER.error("监控降级告警入箱失败（事件已落）：%s: %s", type(exc).__name__, exc)


@dataclass(frozen=True)
class ChildSpec:
    """一枚受管子进程：模块入口（或整条命令）+ 固定参数 + 心跳 job_id（空 = 不写心跳行）。"""
    name: str
    module: str = ""
    args: tuple[str, ...] = ()
    cmd: tuple[str, ...] = ()
    job_id: str = ""


DEFAULT_CHILDREN: tuple[ChildSpec, ...] = (
    ChildSpec("detect", module="jobs.ops_detect_daemon", args=("--interval", "60"), job_id="ops_detect"),
    ChildSpec("worker", module="jobs.ops_worker", job_id="ops_worker"),
    ChildSpec("workflow", module="jobs.ops_workflow_daemon", args=("--interval", "300"), job_id="ops_workflow"),
    ChildSpec("health", module="jobs.ops_health", args=("--loop", "--interval", "15", "--write"), job_id="ops_health"),
    ChildSpec("metrics_snapshot", module="jobs.ops_metrics_snapshot",
              args=("--loop", "--interval", "60", "--write"), job_id="ops_metrics_snapshot"),
    # A-P6：/ready 独立探测（10 秒一次）；心跳由它自己写，supervisor 只负责拉起与重试。
    ChildSpec("ready_probe", module="jobs.ops_ready_probe",
              args=("--loop", "--interval", "10", "--write"), job_id="ops_ready_probe"),
)


def effective_interval(seconds: float) -> float:
    """看护间隔下限 1 秒：再密只会空转（子进程退出到被发现本来就隔一轮）。"""
    return max(MIN_POLL_INTERVAL_SECONDS, float(seconds))


@dataclass
class _ChildState:
    """一枚子进程的运行账（只存机制数据：PID/重启数/退避；心跳在 DB、日志在文件）。"""
    spec: ChildSpec
    proc: subprocess.Popen | None = None
    log_fh = None
    restarts: int = 0
    consecutive_deaths: int = 0
    backoff_s: float = 0.0
    backoff_until: float = 0.0
    started_mono: float = 0.0
    last_exit_code: int | None = None
    last_exit_at: str | None = None

    def alive(self) -> bool:
        return self.proc is not None and self.proc.poll() is None


class Supervisor:
    """看护循环本体。子进程按 `ChildSpec` 拉起；测试注入 children/health/停止文件路径替换真件。"""

    def __init__(self, children: list[ChildSpec], *, state_dir: str | Path,
                 poll_interval: float = DEFAULT_POLL_INTERVAL_SECONDS,
                 health=None, meta_monitor: MetaMonitor | None = None,
                 base_backoff: float = DEFAULT_BASE_BACKOFF_SECONDS,
                 max_backoff: float = DEFAULT_MAX_BACKOFF_SECONDS,
                 stability_window: float = DEFAULT_STABILITY_WINDOW_SECONDS,
                 stop_grace: float = DEFAULT_STOP_GRACE_SECONDS,
                 instance_id: str = SUPERVISOR_JOB_ID,
                 stop_file: str | Path | None = None,
                 pause_file: str | Path | None = None):
        self.children = [_ChildState(spec=c) for c in children]
        self.state_dir = Path(state_dir)
        self.poll_interval = effective_interval(poll_interval)
        # 心跳存储鸭子类型（JobHealthStore 或测试假件）；None = 不写心跳，只看护。
        self.health = health
        # 元监控（P3-3）：None = 无 DB 上报通道，降级只进日志（fail-visible）。
        self.meta_monitor = meta_monitor
        self.base_backoff = max(0.1, float(base_backoff))
        self.max_backoff = max(self.base_backoff, float(max_backoff))
        self.stability_window = float(stability_window)
        self.stop_grace = max(0.5, float(stop_grace))
        self.instance_id = instance_id
        self.stop_file = Path(stop_file) if stop_file else self.state_dir / STOP_FILE_NAME
        self.pause_file = Path(pause_file) if pause_file else self.state_dir / PAUSE_FILE_NAME
        self._stop_event = threading.Event()
        self._stop_reason: str | None = None
        self._pause: dict | None = None

    # ------------------------------------------------------------------ 停止入口

    def request_stop(self, reason: str) -> None:
        """信号处理器/测试/停止文件共用的唯一停止入口；幂等，先到先记原因。"""
        if not self._stop_event.is_set():
            self._stop_reason = reason
        self._stop_event.set()

    def _install_signal_handlers(self) -> None:
        def _on_signal(signum, _frame):
            self.request_stop(f"signal:{signum}")

        for sig in (signal.SIGINT, signal.SIGTERM,
                    *( (signal.SIGBREAK,) if hasattr(signal, "SIGBREAK") else () )):
            try:
                signal.signal(sig, _on_signal)
            except ValueError:
                pass  # 非主线程（pytest 里 run() 跑在工作线程）注册不了信号；停止走 request_stop()

    def _check_stop_file(self) -> None:
        try:
            if self.stop_file.exists():
                self.stop_file.unlink()
                self.request_stop("stop-file")
        except OSError as exc:
            LOGGER.warning("停止文件检查失败（不停止）：%s", exc)

    def _check_pause_file(self) -> dict | None:
        """急停/维护窗口判定：`PAUSE` 在 = 看护暂停；带截止的窗口到点 = 自动删文件恢复看护。"""
        try:
            if not self.pause_file.exists():
                return None
            text = self.pause_file.read_text(encoding="utf-8").strip()
        except OSError as exc:
            LOGGER.warning("急停文件读失败（按未急停处理）：%s", exc)
            return None
        until = None
        reason = "kill-switch"
        for part in text.split():
            key, _, value = part.partition("=")
            if key == "until":
                try:
                    until = dt.fromisoformat(value)
                except ValueError:
                    LOGGER.warning("PAUSE until 时刻解析失败，按纯急停处理：%r", value)
            elif key == "minutes":
                try:
                    # 🔴 以文件 mtime 为锚：`minutes=N` 每轮按「当前时刻+N」重算的话窗口永远到不了点
                    mtime = dt.fromtimestamp(self.pause_file.stat().st_mtime)
                    until = mtime + timedelta(minutes=float(value))
                except (OSError, ValueError):
                    LOGGER.warning("PAUSE minutes 解析失败，按纯急停处理：%r", value)
            elif key == "reason" and value:
                reason = value
        if until is not None and until <= dt.now():
            try:
                self.pause_file.unlink()
            except OSError:
                pass
            LOGGER.info("维护窗口已到点，恢复看护（死子进程按退避接续）")
            return None
        return {"until": until.isoformat(timespec="seconds") if until else None,
                "reason": reason, "window": until is not None}

    # ------------------------------------------------------------------ 子进程管理

    def _spawn(self, st: _ChildState) -> None:
        if st.log_fh is not None:
            st.log_fh.close()
        # 追加写：每次重启接在上一次的日志后面，崩溃原因可审计（不滚动，量由重启频率自然约束）。
        st.log_fh = open(self.state_dir / f"{st.spec.name}.log", "ab")
        cmd = list(st.spec.cmd) if st.spec.cmd else [sys.executable, "-m", st.spec.module, *st.spec.args]
        flags = subprocess.CREATE_NEW_PROCESS_GROUP if os.name == "nt" else 0
        st.proc = subprocess.Popen(cmd, stdout=st.log_fh, stderr=subprocess.STDOUT,
                                   creationflags=flags)
        st.started_mono = time.monotonic()
        LOGGER.info("子进程拉起：name=%s pid=%s cmd=%s", st.spec.name, st.proc.pid, " ".join(cmd))

    def _note_death(self, st: _ChildState) -> None:
        code = st.proc.returncode
        st.last_exit_code = code
        st.last_exit_at = dt.now().isoformat(timespec="seconds")
        st.consecutive_deaths += 1
        st.backoff_s = min(self.max_backoff, self.base_backoff * (2 ** (st.consecutive_deaths - 1)))
        st.backoff_until = time.monotonic() + st.backoff_s
        st.proc = None
        LOGGER.warning("子进程退出：name=%s exit=%s 连续崩溃=%s 下次拉起退避=%.1fs",
                       st.spec.name, code, st.consecutive_deaths, st.backoff_s)

    def _supervise_round(self) -> None:
        now = time.monotonic()
        self._pause = self._check_pause_file()
        for st in self.children:
            if st.proc is not None and st.proc.poll() is not None:
                self._note_death(st)
                self._report_if_degraded(st)
            if st.alive():
                if self.stability_window and now - st.started_mono >= self.stability_window:
                    st.consecutive_deaths = 0
                continue
            if self._pause is not None:
                continue  # 急停/维护窗口：不拉起（首拉一并冻结），恢复后按退避接续
            if st.last_exit_code is None:
                self._spawn(st)  # 首拉不退避
            elif now >= st.backoff_until:
                st.restarts += 1
                LOGGER.info("子进程重启（第 %s 次）：name=%s", st.restarts, st.spec.name)
                self._spawn(st)

    def _report_if_degraded(self, st: _ChildState) -> None:
        """死亡事件的降级上报（死亡只在 poll 时边沿发现一次，天然不重复刷）。

        优先级：急停压停 > 崩溃循环；维护窗口内退出 = 计划内停 ⛔ 不上报。
        """
        if self._pause is not None:
            if self._pause["window"]:
                LOGGER.info("维护窗口内子进程退出（计划内停，不上报）：name=%s exit=%s",
                            st.spec.name, st.last_exit_code)
                return
            kind = "suppressed-by-kill-switch"
        elif st.consecutive_deaths == MetaMonitor.CRASH_LOOP_DEATHS:
            kind = "crash-loop"  # 边沿触发：恰在第 3 次连崩上报一次；后续轮由指纹幂等兜底
        else:
            return
        if self.meta_monitor is None:
            LOGGER.error("监控降级（无 DB 上报通道，仅日志）：job=%s kind=%s", st.spec.name, kind)
            return
        detail = (f"急停压停期间退出 exit={st.last_exit_code}" if kind == "suppressed-by-kill-switch"
                  else f"连崩 {st.consecutive_deaths} 次（退避重启压不住），backoff={st.backoff_s:.0f}s")
        try:
            self.meta_monitor.report_degradation(st.spec.job_id or st.spec.name, kind=kind, detail=detail)
        except Exception as exc:  # noqa: BLE001 —— 上报通道本身坏了也不能拖死看护循环
            LOGGER.error("监控降级上报通道异常（不影响看护）：%s: %s", type(exc).__name__, exc)

    def _signal_child(self, st: _ChildState) -> None:
        try:
            if os.name == "nt":
                # 子进程带 CREATE_NEW_PROCESS_GROUP 拉起 ⇒ CTRL_BREAK 只打它自己；
                # 四个守护 CLI 都注册了 SIGBREAK（=CTRL_BREAK）优雅退出。
                os.kill(st.proc.pid, signal.CTRL_BREAK_EVENT)
            else:
                st.proc.terminate()
        except OSError as exc:
            LOGGER.warning("向子进程发停止信号失败（多半已退出）：name=%s %s", st.spec.name, exc)

    def _stop_children(self) -> None:
        for st in self.children:
            if not st.alive():
                continue
            self._signal_child(st)
            try:
                st.proc.wait(timeout=self.stop_grace)
            except subprocess.TimeoutExpired:
                LOGGER.warning("子进程宽限期未退，硬杀：name=%s pid=%s", st.spec.name, st.proc.pid)
                st.proc.terminate()
                try:
                    st.proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    st.proc.kill()
        for st in self.children:
            if st.log_fh is not None:
                st.log_fh.close()
                st.log_fh = None

    # ------------------------------------------------------------------ 心跳（fail-open）

    def _mark(self, method: str, *args, **kwargs) -> None:
        if self.health is None:
            return
        try:
            getattr(self.health, method)(*args, **kwargs)
        except Exception as exc:  # noqa: BLE001 —— 心跳是独立观测数据，失败不阻塞看护
            LOGGER.warning("心跳写失败（不影响看护）：%s %s: %s", method, type(exc).__name__, exc)

    def _disable_heartbeats(self) -> None:
        job_ids = [SUPERVISOR_JOB_ID] + [c.spec.job_id for c in self.children if c.spec.job_id]
        for job_id in job_ids:
            self._mark("disable", job_id)

    # ------------------------------------------------------------------ 状态文件

    def _state_payload(self, *, stopped: dict | None = None) -> dict:
        return {
            "supervisor_pid": os.getpid(),
            "instance_id": self.instance_id,
            "started_at": getattr(self, "_started_at", None),
            "poll_interval_s": self.poll_interval,
            "paused": getattr(self, "_pause", None),
            "children": {
                st.spec.name: {
                    "module": st.spec.module or " ".join(st.spec.cmd),
                    "pid": st.proc.pid if st.proc else None,
                    "alive": st.alive(),
                    "restarts": st.restarts,
                    "consecutive_deaths": st.consecutive_deaths,
                    "backoff_s": st.backoff_s,
                    "last_exit_code": st.last_exit_code,
                    "last_exit_at": st.last_exit_at,
                } for st in self.children
            },
            "stopped": stopped,
        }

    def _write_state(self, *, stopped: dict | None = None) -> None:
        try:
            payload = self._state_payload(stopped=stopped)
            tmp = self.state_dir / "supervisor-state.json.tmp"
            tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=1), encoding="utf-8")
            os.replace(tmp, self.state_dir / "supervisor-state.json")
        except OSError as exc:
            LOGGER.warning("状态文件写失败（不影响看护）：%s", exc)

    # ------------------------------------------------------------------ 主循环

    def run(self) -> None:
        self.state_dir.mkdir(parents=True, exist_ok=True)
        self._started_at = dt.now().isoformat(timespec="seconds")
        self._install_signal_handlers()
        self._write_state()
        self._mark("mark_started", SUPERVISOR_JOB_ID, self.instance_id)
        try:
            while not self._stop_event.is_set():
                self._check_stop_file()
                if self._stop_event.is_set():
                    break
                self._supervise_round()
                self._write_state()
                self._mark("mark_heartbeat", SUPERVISOR_JOB_ID, self.instance_id)
                self._stop_event.wait(self.poll_interval)
        except KeyboardInterrupt:
            self.request_stop("keyboard-interrupt")
        finally:
            self._graceful_stop()

    def _graceful_stop(self) -> None:
        self._stop_children()
        self._disable_heartbeats()
        self._write_state(stopped={
            "at": dt.now().isoformat(timespec="seconds"),
            "reason": self._stop_reason or "unknown",
            "total_restarts": {st.spec.name: st.restarts for st in self.children},
        })
        LOGGER.info("监督者停止：reason=%s 拉起次数=%s",
                    self._stop_reason, {st.spec.name: st.restarts for st in self.children})


def _open_monitor_stores():
    """监督者的 DB 两件（心跳 + 元监控，元监控内含发件箱告警面）：直读 `MALL_OPS_*` 环境变量，
    不走 Nacos——监督者存在的意义就是 Nacos/DB 抽风时还有人看护子进程，⛔ 不给自己加那层启动依赖。
    失败返回 (None, None)：心跳/降级上报都不写，看护照常（降级只进日志，fail-visible）。"""
    try:
        from app import db_ops
        from app.ops_alert_outbox import AlertOutboxStore
        conn = db_ops.open_writer(db_ops.DbConfig.from_env())
        return db_ops.JobHealthStore(conn), MetaMonitor(conn, outbox=AlertOutboxStore(conn))
    except Exception as exc:  # noqa: BLE001 —— 心跳/上报是独立观测数据，失败不阻塞看护
        LOGGER.warning("任务运行账不可用（supervisor 心跳/元监控不写，看护照常）：%s: %s",
                       type(exc).__name__, exc)
        return None, None


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(levelname)s %(name)s %(message)s")
    ap = argparse.ArgumentParser(description="MallOps 常驻进程监督者（P3-1）")
    ap.add_argument("--interval", type=float, default=DEFAULT_POLL_INTERVAL_SECONDS,
                    help="看护轮询间隔秒（下限 1）")
    ap.add_argument("--state-dir", default=DEFAULT_STATE_DIR,
                    help="状态文件/子进程日志/停止文件目录")
    ap.add_argument("--no-health", action="store_true",
                    help="不拉起独立巡检 jobs.ops_health（如已独立部署）")
    args = ap.parse_args(argv)

    health, meta_monitor = _open_monitor_stores()
    if health is None:
        LOGGER.warning("任务运行账未连接（supervisor 心跳/元监控不写，看护照常）")
    children = [c for c in DEFAULT_CHILDREN if not (args.no_health and c.name == "health")]
    supervisor = Supervisor(children, state_dir=args.state_dir,
                            poll_interval=effective_interval(args.interval),
                            health=health, meta_monitor=meta_monitor,
                            instance_id=f"{SUPERVISOR_JOB_ID}-{os.getpid()}")
    LOGGER.info("监督者启动：children=%s state_dir=%s",
                [c.name for c in children], supervisor.state_dir)
    supervisor.run()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
