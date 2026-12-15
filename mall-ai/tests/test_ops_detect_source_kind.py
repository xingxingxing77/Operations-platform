# -*- coding: utf-8 -*-
"""C-P1/C-P3 来源分派判据：sql/http/metric 可执行，未实现来源显式报 `unsupported`。

metric 的计算判据在 `test_ops_metric_rules.py`；本文件只钉未实现的 log/trace 不伪装成功。
既有 20 条规则的扫描行为由 `test_ops_detect*.py` 原有用例守着（本文件不改它们）。
"""

from __future__ import annotations

import pytest

from app.ops_rules import RULES, Rule, source_kind_of
from jobs import ops_detect, ops_detect_daemon


def _rule(rule_id="X1", *, source="sql", source_kind=None, alias_of=None,
          window_seconds=None, threshold=None):
    """构造一条只用于分派测试的规则；没声明的字段用最小合法值。"""
    return Rule(
        rule_id=rule_id, domain="X", incident_type="TEST_TYPE", severity=3,
        object_name="oms_order", key_field="id", source=source, sql=None,
        params=(), title_tpl="test", tier="READ-ONLY", risk_level=0,
        repairable=False, impl_ref="tests/test_ops_detect_source_kind.py",
        alias_of=alias_of, source_kind=source_kind,
        window_seconds=window_seconds, threshold=threshold,
    )


def test_existing_rules_keep_legacy_source_and_new_fields_default():
    assert len(RULES) == 24
    for rule in RULES:
        if rule.rule_id in {"M1", "M2", "M3", "M4"}:
            assert rule.source == "metric" and rule.source_kind == "metric", rule.rule_id
            assert rule.window_seconds == 120 and rule.threshold is not None, rule.rule_id
            continue
        assert rule.source_kind is None, rule.rule_id
        assert rule.window_seconds is None and rule.threshold is None, rule.rule_id
        if rule.source in ("alias", "needs_grant"):
            continue
        expected = "http" if rule.source == "http" else "sql"
        assert source_kind_of(rule) == expected, rule.rule_id


def test_explicit_kind_wins_over_legacy_source():
    assert source_kind_of(_rule("M1", source_kind="metric")) == "metric"
    assert source_kind_of(_rule("H1", source="http")) == "http"
    assert source_kind_of(_rule("S1", source="sql")) == "sql"


def test_typo_source_kind_is_unsupported_not_silently_run():
    typo = _rule("M2", source_kind="metirc")

    rr = ops_detect.run_detection(object(), object(), None, rules=(typo,)).by_rule("M2")

    assert rr.status == "unsupported"
    assert "metirc" in rr.note


def test_alias_and_needs_grant_short_circuit_before_kind():
    alias = _rule("E9", source="alias", alias_of="A1", source_kind="metric")
    needs_grant = _rule("G9", source="needs_grant", source_kind="metric")

    report = ops_detect.run_detection(object(), object(), None,
                                      rules=(alias, needs_grant))

    assert report.by_rule("E9").status == "alias"
    assert report.by_rule("G9").status == "needs_grant"
    assert ops_detect.unsupported_count(report) == 0


def test_rule_ids_are_checked_against_injected_registry():
    metric = _rule("L1", source_kind="log")

    with pytest.raises(ValueError):
        ops_detect.run_detection(object(), object(), None, rules=(metric,), rule_ids=["A1"])

    report = ops_detect.run_detection(object(), object(), None, rules=(metric,), rule_ids=["L1"])
    assert [rr.rule_id for rr in report.rules] == ["L1"]


def test_unsupported_count_counts_every_unimplemented_kind():
    rules = (_rule("L1", source_kind="log"),
             _rule("T1", source_kind="trace"))

    report = ops_detect.run_detection(object(), object(), None, rules=rules)

    assert [rr.status for rr in report.rules] == ["unsupported", "unsupported"]
    assert ops_detect.unsupported_count(report) == 2


def test_unsupported_rules_make_exit_nonzero():
    """未实现来源不能只在报告里出现，还必须让调度退出非零。"""
    report = ops_detect.run_detection(
        object(), object(), None, rules=(_rule("L1", source_kind="log"),))

    assert ops_detect.failure_reason(report) == "unsupported"
    assert ops_detect.failed_exit_code(report) == 1


def test_zero_requests_does_not_mask_unsupported_exit():
    report = ops_detect.Report(rules=[
        ops_detect.RuleReport("M1", status="zero_requests"),
        ops_detect.RuleReport("L1", status="unsupported"),
    ])

    assert ops_detect.failure_reason(report) == "unsupported"
    assert ops_detect.failed_exit_code(report) == 1


def test_healthy_backlog_with_failed_stock_does_not_fail_round():
    """历史 FAILED 存量是告警读数；队列自身健康时不得让每轮检测退出失败。"""
    report = ops_detect.Report(backlog=ops_detect.BacklogReport(
        enqueued=2, done=2, pending=0, failed=3, status="ok"))

    assert ops_detect.failure_reason(report) == ""
    assert ops_detect.failed_exit_code(report) == 0


def test_daemon_marks_failure_when_only_unsupported_rules():
    """常驻任务账不得把"只有未实现规则"记成成功。"""
    report = ops_detect.run_detection(
        object(), object(), None, rules=(_rule("L1", source_kind="log"),))
    calls = []

    class _Health:
        def mark_success(self, job_id, instance):
            calls.append(("success", job_id, instance))

        def mark_failure(self, job_id, instance, reason):
            calls.append(("failure", job_id, instance, reason))

    reason = ops_detect_daemon.record_round_health(_Health(), "inst", report)

    assert reason == "unsupported"
    assert calls == [("failure", "ops_detect", "inst", "unsupported")]


def test_daemon_marks_success_when_round_is_clean():
    report = ops_detect.run_detection(
        object(), object(), None,
        rules=(_rule("E9", source="alias", alias_of="A1"),))
    calls = []

    class _Health:
        def mark_success(self, job_id, instance):
            calls.append(("success", job_id, instance))

        def mark_failure(self, job_id, instance, reason):
            calls.append(("failure", job_id, instance, reason))

    assert ops_detect_daemon.record_round_health(_Health(), "inst", report) == ""
    assert calls == [("success", "ops_detect", "inst")]
