"""批70-2 的离线判据：5 个只读接口的形状 + timeout/重试/fallback 三档。

真调（起 mall-portal/mall-search 打真 HTTP）是本批剩余半边，**不在**这份单测里冒充。
这份测的是：路径与查询参数拼得对、重试次数对、三档 fallback 各在哪一档。
"""

from __future__ import annotations

import httpx
import pytest

from app.java_client import FallbackLevel, JavaClient

PORTAL = "http://portal.invalid"
SEARCH = "http://search.invalid"


class Recorder:
    """记下每次请求，便于断路径/参数/次数。"""

    def __init__(self, *, fail_times: int = 0, business_code: int = 200, http_status: int = 200) -> None:
        self.calls: list[httpx.Request] = []
        self.fail_times = fail_times
        self.business_code = business_code
        self.http_status = http_status

    def handler(self, request: httpx.Request) -> httpx.Response:
        self.calls.append(request)
        if len(self.calls) <= self.fail_times:
            raise httpx.ConnectError("boom", request=request)
        if self.http_status != 200:
            return httpx.Response(self.http_status, json={"code": 500, "message": "boom"})
        return httpx.Response(200, json={"code": self.business_code, "message": "success",
                                         "data": {"total": 3, "list": [{"id": 1}]}})

    def transport(self) -> httpx.MockTransport:
        return httpx.MockTransport(self.handler)


def client(rec: Recorder, *, search: str | None = SEARCH, attempts: int = 3) -> JavaClient:
    return JavaClient(httpx.AsyncClient(transport=rec.transport()), PORTAL, search, attempts=attempts)


async def test_all_five_readonly_tools_hit_the_right_path():
    rec = Recorder()
    jc = client(rec)
    results = [
        await jc.product_search("耳机", page_num=1, page_size=5, min_price="100", max_price="500"),
        await jc.product_categories(),
        await jc.product_detail(26),
        await jc.es_search("耳机"),
        await jc.es_recommend(26),
    ]
    assert [r.ok for r in results] == [True] * 5
    assert all(r.fallback is FallbackLevel.NONE for r in results)
    assert results[0].total == 3
    paths = [c.url.path for c in rec.calls]
    assert paths == ["/product/search", "/product/categoryTreeList", "/product/detail/26",
                     "/esProduct/search", "/esProduct/recommend/26"]
    assert rec.calls[0].url.params["minPrice"] == "100"
    assert rec.calls[0].url.params["keyword"] == "耳机"
    assert rec.calls[3].url.host == "search.invalid", "ES 两个接口必须打到 search 那台"


async def test_es_search_first_page_omits_page_num_and_later_pages_send_zero_based():
    """批70 判据⑤ 真调暴露的形状差：该口 pageNum 是 0 基，而 T-29 守卫拒**显式** pageNum<1。

    真调现证（`:8081`）：发 `pageNum=1` ⇒ `total=2 / list=[]`（其实是第 2 页）；**省参** ⇒ 6 条。
    ⇒ 第一页在这条口上只能省参，第 n 页发 0 基下标 n-1。
    """
    rec = Recorder()
    jc = client(rec)
    await jc.es_search("小米")
    await jc.es_search("小米", page_num=2)
    first, second = rec.calls[0], rec.calls[1]
    assert "pageNum" not in first.url.params, "第一页必须省 pageNum（显式 0 会被守卫拒）"
    assert second.url.params["pageNum"] == "1", "第 n 页发 0 基下标 n-1"
    assert first.url.params["pageSize"] == "5"


async def test_retry_then_success_is_not_a_fallback():
    rec = Recorder(fail_times=2)
    result = await client(rec).product_categories()
    assert result.ok is True
    assert result.fallback is FallbackLevel.NONE
    assert len(rec.calls) == 3, "tenacity 该在第 3 次成功"


async def test_exhausted_retries_are_partial_not_full():
    rec = Recorder(fail_times=99)
    result = await client(rec, attempts=3).product_categories()
    assert result.ok is False
    assert result.fallback is FallbackLevel.PARTIAL
    assert len(rec.calls) == 3
    assert result.detail


async def test_missing_search_base_url_is_full_fallback_without_any_call():
    """没配 search-base-url ⇒ 通道级降级（FULL），且**一次都不发**（重试变不出地址来）。"""
    rec = Recorder()
    result = await client(rec, search=None).es_search("耳机")
    assert result.ok is False
    assert result.fallback is FallbackLevel.FULL
    assert rec.calls == []


async def test_business_code_not_200_is_partial_and_not_retried():
    rec = Recorder(business_code=404)
    result = await client(rec).product_detail(26)
    assert result.ok is False
    assert result.fallback is FallbackLevel.PARTIAL
    assert len(rec.calls) == 1, "业务码不对重试也改不了结论 ⇒ 不重试"


# ---------- 服务端拒绝原因不许被拍平（旧形状只写 `code=NNN`） ----------


async def test_business_rejection_keeps_the_server_message():
    """入参守卫回的是 `CommonResult.validateFailed` ⇒ `{code:404, message:"pageSize 必须在 1~100 之间"}`。

    🔴 旧形状 `detail="code=404"` 把这条**可执行的信息**丢了 ⇒ 日志 / `grounding.reason` / 运维读数
    分不出「参数被守卫拒」与「服务坏了」。这条口正是 `AGENTS.md` §8 那条 pageSize 上界的现场。
    """
    seen: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        return httpx.Response(200, json={"code": 404, "message": "pageSize 必须在 1~100 之间", "data": None})

    jc = JavaClient(httpx.AsyncClient(transport=httpx.MockTransport(handler)), PORTAL, SEARCH)
    got = await jc.product_search("耳机", page_size=500)

    assert got.ok is False and got.fallback is FallbackLevel.PARTIAL
    assert got.detail == "code=404:pageSize 必须在 1~100 之间"
    assert len(seen) == 1, "业务码不对 ⇒ 不重试（与上一条同口径）"


