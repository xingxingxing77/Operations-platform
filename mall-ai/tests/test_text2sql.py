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
