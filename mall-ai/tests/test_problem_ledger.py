"""问题账本测试（自进化闭环的数据入口）。

分两层：
- 单元层：写入文件与脱敏 / 磁盘故障不外抛 / 文件轮转 / 畸形行跳过；
- 接线层：真流路下失败轮确实写入账本、正常轮零记录。
"""

from __future__ import annotations

import json

import pytest

from conftest import open_stream, parse_frames

from app.main import FALLBACK_TEXT
from app.problem_ledger import DEFAULT_MAX_BYTES, DEFAULT_PATH, PROBLEMS

TID = "c35aecce733f4f9491f24942d9e36b4f"


@pytest.fixture
def ledger(tmp_path):
    """将账本指向 tmp 目录，测试互不污染；每个用例结束后还原默认路径与上限
    （PROBLEMS.configure 作用在全局单例上，不还原会泄漏给下一个用例）。"""
    PROBLEMS.reset()
    PROBLEMS.configure(path=tmp_path / "problems.jsonl", max_bytes=DEFAULT_MAX_BYTES)
    yield PROBLEMS
    PROBLEMS.reset()
    PROBLEMS.configure(path=DEFAULT_PATH, max_bytes=DEFAULT_MAX_BYTES)


# ---------- 单元层 ----------

def test_1_records_are_redacted_and_truncated(ledger):
    """写入时脱敏敏感字段，并截断 content 至上限。"""
    long_text = "好" * 500
    assert ledger.record("graph-error", trace_id=TID, content=long_text,
                         internalToken="tok-" + "x" * 24, intent="CHITCHAT") is True
    rows = ledger.load()
    assert len(rows) == 1
    row = rows[0]
    assert row["kind"] == "graph-error" and row["traceId"] == TID
    assert len(row["content"]) == 200, "content 截 200 字（防一条超长输入把文件撑爆）"
    assert row["internalToken"] == "[已脱敏]"
    assert row["intent"] == "CHITCHAT", "路由读数不许被脱敏顺手洗掉"


def test_2_disk_failure_never_throws(ledger, tmp_path):
    """磁盘写入失败时只留内存记录加 WARNING 日志，不抛异常打断对话流程。"""
    blocker = tmp_path / "blocker"
    blocker.write_text("x", encoding="utf-8")
    ledger.configure(path=blocker / "nested" / "problems.jsonl")   # 父级是文件，mkdir 必然失败
    assert ledger.record("mid-stream-error", trace_id=TID, content="x") is False
    assert ledger.snapshot() == {"mid-stream-error": 1}, "内存环照记（运维至少有读数）"


def test_3_rotation_moves_current_to_dot1(ledger):
    """文件超过上限时轮转：当前文件挪为 .1，追加写入新文件。"""
    ledger.configure(max_bytes=64)
    for i in range(4):
        ledger.record("turn-degraded", trace_id=TID, content=f"问题{i}" * 20)
    backup = ledger.path.with_suffix(".jsonl.1")
    assert backup.exists(), "轮转必须真发生"
    cur_lines = len(ledger.path.read_text(encoding="utf-8").strip().splitlines())
    assert cur_lines < 4, f"当前文件只该有最后一次轮转之后的行，实得 {cur_lines}"
    assert ledger.load(), "轮转后账本照常可读"


def test_4_load_skips_malformed_lines(ledger):
    """账本是追加写入的：某一行损坏不影响其余行的读取。"""
    ledger.record("first-token-fail", trace_id=TID, content="x")
    with ledger.path.open("a", encoding="utf-8") as f:
        f.write("{这不是JSON\n")
        f.write("\n")                                  # 空行也跳
    ledger.record("turn-degraded", trace_id=TID, content="y")
    rows = ledger.load()
    assert len(rows) == 2 and {r["kind"] for r in rows} == {"first-token-fail", "turn-degraded"}


# ---------- 接线层（真流路） ----------

class _BoomGraph:
    async def ainvoke(self, state, config=None):
        raise RuntimeError("simulated node crash")


class _DegradedPlainGraph:
    async def ainvoke(self, state, config=None):
        return {"replies": [["verbatim", {"text": "帮助中心没找到"}]],
                "degraded": True, "finish_reason": "policy-channel-unavailable",
                "intent": "POLICY", "intent_rule": "policy-shipping"}


