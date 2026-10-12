"""批76 · A6.1 Text-to-SQL 规划半件的判据。

三件事各有一条读数，合起来才是"LLM 只产结构化对象"这条口径：

1. **形状校验在本地**：畸形对象 ⇒ `stage=shape` 且 **Java 侧零请求**（判据⑥ 的核心 —— 不是
   "发过去被拒"，是**根本没发**）；
2. **闸门拒绝要保住原因**：Java 回 `code:500 + rejectedGate` ⇒ 本层要把它透出来，
   ⛔ 不许拍平成 `code=500`（那与"服务坏了"分不开）；
3. **视图/列名单与 Java 侧不漂**：`VIEWS` 是提示词副本，本文件把它钉成 14 列。

⛔ 不打真模型、不连 Java：`LlmStream.stream_text` 由 conftest 的 `install_llm` 脚本化，
Java 侧用 `httpx.MockTransport`。
"""

from __future__ import annotations

import json

import httpx
import pytest

from app import main as app_main
from app.java_client import JavaClient
from app.text2sql import (
    OPS,
    VIEWS,
    QueryObject,
    QueryShapeInvalid,
    Text2SqlPlanner,
    parse_query_object,
)

BODY = {"question": "卖得最好的 5 个商品是什么"}


# --------------------------------------------------------------------- 纯解析档


def test_views_mirror_the_java_whitelist() -> None:
    # 🔴 漂移哨：这 14 列与 mall-dev 的 AiQueryGate.VIEW_COLUMNS 是两份手抄。
    #    任何一边改了列，这条必须红 —— 它存在的唯一意义就是逼人两边一起改。
    assert set(VIEWS) == {"v_ai_product_overview", "v_ai_comment_aspect"}
    assert sum(len(c) for c in VIEWS.values()) == 14
    assert VIEWS["v_ai_product_overview"] == (
        "product_id", "product_name", "sub_title", "price",
        "promotion_price", "stock", "sale", "publish_status")
    assert VIEWS["v_ai_comment_aspect"] == (
        "product_id", "aspect", "positive_count", "negative_count", "sample_count", "update_time")
    assert OPS == ("eq", "ne", "lt", "le", "gt", "ge", "like", "in")


def test_parses_fenced_json_and_camel_order_by() -> None:
    raw = '```json\n{"view":"v_ai_product_overview","columns":["product_id"],' \
          '"orderBy":[{"col":"sale","dir":"desc"}],"limit":5}\n```'
    got = parse_query_object(raw)
    assert isinstance(got, QueryObject)
    assert got.view == "v_ai_product_overview"
    assert got.order_by[0].col == "sale"
    # 发给 Java 时必须回到 camelCase（Java DTO 的字段名就是 orderBy）
    assert "orderBy" in got.model_dump(by_alias=True)


def test_tolerates_brace_preamble_before_the_object() -> None:
    # 🔴 批185：思考型模型先在推理里出现花括号，再给真正的对象 —— 旧的贪婪 find/rfind 会把两段
    #     连成一段 ⇒ json.loads 失败。逐候选解析应挑出真对象（前导那个缺 columns/多 sql 会被 shape 校验拒）。
    raw = ('参考格式 {"view":"..","sql":".."} 仅示意。\n最终：'
           '{"view":"v_ai_product_overview","columns":["product_id"],"limit":10}')
    got = parse_query_object(raw)
    assert got.view == "v_ai_product_overview" and got.limit == 10


def test_tolerates_lone_brace_inside_a_string_value() -> None:
    # 🔴 批186：like 值里落单的 `{` 不该把括号计数带偏（朴素计数版会一个候选都产不出）
    raw = ('{"view":"v_ai_product_overview","columns":["product_id"],'
           '"filters":[{"col":"product_name","op":"like","value":"%{华为%"}],"limit":5}')
    got = parse_query_object(raw)
    assert got.view == "v_ai_product_overview" and got.limit == 5


@pytest.mark.parametrize("raw", [
    'no json here at all',
    '{"view":"v_ai_product_overview"}',                                   # 缺 columns
    '{"view":"","columns":["product_id"],"limit":5}',                     # view 空
    '{"view":"v","columns":[],"limit":5}',                                # columns 空
    '{"view":"v","columns":["a"],"limit":0}',                             # limit < 1
    '{"view":"v","columns":["a"],"limit":5,"orderBy":[{"col":"a","dir":"desc; drop"}]}',
    '{"view":"v","columns":["a"],"limit":5,"filters":[{"col":"a","op":"in","value":"1,2"}]}',
    '{"view":"v","columns":["a"],"limit":5,"filters":[{"col":"a","op":"eq","value":[1,2]}]}',
    '{"view":"v","columns":["a"],"limit":5,"sql":"SELECT * FROM t"}',      # ⛔ 多出来的键一律拒
])
def test_shape_violations_are_rejected_locally(raw: str) -> None:
    with pytest.raises(QueryShapeInvalid):
        parse_query_object(raw)


