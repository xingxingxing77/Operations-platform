"""Text-to-SQL 规划器的测试：模型只产出结构化查询对象，不产出 SQL。

覆盖三件事：

1. **形状校验在本地完成**：模型返回畸形对象时，响应是 `stage=shape`，并且**不向 Java 侧发出任何请求**。
   重点是"根本没发"，而不是"发过去被拒"；
2. **闸门拒绝要保留原因**：Java 返回 `code:500` 并在 data 里带 `rejectedGate` 时，本层要把它透出来，
   不能压成 `code=500`（那样和"服务本身故障"分不开）；
3. **视图与列名单和 Java 侧保持一致**：`VIEWS` 只是提示词里的副本，本用例把它固定为 14 列。

不打真实模型，也不连 Java：`LlmStream.stream_text` 由 conftest 的 `install_llm` 脚本化，
Java 侧用 `httpx.MockTransport` 模拟。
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


# --------------------------------------------------------------------- 纯解析


def test_views_mirror_the_java_whitelist() -> None:
    # 这 14 列与 mall-admin 侧 AiQueryGate.VIEW_COLUMNS 是各自手抄的两份，会分别漂移。
    #    本用例的唯一作用就是：任何一边改了列，这里就会失败，逼着两边一起改。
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
    # 思考型模型会先在推理内容里出现花括号，之后才给出真正的对象。
    # 旧的贪婪 find/rfind 会把两段连成一段，导致 json.loads 失败；
    # 逐候选解析要挑出真正的对象：前导那段缺 columns、多了 sql，会被形状校验拒绝。
    raw = ('参考格式 {"view":"..","sql":".."} 仅示意。\n最终：'
           '{"view":"v_ai_product_overview","columns":["product_id"],"limit":10}')
    got = parse_query_object(raw)
    assert got.view == "v_ai_product_overview" and got.limit == 10


def test_tolerates_lone_brace_inside_a_string_value() -> None:
    # like 的值里出现落单的 `{` 时，不该把括号计数带偏；朴素计数版会一个候选都产不出来。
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
    '{"view":"v","columns":["a"],"limit":5,"sql":"SELECT * FROM t"}',      # 多出来的键一律拒绝
])
def test_shape_violations_are_rejected_locally(raw: str) -> None:
    with pytest.raises(QueryShapeInvalid):
        parse_query_object(raw)


# --------------------------------------------------------------------- 修复轮


class _ScriptedLlm:
    """按调用次序回放预设文本的替身。

    每次调用记录一份 messages（用于检查回灌了什么）和一份 `max_tokens`（用于检查上限有没有真的传下去）。
    脚本用完后一直重放最后一项，因此写成 `[(BAD,)]` 就等于"这个模型永远修不好"。
    `finish_reasons` 按次序设置 `last_finish_reason`（与生产 `LlmStream` 的同名属性一致，
    plan() 读它区分截断与非截断）；不传则保持 None，等同于服务端没返回结束原因。
    """

    def __init__(self, scripts: tuple[tuple[str, ...], ...],
                 finish_reasons: tuple[str | None, ...] | None = None) -> None:
        self._scripts = list(scripts)
        self._finish = list(finish_reasons) if finish_reasons is not None else None
        self.calls: list[list[dict]] = []
        self.maxtokens: list[int | None] = []
        self.last_finish_reason: str | None = None      # 与 LlmStream 同名（plan() 用 getattr 读）

    async def stream_text(self, messages, max_tokens=None):
        self.calls.append([dict(m) for m in messages])
        self.maxtokens.append(max_tokens)
        index = min(len(self.calls) - 1, len(self._scripts) - 1)
        if self._finish is not None:
            self.last_finish_reason = self._finish[min(index, len(self._finish) - 1)]
        for piece in self._scripts[index]:
            yield piece


class _FaultyLlm:
    """接口故障场景用：按次序抛出给定异常（末项重放）；对应位置是 `None` 时改为返回一段合规 JSON。

    抛出的必须是真正的 openai 异常类型 —— `_is_retryable_api_fault` 按类型继承关系判断，类名像不算。
    """

    def __init__(self, faults: tuple[BaseException | None, ...], success: str | None = None) -> None:
        self._faults = list(faults)
        self._success = success if success is not None else GOOD_QUERY   # 延迟到调用期取（常量在本类之后才定义）
        self.calls: list[list[dict]] = []
        self.last_finish_reason: str | None = None

    async def stream_text(self, messages, max_tokens=None):
        self.calls.append([dict(m) for m in messages])
        fault = self._faults[min(len(self.calls) - 1, len(self._faults) - 1)]
        if fault is not None:
            raise fault
        yield self._success


def _openai_error(cls: type, status: int):
    """构造真实的 openai 状态码异常；429 与 401 属于不同的可重试族，见 `_RETRYABLE_API_FAULTS`。"""
    import httpx as _httpx

    return cls("simulated", response=_httpx.Response(
        status, request=_httpx.Request("POST", "http://example.invalid/v1/chat/completions")), body=None)


BAD_OBJECT = '{"view":"v_ai_product_overview"}'          # 缺 columns 的畸形对象
GOOD_QUERY = ('{"view":"v_ai_product_overview","columns":["product_id","product_name"],'
              '"orderBy":[{"col":"sale","dir":"desc"}],"limit":5}')


async def test_shape_failure_gets_one_repair_round_with_the_validator_message():
    """第一次产出畸形对象时，把校验器的报错和上一次的原始输出一起回灌，第二次即可成功。

    重点不是"它能修好"，而是回灌的内容：不带原始输出，模型不知道要改哪里；
    不带校验报错，就退化成盲目重发。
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
    """修复轮不能无限进行：最多补一次，仍不合格就抛出异常（替身始终回放同一个畸形对象）。"""
    llm = _ScriptedLlm([(BAD_OBJECT,)])
    with pytest.raises(QueryShapeInvalid):
        await Text2SqlPlanner(llm).plan("卖得最好的 5 个商品是什么")
    assert len(llm.calls) == 2, "上限 = 1 发修复"


