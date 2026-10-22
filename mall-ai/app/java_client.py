"""访问 Java 侧只读接口的 HTTP 客户端。

封装 mall-portal 与 mall-search 的 5 个只读接口：

| # | 方法 | 路径 |
|---|---|---|
| 1 | GET | `/product/search`（keyword/brandId/productCategoryId/pageNum/pageSize/sort/minPrice/maxPrice） |
| 2 | GET | `/product/categoryTreeList` |
| 3 | GET | `/product/detail/{id}` |
| 4 | GET | `/esProduct/search`（keyword/pageNum/pageSize） |
| 5 | GET | `/esProduct/recommend/{id}` |

每个调用都带 timeout，并用 tenacity 重试；失败按三档 fallback 上报，划分依据是"哪一层坏了"，
不是"错了几次"：
- :attr:`FallbackLevel.NONE` —— 调用成功；
- :attr:`FallbackLevel.PARTIAL` —— 这个**工具**重试耗尽（单点失败）：调用方跳过它、整条链路继续，
  只在返回帧里带一句「这一项暂时查不到」；
- :attr:`FallbackLevel.FULL` —— **通道**不可用（没配 base-url / 客户端已关闭）：整条链路降级，
  由 `main` 翻成 ``X-AI-Fallback: true`` + ``done.finishReason=fallback``。

httpx 客户端一律由调用方注入（`app.state.http`），绝不在请求处理过程中临时创建或关闭
（`tests/test_no_adhoc_http_client.py` 会扫描源码禁止这种写法）。
"""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass, field
from enum import Enum

import httpx
from tenacity import AsyncRetrying, retry_if_exception_type, stop_after_attempt, wait_exponential_jitter

# 单个只读调用的超时：比 LLM 侧的 60 s 短得多 —— 只读接口慢过 5 s 就该降级，不该让用户干等
READ_TIMEOUT = httpx.Timeout(5.0, connect=2.0)
# 结构化查询的客户端超时必须比 Java 侧的语句超时（5 秒）长：否则先触发的是客户端的通用超时，
# 「被查询闸门拒绝」这个原因就报不出来（看到的只是一个分不清是不是超时的网络错）。
# Java 侧 `AiQueryGate.QUERY_TIMEOUT_SECONDS = 5`，这里给 8 s，留 3 s 传输余量。
QUERY_TIMEOUT = httpx.Timeout(8.0, connect=2.0)
DEFAULT_ATTEMPTS = 3


class FallbackLevel(str, Enum):
    NONE = "none"
    PARTIAL = "partial"
    FULL = "full"


#: 业务码非 200 时 `detail` 里 message 的截断长度。它会出现在 `grounding.reason` 与输出帧的
#: `finishReason` 等字段里，不封顶就等于把一段任意长度的服务端文本原样带出去。
_BIZ_MESSAGE_MAX = 120


def _biz_detail(body: object) -> str:
    """业务码非 200 的降级说明：`code=<码>[:<服务端 message>]`。

    为什么要保留 message：可用的信息基本都在 message 里。例如入参守卫返回的是
    `CommonResult.validateFailed`（`{code:404, message:"pageSize 必须在 1~100 之间"}`），
    只留状态码的话，日志和 `grounding.reason` 的读者就分不出「参数被守卫拒绝」和「服务本身坏了」。
    """
    if not isinstance(body, Mapping):
        return "code=non-json"
    code = body.get("code")
    message = body.get("message")
    text = " ".join(str(message).split()) if isinstance(message, str) else ""
    return f"code={code}:{text[:_BIZ_MESSAGE_MAX]}" if text else f"code={code}"


@dataclass(frozen=True)
class ReadResult:
    tool: str
    ok: bool
    data: object | None = None
    fallback: FallbackLevel = FallbackLevel.NONE
    detail: str = ""

    @property
    def total(self) -> int | None:
        """列表类接口返回的总条数（`CommonPage.total`），供审计使用。"""
        if isinstance(self.data, Mapping):
            value = self.data.get("total")
            if isinstance(value, int):
                return value
        return None


