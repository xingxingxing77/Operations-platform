"""问题账本测试（MallOps 排障的数据入口）。

单元层：写入文件与脱敏 / 磁盘故障不外抛 / 文件轮转 / 畸形行跳过。
历史上还有一层"接线层"（真对话流路下失败轮写入账本），随 C 端对话链剔除（2026-11-08）；
账本模块本身保留，仍有 jobs 与运维读数消费。
"""

from __future__ import annotations

import pytest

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
    """磁盘写入失败时只留内存记录加 WARNING 日志，不抛异常打断调用方。"""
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


def test_10_pytest_never_touches_the_operator_ledger():
    """运行测试时不得往运维账本文件 `mall-ai/data/problems.jsonl` 写入任何内容。

    背景：该文件曾被走真流路的测试用例污染（未重定向账本路径），
    导致收编作业将测试夹具误收为评估草案，破坏闭环的数据入口。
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