async def test_repair_round_can_be_turned_off():
    """把 `max_shape_repairs=0` 关掉修复轮，只请求一次就抛异常，说明第二次请求确实来自修复轮。"""
    llm = _ScriptedLlm([(BAD_OBJECT,), (GOOD_QUERY,)])
    with pytest.raises(QueryShapeInvalid):
        await Text2SqlPlanner(llm, max_shape_repairs=0).plan("卖得最好的 5 个商品是什么")
    assert len(llm.calls) == 1


# --------------------------------------------------------------------- 空正文可重试


async def test_empty_generation_gets_one_more_shot():
    """模型只输出推理、可见正文为空时，重发一次通常就能拿到结果。

    真模型实测：预算 1200 时 4/33 次调用正文为空，预算 200000 时 5/32 次为空；
    提高预算并不能降低这个比例（不是截断造成的），只能靠重试。
    本用例检查重试确实发生，且总共只请求两次。
    """
    llm = _ScriptedLlm([("",), (GOOD_QUERY,)])          # 第一次返回空正文，第二次返回合规对象
    got = await Text2SqlPlanner(llm).plan("卖得最好的 5 个商品是什么")
    assert got.view == "v_ai_product_overview"
    assert len(llm.calls) == 2, "空正文应触发一次重试"
    # 空正文不是形状问题，因此重试时不回灌：第二次的 messages 与第一次逐字相同
    assert llm.calls[0] == llm.calls[1], "空正文的重试必须原样重发，⛔ 不追加回灌消息"


async def test_always_empty_generation_is_bounded():
    """每次都返回空正文时，仍然只请求两次就抛异常（不无限重试），并归类为非截断的空正文。"""
    from app.text2sql import PlannerUnavailable

    llm = _ScriptedLlm([("",)])
    with pytest.raises(PlannerUnavailable) as ei:
        await Text2SqlPlanner(llm).plan("卖得最好的 5 个商品是什么")
    assert len(llm.calls) == 2, "上限 = 1 次重试"
    assert ei.value.retry_reason == "B-empty", "fr 非 length 的空正文归 B 档（TB3 分流）"


# --------------------------------------------------------------------- 输出 token 上限


async def test_default_budget_is_4000_and_is_forwarded_to_the_model():
    """默认上限是 4000，并且真的传给了模型（`_collect` 用 `max_tokens=self._max_tokens` 发出）。

    为什么要同时检查这两点：
    ① 这个常量先后改成过 1200、200000、8000、4000，此前没有任何用例固定它，值可以再次静默漂移；
    ② "常量正确但没传下去"是同一类假通过——预算写进了常量，发请求时 kwargs 却是空的，等于限制没生效。
    已实测预算过小会产生 `finish_reason=length` 的空正文，限制没接上时这道防线会无声消失。

    4000 的来历：在 1200/4000/8000/12000 四个取值下对比截断率，1200 的截断率 9.09% 不够用，
    其余三个取值截断率都是 0，因此选其中最小的 4000。
    """
    from app.text2sql import DEFAULT_MAX_TOKENS

    assert DEFAULT_MAX_TOKENS == 4_000
    llm = _ScriptedLlm([(GOOD_QUERY,)])
    await Text2SqlPlanner(llm).plan("卖得最好的 5 个商品是什么")
    assert llm.maxtokens == [4_000], "默认建的规划器要把 4000 传给 llm"
    llm2 = _ScriptedLlm([(GOOD_QUERY,)])
    await Text2SqlPlanner(llm2, max_tokens=1234).plan("卖得最好的 5 个商品是什么")
    assert llm2.maxtokens == [1234], "显式传的上限也必须被原样带下去"


