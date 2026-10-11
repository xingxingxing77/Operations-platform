"""Java 只读通道（批70-2）。

**5 个只读接口（开工第一件事是现查路由表，不是照"应该有"写码）** —— 现证全部已存在，且都在网关匿名白名单里：

| # | 方法 | 路径 | 出处 |
|---|---|---|---|
| 1 | GET | `/product/search`（keyword/brandId/productCategoryId/pageNum/pageSize/sort/minPrice/maxPrice） | `PmsPortalProductController:44`，白名单 `/mall-portal/product/**` |
| 2 | GET | `/product/categoryTreeList` | 同上 `:60` |
| 3 | GET | `/product/detail/{id}` | 同上 `:68` |
| 4 | GET | `/esProduct/search`（keyword/pageNum/pageSize） | `EsProductController:55`，白名单 `/mall-search/esProduct/search/**` |
| 5 | GET | `/esProduct/recommend/{id}` | 同上 `:92`，白名单 `/mall-search/esProduct/recommend/**` |

出站三件（卡上 70-2 原文）：**每个调用带 timeout**、**tenacity 重试**、**fallback 三档**。

fallback 三档的划分依据是"谁坏了"，不是"错了几次"：
- :attr:`FallbackLevel.NONE` —— 调成功；
- :attr:`FallbackLevel.PARTIAL` —— 这个**工具**重试耗尽（单点失败）⇒ 调用方跳过它、整链路继续，
  只在帧里带一句「这一项暂时查不到」；
- :attr:`FallbackLevel.FULL` —— **通道**不可用（没配 base-url / 客户端已关）⇒ 整链降级，
  由 `main` 翻成 ``X-AI-Fallback: true`` + ``done.finishReason=fallback``。

🔴 httpx 客户端由调用方注入（`app.state.http`），**绝不在请求内现建现关** —— 这正是判据⑦
`grep` 自证的形状（`tests/test_no_adhoc_http_client.py` 会扫源码）。
"""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass, field
from enum import Enum

import httpx
from tenacity import AsyncRetrying, retry_if_exception_type, stop_after_attempt, wait_exponential_jitter

# 单个只读调用的超时：比 LLM 那 60 s 短得多 —— 只读接口慢过 5 s 就该降级，别把用户挂在那儿
READ_TIMEOUT = httpx.Timeout(5.0, connect=2.0)
# 🔴 A6.1 结构化查询的**客户端超时必须比 Java 侧的语句超时(5s)长**：否则先到的是客户端的
#    通用超时，「闸门③拒了」就永远报不出来（看到一个网络错，看不出是超时）。
#    Java 侧 `AiQueryGate.QUERY_TIMEOUT_SECONDS = 5` ⇒ 这里给 8 s，留 3 s 传输余量。
QUERY_TIMEOUT = httpx.Timeout(8.0, connect=2.0)
DEFAULT_ATTEMPTS = 3


class FallbackLevel(str, Enum):
    NONE = "none"
    PARTIAL = "partial"
    FULL = "full"


#: 业务码非 200 时 `detail` 里 message 的截断长度。它会上行到 `grounding.reason` 与出帧的
#: `finishReason` 一类字段 ⇒ 不封顶等于把一段服务端文本原样带出去。
_BIZ_MESSAGE_MAX = 120


