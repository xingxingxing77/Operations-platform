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
from dataclasses import dataclass
from enum import Enum

import httpx
from tenacity import AsyncRetrying, retry_if_exception_type, stop_after_attempt, wait_exponential_jitter

# 单个只读调用的超时：比 LLM 那 60 s 短得多 —— 只读接口慢过 5 s 就该降级，别把用户挂在那儿
READ_TIMEOUT = httpx.Timeout(5.0, connect=2.0)
DEFAULT_ATTEMPTS = 3


class FallbackLevel(str, Enum):
    NONE = "none"
    PARTIAL = "partial"
    FULL = "full"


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


class JavaUnavailable(Exception):
    """通道级不可用（没配 base-url）。工具级失败走 ReadResult(fallback=PARTIAL)，不抛这个。"""


class JavaClient:
    def __init__(self, http: httpx.AsyncClient, portal_base_url: str, search_base_url: str | None = None, *,
                 internal_token: str = "", attempts: int = DEFAULT_ATTEMPTS) -> None:
        self._http = http
        self._portal = portal_base_url.rstrip("/")
        self._search = (search_base_url or "").rstrip("/")
        self._internal = internal_token
        self._attempts = attempts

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
                    retry=retry_if_exception_type(httpx.HTTPError),
                    reraise=True):
                with attempt:
                    resp = await self._http.get(url, params=params, timeout=READ_TIMEOUT, headers=headers)
                    resp.raise_for_status()
                    body = resp.json()
        except httpx.HTTPError as e:
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL,
                              detail=f"{type(e).__name__}")
        if not isinstance(body, Mapping) or body.get("code") != 200:
            # 200 但业务码不是 200：也算这一格查不到，但不重试（重试改不了业务结论）
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL,
                              detail=f"code={body.get('code') if isinstance(body, Mapping) else 'non-json'}")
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
                    retry=retry_if_exception_type(httpx.HTTPError),
                    reraise=True):
                with attempt:
                    resp = await self._http.post(url, json=dict(body), timeout=READ_TIMEOUT, headers=headers)
                    resp.raise_for_status()
                    parsed = resp.json()
        except httpx.HTTPError as e:
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL, detail=f"{type(e).__name__}")
        if not isinstance(parsed, Mapping) or parsed.get("code") != 200:
            return ReadResult(tool, ok=False, fallback=FallbackLevel.PARTIAL,
                              detail=f"code={parsed.get('code') if isinstance(parsed, Mapping) else 'non-json'}")
        return ReadResult(tool, ok=True, data=parsed.get("data"), fallback=FallbackLevel.NONE)