async def test_business_rejection_without_message_stays_short():
    """阳性对照：服务端**没给** message ⇒ 退回 `code=NNN`，⛔ 不凭空补一句话。"""
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"code": 500, "data": None})

    jc = JavaClient(httpx.AsyncClient(transport=httpx.MockTransport(handler)), PORTAL, SEARCH)
    got = await jc.product_detail(26)
    assert got.detail == "code=500"


async def test_write_and_ai_query_paths_keep_the_message_too():
    """另两条出口（偏好回写 `_post` / A6.1 `ai_query`）与 `_get` 同口径 —— 三处一起改，⛔ 不许只改一处。"""
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"code": 500, "message": "内部凭据无效", "data": None})

    jc = JavaClient(httpx.AsyncClient(transport=httpx.MockTransport(handler)), PORTAL, SEARCH,
                    admin_base_url="http://admin.invalid", internal_token="t")

    wrote = await jc.member_ai_preference_write(12, {"budget": 500})
    assert wrote.ok is False and wrote.detail == "code=500:内部凭据无效"

    asked = await jc.ai_query({"view": "v_ai_product_overview"})
    assert asked.ok is False and asked.detail == "code=500:内部凭据无效"


# ---------- 批116：4xx 不重试 / 非 JSON 不抛 ----------


async def test_4xx_is_not_retried():
    """🔴 旧重试条件是 `httpx.HTTPError`，把 4xx（`HTTPStatusError ⊂ HTTPError`）也吞进去 ⇒
    确定性拒绝被白白重打 3 发。守卫 = 只重试 `TransportError` ⇒ 一发即收。"""
    rec = Recorder(http_status=404)
    result = await client(rec).product_detail(26)
    assert result.ok is False and result.fallback is FallbackLevel.PARTIAL
    assert len(rec.calls) == 1, f"4xx 不该重试，实际发了 {len(rec.calls)} 发"
    assert "HTTPStatusError" in result.detail


async def test_transport_error_is_still_retried():
    """阳性对照：连不上（`ConnectError ⊂ TransportError`）照旧重试满 3 发 —— ⛔ 没把重试一起关掉。"""
    rec = Recorder(fail_times=2)
    result = await client(rec).product_detail(26)
    assert result.ok is True and len(rec.calls) == 3


async def test_non_json_body_is_partial_instead_of_raising():
    """🔴 旧写法 `resp.json()` 的 ValueError 逃出 `except httpx.HTTPError`（JSONDecodeError ⊄ HTTPError）
    ⇒ 抛给调用方，违反「三档 fallback ⛔不抛」契约。"""
    calls: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request)
        return httpx.Response(200, text="<html>not json</html>",
                              headers={"content-type": "text/html"})

    jc = JavaClient(httpx.AsyncClient(transport=httpx.MockTransport(handler)), PORTAL, SEARCH)
    got = await jc.product_categories()
    assert got.ok is False and got.fallback is FallbackLevel.PARTIAL and got.detail == "non-json"
    assert len(calls) == 1, "解析失败不是传输错误 ⇒ 不该重试"


async def test_post_and_ai_query_non_json_are_partial_too():
    """另两条通道（偏好写口 / A6.1 结构化查询）与 `_get` 同口径：解析失败收敛成 PARTIAL，⛔ 不抛。"""
    calls: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request)
        return httpx.Response(200, text="nope", headers={"content-type": "text/plain"})

    jc = JavaClient(httpx.AsyncClient(transport=httpx.MockTransport(handler)), PORTAL, SEARCH,
                    admin_base_url="http://admin.invalid", internal_token="t")
    wrote = await jc.member_ai_preference_write(12, {"budget": 500})
    assert wrote.ok is False and wrote.fallback is FallbackLevel.PARTIAL and wrote.detail == "non-json"

    asked = await jc.ai_query({"view": "v_ai_product_sales"})
    assert asked.ok is False and asked.fallback is FallbackLevel.PARTIAL and asked.detail == "non-json"
    assert asked.attempted is True, "真发过请求（attempted 是审计口径）"
    assert len(calls) == 2, "两条口各一发，解析失败都不重试"


async def test_ai_query_4xx_is_not_retried():
    calls: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request)
        return httpx.Response(400, json={"code": 400, "message": "gate rejected"})

    jc = JavaClient(httpx.AsyncClient(transport=httpx.MockTransport(handler)), PORTAL, SEARCH,
                    admin_base_url="http://admin.invalid", internal_token="t")
    got = await jc.ai_query({"view": "v_ai_product_sales"})
    assert got.ok is False and got.fallback is FallbackLevel.PARTIAL
    assert len(calls) == 1, f"4xx 不该重试，实际发了 {len(calls)} 发"


@pytest.mark.parametrize("tool", ["product_search", "product_categories", "product_detail", "es_search", "es_recommend"])
async def test_every_tool_passes_an_explicit_timeout(tool):
    """卡上「每个出站调用带 timeout」：五个口一个都不能漏（用真实请求上的 timeout 值断言）。"""
    seen: list[object] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request.extensions.get("timeout"))
        return httpx.Response(200, json={"code": 200, "data": {}})

    jc = JavaClient(httpx.AsyncClient(transport=httpx.MockTransport(handler)), PORTAL, SEARCH)
    args = {"product_detail": (26,), "es_recommend": (26,), "product_categories": ()}.get(tool, ("耳机",))
    await getattr(jc, tool)(*args)
    assert seen and seen[0] is not None, f"{tool} 出站调用缺 timeout"
