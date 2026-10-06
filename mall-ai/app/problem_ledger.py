"""批207 · 问题账本（自进化闭环的数据入口）—— 「出了什么问题」的本地事实清单。

口径四条（每条都对应一条判据）：

1. **记什么**：凡是「这一轮没按设计走」的对话轮都记一笔，按 kind 分类 ——
   `graph-error`（图内未捕异常）/ `first-token-fail`（首 token 失败）/ `mid-stream-error`
   （流中途异常）/ `llm-empty-reply`（模型零内容，`llm.py` 现证的静默回空）/
   `channel-degraded`（Java 通道断）/ `turn-degraded`（图自己标了降级，如检索通道断）。
   正常轮**零记录**（账是问题清单，不是访问日志）。
2. **脱敏再落盘**：整条记录过 `security/redact.redact()`，`content` 截 200 字 ——
   本地文件也要按"会被人读到"的口径写（`logs/` 全文是 dev 口径，账本走收敛口径）。
3. **⛔ 永不抛出、永不打断对话**：与批79/批132 同族 —— 账本挂了就是挂了，
   该轮对话照常回。文件写不进 ⇒ 只留内存环 + WARNING。
4. **进程内 + 本地 JSONL**：跨进程聚合是另一件事；⛔ 不落 MySQL（那是新 DDL，归用户/DBA），
   也不上报 Langfuse（trace 已有 `degraded` 分，账本是**给 harvest 工具**吃的原料）。

消费方：`jobs/harvest_cases.py`（把账本里的案例收敛成 golden_set 草案，人审后进回归集）。
"""

from __future__ import annotations

import json
import logging
from collections import deque
from datetime import datetime, timezone
from pathlib import Path

from app.security.redact import redact

LOGGER = logging.getLogger("mall-ai.problems")

#: 失败类型全集。⛔ 加 kind 要同时在 main.py 有调用点，否则那一档永远是 0（会被误读成"没发生过"）。
KINDS: tuple[str, ...] = (
    "graph-error",       # 对话图/计划消化未捕异常（批205 的守卫里记）
    "first-token-fail",  # 首 token 失败（模型侧 429/超时/断连）
    "mid-stream-error",  # 流中途异常（头已发出，done(error) 那条腿）
    "llm-empty-reply",   # 模型零内容（finishReason=stop 但 0 个 delta）
    "channel-degraded",  # Java 通道断（票根问不到）
    "turn-degraded",     # 图自己标的降级（如 policy-channel-unavailable）
)

#: 内容字段在账本里的截断长度（防一条超长输入把文件撑爆）
CONTENT_CHARS = 200

#: 默认落盘位置（mall-ai/data/problems.jsonl）。⛔ 目录不存在会自动建；写不进就只留内存。
DEFAULT_PATH = Path(__file__).resolve().parent.parent / "data" / "problems.jsonl"

#: 单文件上限（超过轮转到 .1）。5MB ≈ 一万多条，harvest 前足够。
DEFAULT_MAX_BYTES = 5 * 1024 * 1024