def _biz_detail(body: object) -> str:
    """业务码非 200 的降级说明：`code=<码>[:<服务端 message>]`。

    🔴 为什么要把 message 留下（旧形状只写 `code=404`）：**可执行的信息全在 message 里** ——
    入参守卫回的是 `CommonResult.validateFailed`（`{code:404, message:"pageSize 必须在 1~100 之间"}`），
    只留码 ⇒ 日志、`grounding.reason` 与运维看到的是同一个 "code=404"，分不出「参数被守卫拒」
    与「服务坏了」。这正是 `AiQueryResult` 为闸门单开一档的那条理由（`:72-74`），对 `_get/_post` 同样成立。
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
        """列表类接口的条数（`CommonPage.total`），给审计与判据用。"""
        if isinstance(self.data, Mapping):
            value = self.data.get("total")
            if isinstance(value, int):
                return value
        return None


@dataclass(frozen=True)
class AiQueryResult:
    """A6.1 结构化查询的结果 —— **带闸门原因**。

    🔴 为什么不复用 `ReadResult`：闸门拒要的是**结构化的两格**（`rejectedGate` + `reason`），
    不是一段文本 —— 「被闸门拒」与「服务坏了」必须分得开：前者重试无用（模型产的对象不合规）、
    后者才有意义。（`_get/_post` 那条路没有这两格，但轻的那一半已由 `_biz_detail` 补上：
    至少把服务端的 message 留下。）
    """

    ok: bool
    rows: list = field(default_factory=list)
    row_count: int = 0
    rejected_gate: int | None = None
    reason: str | None = None
    detail: str = ""
    fallback: FallbackLevel = FallbackLevel.NONE
    #: 是否**真的发出过**请求。🔴 「通道没配/凭据没配」这两支是提前返回、一个包都没发，
    #: 与「发了但被拒」在审计上是两件事 —— 判据里那条「畸形对象根本不发往 Java」就靠它。
    attempted: bool = False


class JavaUnavailable(Exception):
    """通道级不可用（没配 base-url）。工具级失败走 ReadResult(fallback=PARTIAL)，不抛这个。"""


class JavaClient:
    def __init__(self, http: httpx.AsyncClient, portal_base_url: str, search_base_url: str | None = None, *,
                 admin_base_url: str | None = None,
                 internal_token: str = "", attempts: int = DEFAULT_ATTEMPTS) -> None:
        self._http = http
        self._portal = portal_base_url.rstrip("/")
        self._search = (search_base_url or "").rstrip("/")
        self._admin = (admin_base_url or "").rstrip("/")
        self._internal = internal_token
        self._attempts = attempts
        # FAQ 整行（`/internal/help/faq`）的短缓存：语料是 16 行、几乎不变的静态件，
        # 每问一题都打一次 admin 太浪费；🔴 **只缓存成功**（失败不缓存 ⇒ 通道恢复后下一问立刻就好）。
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
        # 🔴 这个口的 pageNum 是 **0 基**（`EsProductController:57` 把入参直传 `PageRequest.of(pageNum,…)`），
        # 而平台入参守卫（T-29）要求**显式** pageNum ≥ 1 ⇒ 第一页在这条口上只能**不带该参数**发
        # （控制器默认 0 = 0 基的第一页）。批70 判据⑤ 真调现证：发 pageNum=1 会拿到 total=2 / list=[]，
        # 即第 2 页（`docs/api/search.md:29` 与 `docs/frontend/app.md:46` 两处旧读数同形）。
        # 本方法按 1 基收口：1 ⇒ 省参；n≥2 ⇒ 发 n-1（0 基里第 n 页的下标就是 n-1）。
        params: dict[str, object] = {"keyword": keyword, "pageSize": page_size}
        if page_num > 1:
            params["pageNum"] = page_num - 1
        return await self._get("es_search", self._search, "/esProduct/search", params)

    async def es_recommend(self, product_id: int) -> ReadResult:
        return await self._get("es_recommend", self._search, f"/esProduct/recommend/{int(product_id)}", None)

    async def faq_rows(self, *, ttl_seconds: float = 300.0) -> ReadResult:
        """`GET /internal/help/faq`（admin 内部只读口）⇒ FAQ **整行**（含正文）。

        🔴 为什么要有它：faq 面向量索引是按 **chunk** 存的（一条 FAQ 被切成好几片，实测「下单后多久发货」
        1 行 161 字 ⇒ 3 片），检索命中的是**片段**。而 A3 卡的契约是「政策类问题拿 `cms_help` **原文**」
        ⇒ 拿片段回等于只答了三分之一。这条口给的才是整行。
        ⚠️ 它属于 A2.1 的 faq **面源**（`mall.ai.admin.base-url`），没配就整面跳过 —— 不因此起不来。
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
        """按会员读订单（A3 智能客服）。

        🔴 `member_id` **只能来自票**（`grant.member_id`），⛔ 绝不许来自用户输入或请求体 ——
        否则这条口就变成"谁都能查别人订单"了（`plan/08` 批74 判据里那条越权对照测的就是它）。
        走 `/internal/**` ⇒ 必须带内部凭据（本类的 `internal_token`）。
        """
        return await self._get("order_query", self._portal, "/internal/order/query",
                               {"memberId": int(member_id), "status": status,
                                "pageNum": page_num, "pageSize": page_size}, internal=True)

    async def member_ai_preference(self, member_id: int) -> ReadResult:
        """读会员的 AI 跨会话偏好（§3.4）。🔴 `member_id` 只能来自票（`grant.member_id`）。

        没有偏好 / 会员已自助清除 ⇒ **成功且 data 为空对象**（Java 侧把两种"没有"都收成空 Map）——
        与"读不到"（`ok=False`）必须分得开：前者是正常状态，后者才要标降级。
        """
        return await self._get("member_ai_preference", self._portal, "/internal/ai/preference",
                               {"memberId": int(member_id)}, internal=True)

    async def member_ai_preference_write(self, member_id: int, preferences: Mapping[str, object]) -> ReadResult:
        """写回偏好（白名单外的键由 Java 侧丢弃 —— 模型抽出来的东西不许原样落库）。"""
        return await self._post("member_ai_preference_write", f"{self._portal}/internal/ai/preference",
                                {"memberId": int(member_id), "preferences": dict(preferences)}, internal=True)

    async def ai_query(self, query: Mapping[str, object]) -> AiQueryResult:
        """A6.1：把**结构化查询对象**交给 admin 侧的四道闸门执行（`POST /internal/ai/query`）。

        ⛔ `query` 里不许出现 SQL 文本 —— 形状由 `app.text2sql` 先本地校验过才发到这儿，
        列名/视图名的白名单在 Java 侧（单一真源，本文件不复制那份名单）。
        """
        if not self._admin:
            # 通道没配 ⇒ 整链降级（与 _get 的 base-url 分支同档）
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
                    # 🔴 只重试**传输类**错误（连不上/超时…）：旧条件 `httpx.HTTPError` 把 4xx 也包了
                    # （HTTPStatusError ⊂ HTTPError）⇒ 确定性拒绝被白白重打 3 发（批116 修）。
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
            # `resp.json()` 解析失败（JSONDecodeError ⊂ ValueError）——旧写法让它**逃出** except HTTPError，
            # 违反「三档 fallback ⛔不抛」契约；与下面 `non-json` 同档（批116 修）。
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
            # 通道没配 ⇒ 整链降级，不重试（重试也变不出地址来）
            return ReadResult(tool, ok=False, fallback=FallbackLevel.FULL, detail="base-url-not-configured")
        if internal and not self._internal:
            # 内部口没配凭据 ⇒ 与"通道没配"同档：这条工具查不到，但不把整链拖垮
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail="internal-token-not-configured")
        url = f"{base_url}{path}"
        headers = {"X-Mall-Internal-Token": self._internal} if internal else None
        try:
            async for attempt in AsyncRetrying(
                    stop=stop_after_attempt(self._attempts),
                    wait=wait_exponential_jitter(initial=0.05, max=0.5),
                    # 🔴 只重试**传输类**错误（4xx 是确定性结论，重打改变不了它）——批116 修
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
            # `resp.json()` 解析失败：旧写法让它逃出 except（JSONDecodeError ⊄ HTTPError）⇒ 抛给调用方，
            # 违反「三档 fallback ⛔不抛」契约（批116 修）。
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail="non-json")
        if not isinstance(body, Mapping) or body.get("code") != 200:
            # 200 但业务码不是 200：也算这一格查不到，但不重试（重试改不了业务结论）
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail=_biz_detail(body))
        return ReadResult(tool, ok=True, data=body.get("data"), fallback=FallbackLevel.NONE)

    async def _post(self, tool: str, url: str, body: Mapping[str, object], *,
                    internal: bool = True) -> ReadResult:
        """写口（目前只有偏好回写）。口径与 `_get` 一致：超时/重试/三档 fallback，⛔ 不抛给调用方。"""
        if internal and not self._internal:
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail="internal-token-not-configured")
        headers = {"X-Mall-Internal-Token": self._internal} if internal else {}
        try:
            async for attempt in AsyncRetrying(
                    stop=stop_after_attempt(self._attempts),
                    wait=wait_exponential_jitter(initial=0.05, max=0.5),
                    retry=retry_if_exception_type(httpx.TransportError),   # 同 `_get`：4xx 不重试（批116 修）
                    reraise=True):
                with attempt:
                    resp = await self._http.post(url, json=dict(body), timeout=READ_TIMEOUT, headers=headers)
                    resp.raise_for_status()
                    parsed = resp.json()
        except httpx.HTTPError as e:
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail=f"{type(e).__name__}")
        except ValueError:
            # 同 `_get`：解析失败收敛成 PARTIAL，⛔ 不抛（批116 修）
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail="non-json")
        if not isinstance(parsed, Mapping) or parsed.get("code") != 200:
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail=_biz_detail(parsed))
        return ReadResult(tool, ok=True, data=parsed.get("data"), fallback=FallbackLevel.NONE)
