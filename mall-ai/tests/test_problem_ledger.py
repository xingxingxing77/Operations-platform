"""批207 判据：问题账本（自进化闭环的数据入口）。

分两层：
- **单元层**（判据①~④）：落盘+脱敏 / 磁盘坏了不抛 / 轮转 / 未知 kind 不吞；
- **接线层**（判据⑤~⑨，本批的重头）：真流路上失败轮**真的进账**、正常轮**零记录** ——
  账本写好了没人调 = 死代码，97 条判据全绿也白搭（批70 的教训，`test_reachability.py` 的由来）。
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
    """账本指到 tmp：测试互不污染，跑完还原默认路径与上限（🔴 单例上的 configure 是全局的，
    不还原会泄漏给下一个用例 —— test_3 那个 max_bytes=64 就这样把 test_4 的第一笔轮转没了）。"""
    PROBLEMS.reset()
    PROBLEMS.configure(path=tmp_path / "problems.jsonl", max_bytes=DEFAULT_MAX_BYTES)
    yield PROBLEMS
    PROBLEMS.reset()
    PROBLEMS.configure(path=DEFAULT_PATH, max_bytes=DEFAULT_MAX_BYTES)


# ---------- 单元层 ----------

def test_1_records_are_redacted_and_truncated(ledger):
    """判据① 落盘 + 出门脱敏 + content 截断。"""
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
    """判据② 账本挂了就是挂了：文件写不进 ⇒ 只留内存环 + WARNING，⛔ 绝不外抛打断对话。"""
    blocker = tmp_path / "blocker"
    blocker.write_text("x", encoding="utf-8")
    ledger.configure(path=blocker / "nested" / "problems.jsonl")   # 父级是文件 ⇒ mkdir 必败
    assert ledger.record("mid-stream-error", trace_id=TID, content="x") is False
    assert ledger.snapshot() == {"mid-stream-error": 1}, "内存环照记（运维至少有读数）"


def test_3_rotation_moves_current_to_dot1(ledger):
    """判据③ 轮转：超过上限 ⇒ 现文件挪 .1，追加继续在新文件。"""
    ledger.configure(max_bytes=64)
    for i in range(4):
        ledger.record("turn-degraded", trace_id=TID, content=f"问题{i}" * 20)
    backup = ledger.path.with_suffix(".jsonl.1")
    assert backup.exists(), "轮转必须真发生"
    cur_lines = len(ledger.path.read_text(encoding="utf-8").strip().splitlines())
    assert cur_lines < 4, f"当前文件只该有最后一次轮转之后的行，实得 {cur_lines}"
    assert ledger.load(), "轮转后账本照常可读"


def test_4_load_skips_malformed_lines(ledger):
    """判据④ 账是 append-only：一行坏不许全盘读不出。"""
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
    """判据⑤ 接线：图崩 ⇒ 账本恰一笔 graph-error，traceId 与 done 帧同指一条链。"""
    app = build_app()
    app.state.cs_graph = _BoomGraph()
    status, headers, body = await open_stream(app)
    assert status == 200, body[:200]
    rows = ledger.load()
    assert len(rows) == 1 and rows[0]["kind"] == "graph-error"
    assert rows[0]["traceId"] == parse_frames(body)[-1][1]["traceId"]
    assert "RuntimeError" in rows[0]["error"]


async def test_6_normal_turn_records_nothing(build_app, ledger):
    """判据⑥ 阳性对照：正常轮**零记录** —— 账是问题清单，不是访问日志。"""
    app = build_app()
    status, headers, body = await open_stream(app)
    assert status == 200 and parse_frames(body)[-1][1]["finishReason"] == "stop"
    assert ledger.load() == [], "正常轮不许进问题账"


async def test_7_degraded_turn_records_route(build_app, ledger):
    """判据⑦：图自己标降级 ⇒ turn-degraded，带 intent/rule（harvest 分桶靠它）。"""
    app = build_app()
    app.state.cs_graph = _DegradedPlainGraph()
    status, headers, body = await open_stream(app)
    assert status == 200 and headers.get("x-ai-fallback") == "true"
    rows = ledger.load()
    assert len(rows) == 1 and rows[0]["kind"] == "turn-degraded"
    assert rows[0]["rule"] == "policy-shipping"
    assert rows[0]["finishReason"] == "policy-channel-unavailable"


async def test_8_first_token_failure_records(build_app, ledger):
    """判据⑧：首 token 失败 ⇒ first-token-fail（模型侧那类故障的计数位）。"""
    app = build_app(fail_at_start=True)
    status, headers, body = await open_stream(app)
    assert status == 200 and headers.get("x-ai-fallback") == "true"
    rows = ledger.load()
    assert len(rows) == 1 and rows[0]["kind"] == "first-token-fail"
    assert rows[0]["error"] == "RuntimeError"


async def test_9_empty_model_reply_records(build_app, ledger):
    """判据⑨：模型零内容（无异常 0 delta）⇒ llm-empty-reply —— llm.py:63 那格"静默回空"从此有账。

    🔴 批224 形状翻面（旧钉「形状不变：只有 done 帧（改形状另立批）」的原文留档在批224 日志）：
    对外从「空 done(stop)」改成**降级话术帧**（delta(FALLBACK_TEXT) + done(fallback, true)，与 B-F6 两支同形）。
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
    """判据⑩（批211 活体枪）：跑判据⛔ 不许往运维账本 `mall-ai/data/problems.jsonl` 里写一笔。

    活体现场：那份文件里躺着 **10 行**夹具字符串（`content=你好呀`、`error=RuntimeError: simulated node crash`）
    —— 是 `test_graph_fallback.py` 那批走真流路的用例没重定向留下的假轮次，而 `jobs/harvest_cases`
    会照单收敛成评估草案 ⇒ **自进化闭环的数据入口被自家测试污染**。修在 `conftest.py` 的函数级 autouse 兜底。
    🔴 变异：删掉那枚 autouse 夹具 ⇒ 本条第一格红（记录会落回真文件，size 变大）。
    """
    from app.problem_ledger import PROBLEMS

    before = DEFAULT_PATH.stat().st_size if DEFAULT_PATH.exists() else 0
    assert PROBLEMS.record("graph-error", trace_id=TID, content="判据⑩自己这一笔") is True
    after = DEFAULT_PATH.stat().st_size if DEFAULT_PATH.exists() else 0
    assert after == before, "运维账本被测试写进了 %d 字节" % (after - before)
    # 阳性对照：这笔确实记到了别处（⛔ 不是"record 静默失败"造成的没变大）
    rows = PROBLEMS.load()
    assert rows and rows[-1]["content"].startswith("判据⑩")
    assert PROBLEMS.path != DEFAULT_PATH          # `path` 是 property（写成 `path()` 会 TypeError）


if __name__ == "__main__":                     # noqa: 只给手工单跑用
    raise SystemExit(pytest.main([__file__, "-q"]))