class ProblemLedger:
    """问题账本：内存环（给 snapshot 读数）+ JSONL 落盘（给 harvest 吃）。⛔ 单进程口径。"""

    def __init__(self) -> None:
        self._path = DEFAULT_PATH
        self._max_bytes = DEFAULT_MAX_BYTES
        self._ring: deque[dict] = deque(maxlen=200)
        self._enabled = True

    def configure(self, *, path: str | Path | None = None, max_bytes: int | None = None,
                  enabled: bool = True) -> None:
        """装配口（测试换 tmp 目录 / 运维换盘用）。`enabled=False` = 整格关闭（对话照常）。"""
        if path is not None:
            self._path = Path(path)
        if max_bytes is not None:
            self._max_bytes = int(max_bytes)
        self._enabled = bool(enabled)

    @property
    def path(self) -> Path:
        return self._path

    def record(self, kind: str, *, trace_id: str, content: str | None = None,
               **fields: object) -> bool:
        """记一笔。`fields` 收意图路由读数（intent/rule/finishReason/totalMs/error…）。
        返回「是否真落了盘」；⛔ 任何失败只 WARNING，绝不外抛。"""
        if kind not in KINDS:
            LOGGER.warning("problems: 未知 kind %r ⇒ 照记（但别让它流浪到集合外）", kind)
        entry: dict = {
            "ts": datetime.now(timezone.utc).isoformat(timespec="seconds"),
            "kind": kind,
            "traceId": trace_id,
            "content": (content or "")[:CONTENT_CHARS],
        }
        entry.update({k: v for k, v in fields.items() if v is not None})
        entry = redact(entry)
        self._ring.append(entry)
        if not self._enabled:
            return False
        try:
            self._rotate_if_needed()
            self._path.parent.mkdir(parents=True, exist_ok=True)
            with self._path.open("a", encoding="utf-8") as f:
                f.write(json.dumps(entry, ensure_ascii=False) + "\n")
            return True
        except Exception as e:
            LOGGER.warning("problems: 落盘失败（只留内存环）：%s: %s", type(e).__name__, e)
            return False

    def load(self) -> list[dict]:
        """读全量（harvest 用）。坏行跳过并 WARNING —— 文件是 append-only 的账，不许一行坏全盘读不出。"""
        if not self._enabled or not self._path.exists():
            return []
        out: list[dict] = []
        try:
            for line in self._path.read_text(encoding="utf-8").splitlines():
                line = line.strip()
                if not line:
                    continue
                try:
                    out.append(json.loads(line))
                except json.JSONDecodeError:
                    LOGGER.warning("problems: 坏行跳过（%.40s…）", line)
        except Exception as e:
            LOGGER.warning("problems: 账本读不出（%s: %s）⇒ 当空账", type(e).__name__, e)
        return out

    def save(self, rows: list[dict]) -> bool:
        """整份重写（harvest 标记 `harvested` 后回写用）。临时文件 + 替换，不落半个文件的账。"""
        if not self._enabled:
            return False
        try:
            tmp = self._path.with_suffix(".jsonl.tmp")
            tmp.parent.mkdir(parents=True, exist_ok=True)
            with tmp.open("w", encoding="utf-8") as f:
                for row in rows:
                    f.write(json.dumps(row, ensure_ascii=False) + "\n")
            tmp.replace(self._path)
            return True
        except Exception as e:
            LOGGER.warning("problems: 账本回写失败：%s: %s", type(e).__name__, e)
            return False

    def snapshot(self) -> dict[str, int]:
        """进程内读数：按 kind 的计数（判据/运维看一眼用）。⛔ 它只看**内存环**，不是全量账。"""
        out: dict[str, int] = {}
        for row in self._ring:
            out[row["kind"]] = out.get(row["kind"], 0) + 1
        return out

    def reset(self) -> None:
        """测试口：清内存环。⛔ 不动磁盘文件（测试用 tmp 路径隔离）。"""
        self._ring.clear()

    def _rotate_if_needed(self) -> None:
        try:
            if self._path.exists() and self._path.stat().st_size >= self._max_bytes:
                backup = self._path.with_suffix(".jsonl.1")
                self._path.replace(backup)          # Path.replace 自带覆盖：旧 .1 直接被顶掉
                LOGGER.warning("problems: 账本超过 %d 字节 ⇒ 轮转到 %s", self._max_bytes, backup.name)
        except Exception as e:  # 轮转失败不记账中断
            LOGGER.warning("problems: 轮转失败（照常追加）：%s: %s", type(e).__name__, e)


#: 进程内单例。⛔ 别在别处再 new 一个 —— 那会得到第二份账（与 cost.LEDGER 同一条纪律）。
PROBLEMS = ProblemLedger()


def record_problem(kind: str, **kwargs: object) -> bool:
    """调用点唯一要写的一行（与 cost.record_usage 同款封装）。"""
    return PROBLEMS.record(kind, **kwargs)