# --------------------------------------------------------------------- 修复轮档


class _ScriptedLlm:
    """按调用次序喂脚本的替身；每次调用留一份 messages（判"回灌了什么"）与一发 `max_tokens`（判"上限传没传下去"）。

    脚本用完了就**一直重放最后一发** ⇒ 写 `[(BAD,)]` 就等于"这个人永远修不好"。
    """

    def __init__(self, scripts: tuple[tuple[str, ...], ...]) -> None:
        self._scripts = list(scripts)
        self.calls: list[list[dict]] = []
        self.maxtokens: list[int | None] = []

    async def stream_text(self, messages, max_tokens=None):
        self.calls.append([dict(m) for m in messages])
        self.maxtokens.append(max_tokens)
        index = min(len(self.calls) - 1, len(self._scripts) - 1)
        for piece in self._scripts[index]:
            yield piece


BAD_OBJECT = '{"view":"v_ai_product_overview"}'          # 缺 columns（判据① 用过的那个形状）
GOOD_QUERY = ('{"view":"v_ai_product_overview","columns":["product_id","product_name"],'
              '"orderBy":[{"col":"sale","dir":"desc"}],"limit":5}')


async def test_shape_failure_gets_one_repair_round_with_the_validator_message():
    """第一发畸形 ⇒ 把**校验器那句话**和上一次的原输出一起回灌，再发一发就成。

    🔴 判据的核心不是"它能修好"，而是**回灌的内容**：少带原输出 ⇒ 模型不知道改哪儿；
    少带校验文案 ⇒ 变成盲重发（等于拿钱买随机性）。
    """
    llm = _ScriptedLlm([(BAD_OBJECT,), (GOOD_QUERY,)])
    got = await Text2SqlPlanner(llm).plan("卖得最好的 5 个商品是什么")

    assert got.view == "v_ai_product_overview" and got.limit == 5
    assert len(llm.calls) == 2, "第一发不合格 ⇒ 恰好再发一发"
    repair = llm.calls[1]
    assert [m["role"] for m in repair][-2:] == ["assistant", "user"]
    assert repair[-2]["content"] == BAD_OBJECT, "上一次的原输出要带回去（模型才知道改哪儿）"
    assert "columns" in repair[-1]["content"], "回灌的是校验器那句话（哪个字段不合规），不是「请重试」"
    assert llm.calls[0] == [m for m in repair[:2]], "第一发那两段一个字都没改"


async def test_repair_round_is_bounded_to_one_extra_call():
    """⛔ 不许无限修：修不好就是修不好，上限压在一发（脚本恒回同一发畸形）。"""
    llm = _ScriptedLlm([(BAD_OBJECT,)])
    with pytest.raises(QueryShapeInvalid):
        await Text2SqlPlanner(llm).plan("卖得最好的 5 个商品是什么")
    assert len(llm.calls) == 2, "上限 = 1 发修复"


async def test_repair_round_can_be_turned_off():
    """差量对照：`max_shape_repairs=0` ⇒ 只发一发就抛 ⇒ 证明"2 发"确实是修复轮带来的。"""
    llm = _ScriptedLlm([(BAD_OBJECT,), (GOOD_QUERY,)])
    with pytest.raises(QueryShapeInvalid):
        await Text2SqlPlanner(llm, max_shape_repairs=0).plan("卖得最好的 5 个商品是什么")
    assert len(llm.calls) == 1


# --------------------------------------------------------------------- 空正文可重试档


async def test_empty_generation_gets_one_more_shot():
    """🔴 空正文（模型只出推理、不出可见正文）**再发一发**就能救回来。

    实测依据（真模型两枪）：1200 档 4/33 = 12%、200k 档 5/32 = 16% 的调用正文为空，
    **放宽预算治不了**（不是被截断）⇒ 只能重试。这条判据钉"重试真的发生了、且只发两发"。
    """
    llm = _ScriptedLlm([("",), (GOOD_QUERY,)])          # 第一发空正文，第二发合规
    got = await Text2SqlPlanner(llm).plan("卖得最好的 5 个商品是什么")
    assert got.view == "v_ai_product_overview"
    assert len(llm.calls) == 2, "空正文应触发一次重试"
    # ⛔ 空正文不是形状问题 ⇒ **不回灌**（第二发的 messages 与第一发逐字相同）
    assert llm.calls[0] == llm.calls[1], "空正文的重试必须原样重发，⛔ 不追加回灌消息"


