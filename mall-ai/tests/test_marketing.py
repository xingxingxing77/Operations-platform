"""批77 · A6.2 营销建议链的判据。

三条口径各有一条读数：

1. **建议是有界且可机检的** —— 每个字段过范围校验，不合规**整条作废**（⛔ 不取"能用的那半"）；
2. **只出建议、不落库** —— 卡片带 `note` 明说"我没有改动任何数据"，且 `rationale` 只做展示；
3. 🔴 **权限门**：没有 `ai:operations` ⇒ 固定话术**且零 LLM 调用**（⛔ 不许退化成"讲讲营销常识"）。
"""

from __future__ import annotations

import json

import pytest

from app.agents import cs as cs_mod
from app.agents.cs import INTENT_MARKETING, INTENT_PRODUCT, classify
from app.chains.marketing import (
    CARD_KIND,
    MARKETING_HINT,
    ProposalUnavailable,
    card_payload,
    parse_proposal,
)

OK_AMOUNT = json.dumps({
    "name": "国庆满减券", "discountKind": 0, "amount": 50, "minPoint": 500,
    "days": 7, "scopeProductId": 26, "rationale": "节前冲量，门槛压在客单价上方一档。",
})
OK_PERCENT = json.dumps({
    "name": "清仓八五折", "discountKind": 1, "percent": 8.5, "minPoint": 0,
    "days": 3, "scopeProductId": None, "rationale": "依据不足，先给一个保守方案。",
})


# ------------------------------------------------------------------ 1. 有界解析


def test_parses_amount_kind() -> None:
    got = parse_proposal(OK_AMOUNT)
    assert got.analyzed is True
    assert got.discount_kind == 0 and got.amount == 50.0
    assert got.percent is None, "满减档不该带折扣率"
    assert got.min_point == 500.0 and got.days == 7 and got.scope_product_id == 26


def test_parses_percent_kind_and_tolerates_fence() -> None:
    got = parse_proposal(f"```json\n{OK_PERCENT}\n```")
    assert got.discount_kind == 1 and got.percent == 8.5
    assert got.amount is None, "折扣档不该带满减额"
    assert got.scope_product_id is None


def test_tolerates_brace_preamble_before_the_object() -> None:
    # 🔴 批185：思考型模型先在推理里出现花括号，再给真正的对象 —— 旧的贪婪 find/rfind 会把两段
    #     连成一段 ⇒ json.loads 失败。逐候选解析应挑出真对象（前导那个缺 amount 会被校验拒）。
    raw = '先复述格式 {"name":"..","discountKind":0} 完毕。\n最终：' + OK_AMOUNT
    got = parse_proposal(raw)
    assert got.discount_kind == 0 and got.amount == 50.0


def test_tolerates_lone_brace_inside_rationale() -> None:
    # 🔴 批186：rationale 是自由文本，里面落单的 `}` 不该把括号计数带偏
    raw = ('{"name":"双十一满减","discountKind":0,"amount":30,"minPoint":0,"days":7,'
           '"rationale":"门槛放在 } 上方一档"}')
    got = parse_proposal(raw)
    assert got.amount == 30.0


@pytest.mark.parametrize("bad", [
    "no json at all",
    '[1,2]',
    '{"name":"x"}',                                                        # 缺 discountKind
    '{"name":"x","discountKind":2,"amount":10,"minPoint":0,"days":7}',      # 类型不在枚举
    '{"name":"","discountKind":0,"amount":10,"minPoint":0,"days":7}',       # 券名空
    '{"name":"x","discountKind":0,"amount":0,"minPoint":0,"days":7}',       # amount 下界 1
    '{"name":"x","discountKind":0,"amount":20000,"minPoint":0,"days":7}',   # amount 上界 10000
    '{"name":"x","discountKind":1,"percent":10,"minPoint":0,"days":7}',     # percent 上界 9.9
    '{"name":"x","discountKind":1,"percent":0.05,"minPoint":0,"days":7}',   # percent 下界 0.1
    '{"name":"x","discountKind":0,"amount":10,"minPoint":-1,"days":7}',     # minPoint 下界 0
    '{"name":"x","discountKind":0,"amount":10,"minPoint":0,"days":0}',      # days 下界 1
    '{"name":"x","discountKind":0,"amount":10,"minPoint":0,"days":366}',    # days 上界 365
    '{"name":"x","discountKind":0,"amount":10,"minPoint":0,"days":7.5}',    # days 必须整数
    '{"name":"x","discountKind":0,"amount":10,"minPoint":0,"days":7,"scopeProductId":0}',   # 商品 id 必须 > 0
])
def test_shape_violations_kill_the_whole_proposal(bad: str) -> None:
    with pytest.raises(ProposalUnavailable):
        parse_proposal(bad)