# --------------------------------------------------------------------- 失败分类与重试


async def test_length_truncation_escalates_budget_and_never_echoes():
    """因 `finish_reason=length` 被截断时，提高预算重发，且不回灌半截 JSON。两种表现都要覆盖：

    ① 正文非空但 JSON 只输出了一半：第二次预算翻倍，messages 逐字不变，最终拿到对象；
    ② 正文为空但 token 用量已经吃满上限：同样提高预算重发；两次都被截断则抛异常，
       并带上 `retry_reason='A-length'`。

    期望值从 `DEFAULT_MAX_TOKENS` 推导而不是写死数字，这样调整常量时不必改用例；
    常量本身的取值由上面那条默认上限的用例负责。
    """
    from app.text2sql import _RETRY_BUDGET_CEILING, DEFAULT_MAX_TOKENS, PlannerUnavailable

    doubled = min(DEFAULT_MAX_TOKENS * 2, _RETRY_BUDGET_CEILING)
    partial = '{"view":"v_ai_product_overview","columns":'
    llm = _ScriptedLlm([(partial,), (GOOD_QUERY,)], finish_reasons=("length", "stop"))
    got = await Text2SqlPlanner(llm).plan("卖得最好的 5 个商品是什么")
    assert got.view == "v_ai_product_overview"
    assert llm.maxtokens == [DEFAULT_MAX_TOKENS, doubled], "截断 ⇒ 预算翻倍再发（上限 16000）"
    assert llm.calls[0] == llm.calls[1], "⛔ 不回灌半截 JSON：原样重发"

    llm2 = _ScriptedLlm([("",)], finish_reasons=("length",))
    with pytest.raises(PlannerUnavailable) as ei:
        await Text2SqlPlanner(llm2).plan("卖得最好的 5 个商品是什么")
    assert ei.value.retry_reason == "A-length"
    assert llm2.maxtokens == [DEFAULT_MAX_TOKENS, doubled], "空正文 + fr=length 也走高预算那条路"
    assert len(llm2.calls) == 2


async def test_api_fault_backs_off_only_for_the_retryable_family(monkeypatch):
    """429 这类限流错误做有上限的退避（最多补发两次），401 这类鉴权错误一次都不重试。

    两者不能归为同一类：限流是过一会儿就能成功，鉴权失败则重发多少次拿到的都是同一个拒绝。
    本用例只关心调用次数，不关心退避时长，因此把延迟改成 (0, 0)，免得白等 1.5 秒。
    """
    import openai

    from app import text2sql as t2s
    from app.text2sql import PlannerUnavailable

    monkeypatch.setattr(t2s, "_API_RETRY_DELAYS", (0.0, 0.0))
    rate = _openai_error(openai.RateLimitError, 429)
    auth = _openai_error(openai.AuthenticationError, 401)

    llm = _FaultyLlm((rate, rate, None))                # 429 退避两次后第三次成功，说明退避确实能救回来
    got = await Text2SqlPlanner(llm).plan("卖得最好的 5 个商品是什么")
    assert got.limit == 5
    assert len(llm.calls) == 3, "429 ⇒ 1 发 + 2 次退避重发"

    llm2 = _FaultyLlm((rate,))                          # 一直返回 429 时，恰好请求三次后停止
    with pytest.raises(PlannerUnavailable) as ei:
        await Text2SqlPlanner(llm2).plan("卖得最好的 5 个商品是什么")
    assert ei.value.retry_reason == "C-api"
    assert len(llm2.calls) == 3, "上限 = 2 次退避，⛔ 不许无限重试"

    llm3 = _FaultyLlm((auth,))                          # 401 属于不可重试的一类，请求一次就停
    with pytest.raises(PlannerUnavailable) as ei3:
        await Text2SqlPlanner(llm3).plan("卖得最好的 5 个商品是什么")
    assert ei3.value.retry_reason == "C-fatal"
    assert len(llm3.calls) == 1, "401 与 429 不同族：重发只会再拿同一个拒绝"