async def test_always_empty_generation_is_bounded():
    """阳性对照的反面：**一直空** ⇒ 仍只发两发就抛（⛔ 不许无限重试）。"""
    from app.text2sql import PlannerUnavailable

    llm = _ScriptedLlm([("",)])
    with pytest.raises(PlannerUnavailable):
        await Text2SqlPlanner(llm).plan("卖得最好的 5 个商品是什么")
    assert len(llm.calls) == 2, "上限 = 1 次重试"


# --------------------------------------------------------------------- 预算档（批314·TB2）


async def test_default_budget_is_8000_and_is_forwarded_to_the_model():
    """默认上限 = **8000**（防跑飞那道闸的现值）且**真的被传下去**（`_collect` 的 `max_tokens=self._max_tokens`）。

    为什么要这两条：① 常量从 1200 → 200000 → 8000 三次改动里，前两次**没有任何判据钉住它** ⇒ 值可以再次静默漂走；
    ② 「常量对了、但没传下去」是同一类假绿（上限写进常量、发出去的却是空 kwargs = 闸没接上）——
    TB1 已现证"预算偏小会出 `finish_reason=length` 的空正文"，闸没接上时这条防线无声消失。
    """
    from app.text2sql import DEFAULT_MAX_TOKENS

    assert DEFAULT_MAX_TOKENS == 8_000
    llm = _ScriptedLlm([(GOOD_QUERY,)])
    await Text2SqlPlanner(llm).plan("卖得最好的 5 个商品是什么")
    assert llm.maxtokens == [8_000], "默认建的规划器要把 8000 传给 llm"
    llm2 = _ScriptedLlm([(GOOD_QUERY,)])
    await Text2SqlPlanner(llm2, max_tokens=1234).plan("卖得最好的 5 个商品是什么")
    assert llm2.maxtokens == [1234], "显式传的上限也必须被原样带下去"


# --------------------------------------------------------------------- 端点档


def _install(app: object, *, admin_handler, pieces: tuple[str, ...] = ()) -> list:
    """把 http / java / text2sql 三处装成与 lifespan 同形；返回**请求记录表**（判"有没有发往 Java"）。"""
    seen: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        return admin_handler(request)

    app.state.http = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    token = app.state.settings.internal_token
    app.state.java = JavaClient(app.state.http, "http://portal.invalid", None,
                                admin_base_url="http://admin.invalid", internal_token=token)
    app.state.text2sql = Text2SqlPlanner(app.state.llm_no_retry)
    return seen


async def _post(app: object, *, token: str | None, payload: dict | None = None):
    headers = {"content-type": "application/json"}
    if token is not None:
        headers["X-Mall-Internal-Token"] = token
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                 base_url="http://ai.invalid") as c:
        r = await c.post("/text2sql/query", headers=headers, json=payload or BODY)
        return r.status_code, dict(r.headers), (r.json().get("data") or {})


GOOD_QUERY = json.dumps({"view": "v_ai_product_overview", "columns": ["product_id", "product_name"],
                         "orderBy": [{"col": "sale", "dir": "desc"}], "limit": 5})


async def test_missing_internal_token_is_401(build_app) -> None:
    app = build_app()
    _install(app, admin_handler=lambda req: httpx.Response(200, json={"code": 200, "data": {}}))
    status, _, _ = await _post(app, token=None)
    assert status == 401


async def test_happy_path_returns_rows_and_reaches_java(build_app) -> None:
    app = build_app(pieces=(GOOD_QUERY,))
    rows = [{"product_id": 26, "product_name": "Redmi K50"}]
    seen = _install(app, admin_handler=lambda req: httpx.Response(
        200, json={"code": 200, "message": "success", "data": {"rows": rows, "rowCount": 1}}))

    status, headers, data = await _post(app, token=app.state.settings.internal_token)

    assert status == 200
    assert data["ok"] is True and data["sentToJava"] is True
    assert data["rows"] == rows and data["rowCount"] == 1
    assert data["query"]["orderBy"] == [{"col": "sale", "dir": "desc"}]
    assert len(seen) == 1 and str(seen[0].url) == "http://admin.invalid/internal/ai/query"
    # 真发了 /internal/ai/query ⇒ 必须带内部凭据头（不然 Java 侧会 401）
    assert seen[0].headers.get("X-Mall-Internal-Token") == app.state.settings.internal_token
    assert "x-ai-fallback" not in headers


