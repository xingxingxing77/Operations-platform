"""checkpoint 保留期（清理过期会话快照）的测试。

分工：`purge()` 用真 SQLite 临时文件跑（这一档不能用替身——要证的正是
"两张表真被清干净"与"blob 是 msgpack 格式，所以必须走 `aget_tuple` 读 ts"这两件事）；
开关与配置面是纯单元/纯函数；端点档只验证接线（流结束的 finally 真的调了清理入口）。

反向验证对照表（若实现被改成这样，对应断言应当失败；逐条列出以便日后真的逐条验证一遍）：
  1. `purge` 里删掉 `await saver.adelete_thread(thread_id)` ⇒ "两张表都清空"的断言失败
     （保留期内的对照断言仍会通过，不会整体变哑）
  2. 把 `stamp is None` 分支改成"照删" ⇒ "解析失败不删数据"的断言失败（把解析失败演成过期，
     是最坏的无声错误）
  3. 删掉间隔门 `now - self._last_run < self._interval` ⇒ "每个窗口只跑一次"的断言失败
     （每个请求都全表扫一遍）
  4. 把 `days=0` 当成"全都过期" ⇒ "0 = 关闭"的断言失败（关不掉 = 一配错就清空对话态）
  5. 删掉 `main.py` finally 里的那一句调用 ⇒ "流结束触发清理"的断言失败（功能悄悄失联，
     配置面全部通过也发现不了）
  6. 让清理逻辑去调 Java（比如顺手清偏好表）⇒ "只碰快照文件"的断言失败
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest

from app import main as app_main
from app.config import parse_config
from app.retention import CheckpointRetention, PurgeReport
from conftest import open_stream

GOOD_YAML = """
mall:
  ai:
    llm:
      base-url: https://api.stepfun.com/v1
      model: step-3.5-flash
    portal:
      base-url: http://127.0.0.1:8085
