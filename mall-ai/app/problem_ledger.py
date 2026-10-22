"""问题账本（自进化闭环的数据入口）：记录"出了什么问题"的本地事实清单。

约定四条：

1. 记什么：凡是"这一轮没按设计走"的对话轮都记一笔，按 kind 分类 ——
   `graph-error`（图内未捕获异常）/ `first-token-fail`（首 token 失败）/ `mid-stream-error`
   （流式响应中途异常）/ `llm-empty-reply`（模型返回零内容，即静默返回空回复的情况）/
   `channel-degraded`（Java 通道不可用）/ `turn-degraded`（图自身标记的降级，如检索通道断）。
   正常轮次零记录：这是问题清单，不是访问日志。
2. 脱敏后再写入本地文件：整条记录过 `security/redact.redact()`，`content` 截断到 200 字 ——
   本地文件也按"会被人读到"的标准写。
3. 永不抛出、永不打断对话：账本自身失败时该轮对话照常返回；文件写不进 ⇒ 只保留内存环并记 WARNING。
4. 数据只存进程内 + 本地 JSONL：跨进程聚合是另一件事；不写 MySQL，也不上报 Langfuse
   （trace 里已有 `degraded` 标记，这里存的是给 `jobs/harvest_cases.py` 用的原料）。

消费方：`jobs/harvest_cases.py`（把账本里的案例整理成 golden_set 草案，人工审核后进入回归集）。
"""

from __future__ import annotations

import json
import logging
from collections import deque
from datetime import datetime, timezone
from pathlib import Path

from app.security.redact import redact

LOGGER = logging.getLogger("mall-ai.problems")

#: 失败类型全集。新增 kind 必须同时在 main.py 有调用点，否则该类型计数永远是 0，容易被误读成"没发生过"。
KINDS: tuple[str, ...] = (
    "graph-error",       # 对话图/计划解析中的未捕获异常
    "first-token-fail",  # 首 token 失败（模型侧 429/超时/断连）
    "mid-stream-error",  # 流式响应中途异常（响应头已发出，done(error) 那条路径）
    "llm-empty-reply",   # 模型零内容（finishReason=stop 但 0 个 delta）
    "channel-degraded",  # Java 通道不可用（会员票无法校验）
    "turn-degraded",     # 图自身标记的降级（如 policy-channel-unavailable）
)

#: content 字段在记录里的截断长度（防止一条超长输入把文件撑爆）
CONTENT_CHARS = 200

#: 默认写入位置（mall-ai/data/problems.jsonl）。目录不存在会自动创建；写不进时只保留内存环。
DEFAULT_PATH = Path(__file__).resolve().parent.parent / "data" / "problems.jsonl"

#: 单文件大小上限（超过后轮转到 .1）。5MB 约一万多条，案例回收前足够用。
DEFAULT_MAX_BYTES = 5 * 1024 * 1024


class ProblemLedger:
    """问题账本：内存环（供 snapshot 统计）+ 本地 JSONL 文件（供 harvest 消费）。仅供单进程使用。"""

    def __init__(self) -> None:
        self._path = DEFAULT_PATH
        self._max_bytes = DEFAULT_MAX_BYTES
        self._ring: deque[dict] = deque(maxlen=200)
        self._enabled = True

    def configure(self, *, path: str | Path | None = None, max_bytes: int | None = None,
                  enabled: bool = True) -> None:
        """配置入口（测试换到临时目录 / 部署换存储路径时用）。`enabled=False` 时整体关闭写入，对话不受影响。"""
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
        """记一笔。`fields` 收意图路由等附加信息（intent/rule/finishReason/totalMs/error…）。
        返回是否真正写入了文件；任何写入失败只记 WARNING，绝不向外抛异常。"""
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
        """读取全部记录（harvest 使用）。坏行跳过并记 WARNING —— 文件是只追加的账本，一行损坏不应导致整体读不出。"""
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
        """整份重写（harvest 标记 `harvested` 后回写时用）。先写临时文件再替换，不会留下半个文件的记录。"""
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
        """进程内统计：按 kind 的记录计数（监控与测试快速查看用）。只统计内存环，不是文件全量。"""
        out: dict[str, int] = {}
        for row in self._ring:
            out[row["kind"]] = out.get(row["kind"], 0) + 1
        return out

    def reset(self) -> None:
        """测试用：清空内存环，不删除磁盘文件（测试应使用临时路径隔离）。"""
        self._ring.clear()

    def _rotate_if_needed(self) -> None:
        try:
            if self._path.exists() and self._path.stat().st_size >= self._max_bytes:
                backup = self._path.with_suffix(".jsonl.1")
                self._path.replace(backup)          # Path.replace 自带覆盖：旧 .1 直接被顶掉
                LOGGER.warning("problems: 账本超过 %d 字节 ⇒ 轮转到 %s", self._max_bytes, backup.name)
        except Exception as e:  # 轮转失败不中断写入
            LOGGER.warning("problems: 轮转失败（照常追加）：%s: %s", type(e).__name__, e)


#: 进程内单例。不要在别处再实例化一个 —— 那会得到第二份账本（与 cost.LEDGER 是同一条约定）。
PROBLEMS = ProblemLedger()


def record_problem(kind: str, **kwargs: object) -> bool:
    """调用点只需写这一行的封装（与 cost.record_usage 同款）。"""
    return PROBLEMS.record(kind, **kwargs)