async def test_malformed_first_shot_is_repaired_before_java_sees_anything(build_app) -> None:
    """端到端：第一发畸形、第二发合规 ⇒ 回 `ok=True`，且 Java 侧**只看到那个合规对象**。

    🔴 与 `test_malformed_object_never_reaches_java` 是一对：那条钉「畸形的不发」，
    这条钉「修完再发、且发出去的**不是**畸形那一个」—— 修复轮不许把不合格的对象漏出去。
    """
    app = build_app()
    rows = [{"product_id": 26, "product_name": "Redmi K50"}]
    seen = _install(app, admin_handler=lambda req: httpx.Response(
        200, json={"code": 200, "message": "success", "data": {"rows": rows, "rowCount": 1}}))
    llm = _ScriptedLlm([(BAD_OBJECT,), (GOOD_QUERY,)])
    app.state.text2sql = Text2SqlPlanner(llm)      # ⛔ 必须在 `_install` 之后覆盖（它装的是夹具那枚）

    status, _, data = await _post(app, token=app.state.settings.internal_token)

    assert status == 200
    assert data["ok"] is True and data["sentToJava"] is True
    assert data["query"]["columns"] == ["product_id", "product_name"]
    assert len(llm.calls) == 2 and len(seen) == 1, "Java 侧只收到合规那一个（畸形那个没漏出去）"


async def test_malformed_object_never_reaches_java(build_app) -> None:
    # 🔴 判据⑥ 的核心：模型产了个缺 columns 的对象 ⇒ 本地拦下，Java 侧**一个请求都没有**
    app = build_app(pieces=('{"view":"v_ai_product_overview"}',))
    seen = _install(app, admin_handler=lambda req: httpx.Response(
        200, json={"code": 200, "message": "success", "data": {"rows": [], "rowCount": 0}}))

    _, headers, data = await _post(app, token=app.state.settings.internal_token)

    assert data["ok"] is False and data["stage"] == "shape" and data["sentToJava"] is False
    assert seen == [], "形状不合格就不许发往 Java（发了就证明本地校验没生效）"
    assert headers.get("x-ai-fallback") == "true"


async def test_gate_rejection_keeps_rejected_gate(build_app) -> None:
    # Java 侧闸门③拒：code=500 但 data 里带着 rejectedGate/reason —— 本层必须透出来
    app = build_app(pieces=(GOOD_QUERY,))
    _install(app, admin_handler=lambda req: httpx.Response(200, json={
        "code": 500, "message": "AI 查询被闸门拒绝",
        "data": {"rejectedGate": 3, "reason": "limit 上界 200，收到 500"}}))

    _, headers, data = await _post(app, token=app.state.settings.internal_token)

    assert data["ok"] is False and data["stage"] == "gate"
    assert data["rejectedGate"] == 3
    assert "limit 上界 200" in data["reason"], "拒绝原因不许被拍平成 code=500"
    assert data["sentToJava"] is True
    assert headers.get("x-ai-fallback") == "true"


async def test_planner_unavailable_degrades_without_calling_java(build_app) -> None:
    app = build_app(pieces=("x",), fail_at_start=True)
    seen = _install(app, admin_handler=lambda req: httpx.Response(200, json={"code": 200, "data": {}}))

    _, headers, data = await _post(app, token=app.state.settings.internal_token)

    assert data["ok"] is False and data["stage"] == "planner" and data["sentToJava"] is False
    assert seen == []
    assert headers.get("x-ai-fallback") == "true"


async def test_admin_channel_not_configured_is_channel_stage(build_app) -> None:
    app = build_app(pieces=(GOOD_QUERY,))
    seen = _install(app, admin_handler=lambda req: httpx.Response(200, json={"code": 200, "data": {}}))
    # 把 admin 基址摘掉 ⇒ 通道级降级（与 _get 的 base-url 分支同档）
    app.state.java = JavaClient(app.state.http, "http://portal.invalid", None,
                                internal_token=app.state.settings.internal_token)

    _, headers, data = await _post(app, token=app.state.settings.internal_token)

    assert data["ok"] is False and data["stage"] == "channel"
    assert data["sentToJava"] is False
    assert seen == []
    assert headers.get("x-ai-fallback") == "true"