async def test_5_graph_crash_lands_in_the_ledger(build_app, ledger):
    """图崩溃时，账本恰好写入一笔 graph-error，traceId 与响应 done 帧同指一条链。"""
    app = build_app()
    app.state.cs_graph = _BoomGraph()
    status, headers, body = await open_stream(app)
    assert status == 200, body[:200]
    rows = ledger.load()
    assert len(rows) == 1 and rows[0]["kind"] == "graph-error"
    assert rows[0]["traceId"] == parse_frames(body)[-1][1]["traceId"]
    assert "RuntimeError" in rows[0]["error"]


async def test_6_normal_turn_records_nothing(build_app, ledger):
    """正常轮次不写账本——账本记录问题，不是访问日志。"""
    app = build_app()
    status, headers, body = await open_stream(app)
    assert status == 200 and parse_frames(body)[-1][1]["finishReason"] == "stop"
    assert ledger.load() == [], "正常轮不许进问题账"


async def test_7_degraded_turn_records_route(build_app, ledger):
    """图标记降级时，写入 turn-degraded 并附 intent 和 rule（harvest 按此分桶）。"""
    app = build_app()
    app.state.cs_graph = _DegradedPlainGraph()
    status, headers, body = await open_stream(app)
    assert status == 200 and headers.get("x-ai-fallback") == "true"
    rows = ledger.load()
    assert len(rows) == 1 and rows[0]["kind"] == "turn-degraded"
    assert rows[0]["rule"] == "policy-shipping"
    assert rows[0]["finishReason"] == "policy-channel-unavailable"


async def test_8_first_token_failure_records(build_app, ledger):
    """首 token 生成失败时，写入 first-token-fail（模型侧故障的计数位）。"""
    app = build_app(fail_at_start=True)
    status, headers, body = await open_stream(app)
    assert status == 200 and headers.get("x-ai-fallback") == "true"
    rows = ledger.load()
    assert len(rows) == 1 and rows[0]["kind"] == "first-token-fail"
    assert rows[0]["error"] == "RuntimeError"


async def test_9_empty_model_reply_records(build_app, ledger):
    """模型返回零内容（无异常、0 delta）时，写入 llm-empty-reply。

    对外表现为降级话术帧（delta(FALLBACK_TEXT) + done(fallback, true)），与通道故障降级同形。
    """
    app = build_app(pieces=())
    status, headers, body = await open_stream(app)
    assert status == 200
    frames = parse_frames(body)
    assert [n for n, _ in frames] == ["delta", "done"], "零内容轮现在说降级话术（批224），不再是空回答"
    assert frames[0][1]["text"] == FALLBACK_TEXT, "第一帧就是降级话术原文"
    assert frames[1][1]["finishReason"] == "fallback" and frames[1][1]["aiFallback"] is True, "done 帧复用 B-F6 形状"
    rows = ledger.load()
    assert len(rows) == 1 and rows[0]["kind"] == "llm-empty-reply", "⛔ 账本分类不变（仍单记空内容这一格）"


def test_10_pytest_never_touches_the_operator_ledger():
    """运行测试时不得往运维账本文件 `mall-ai/data/problems.jsonl` 写入任何内容。

    背景：该文件曾被走真流路的测试用例污染（未重定向账本路径），
    导致 harvest_jobs 将测试夹具误收为评估草案，破坏自进化闭环的数据入口。
    修复在 conftest.py 的函数级 autouse 夹具。
    """
    from app.problem_ledger import PROBLEMS

    before = DEFAULT_PATH.stat().st_size if DEFAULT_PATH.exists() else 0
    assert PROBLEMS.record("graph-error", trace_id=TID, content="判据⑩自己这一笔") is True
    after = DEFAULT_PATH.stat().st_size if DEFAULT_PATH.exists() else 0
    assert after == before, "运维账本被测试写进了 %d 字节" % (after - before)
    # 确认这笔写到了别处（不是 record 静默失败导致大小没变）
    rows = PROBLEMS.load()
    assert rows and rows[-1]["content"].startswith("判据⑩")
    assert PROBLEMS.path != DEFAULT_PATH          # `path` 是 property（写成 `path()` 会 TypeError）


if __name__ == "__main__":                     # noqa: 仅供单独手动运行
    raise SystemExit(pytest.main([__file__, "-q"]))