def test_min_point_null_means_zero() -> None:
    """🔴 批116：key 在但值是 null 时，旧写法 `_num(payload.get("minPoint", 0))` 先拿到 None 并抛
    ⇒ 紧跟其后的"null→0"分支**永远不可达**（死代码）。守卫 = null 与缺省同档 ⇒ 0。"""
    got = parse_proposal(json.dumps({
        "name": "无门槛券", "discountKind": 0, "amount": 10,
        "minPoint": None, "days": 7, "rationale": "x",
    }))
    assert got.min_point == 0.0


def test_min_point_absent_still_defaults_to_zero() -> None:
    """阳性对照：整键缺省也是 0（⛔ 没把缺省一起弄丢）。"""
    got = parse_proposal(json.dumps({
        "name": "无门槛券", "discountKind": 0, "amount": 10, "days": 7, "rationale": "x",
    }))
    assert got.min_point == 0.0


def test_name_is_sanitized_and_capped() -> None:
    got = parse_proposal(json.dumps({
        "name": "满减券<script>alert(1)</script>" + "长" * 60, "discountKind": 0,
        "amount": 10, "minPoint": 0, "days": 7, "rationale": "x",
    }))
    assert "<" not in got.name and ">" not in got.name and "/" not in got.name
    assert len(got.name) <= 32


# ------------------------------------------------------------------ 2. 只出建议


def test_card_carries_hint_and_only_displayable_fields() -> None:
    card = card_payload(parse_proposal(OK_AMOUNT))
    assert card["kind"] == CARD_KIND
    assert card["note"] == MARKETING_HINT
    assert "确认" in MARKETING_HINT and "没有改动任何数据" in MARKETING_HINT
    item = card["items"][0]
    assert item["amount"] == 50.0 and "percent" not in item
    # ⛔ 卡片里不许出现任何"落库用"的字段（时间窗、库表列名）—— 落库 payload 由 Java 侧重建
    assert not ({"startTime", "endTime", "couponId", "type"} & set(item))


# ------------------------------------------------------------------ 3. 权限门（走真 /chat/stream）


def test_marketing_keywords_route_to_marketing_but_member_phrasing_does_not() -> None:
    assert classify("帮我发券做个活动")[0] == INTENT_MARKETING
    assert classify("来个促销方案")[0] == INTENT_MARKETING
    # 🔴 会员口吻的「优惠券」不许被吞进营销（那是查自己的券）
    assert classify("有没有优惠券")[0] == INTENT_PRODUCT


async def test_suggests_a_card_when_operations_scope_is_granted(build_app) -> None:
    from tests.conftest import open_stream

    app = build_app(scope=("chat", "ai:operations"), pieces=(OK_AMOUNT,))
    status, _, body = await open_stream(app, content="帮我发券做个活动")

    assert status == 200
    assert '"kind":"marketing"' in body or '"kind": "marketing"' in body
    assert "国庆满减券" in body
    assert "确认" in body, "卡片 note 要带上「确认后才落库」那句"
    assert "marketing-suggest" not in body  # finishReason 是埋在 done 帧里的，这里只保证没走拒绝分支


async def test_denied_without_operations_scope_and_never_calls_the_model(build_app) -> None:
    from tests.conftest import open_stream

    # 票只给 chat ⇒ 营销那条走固定话术
    app = build_app(scope=("chat",), pieces=(OK_AMOUNT,))
    _, _, body = await open_stream(app, content="帮我发券做个活动")

    assert "ai:operations" in body, "要把「缺哪个权限」说清楚，让运营能去开"
    assert "国庆满减券" not in body, "被拒时⛔ 不许调模型——模型输出出现在帧里就说明它被调了"
    # ⚠️ 断**卡片的形状**而不是断 "marketing" 这个词：后者会命中 `finishReason":"marketing-denied"`
    #    —— 那是把"分支名"当成"出了卡片"（本类第一版就是这么红的）。
    assert '"kind":"marketing"' not in body and '"kind": "marketing"' not in body


async def test_unavailable_model_degrades_to_a_fixed_line(build_app) -> None:
    from tests.conftest import open_stream

    # 有权限、但模型起手就失败 ⇒ 明说"没出建议"，⛔ 不拿常识凑
    app = build_app(scope=("chat", "ai:operations"), fail_at_start=True)
    _, headers, body = await open_stream(app, content="帮我发券做个活动")

    assert "没能生成营销建议" in body
    assert '"kind":"marketing"' not in body and '"kind": "marketing"' not in body
    assert headers.get("x-ai-fallback") == "true"