async def test_all_fault_classes_exit_through_the_same_two_doors(monkeypatch):
    """三类故障各自重试穷尽后，抛出的都必须恰好是 `PlannerUnavailable`，不能引入新的异常类型。

    形状不合格走的是另一个异常 `QueryShapeInvalid`，由 `test_repair_round_is_bounded_to_one_extra_call` 覆盖。
    """
    import openai

    from app import text2sql as t2s
    from app.text2sql import PlannerUnavailable

    monkeypatch.setattr(t2s, "_API_RETRY_DELAYS", (0.0, 0.0))
    scenarios = (("A", _ScriptedLlm([("",)], finish_reasons=("length",))),
                 ("B", _ScriptedLlm([("",)])),
                 ("C", _FaultyLlm((_openai_error(openai.RateLimitError, 429),))))
    for tag, llm in scenarios:
        with pytest.raises(PlannerUnavailable) as ei:
            await Text2SqlPlanner(llm).plan("卖得最好的 5 个商品是什么")
        assert type(ei.value) is PlannerUnavailable, f"{tag} 档漏出了别的异常类型"
        assert ei.value.retry_reason in {"A-length", "B-empty", "C-api"}, f"{tag} 档没带分流档"


# --------------------------------------------------------------------- HTTP 端点


def _install(app: object, *, admin_handler, pieces: tuple[str, ...] = ()) -> list:
    """按 lifespan 的结构装配 http / java / text2sql 三处依赖，并返回请求记录，用于检查请求有没有真的发往 Java。"""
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
    # 请求确实发到了 /internal/ai/query，那就必须带内部令牌请求头，否则 Java 侧会返回 401
    assert seen[0].headers.get("X-Mall-Internal-Token") == app.state.settings.internal_token
    assert "x-ai-fallback" not in headers


async def test_malformed_first_shot_is_repaired_before_java_sees_anything(build_app) -> None:
    """端到端：第一次产出畸形对象、第二次合规时返回 `ok=True`，且 Java 侧只收到那个合规对象。

    与 `test_malformed_object_never_reaches_java` 成对：那条检查畸形对象不发出，
    这条检查修复之后才发出，而且发出去的不是畸形的第一个。
    """
    app = build_app()
    rows = [{"product_id": 26, "product_name": "Redmi K50"}]
    seen = _install(app, admin_handler=lambda req: httpx.Response(
        200, json={"code": 200, "message": "success", "data": {"rows": rows, "rowCount": 1}}))
    llm = _ScriptedLlm([(BAD_OBJECT,), (GOOD_QUERY,)])
    app.state.text2sql = Text2SqlPlanner(llm)      # 必须在 `_install` 之后覆盖，它装的是夹具自带的规划器

    status, _, data = await _post(app, token=app.state.settings.internal_token)

    assert status == 200
    assert data["ok"] is True and data["sentToJava"] is True
    assert data["query"]["columns"] == ["product_id", "product_name"]
    assert len(llm.calls) == 2 and len(seen) == 1, "Java 侧只收到合规那一个（畸形那个没漏出去）"


async def test_malformed_object_never_reaches_java(build_app) -> None:
    # 模型产出缺 columns 的对象时在本地拦下，Java 侧不应收到任何请求
    app = build_app(pieces=('{"view":"v_ai_product_overview"}',))
    seen = _install(app, admin_handler=lambda req: httpx.Response(
        200, json={"code": 200, "message": "success", "data": {"rows": [], "rowCount": 0}}))

    _, headers, data = await _post(app, token=app.state.settings.internal_token)

    assert data["ok"] is False and data["stage"] == "shape" and data["sentToJava"] is False
    assert seen == [], "形状不合格就不许发往 Java（发了就证明本地校验没生效）"
    assert headers.get("x-ai-fallback") == "true"


async def test_gate_rejection_keeps_rejected_gate(build_app) -> None:
    # Java 侧查询闸门拒绝时返回 code=500，data 里带 rejectedGate 和 reason，本层必须原样透出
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
    # 去掉 admin 基址后走通道级降级，与 JavaClient 里 base-url 缺失的分支一致
    app.state.java = JavaClient(app.state.http, "http://portal.invalid", None,
                                internal_token=app.state.settings.internal_token)

    _, headers, data = await _post(app, token=app.state.settings.internal_token)

    assert data["ok"] is False and data["stage"] == "channel"
    assert data["sentToJava"] is False
    assert seen == []
    assert headers.get("x-ai-fallback") == "true"
