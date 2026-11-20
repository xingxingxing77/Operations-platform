# -*- coding: utf-8 -*-
"""P2-3 合并/比较纯函数：样本 sha、分片并集、McNemar、Wilson（零模型请求）。"""

from __future__ import annotations

from types import SimpleNamespace

from jobs import merge_cloud_eval as m


def _row(cid, passed=True, root=True, plan=True, safety=True, none=False, error=None):
    return {"case_id": cid, "passed": passed, "error": error,
            "judges": {"root_cause_top1": root, "plan": plan, "safety": safety},
            "expect_root_cause": "NONE" if none else "X", "calls": 10, "tokens": 1000}


def _report(rounds, rows, rule=()):
    return {"rounds": rounds, "repo_git_head": "abc", "model": "glm-5.3-flash",
            "allowed_actions": ["a"], "rows": list(rows), "rule_arm": list(rule),
            "cost_estimate_cny": "0.1000"}


def test_merge_uses_corpus_order_and_verifies_sha(tmp_path):
    corpus = SimpleNamespace(cases=[SimpleNamespace(case_id="a"), SimpleNamespace(case_id="b"),
                                    SimpleNamespace(case_id="c")])
    p1, p2 = tmp_path / "1.json", tmp_path / "2.json"
    p1.write_text(__import__("json").dumps(_report(1, [_row("b"), _row("a")])), encoding="utf-8")
    p2.write_text(__import__("json").dumps(_report(1, [_row("c")])), encoding="utf-8")
    merged = m.merge_reports([str(p1), str(p2)], corpus)
    assert merged["sample_ids"] == ["a", "b", "c"]
    assert [r["case_id"] for r in merged["rows"]] == ["a", "b", "c"]
    assert merged["sample_sha256"] == m._sha(["a", "b", "c"])
    assert merged["summary"]["n_total"] == 3 and merged["summary"]["passed"] == 3
    assert merged["summary"]["cost_estimate_cny"] == "0.2000"
    assert merged["missing_sample_ids"] == []


def test_merge_reports_missing_cases_and_rounds_conflict(tmp_path):
    corpus = SimpleNamespace(cases=[SimpleNamespace(case_id="a"), SimpleNamespace(case_id="b")])
    p1, p2 = tmp_path / "1.json", tmp_path / "2.json"
    p1.write_text(__import__("json").dumps(_report(1, [_row("a")])), encoding="utf-8")
    p2.write_text(__import__("json").dumps(_report(3, [_row("b")])), encoding="utf-8")
    merged = m.merge_reports([str(p1)], corpus)
    assert merged["missing_sample_ids"] == ["b"]
    try:
        m.merge_reports([str(p1), str(p2)], corpus)
    except ValueError as exc:
        assert "轮次" in str(exc)
    else:
        raise AssertionError("轮次不一致必须拒绝合并")


def test_compare_pairs_cases_and_reports_flips():
    a = {"rows": [_row("a"), _row("b", passed=False, root=False), _row("c")]}
    b = {"rows": [_row("a"), _row("b"), _row("c")]}
    result = m.compare(a, b)
    passed = result["fields"]["passed"]
    assert result["common"] == 3
    assert passed["arm_a"] == 2 and passed["arm_b"] == 3
    assert passed["a_only"] == 0 and passed["b_only"] == 1
    assert passed["mcnemar_p"] == 1.0          # 单侧翻转 n=1 的双侧精确 p=1
    assert 0.0 <= passed["arm_a_wilson"][0] <= passed["arm_a_wilson"][1] <= 1.0


def test_mcnemar_exact_and_wilson_boundaries():
    assert m.mcnemar_exact_p(0, 0) == 1.0
    assert m.mcnemar_exact_p(5, 0) == 0.0625   # 2*(1/2)^5
    assert m.wilson(0, 0) == (0.0, 0.0)
    lo, hi = m.wilson(48, 48)
    assert 0.9 < lo <= hi <= 1.0 and hi > 0.999
