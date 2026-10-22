"""问题统计工具（jobs/problem_stats.py：零结果率 / 降级率的取法）的单元测试。

这个工具最危险的失效方式不是报错，而是静默输出 0：正则不匹配、日志级别不对、账本文件缺失，
三种情况都会打出一张"全部为 0"的报表。因此本文件的测试围绕三条：

1. 数值 0 与"未观测"必须是两种不同的输出；
2. 解析器必须配对照样本：同形状的日志行要能回数，并且字段值改变时计数跟着变；
3. 分类名逐字取自生产代码，工具不得自行新增分类名。
"""

from __future__ import annotations

import json
from pathlib import Path

from app.problem_ledger import KINDS
from jobs.problem_stats import (ZERO_RESULT_SUFFIX, ledger_counts, log_counts, main,
                                render)

ROOT = Path(__file__).resolve().parents[1]
TID = "0123456789abcdef0123456789abcdef"

#: 与生产日志行逐字同形状（`app/main.py:928`）。测试夹具只替换字段值，不改行结构。
TURN_LINE = ("2026-10-11 04:56:12,345 INFO [mall-ai] trace_id={tid} intent={intent} rule={rule} "
             "source={source} hit={hit} plan=llm finish={finish} retry=0 degraded={degraded} path=reply")
SEARCH_LINE = ("2026-10-11 04:56:13,000 INFO [mall-ai] trace_id={tid} 检索 corpus=product cacheHit=False "
               "rrfK=60 numCandidates=200 hits=10 rerankApplied={applied} rerankReason={reason} "
               "rerankCandidates=20 ticket_via=signed")


def _turn(**kw) -> str:
    d = {"tid": TID, "intent": "PRODUCT", "rule": "word-nearest", "source": "shop",
         "hit": "True", "finish": "shop-recommend", "degraded": "False"}
    d.update(kw)
    return TURN_LINE.format(**d)


def _search(**kw) -> str:
    d = {"tid": TID, "applied": "True", "reason": "None"}
    d.update(kw)
    return SEARCH_LINE.format(**d)


def _kind_line(text: str, kind: str) -> str:
    """按 kind 名取它那一行（表格用 `{kind:<18}` 补齐 ⇒ 不许拿 f"{kind} 0" 这种整串去比）。"""
    hits = [l for l in text.splitlines() if l.strip().startswith(kind + " ")]
    assert len(hits) == 1, (kind, text)
    return hits[0]


def test_turn_line_in_production_shape_is_parsed(tmp_path: Path) -> None:
    """对照样本：生产形状的一行必须被解析回数，且字段值改变时计数跟着变（只会输出 0 的解析器等于没解析）。"""
    log = tmp_path / "ai.log"
    log.write_text("\n".join([_turn(), _turn(finish="shop-not-found", hit="False"),
                              "完全无关的一行 uvicorn started"]), encoding="utf-8")
    got = log_counts([log])
    assert got["turnLines"] == 2, got
    assert got["byFinish"] == {"shop-recommend": 1, "shop-not-found": 1}, got["byFinish"]
    assert got["zeroResultTurns"] == 1 and got["hitFalseTurns"] == 1, got
    assert got["degradedTurns"] == 0, got


def test_degraded_turn_is_counted_by_finish(tmp_path: Path) -> None:
    """降级率的分子按生产代码现有的 finishReason 分档统计：不合并、不新造名字。"""
    log = tmp_path / "ai.log"
    log.write_text("\n".join([_turn(degraded="True", finish="policy-channel-unavailable",
                                    source="faq", hit="False"),
                              _turn(degraded="True", finish="shop-recommend")]), encoding="utf-8")
    got = log_counts([log])
    assert got["degradedTurns"] == 2, got
    assert got["degradedByFinish"] == {"policy-channel-unavailable": 1, "shop-recommend": 1}, got
    assert got["zeroResultTurns"] == 0, "policy-channel-unavailable 不是零结果，是通道断 ⇒ 两格不许并"


def test_unparsable_log_is_not_reported_as_zero_rate(tmp_path: Path) -> None:
    """解析不到每轮行时不产比率：报表必须写明"没解析到"，不得输出看似正常的 0 或比率。"""
    log = tmp_path / "ai.log"
    log.write_text("2026-10-11 04:56 INFO uvicorn running on :8000\n", encoding="utf-8")
    got = log_counts([log])
    assert got["turnLines"] == 0
    text = render(ledger_counts(tmp_path / "nope.jsonl"), got)
    assert "一条每轮行都没解析到" in text, text
    assert "降级率" not in text, "分母为 0 时不许打比率"


def test_rerank_fields_are_counted_by_reason(tmp_path: Path) -> None:
    """检索侧按 `rerankApplied`/`rerankReason` 计数：这是精排未生效原因分析的观测位，必须能分开统计。"""
    log = tmp_path / "ai.log"
    log.write_text("\n".join([_search(), _search(applied="False", reason="ConnectError"),
                              _search(applied="False", reason="ConnectError")]), encoding="utf-8")
    got = log_counts([log])
    assert got["rerankLines"] == 3, got
    assert got["rerankApplied"] == {"True": 1, "False": 2}, got
    assert got["rerankReasons"] == {"ConnectError": 2}, got


