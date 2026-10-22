"""query_rewrite_batch 预算闸门的离线测试（假 LLM、零真实请求）：先证明闸门能拦住，再验证放行行为。"""
import json
from pathlib import Path

import pytest

from jobs.query_rewrite_batch import Budget, parse_rewrite, run

POS = [{"id": f"anaphora-{i}", "kind": "anaphora", "expectDropped": False,
        "utterance": "这个多少钱", "goldRewrite": "耳机 跑步 这个多少钱",
        "prevProfile": {"category": "耳机", "scene": "跑步", "budget": 500}} for i in range(10)]
ALL = POS + [{"id": "cross-topic-1", "kind": "cross-topic", "expectDropped": True,
              "utterance": "那这款手机多少钱", "goldRewrite": "",
              "prevProfile": {"category": "耳机", "scene": "跑步", "budget": 500}}]


class FakeLlm:
    def __init__(self, pieces=("<rewrite>耳机 跑步 这款</rewrite>\n好的",), usage=None):
        self._pieces, self._usage = pieces, usage or {"prompt_tokens": 600, "completion_tokens": 120}
        self.last_usage, self.calls = {}, 0

    async def stream_text(self, messages, max_tokens=None):
        self.calls += 1
        for p in self._pieces:
            yield p
        self.last_usage = dict(self._usage)


@pytest.fixture
def cases_file(tmp_path):
    f = tmp_path / "multi_turn.json"
    f.write_text(json.dumps({"cases": ALL}, ensure_ascii=False), encoding="utf-8")
    return f


def test_dry_run_issues_zero_requests(monkeypatch, cases_file, tmp_path):
    import jobs.query_rewrite_batch as qb
    made = []
    monkeypatch.setattr(qb, "LlmStream", lambda *a, **k: made.append(1) or FakeLlm())
    rc = _run(qb, cases_file, tmp_path / "o.json", go=False)
    assert rc == 0 and made == []


def test_call_cap_stops_even_when_money_is_ample():
    """请求停在首 token 之前时 usage 不回填，只按金额会计漏，所以调用次数是独立的一道闸。"""
    b = Budget(max_cny=999.0, max_calls=3, max_tokens=200)
    b.calls = 3
    ok, reason = b.allow_next(50)
    assert not ok and "发数已达上限 3" in reason


def test_money_gate_stops_on_projection_and_price_has_teeth():
    b = Budget(max_cny=0.01, max_calls=100, max_tokens=200)
    b.spent = 0.0099
    ok, reason = b.allow_next(5_000)                 # 5k 输入 + 200 输出 ⇒ 投影越界
    assert not ok and "投影成本" in reason
    free = Budget(max_cny=0.01, max_calls=100, max_tokens=200, price_in=0.0, price_out=0.0)
    free.spent = 0.0099
    assert free.allow_next(5_000)[0], "单价归零后闸就不该拦 —— 反证这道闸真在用单价算"


def test_record_uses_actual_usage_not_the_estimate():
    b = Budget(max_cny=3.0, max_calls=10, max_tokens=200)
    spent = b.record({"prompt_tokens": 1000, "completion_tokens": 1000})
    assert round(spent, 6) == round(1000 * 0.7 / 1e6 + 1000 * 2.1 / 1e6, 6)
    assert b.calls == 1 and b.spent > 0


def test_parse_rewrite_three_shapes():
    assert parse_rewrite("<rewrite>耳机 跑步</rewrite>\n正文")[0] == "耳机 跑步"
    assert parse_rewrite("<rewrite>耳机 跑步</rewrite>\n正文")[1] is True
    assert parse_rewrite("没有协议行的一整句")[1] is False          # 遵守率统计里这种情况要如实记 False
    assert parse_rewrite("只有开标签 <rewrite 不闭合")[1] is False


def test_run_records_aggregates_and_stops_at_cap(monkeypatch, cases_file, tmp_path):
    import jobs.query_rewrite_batch as qb
    fake = FakeLlm()
    monkeypatch.setattr(qb, "LlmStream", lambda *a, **k: fake)
    out = tmp_path / "o.json"
    rc = _run(qb, cases_file, out, go=True, limit=10, max_calls=4, max_cny=3.0)
    rep = json.loads(out.read_text(encoding="utf-8"))
    assert rc == 0 and rep["calls"] == 4 and fake.calls == 4
    assert "发数已达上限" in rep["stoppedReason"]
    assert rep["protocolHits"] == 4 and rep["protocolHitRate"] == 1.0
    assert rep["priceAssumed"]["inPer1M"] == 0.7


def _run(qb, cases_file, out, *, go, limit=10, max_calls=60, max_cny=3.0):
    """跑一次真实的 `run()`：把 `load_settings` 替换成返回 None 的假件，测试不访问 Nacos 配置中心。"""
    import asyncio
    original = qb.load_settings
    qb.load_settings = lambda *a, **k: None
    try:
        return asyncio.run(qb.run(limit, max_cny, max_calls, 200, go, Path(cases_file), Path(out)))
    finally:
        qb.load_settings = original
