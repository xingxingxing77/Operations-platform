# -*- coding: utf-8 -*-
"""R4d 自适应轮次判定：先 1 轮，仍有 unknown/缺口才继续。"""

from __future__ import annotations

from app.agents.ops_diagnosis import adaptive_followup_allowed


class _H:
    def __init__(self, state):
        self.state = state


def test_first_round_always_allowed():
    assert adaptive_followup_allowed(rounds=0, hypotheses=[_H("unknown")], missing_evidence=[]) is True


def test_after_first_round_stops_when_all_concluded():
    assert adaptive_followup_allowed(
        rounds=1, hypotheses=[_H("supported"), _H("refuted")], missing_evidence=[]) is False


def test_after_first_round_continues_on_unknown():
    assert adaptive_followup_allowed(
        rounds=1, hypotheses=[_H("supported"), _H("unknown")], missing_evidence=[]) is True


def test_after_first_round_continues_on_missing_evidence():
    assert adaptive_followup_allowed(
        rounds=1, hypotheses=[_H("supported")], missing_evidence=["apply_id"]) is True


def test_dict_hypotheses_supported():
    assert adaptive_followup_allowed(
        rounds=1, hypotheses=[{"state": "supported"}], missing_evidence=[]) is False