def test_missing_ledger_file_reports_unobserved_not_zero(tmp_path: Path) -> None:
    """账本文件不存在时，每个 kind 都要报"未观测"。把"没有文件"当成"零故障"是本工具最主要的失效方式。"""
    led = ledger_counts(tmp_path / "absent.jsonl")
    assert led["fileExists"] is False and led["rows"] == 0
    text = render(led, log_counts([]))
    for kind in KINDS:
        assert "未观测" in _kind_line(text, kind), (kind, text)
    assert "账本文件不存在" in text, text


def test_present_ledger_absent_kind_has_teeth(tmp_path: Path) -> None:
    """账本存在且某些 kind 有记录时，缺失 kind 报 0 才有意义；报表要把有记录的 kind 列出来作对照。"""
    p = tmp_path / "problems.jsonl"
    p.write_text(json.dumps({"ts": "2026-10-11T04:56:00+00:00", "kind": "turn-degraded",
                             "traceId": TID, "content": "预售多久发货",
                             "finishReason": "policy-channel-unavailable"}, ensure_ascii=False) + "\n"
                 + json.dumps({"ts": "2026-10-11T04:57:00+00:00", "kind": "channel-degraded",
                               "traceId": TID, "content": "我的订单呢",
                               "error": "PortalUnreachable"}, ensure_ascii=False) + "\n",
                 encoding="utf-8")
    led = ledger_counts(p)
    assert led["byKind"] == {"turn-degraded": 1, "channel-degraded": 1}, led
    assert led["finishByKind"] == {"turn-degraded": {"policy-channel-unavailable": 1}}, led
    assert led["errorByKind"] == {"channel-degraded": {"PortalUnreachable": 1}}, led
    text = render(led, log_counts([]))
    assert " 0" in _kind_line(text, "first-token-fail"), _kind_line(text, "first-token-fail")
    assert "channel-degraded, turn-degraded" in text, "阳性对照要把出现过的 kind 列出来"


def test_kind_outside_the_ledger_set_gets_its_own_bucket(tmp_path: Path) -> None:
    """`KINDS` 之外的 kind 不吞掉、不并进已知档位（与 app/cost.py 对未知类型单列一档的纪律一致）。"""
    p = tmp_path / "problems.jsonl"
    p.write_text(json.dumps({"ts": "2026-10-11T04:56:00+00:00", "kind": "something-new",
                             "traceId": TID, "content": "x"}) + "\n", encoding="utf-8")
    led = ledger_counts(p)
    assert led["offLedgerKinds"] == ["something-new"], led
    assert "账本外的 kind" in render(led, log_counts([]))


def test_zero_result_family_is_a_shape_not_a_new_name() -> None:
    """零结果一族只按生产 finishReason 的字面后缀识别（由 `app/agents/cs.py:226/:244` 产出的那两个值）。"""
    assert ZERO_RESULT_SUFFIX == "-not-found"
    for name in ("shop-not-found", "policy-not-found"):
        assert name.endswith(ZERO_RESULT_SUFFIX), name
    for name in ("policy-channel-unavailable", "shop-recommend", "policy-verbatim", "plain-llm"):
        assert not name.endswith(ZERO_RESULT_SUFFIX), name


def test_production_log_lines_still_carry_the_anchored_fields() -> None:
    """源码守护：解析依赖那两行日志的字段名与相对顺序，产品侧改动日志格式时必须同步更正这里。

    区分度来源：如果删掉检索行的 `rerankApplied=%s`，本条失败（观测位丢失）；
    如果把每轮行的 `degraded=` 挪到 `finish=` 之前，本条失败（解析器与生产日志的约定断裂）。
    """
    text = (ROOT / "app" / "main.py").read_text(encoding="utf-8")
    assert "rerankApplied=%s rerankReason=%s rerankCandidates=%d" in text, "检索行的三件必须还在"
    turn_anchor = "intent=%s rule=%s source=%s hit=%s plan=%s finish=%s retry=%s degraded=%s"
    assert turn_anchor in text, f"每轮行的字段顺序变了：{turn_anchor}"


def test_cli_end_to_end_prints_both_sources(tmp_path: Path) -> None:
    """CLI 端到端：账本 + 日志 + `--json` 正常时退出码 0；`--since` 格式非法时返回 2。"""
    led_path = tmp_path / "problems.jsonl"
    led_path.write_text(json.dumps({"ts": "2026-10-11T04:56:00+00:00", "kind": "first-token-fail",
                                    "traceId": TID, "content": "你好", "error": "ConnectError"},
                                   ensure_ascii=False) + "\n", encoding="utf-8")
    log = tmp_path / "ai.log"
    log.write_text(_turn(degraded="True", finish="shop-not-found", hit="False") + "\n", encoding="utf-8")
    assert main(["--ledger", str(led_path), "--log", str(log)]) == 0
    assert main(["--ledger", str(led_path), "--log", str(log), "--json"]) == 0
    assert main(["--ledger", str(led_path), "--since", "not-a-date"]) == 2