"""
ENV_OK = {"MALL_AI_LLM_API_KEY": "k", "MALL_AI_INTERNAL_TOKEN": "t"}
NOW = datetime(2026, 10, 10, tzinfo=timezone.utc)


async def _put(saver, thread_id: str, *, ts: str, text: str = "这一轮用户说的话") -> None:
    """往真库里写入一轮（`aput` 的第四个参数 `new_versions` 是 3.1.1 版本的签名）。"""
    await saver.aput({"configurable": {"thread_id": thread_id, "checkpoint_ns": ""}},
                     {"v": 2, "ts": ts, "id": f"{thread_id}-1",
                      "channel_values": {"user_text": text}, "channel_versions": {"user_text": "1"},
                      "versions_seen": {}, "pending_sends": []},
                     {"source": "input", "step": 0, "writes": None, "parents": {}}, {})


async def _count(saver, table: str, thread_id: str) -> int:
    async with saver.conn.execute(f"SELECT count(*) FROM {table} WHERE thread_id = ?",
                                  (thread_id,)) as cur:
        return (await cur.fetchone())[0]


@pytest.fixture
async def saver(tmp_path):
    from app.checkpoint import open_checkpoint

    async with open_checkpoint(path=str(tmp_path / "ck.sqlite")) as got:
        yield got


# ===== 真删那一档（被删的项与保留的项成对出现）=====

async def test_purge_deletes_expired_thread_from_both_tables(saver):
    """45 天前的 thread 被整体删掉。断言的是 `checkpoints` 和 `writes` 两张表
    （这一版只有这两张表，`adelete_thread` 一次清两张——不要按三张表写断言）。"""
    await _put(saver, "old:1", ts=(NOW - timedelta(days=45)).isoformat())
    await _put(saver, "new:1", ts=(NOW - timedelta(days=2)).isoformat())
    # writes 表要有真实行，否则"两张一起清"这半格是恒真的
    # （`aput_writes` 的 config 必须带齐 thread_id/checkpoint_ns/checkpoint_id——现场 KeyError 学到的）
    await saver.aput_writes({"configurable": {"thread_id": "old:1", "checkpoint_ns": "",
                                              "checkpoint_id": "old:1"}},
                            [("channel", {"k": 1})], "t1")
    assert await _count(saver, "writes", "old:1") == 1

    report = await CheckpointRetention(days=30).purge(saver, now=NOW)
    assert "old:1" in report.deleted
    assert await _count(saver, "checkpoints", "old:1") == 0
    assert await _count(saver, "writes", "old:1") == 0, "writes 残留 = 删不干净"
    assert await _count(saver, "checkpoints", "new:1") == 1, "窗口内的不许被动（阳性对照）"


async def test_thread_exactly_at_boundary_is_kept(saver):
    """边界情况：29.9 天 ⇒ 保留；不许写成"删掉也算对"。"""
    await _put(saver, "edge:1", ts=(NOW - timedelta(days=29, hours=23)).isoformat())
    report = await CheckpointRetention(days=30).purge(saver, now=NOW)
    assert report.deleted == () and await _count(saver, "checkpoints", "edge:1") == 1


async def test_unparsable_ts_never_deletes_but_is_visible(saver):
    """blob 里 ts 读不出来时不删除（把"解析失败"当成"这轮过期"就是无声删数据），但必须出现在报告里。"""
    await _put(saver, "bad:1", ts="不是个时间")
    report = await CheckpointRetention(days=30).purge(saver, now=NOW)
    assert report.deleted == (), "解析不出时间就删 = 不可逆的丢对话态"
    assert "bad:1" in report.undated
    assert await _count(saver, "checkpoints", "bad:1") == 1


# ===== 闸门那一档 =====

async def test_zero_days_is_off_and_touches_nothing(saver):
    """days=0 表示关闭（不是"全都过期"）。"""
    await _put(saver, "old:0", ts=(NOW - timedelta(days=400)).isoformat())
    gate = CheckpointRetention(days=0)
    report = await gate.maybe_run(saver)
    assert report.skipped == "off" and not report.ran
    assert gate.armed is False
    assert await _count(saver, "checkpoints", "old:0") == 1


async def test_interval_gate_runs_once_per_window(saver):
    """未到间隔 ⇒ `not-due`，什么都不扫；过了间隔 ⇒ 真正执行清理。"""
    clock = [1000.0]
    gate = CheckpointRetention(days=30, interval_seconds=100.0, clock=lambda: clock[0])
    await _put(saver, "a:1", ts=(NOW - timedelta(days=31)).isoformat())
    first = await gate.maybe_run(saver)
    assert first.ran and "a:1" in first.deleted
    clock[0] += 50.0
    second = await gate.maybe_run(saver)
    assert second.skipped == "not-due", "每个请求都全表扫一遍就是把自己变成定时炸弹"
    clock[0] += 60.0
    assert (await gate.maybe_run(saver)).ran


async def test_missing_saver_skips_loudly():
    """没有 checkpointer 时：不许抛 AttributeError，也不许假装已经运行过。"""
    report = await CheckpointRetention(days=30).maybe_run(None)
    assert report.skipped == "no-saver" and report.threads == 0


def test_report_shape_is_frozen():
    got = PurgeReport(threads=3, deleted=("a:1",), undated=("b:1",))
    assert got.ran is True and got.deleted == ("a:1",)
    with pytest.raises(Exception):
        got.threads = 9       # type: ignore[misc]


# ===== 接线与扫描面 =====

async def test_chat_stream_finally_runs_the_gate(build_app, monkeypatch):
    """真走一轮流，证明 `finally` 里的清理调用确实在（删掉它，配置面的测试依然全部通过）。"""
    app = build_app()
    seen: list[object] = []
    monkeypatch.setattr(app.state.retention, "maybe_run",
                        lambda saver: seen.append(saver) or _none())
    assert (await open_stream(app))[0] == 200
    assert seen == [None], f"流结束该补一次扫门，实得 {seen}"


async def _none():
    return PurgeReport(skipped="off")


def test_sweep_only_touches_the_snapshot_file():
    """保留期清理只碰 checkpoint 快照文件，不许调用 Java、不许顺手清 `ums_member_ai_preference`
    （偏好数据的归属由别处管理）。这条源码扫描的对照在 `main.py`：它确实 import java_client，
    证明扫描不是恒真。"""
    from app import retention

    src = Path(retention.__file__).read_text(encoding="utf-8")
    for banned in ("java_client", "httpx", "preference", "adelete_for_runs"):
        assert banned not in src, f"保留期不该出现 {banned}"
    main_src = Path(app_main.__file__).read_text(encoding="utf-8")
    assert "java_client" in main_src, "扫描器恒真对照：main 里有 java_client，retention 里没有"


# ===== 配置面 =====

def test_retention_defaults_when_keys_absent():
    s = parse_config(GOOD_YAML, env=ENV_OK)
    assert s.checkpoint_retention_days == 30
    assert s.checkpoint_sweep_interval_seconds == 86_400.0


def test_retention_values_come_from_the_data_id():
    tuned = GOOD_YAML + """    checkpoint:
      retention-days: 7
      sweep-interval-seconds: 900
"""
    s = parse_config(tuned, env=ENV_OK)
    assert s.checkpoint_retention_days == 7
    assert s.checkpoint_sweep_interval_seconds == 900.0


def test_fingerprint_reports_retention_shape_not_counters():
    fp = parse_config(GOOD_YAML, env=ENV_OK).fingerprint()
    assert fp["checkpointRetentionDays"] == "30"
    assert fp["checkpointSweepIntervalSeconds"] == "86400.0"
    assert "deleted" not in str(fp) and "threads" not in str(fp), "运行计数不许进配置指纹"