@dataclass(frozen=True)
class AiQueryResult:
    """结构化查询的结果，带闸门拒绝原因。

    为什么不复用 `ReadResult`：被闸门拒绝时需要的是结构化的两个字段（`rejectedGate` + `reason`），
    不是一段文本 —— 「被闸门拒」与「服务坏了」必须分得开：前者重试无用（模型产出的对象不合规），
    后者才有意义。（`_get/_post` 那条路没有这两个字段，但至少会通过 `_biz_detail`
    保留服务端返回的 message。）
    """

    ok: bool
    rows: list = field(default_factory=list)
    row_count: int = 0
    rejected_gate: int | None = None
    reason: str | None = None
    detail: str = ""
    fallback: FallbackLevel = FallbackLevel.NONE
    #: 是否真的发出过请求。「通道没配/凭据没配」这两种情况是提前返回、一个包都没发，
    #: 与「发了但被拒」在审计上是两件事 —— 「不合规的查询对象根本不会发往 Java」就靠这个字段验证。
    attempted: bool = False


class JavaUnavailable(Exception):
    """通道级不可用（没配置 base-url）时抛出。工具级失败走 `ReadResult(fallback=PARTIAL)`，不抛这个异常。"""


class JavaClient:
    """Java 侧只读与内部接口的调用客户端；超时、重试与三档降级都在这一层统一处理。"""

    def __init__(self, http: httpx.AsyncClient, portal_base_url: str, search_base_url: str | None = None, *,
                 admin_base_url: str | None = None,
                 internal_token: str = "", attempts: int = DEFAULT_ATTEMPTS) -> None:
        self._http = http
        self._portal = portal_base_url.rstrip("/")
        self._search = (search_base_url or "").rstrip("/")
        self._admin = (admin_base_url or "").rstrip("/")
        self._internal = internal_token
        self._attempts = attempts
        # FAQ 整行（`/internal/help/faq`）的短缓存：语料只有 16 行、几乎不变的静态内容，
        # 每问一题都打一次 admin 太浪费；只缓存成功的结果（失败不缓存，通道恢复后下一个问题立即正常）。
        self._faq_cache: tuple[float, "ReadResult"] | None = None

    # —— 5 个只读接口 ——
    async def product_search(self, keyword: str, *, page_num: int = 1, page_size: int = 5,
                             sort: int = 0, min_price: str | None = None,
                             max_price: str | None = None) -> ReadResult:
        params: dict[str, object] = {"keyword": keyword, "pageNum": page_num, "pageSize": page_size, "sort": sort}
        if min_price is not None:
            params["minPrice"] = min_price
        if max_price is not None:
            params["maxPrice"] = max_price
        return await self._get("product_search", self._portal, "/product/search", params)

    async def product_categories(self) -> ReadResult:
        return await self._get("product_categories", self._portal, "/product/categoryTreeList", None)

    async def product_detail(self, product_id: int) -> ReadResult:
        return await self._get("product_detail", self._portal, f"/product/detail/{int(product_id)}", None)

    async def es_search(self, keyword: str, *, page_num: int = 1, page_size: int = 5) -> ReadResult:
        # 这个接口的 pageNum 是 0 基（`EsProductController` 把入参直接传给 `PageRequest.of(pageNum,…)`），
        # 而平台入参守卫要求显式传的 pageNum 必须 ≥ 1，所以第一页只能不带该参数发
        # （控制器缺省值 0 就是 0 基的第一页）。实测：带 pageNum=1 发出去拿到的是第二页
        # （total 有值但 list 为空）。本方法对外按 1 基收参数：1 时省略该参数，n≥2 时发 n-1。
        params: dict[str, object] = {"keyword": keyword, "pageSize": page_size}
        if page_num > 1:
            params["pageNum"] = page_num - 1
        return await self._get("es_search", self._search, "/esProduct/search", params)

    async def es_recommend(self, product_id: int) -> ReadResult:
        return await self._get("es_recommend", self._search, f"/esProduct/recommend/{int(product_id)}", None)

    async def faq_rows(self, *, ttl_seconds: float = 300.0) -> ReadResult:
        """`GET /internal/help/faq`（admin 内部只读接口），返回 FAQ 整行（含正文）。

        为什么需要它：面向量索引的 FAQ 是按 chunk 存储的（一条 FAQ 会被切成多个片段，
        例如「下单后多久发货」1 行 161 字被切成 3 片），检索命中的只是片段，
        而回答政策类问题需要 `cms_help` 的完整原文，靠片段等于只答了三分之一。
        本接口返回的才是整行。
        它依赖配置 `mall.ai.admin.base-url`（FAQ 数据源在 admin 侧），没配置时整个来源跳过，
        不影响服务启动。
        """
        import time
        now = time.monotonic()
        if self._faq_cache is not None and now - self._faq_cache[0] < ttl_seconds:
            return self._faq_cache[1]
        got = await self._get("faq_rows", self._admin, "/internal/help/faq", None, internal=True)
        if got.ok:
            self._faq_cache = (now, got)
        return got

    async def order_query(self, member_id: int, *, status: int = -1, page_num: int = 1,
                          page_size: int = 5) -> ReadResult:
        """按会员读订单（智能客服用）。

        `member_id` 只能来自票据（`grant.member_id`），绝不能来自用户输入或请求体，
        否则这个接口就变成"谁都能查别人的订单"。
        走 `/internal/**`，必须携带内部令牌（本类的 `internal_token`）。
        """
        return await self._get("order_query", self._portal, "/internal/order/query",
                               {"memberId": int(member_id), "status": status,
                                "pageNum": page_num, "pageSize": page_size}, internal=True)

    async def member_ai_preference(self, member_id: int) -> ReadResult:
        """读会员的 AI 跨会话偏好。`member_id` 只能来自票据（`grant.member_id`）。

        没有偏好、或会员已自助清除时，返回**成功且 data 为空对象**（Java 侧把这两种"没有"
        都收敛成空 Map）——这与"读不到"（`ok=False`）必须区分开：前者是正常状态，
        后者才需要标记降级。
        """
        return await self._get("member_ai_preference", self._portal, "/internal/ai/preference",
                               {"memberId": int(member_id)}, internal=True)

    async def member_ai_preference_write(self, member_id: int, preferences: Mapping[str, object]) -> ReadResult:
        """写回偏好。白名单之外的键由 Java 侧丢弃 —— 模型抽取出的内容不允许原样写入数据库。"""
        return await self._post("member_ai_preference_write", f"{self._portal}/internal/ai/preference",
                                {"memberId": int(member_id), "preferences": dict(preferences)}, internal=True)

    async def ai_query(self, query: Mapping[str, object]) -> AiQueryResult:
        """把结构化查询对象交给 admin 侧的查询闸门执行（`POST /internal/ai/query`）。

        `query` 里不允许出现 SQL 文本 —— 其形状先由 `app.text2sql` 在本地校验通过才发到这里；
        列名/视图名的白名单维护在 Java 侧（单一来源，本文件不复制那份名单）。
        """
        if not self._admin:
            # 通道没配置：整条链路降级（与 _get 的 base-url 分支同档）
            return AiQueryResult(ok=False, fallback=FallbackLevel.FULL, detail="admin-base-url-not-configured")
        if not self._internal:
            return AiQueryResult(ok=False, fallback=FallbackLevel.PARTIAL,
                                 detail="internal-token-not-configured")
        url = f"{self._admin}/internal/ai/query"
        headers = {"X-Mall-Internal-Token": self._internal}
        attempted = False
        try:
            async for attempt in AsyncRetrying(
                    stop=stop_after_attempt(self._attempts),
                    wait=wait_exponential_jitter(initial=0.05, max=0.5),
                    # 只重试传输类错误（连不上/超时等）：4xx 是服务端的确定性结论，
                    # 重试不会改变它（HTTPStatusError 也属于 httpx.HTTPError，早期条件误把它包了进来）
                    retry=retry_if_exception_type(httpx.TransportError),
                    reraise=True):
                with attempt:
                    attempted = True
                    resp = await self._http.post(url, json=dict(query), timeout=QUERY_TIMEOUT, headers=headers)
                    resp.raise_for_status()
                    body = resp.json()
        except httpx.HTTPError as e:
            return AiQueryResult(ok=False, fallback=FallbackLevel.PARTIAL,
                                 detail=type(e).__name__, attempted=attempted)
        except ValueError:
            # `resp.json()` 解析失败（JSONDecodeError 继承自 ValueError，不属于 HTTPError）。
            # 本方法的契约是按三档 fallback 上报、不向调用方抛异常，这里与下面
            # 「响应不是 JSON 对象」的分支同档处理。
            return AiQueryResult(ok=False, fallback=FallbackLevel.PARTIAL,
                                 detail="non-json", attempted=attempted)
        if not isinstance(body, Mapping):
            return AiQueryResult(ok=False, fallback=FallbackLevel.PARTIAL,
                                 detail="non-json", attempted=attempted)
        data = body.get("data")
        if body.get("code") != 200:
            gate = data.get("rejectedGate") if isinstance(data, Mapping) else None
            reason = data.get("reason") if isinstance(data, Mapping) else None
            return AiQueryResult(ok=False, fallback=FallbackLevel.PARTIAL,
                                 rejected_gate=gate if isinstance(gate, int) else None,
                                 reason=reason if isinstance(reason, str) else None,
                                 detail=_biz_detail(body), attempted=attempted)
        rows = data.get("rows") if isinstance(data, Mapping) else None
        count = data.get("rowCount") if isinstance(data, Mapping) else None
        return AiQueryResult(ok=True, rows=list(rows or []), row_count=int(count or 0),
                             fallback=FallbackLevel.NONE, attempted=attempted)

    async def _get(self, tool: str, base_url: str, path: str, params: Mapping[str, object] | None,
                   internal: bool = False) -> ReadResult:
        if not base_url:
            # 通道没配置：整条链路降级，不重试（重试也变不出地址）
            return ReadResult(tool, ok=False, fallback=FallbackLevel.FULL, detail="base-url-not-configured")
        if internal and not self._internal:
            # 内部接口没配置令牌：这个工具查不到，但不把整条链路拖垮（与"通道没配置"同档）
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail="internal-token-not-configured")
        url = f"{base_url}{path}"
        headers = {"X-Mall-Internal-Token": self._internal} if internal else None
        try:
            async for attempt in AsyncRetrying(
                    stop=stop_after_attempt(self._attempts),
                    wait=wait_exponential_jitter(initial=0.05, max=0.5),
                    # 只重试传输类错误：4xx 是确定性结论，重发不会改变结果
                    retry=retry_if_exception_type(httpx.TransportError),
                    reraise=True):
                with attempt:
                    resp = await self._http.get(url, params=params, timeout=READ_TIMEOUT, headers=headers)
                    resp.raise_for_status()
                    body = resp.json()
        except httpx.HTTPError as e:
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL,
                              detail=f"{type(e).__name__}")
        except ValueError:
            # `resp.json()` 解析失败（JSONDecodeError 不属于 HTTPError，会落到这里）：
            # 按 fallback 上报，不向调用方抛异常。
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail="non-json")
        if not isinstance(body, Mapping) or body.get("code") != 200:
            # HTTP 200 但业务码不是 200：这一个工具算查不到，不重试（重试改变不了业务结论）
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail=_biz_detail(body))
        return ReadResult(tool, ok=True, data=body.get("data"), fallback=FallbackLevel.NONE)

    async def _post(self, tool: str, url: str, body: Mapping[str, object], *,
                    internal: bool = True) -> ReadResult:
        """写接口（目前只有偏好回写）。处理方式与 `_get` 一致：超时、重试、三档 fallback，不向调用方抛异常。"""
        if internal and not self._internal:
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail="internal-token-not-configured")
        headers = {"X-Mall-Internal-Token": self._internal} if internal else {}
        try:
            async for attempt in AsyncRetrying(
                    stop=stop_after_attempt(self._attempts),
                    wait=wait_exponential_jitter(initial=0.05, max=0.5),
                    retry=retry_if_exception_type(httpx.TransportError),   # 同 `_get`：只重试传输类错误，4xx 不重试
                    reraise=True):
                with attempt:
                    resp = await self._http.post(url, json=dict(body), timeout=READ_TIMEOUT, headers=headers)
                    resp.raise_for_status()
                    parsed = resp.json()
        except httpx.HTTPError as e:
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail=f"{type(e).__name__}")
        except ValueError:
            # 同 `_get`：响应解析失败时收敛成 PARTIAL，不向调用方抛异常
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail="non-json")
        if not isinstance(parsed, Mapping) or parsed.get("code") != 200:
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail=_biz_detail(parsed))
        return ReadResult(tool, ok=True, data=parsed.get("data"), fallback=FallbackLevel.NONE)
