"""mall-ai 侧车进程（批66-1 骨架）。

一个进程、一个对话入口（D43 裁决 1/4：路由知识不许复制进 Java 或浏览器）。本批只交
「能收流」那一半：SSE 四类帧编码 + 票校验 + 真流式 + 断连侧实测；State/checkpoint/
redact/prompt boundary 在批70。

启动顺序是刻意的 fail-loud：先读 Nacos，读不到就抛，服务不起 ⇒ 判据⑥⑦量的正是这一段。
"""

from __future__ import annotations

import asyncio
import hmac
import logging
import time
from contextlib import asynccontextmanager
from uuid import uuid4

import httpx
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, StreamingResponse
from pydantic import BaseModel, ConfigDict, Field

from app.analysis.comment_analysis import CommentAnalyzer, AnalysisUnavailable
from app.config import load_settings
from app.frames import ask, card, delta, done
from app.java_client import JavaClient
from app.agents import query_rewrite          # 批288 · B6 查询改写（案 A 搭车 + 案 C 兜底）
from app.langfuse_report import build_client, start_turn
# 🔴 必须别名：本文件下方另有一个同名常量 FALLBACK_TEXT（对话降级话术）⇒ 不别名会被它盖掉，
#    洞察降级就会说出「按普通搜索用着」那句对话话术（本轮由判据先红后修抓到）。
from app.insight import FALLBACK_TEXT as INSIGHT_FALLBACK_TEXT
from app.insight import MAX_HITS, InsightUnavailable, InsightWriter
from app.llm import LlmStream
from app.retrieval.cache import QueryCache
from app.summary import ProductSummaryWriter, SummaryUnavailable
from app.chains.marketing import MarketingPlanner
from app.chains.reply_suggestion import ReplySuggester, SuggestionUnavailable
from app.retrieval.service import HybridSearch, SearchUnavailable
from app.text2sql import PlannerUnavailable, QueryShapeInvalid, Text2SqlPlanner
from app.retrieval.rerank import CrossEncoderReranker
from app.retrieval.rerank_l2 import CloudListwiseReranker
from app.agents.cs import build_graph
from app.checkpoint import open_checkpoint
from app.memory.preference import PreferenceStore
from app.cost import LEDGER, record_usage
from app.problem_ledger import PROBLEMS
from app.rate_limit import MemberRateLimiter
from app.retention import CheckpointRetention
from app.security.auth import SCOPE_CHAT, SCOPE_SEARCH, Auditor, ScopeDenied, require_scope
from app.security.prompt_boundary import wrap_user_data
from app.ticket import Grant, PortalUnreachable, TicketRejected, resolve_ticket
from app.routes_ops import router as ops_router   # MO-M7c：MallOps 网关入口（04 §C0/§C1）+ 一行 include_router

LOGGER = logging.getLogger("mall-ai")

# 🔴 显式配 handler：Python 的 lastResort handler 只把 WARNING+ 打到 stderr，
# 而 D68 第 3 条要的是「自生成 traceId 同写日志」——那行是 INFO（帧数/首字延迟/断连位）。
# 本批第一枪就栽过：ai.log 里只有「票被拒」「首 token 失败」两条 WARNING，三条 INFO 全丢，
# 判据③ 拿不到读数。pytest 的 caplog 会自带 handler，所以单测挡住了这个错。
logging.basicConfig(level=logging.INFO,
                    format="%(asctime)s %(levelname)s %(name)s %(message)s",
                    datefmt="%H:%M:%S")

SYSTEM_PROMPT = "你是 mall 商城的 AI 助手。只用中文简短回答；没有依据时直说不知道，不要编造商品与价格。"


def _grounding_block(grounding: dict) -> str:
    """把客服图给的**依据**塞进 system prompt。

    🔴 两条：① 有据才塞 —— 没据时塞一句"本轮没有依据"反而是在教模型往那个方向编；
    ② 依据是**业务事实/库内原文**（订单事实行、`cms_help` 那行），所以紧跟着一句"只依据以上依据回答"。
    """
    text = (grounding or {}).get("text") or ""
    if not text:
        return ""
    return ("\n\n【本轮依据】\n" + text +
            "\n只依据以上依据回答；依据里没有的信息直说不知道，不要补充你没看到的政策、时间或金额。")

# 前端 textarea 的 maxlength 就是 500（详细设计 §2.5），服务端取同一个上限而不是更松，
# 否则「前端拦得住」会变成唯一的守卫
MAX_CONTENT_CHARS = 500

TICKET_EXPIRED_CODE = 40101  # B-F2：真 HTTP 401 + 这个码 = 票过期 ⇒ 前端只重换票，不登出
SCOPE_DENIED_CODE = 40301
BAD_REQUEST_CODE = 40000  # 用法错（未知语料面等），与票/权限两类码分开  # 批70 判据②：scope 不足是 403，**不是** 401（重换票也换不来权限）
# 批255 会员级请求闸（`app/rate_limit.py`）。🔴 码位**取自 D18**（`docs/decisions.md:87` 那句"若将来要
# 同壳 429，具名句柄是 42901"）⇒ 不是新发明的码；而 D18 的另一半同样成立：**保留真 429**，
# ⛔ 不许包成 `200 + code`（判据 R10 钉这一格）。前端契约不变：`apis/ai.ts` 只按 status 判 429、
# 不解析 body、不重试 ⇒ 这一发的 body 是给 curl 与日志看的，不是给前端看的。
RATE_LIMITED_CODE = 42901
# 批70-③：降级话术只有一份 —— 模型断（首 token 失败）与 Java 通道断（票根问不到）同一条文案
FALLBACK_TEXT = "AI 现在不可用，先按普通搜索用着，稍后再试。"


class ChatBody(BaseModel):
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    session_id: str | None = Field(default=None, alias="sessionId")
    content: str = Field(alias="content", min_length=1, max_length=MAX_CONTENT_CHARS)
    resume: str | None = None


class SearchBody(BaseModel):
    """`/retrieval/search` 的请求体。`corpus` 的取值面在 `retrieval.service.FACES`，未知值回 400（不是降级）。"""
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    query: str = Field(min_length=1, max_length=200)
    corpus: str = Field(default='product', max_length=16)


async def _load_categories(java: JavaClient) -> list[str]:
    """启动期从 `/product/categoryTreeList` 取类目名，展平成词表。失败 ⇒ 空表 + WARNING（服务照常起）。"""
    try:
        res = await java.product_categories()
    except Exception as e:  # noqa: BLE001 任何取数失败都只是"词表为空"这一档降级
        LOGGER.warning('类目词表取数失败 ⇒ 归一按空词表起步：%s: %s', type(e).__name__, str(e)[:120])
        return []
    data = getattr(res, 'data', None)
    if not data:
        LOGGER.warning('类目词表返回空（fallback=%s）⇒ 归一按空词表起步', getattr(res, 'fallback', '?'))
        return []
    out: list[str] = []

    def walk(node: object) -> None:
        if isinstance(node, dict):
            name = node.get('name')
            if isinstance(name, str) and name.strip() and name not in out:
                out.append(name.strip())
            for child in node.get('children') or []:
                walk(child)
        elif isinstance(node, list):
            for item in node:
                walk(item)

    walk(data)
    return out



@asynccontextmanager
async def lifespan(app: FastAPI):
    settings = load_settings()
    app.state.settings = settings
    app.state.http = httpx.AsyncClient(timeout=httpx.Timeout(10.0, connect=3.0), trust_env=False)
    # 🔴 trust_env=False 是必需的：httpx 默认会读 Windows 系统代理（registry），把发给
    #    127.0.0.1:9200/8848 这类**本机隧道**的请求也丢进代理 ⇒ 代理回 502 空体，看起来像 ES 挂了。
    #    2026-09-29 in-situ 现证：同一请求 trust_env=True 得 502/len0，False 得 200/len1137。
    app.state.llm = LlmStream(settings)
    # 🔴 D75 裁决一（2026-09-30 执行）：**两枚客户端，两种重试策略**。
    #    `llm` = 用户盯屏的流式（chat）⇒ 保留 SDK 默认重试（一遇 429 就断给用户看，比多打两枪更坏）；
    #    `llm_no_retry` = 可缺省的旁路生成（洞察 / 评价分析 / L2 精排）⇒ `max_retries=0` **快失败**，
    #    一次 429 就是一发，立刻走各自的降级（200 + fallback）。⛔ 别把 chat 那一路也改成 0。
    app.state.llm_no_retry = LlmStream(settings, max_retries=0)
    # 批132（乙）：Langfuse trace 上报的客户端。🔴 三键缺任一 = 整格关闭（None），
    # 对话链路照常 —— ⛔ 观测面不是启动条件（配齐五键起得来那格不许回归）。
    # 关联键就是下面各接口自生成的 `trace_id`（D68 第 3 条：不改字段、只让它两边同指一条链）。
    app.state.langfuse = build_client(settings)
    LOGGER.info("Langfuse 观测面=%s host=%s（缺三键即关闭，不影响对话）",
                "开" if app.state.langfuse else "关",
                (settings.langfuse_host or "-"))
    # FA3：洞察这一跳的生成器。两个闸（单发 token 上限，缺省 800 / 单次等待上限，缺省 8s）从配置读 —— 800 那一档是端到端现证的（200 会被思考型模型的推理吃光 ⇒ 静默回空）。
    # A5：评价分析器（与洞察用**同一枚快失败客户端**；两个闸缺省 800 / 12s）
    app.state.analyzer = CommentAnalyzer(app.state.llm_no_retry, max_tokens=settings.analysis_max_tokens,
                                         timeout_seconds=settings.analysis_timeout_seconds)
    app.state.insight = InsightWriter(app.state.llm_no_retry, max_tokens=settings.insight_max_tokens,
                                      timeout_seconds=settings.insight_timeout_seconds)
    # 批169 A5「摘要」：与洞察同一枚**快失败**客户端（D75 裁决一同口径），缓存是既有那枚进程内 QueryCache
    app.state.summary = ProductSummaryWriter(app.state.llm_no_retry, max_tokens=settings.summary_max_tokens,
                                           timeout_seconds=settings.summary_timeout_seconds,
                                           min_comments=settings.summary_min_comments)
    app.state.summary_cache = QueryCache(ttl_seconds=settings.summary_cache_ttl_seconds)
    # 只读通道（批70-2）：5 个只读接口的出口。客户端复用上一条 http（判据⑦：不在请求内现建现关）。
    # 批73：内部口（如 `/internal/order/query`）要走内部凭据 ⇒ 把 token 一起交给它。
    app.state.java = JavaClient(app.state.http, settings.portal_base_url, settings.search_base_url,
                                admin_base_url=settings.admin_base_url,
                                internal_token=settings.internal_token)
    # A6.1：Text-to-SQL 的规划半件。⚠️ 用**快失败**那枚（与洞察/评价分析同一个理由：
    # 它也是可缺省的旁路生成，429 一发就降级，别攥着用户等重试）。
    app.state.text2sql = Text2SqlPlanner(app.state.llm_no_retry)
    # 批71 第四段：混合检索装配层。🔴 `mall.ai.es.base-url` 是**可选键** —— 没配就不建这层，
    # /retrieval/search 直接回"能力未配置"的降级形状（200 + fallback），⛔ 不许因此起不来（批66 判据⑥）。
    app.state.search = None
    if settings.es_base_url:
        # 类目词表：从 portal 取一次树（🔴 启动期取，不进每请求 ⇒ 不是"再接一次 Java"，是装配依赖）。
        # 取不到就空表起步 —— 那时复合词不拆、部分措辞 BM25 会召 0，属于**看得见的能力降级**（本轮就是这么现证的），
        # ⛔ 不许拿一张硬编码小表塞进去把判据做绿。
        categories = await _load_categories(app.state.java)
        # A2.2 L1 精排：配了 sidecar 基址才装配（⛔ 不配 = 不启用，检索照常按 RRF 排序，不是启动失败）
        reranker = None
        if settings.rerank_base_url:
            reranker = CrossEncoderReranker(app.state.http, settings.rerank_base_url,
                                            settings.internal_token,
                                            timeout_seconds=settings.rerank_timeout_seconds)
        app.state.search = HybridSearch(app.state.http, settings.es_base_url, settings.ollama_base_url,
                                        rrf_k=settings.rrf_k, top_k=settings.recall_top_k,
                                        categories=categories, lexicon=settings.retrieval_lexicon,
                                        reranker=reranker, rerank_pool=settings.rerank_candidates)
        LOGGER.info('检索层已装配：es=%s rrf_k=%d top_k=%d 类目词表=%d 条 别名表=%d 条 精排=%s（候选池 %d）',
                    settings.es_base_url, settings.rrf_k, settings.recall_top_k, len(categories),
                    len(settings.retrieval_lexicon),
                    settings.rerank_base_url or '未配（按 RRF 排序）', settings.rerank_candidates)
    else:
        LOGGER.warning('未配 mall.ai.es.base-url ⇒ /retrieval/search 走降级（服务照常起）')
    # 批73 A3：客服图。🔴 checkpointer 用 SQLite（⛔ 不用 Redis：那上面是 Sa-Token 的会话态，
    # 一次误 FLUSHDB 会把登录态与对话态一起杀掉，见 app/checkpoint.py）。判据② 靠它按 thread_id 恢复。
    app.state.checkpoint_cm = open_checkpoint()
    # A4/§3.4：记忆接缝（读/写会员 AI 跨会话偏好，走 portal 的内部口）。
    # 🔴 表是真相；读超时/通道断 ⇒ 这一轮回"无画像"并标降级，⛔ 不翻 500。
    app.state.memory = PreferenceStore(app.state.java)
    # M7 成本分账：把告警线装进账（0 = 关闭）。记账本身在各调用点，这里只负责把线接上。
    LEDGER.configure(max_total_tokens=settings.ai_cost_alert_total_tokens,
                     max_calls_per_capability=settings.ai_cost_alert_calls_per_capability)
    # 批255 会员级请求闸：**装在 app.state 上而不是模块单例**（与 LEDGER 不同 —— 单例需要测试里
    # autouse 重置，放在 state 上则每枚夹具自带一份，不会串测）。两枚数都从配置读。
    app.state.member_limiter = MemberRateLimiter(
        max_requests=settings.member_requests_per_minute,
        window_seconds=settings.rate_limit_window_seconds)
    LOGGER.info('会员级请求闸=%s（%d 次/分钟，窗口 %ss）⚠️ 生效半径是每 worker',
                "开" if app.state.member_limiter.armed else "关（配 0 = 不拦）",
                settings.member_requests_per_minute, settings.rate_limit_window_seconds)
    # A2.2 L2：云端 listwise 精排（**只**给 A4 最终推荐）。🔴 与洞察/分析器**共用同一枚快失败客户端**
    #   （`app.state.llm_no_retry`，D75 裁决一已执行 ⇒ 这里从 `llm` 换成它）。
    #   五道闸从配置读（缺省即代码默认值）：并发 / 日发数 / 日 token / 单发 / 单次等待。
    app.state.l2 = CloudListwiseReranker(
        app.state.llm_no_retry, max_concurrency=settings.l2_max_concurrency,
        max_calls_per_day=settings.l2_max_calls_per_day,
        max_tokens_per_day=settings.l2_max_tokens_per_day,
        max_tokens=settings.l2_max_tokens, timeout_seconds=settings.l2_timeout_seconds)
    # 批77 A6.2：营销建议链（单次流水线）。同样用**快失败**那枚 —— 它也是可缺省的旁路生成。
    app.state.marketing = MarketingPlanner(app.state.llm_no_retry)
    # 批259 A5 第三片：商家回复建议起草（🔴 只回文本、零写库）。两个上限沿用评价分析那把一手读数，
    #    同一 prompt 家族、⛔ 不另拍新数（见 app/chains/reply_suggestion.py 抬头注释）。
    app.state.suggester = ReplySuggester(app.state.llm_no_retry,
                                       max_tokens=settings.analysis_max_tokens,
                                       timeout_seconds=settings.analysis_timeout_seconds)
    app.state.cs_graph = build_graph(app.state.java, app.state.search, app.state.memory,
                                     l2=app.state.l2, marketing=app.state.marketing,
                                     checkpointer=await app.state.checkpoint_cm.__aenter__())
    # 批256 checkpoint 保留期：saver 从 cm 里取出来再挂一份到 state（判据与 sweep 都要直接摸它）。
    # 🔴 启动先扫一次 ⇒ 进程只要重启过就一定扫过；运行中再按 `interval_seconds` 惰性补扫，
    #    落点在**流结束的 finally**（用户那一轮的帧序与首字延迟一点不受影响）。
    app.state.checkpoint_saver = app.state.cs_graph.checkpointer
    app.state.retention = CheckpointRetention(days=settings.checkpoint_retention_days,
                                              interval_seconds=settings.checkpoint_sweep_interval_seconds)
    _purge = await app.state.retention.maybe_run(app.state.checkpoint_saver)
    LOGGER.info('checkpoint 保留期=%s（启动那一声：threads=%d 删=%d 无 ts 不删=%d skipped=%s）',
                f"{settings.checkpoint_retention_days} 天" if app.state.retention.armed else "关（配 0）",
                _purge.threads, len(_purge.deleted), len(_purge.undated), _purge.skipped)
    LOGGER.info('L2 精排已装配（同一枚 llm 客户端）：并发≤%d 日发数≤%d 日token≤%d 单发≤%d 超时=%ss',
                settings.l2_max_concurrency, settings.l2_max_calls_per_day,
                settings.l2_max_tokens_per_day, settings.l2_max_tokens, settings.l2_timeout_seconds)
    LOGGER.info("mall-ai 就绪 %s", settings.fingerprint())
    try:
        yield
    finally:
        await app.state.checkpoint_cm.__aexit__(None, None, None)
        await app.state.http.aclose()


# 批243（T-59 同源口径）：FastAPI 自带文档面关闭（/docs、/redoc、/openapi.json 一律不挂）。
# 理由与读数见 docs/api/ai.md §16：全仓零消费（Java/两前端/knife4j/测试都不读它），且不新增默认开放的开关；
# 复议触发点 = 需要给外部/前端提供 AI 面交互文档，或本服务第一次以非 dev 形态部署时（按 T-59 三档重议）。
app = FastAPI(title="mall-ai", lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)

# MO-M7c（卡 M7）：MallOps 网关入口接线 —— 白名单要求"仅追加这一行"（04 §C0 触发 + §C1 SSE）。
app.include_router(ops_router)


def _request_id(request: Request) -> str:
    return request.headers.get("X-Request-Id") or uuid4().hex


@app.get("/health")
def health(request: Request) -> JSONResponse:
    return JSONResponse({
        "code": 200,
        "message": "success",
        "data": {**request.app.state.settings.fingerprint(), "requestId": _request_id(request)},
    })


def _reject_ticket(reason: str, trace_id: str) -> JSONResponse:
    # 401 在这一条通道上只有「票要重换」一个含义（B-F2），所以四种票问题都收敛到 40101
    LOGGER.warning("trace_id=%s 票被拒 reason=%s", trace_id, reason)
    return JSONResponse(
        status_code=401,
        content={"code": TICKET_EXPIRED_CODE, "message": "AI 票不可用，请重新换票", "data": None},
        headers={"X-Trace-Id": trace_id},
    )


def _internal_token_matches(got: str | None, expected: str) -> bool:
    """内部凭据比对（批342 · 台账 B 段 21 行）。

    改前四处都是 `request.headers.get(...) != state.settings.internal_token` —— 非恒时比较，
    与 Java 侧 `InternalAuthInterceptor:76` 的 `MessageDigest.isEqual` 不对称。
    现在两侧都过 `hmac.compare_digest`（长度/内容对时间的依赖与逐字节相等检查脱钩）。
    fail-closed：未配置（expected 空）或头缺失一律不匹配（与逐处旧守卫对缺失头的行为一致）。
    """
    if not got or not expected:
        return False
    return hmac.compare_digest(got.encode("utf-8"), expected.encode("utf-8"))


def _reject_rate_limited(decision, trace_id: str) -> JSONResponse:
    """批255：会员被限流那一发的响应形状（理由与被拦不拦的口径见 `app/rate_limit.py` 抬头）。"""
    # 🔴 **不进 PROBLEMS 台账**：限流是策略结果，与 scope 被拒、营销无权限同一族 —— 那两格也刻意不记，
    #    记了就是把设计里的东西当缺陷刷给运维。读数面 = 调用处那行 WARNING + `limiter.stats()`。
    # ⛔ 不包成 `200 + code`：D18 保留真 429（判据 R10 钉这一格）；`Retry-After` 是建议位
    #    （前端契约：只按 status 判 429、不解析 body）。
    return JSONResponse(
        status_code=429,
        content={"code": RATE_LIMITED_CODE, "message": "AI 现在太快了，稍后再试。", "data": None},
        headers={"X-Trace-Id": trace_id, "Retry-After": str(decision.retry_after_seconds)},
    )


def _stream_headers(request_id: str, trace_id: str, *, fallback: bool = False) -> dict[str, str]:
    headers = {
        "Cache-Control": "no-cache",
        "X-Accel-Buffering": "no",  # 本机无反向代理 ⇒ 这一行是空操作，留着是给 prod 的 nginx 看的（§8.1 待验 3）
        "X-Trace-Id": trace_id,
        "X-Request-Id": request_id,
    }
    if fallback:
        headers["X-AI-Fallback"] = "true"  # B-F6：与 done.aiFallback 同义
    return headers


def _trace_meta(*, thread_id: str, frames: int, finish: str | None, fallback: bool,
                disconnected: bool, started: float, usage: dict | None = None,
                error: str | None = None, first_ms: int | None = None,
                endpoint: str = "/chat/stream") -> dict:
    """批206：trace root 的 metadata 统一形状（原先三处内联各写一份，漂一格 UI 就少一格筛）。
    `started` 是 `time.monotonic()` 起点；`usage` 缺省 = 零生成轮次的空账（⛔ 不补假数）。"""
    meta: dict = {"endpoint": endpoint, "threadId": thread_id, "frames": frames,
                  "finishReason": finish, "aiFallback": fallback, "disconnected": disconnected,
                  "firstTokenMs": first_ms, "totalMs": int((time.monotonic() - started) * 1000),
                  "usage": usage or {}}
    if error:
        meta["error"] = error[:200]
    return meta


def _degraded_stream(request_id: str, trace_id: str) -> StreamingResponse:
    """下游不可用时的统一降级形状（批70-③）：200 + `X-AI-Fallback: true` + `delta(话术)` + `done(fallback)`。

    两条下游断（模型首 token 失败 / Java 票根问不到）走同一条对外形状 —— A1 验收原文那句
    「不是 500」的落点。原「503 + code:50300」一档按实测撤掉：FA0 冻结契约（`plan/04` §6
    错误判别行）里没有它，前端对 503 只有一句通用「AI 服务异常（503）」（`apis/ai.ts`），
    而 200+fallback 是 B-F6 的一等公民（渲染成「正常气泡 + 降级标识」）。运维面靠 ERROR/WARN 日志留痕。
    """

    async def stream():
        yield delta(FALLBACK_TEXT)
        yield done("fallback", True, trace_id)

    return StreamingResponse(
        stream(),
        media_type="text/event-stream",
        headers=_stream_headers(request_id, trace_id, fallback=True),
    )


class InsightBody(BaseModel):
    """`/retrieval/insight` 的请求体。

    `hits` 是**调用方已经渲染的那批结果**（`[{name, price?}]`，条数上限 `MAX_HITS`）：
    这一跳不再检索一次 —— 省一次 embedding + ES，且保证洞察描述的就是用户屏幕上那份清单。
    ⛔ 空 `hits` 不是错误，而是「证据不足」这条判据的触发位（见 `app/insight.py`）。
    """
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    query: str = Field(min_length=1, max_length=200)
    corpus: str = Field(default='product', max_length=16)
    hits: list[dict] = Field(default_factory=list, max_length=MAX_HITS)


@app.post("/retrieval/search", response_model=None)
async def retrieval_search(request: Request, body: SearchBody):
    """A2 检索能力口（**非对话口**，D43 裁决 4 只管对话入口，这条不受"不得按 Agent 拆"的限制）。

    三条口径写在这里，因为它们都是本轮现证过形状的：
    - 鉴权同 `/chat/stream`（`X-AI-Ticket`），但要的是 `search` scope，不是 `chat`；
    - 🔴 **任何下游不可用（票通道断 / ES 挂 / embedding 挂 / 没配 es-base-url）都回 200 + `X-AI-Fallback: true` + 空 hits**，
      与 D72、批70 那条「不是 500」同形；⛔ 不许把"检索拿不到"伪装成"你的票过期"（那是 401 的唯一含义）。
    - 返回体带 `rrfK`/`numCandidates`/`topK`/`cacheKey`/`cacheHit` ⇒ 判据⑤-2「k 从配置读并打日志」在这里可被外部核对。
    """
    state = request.app.state
    trace_id = uuid4().hex
    fallback_headers = {"X-AI-Fallback": "true", "X-Trace-Id": trace_id}

    try:
        grant, ticket_via = await resolve_ticket(
            state.settings.ticket_secret, state.http, state.settings.portal_base_url,
            state.settings.internal_token, request.headers.get("X-AI-Ticket") or "")
    except TicketRejected as e:
        return _reject_ticket(e.reason, trace_id)
    except PortalUnreachable as e:
        LOGGER.warning("trace_id=%s 检索口：票通道不可用（%s）⇒ 对外降级", trace_id, type(e).__name__)
        return JSONResponse({"code": 200, "message": "success",
                             "data": {"fallback": True, "hits": [], "reason": "ticket-channel-unreachable"}},
                            headers=fallback_headers)

    try:
        require_scope(grant, SCOPE_SEARCH, Auditor())
    except ScopeDenied:
        return JSONResponse({"code": SCOPE_DENIED_CODE, "message": "当前票不含该能力", "data": None},
                            status_code=403)

    if state.search is None:
        LOGGER.warning("trace_id=%s 检索口：未配 mall.ai.es.base-url ⇒ 能力未开", trace_id)
        return JSONResponse({"code": 200, "message": "success",
                             "data": {"fallback": True, "hits": [], "reason": "not-configured"}},
                            headers=fallback_headers)

    try:
        result = await state.search.search(body.query, body.corpus)
    except ValueError as e:                       # 用法错（未知语料面），不是故障 ⇒ 不降级、直接 400
        return JSONResponse({"code": BAD_REQUEST_CODE, "message": str(e)[:160], "data": None}, status_code=400)
    except SearchUnavailable as e:
        LOGGER.warning("trace_id=%s 检索下游不可用：%s", trace_id, str(e)[:200])
        return JSONResponse({"code": 200, "message": "success",
                             "data": {"fallback": True, "hits": [], "reason": "search-unavailable"}},
                            headers=fallback_headers)

    LOGGER.info("trace_id=%s 检索 corpus=%s cacheHit=%s rrfK=%d numCandidates=%d hits=%d "
                "rerankApplied=%s rerankReason=%s rerankCandidates=%d ticket_via=%s",
                trace_id, result['corpus'], result['cacheHit'], result['rrfK'], result['numCandidates'],
                len(result['hits']), result['rerankApplied'], result['rerankReason'],
                result['rerankCandidates'], ticket_via)
    return JSONResponse({"code": 200, "message": "success", "data": result},
                        headers={"X-Trace-Id": trace_id})


@app.post("/retrieval/insight", response_model=None)
async def retrieval_insight(request: Request, body: InsightBody) -> JSONResponse:
    """FA3 搜索面的 AI 洞察（判据⑤-6 + D73 那格「云端 429」的落点）。

    三条口径（每条都有机器可验的形状，见 `tests/test_insight.py`）：
    - 🔴 **独立端点**：`/retrieval/search` 那条链路必须零 generation（判据⑤-1）⇒ 洞察是**另一跳**，
      带自己的超时与降级；它坏了不影响结果列表。
    - 🔴 **证据不足不编**：`hits` 为空 ⇒ 200 + 固定话术 + `generated=false/reason=no-evidence`，
      **一次 LLM 都不发**。⚠️ 这一档**不带** `X-AI-Fallback` 头 —— 它不是"下游不可用"，
      而是"按设计不生成"，前端两种显示（普通文案 / 降级标识）就此分开。
    - 🔴 **模型不可用**（429 / 超时 / 5xx / 空 content）⇒ 200 + `X-AI-Fallback: true` + 固定话术 +
      `reason=model-<类型名>`（那一位就是 429 的可见位），⛔ 不是 5xx。
    """
    state = request.app.state
    trace_id = uuid4().hex
    fallback_headers = {"X-AI-Fallback": "true", "X-Trace-Id": trace_id}

    try:
        grant, ticket_via = await resolve_ticket(
            state.settings.ticket_secret, state.http, state.settings.portal_base_url,
            state.settings.internal_token, request.headers.get("X-AI-Ticket") or "")
    except TicketRejected as e:
        return _reject_ticket(e.reason, trace_id)
    except PortalUnreachable as e:
        # 与检索口同形：票通道断 ⇒ 降级（不是 401，也不是 5xx）
        LOGGER.warning("trace_id=%s 洞察口：票通道不可用（%s）⇒ 对外降级", trace_id, type(e).__name__)
        return _insight_body(INSIGHT_FALLBACK_TEXT, False, "ticket-channel-unreachable", trace_id, body, fallback_headers)

    try:
        require_scope(grant, SCOPE_SEARCH, Auditor())
    except ScopeDenied:
        return JSONResponse({"code": SCOPE_DENIED_CODE, "message": "当前票不含该能力", "data": None},
                            status_code=403, headers={"X-Trace-Id": trace_id})

    # 批255：洞察口与对话口**共用同一枚会员桶**（钱是同一本账，分端点限会被"换口打"绕开）。
    # ⛔ `/retrieval/search` 不接：它零生成（判据⑤-1），最坏成本是本机 embedding，不是云端 token。
    rate_decision = state.member_limiter.try_acquire(grant.member_id)
    if not rate_decision.allowed:
        LOGGER.warning("trace_id=%s 会员被限流（洞察口）member_id=%s count=%s reason=%s",
                       trace_id, grant.member_id, rate_decision.count, rate_decision.reason)
        return _reject_rate_limited(rate_decision, trace_id)

    try:
        insight = await state.insight.write(body.query, body.hits)
    except InsightUnavailable as e:
        LOGGER.warning("trace_id=%s 洞察生成不可用：%s", trace_id, str(e)[:120])
        return _insight_body(INSIGHT_FALLBACK_TEXT, False, f"model-{e}", trace_id, body, fallback_headers)

    headers = {"X-Trace-Id": trace_id}
    if not insight.generated and insight.reason == "no-evidence":
        # 证据不足是**正常结果**（没有 X-AI-Fallback），只把原因带回给前端
        LOGGER.info("trace_id=%s 洞察跳过生成（证据不足）corpus=%s hits=0 ticket_via=%s", trace_id, body.corpus, ticket_via)
    else:
        LOGGER.info("trace_id=%s 洞察生成 corpus=%s hits=%d usage=%s ticket_via=%s",
                    trace_id, body.corpus, len(body.hits), getattr(state.llm_no_retry, "last_usage", None), ticket_via)
    return JSONResponse({"code": 200, "message": "success",
                         "data": {"text": insight.text, "generated": insight.generated,
                                  "reason": insight.reason, "traceId": trace_id,
                                  "corpus": body.corpus, "hitsUsed": min(len(body.hits), MAX_HITS)}},
                        headers=headers)


def _insight_body(text: str, generated: bool, reason: str, trace_id: str,
                  body: InsightBody, headers: dict[str, str]) -> JSONResponse:
    """降级那一支的统一返回（固定话术 + `X-AI-Fallback`）。抽出来是为了四支降级**逐字同形**，
    少一个字段就是少一条前端判据。"""
    return JSONResponse({"code": 200, "message": "success",
                         "data": {"text": text, "generated": generated, "reason": reason,
                                  "traceId": trace_id, "corpus": body.corpus,
                                  "hitsUsed": min(len(body.hits), MAX_HITS)}},
                        headers=headers)



class CommentAnalysisBody(BaseModel):
    """`POST /analysis/comment` 的请求体（调用方是 mall-portal 的**服务间**调用）。"""
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    comment_id: int = Field(alias="commentId", gt=0)
    product_id: int | None = Field(default=None, alias="productId")
    product_name: str = Field(default="", alias="productName", max_length=200)
    content: str = Field(min_length=1, max_length=500)
    star: int | None = Field(default=None, ge=1, le=5)


@app.post("/analysis/comment", response_model=None)
async def analyze_comment(request: Request, body: CommentAnalysisBody) -> JSONResponse:
    """A5 第一片：一条评价 → 结构化结论（sentiment / quality / aspects / keywords）。

    - 🔴 **入站鉴权是内部凭据**（`X-Mall-Internal-Token`，D41 同一枚）：调用方是 mall-portal 的
      afterCommit 触发器，**不是**浏览器；⛔ 这里没有 C 端入口（评价分析不该被会员直接驱动花费）。
    - 🔴 **解析不出合规结构 / 模型不可用 ⇒ 200 + `analyzed=false` + reason**，由调用方决定不写回
      （⛔ 不许拿中性值去顶 —— 那等于把"没分析成"写成"分析结果是中性"）。
    - 返回体带 `model`，便于回写时记 `ai_model`（M7 分账要按模型对账）。
    """
    state = request.app.state
    trace_id = uuid4().hex
    if not _internal_token_matches(request.headers.get("X-Mall-Internal-Token"), state.settings.internal_token):
        # 与 mall-search 的内部守卫同形：不回显凭据值，也不说"你猜对了没有"
        return JSONResponse({"code": 401, "message": "缺少内部凭据", "data": None},
                            status_code=401, headers={"X-Trace-Id": trace_id})
    try:
        got = await state.analyzer.analyze(body.content, body.product_name)
    except AnalysisUnavailable as e:
        LOGGER.warning("trace_id=%s 评价分析不可用：%s（comment_id=%s）", trace_id, str(e)[:120], body.comment_id)
        return JSONResponse({"code": 200, "message": "success",
                             "data": {"analyzed": False, "reason": f"model-{e}", "commentId": body.comment_id,
                                      "traceId": trace_id}},
                            headers={"X-AI-Fallback": "true", "X-Trace-Id": trace_id})
    LOGGER.info("trace_id=%s 评价分析 comment_id=%s analyzed=%s sentiment=%s quality=%s aspects=%d keywords=%d suspicion=%s usage=%s",
                trace_id, body.comment_id, got.analyzed, got.sentiment, got.quality, len(got.aspects),
                len(got.keywords), got.suspicion, getattr(state.llm_no_retry, "last_usage", None))
    return JSONResponse({"code": 200, "message": "success",
                         "data": {"analyzed": got.analyzed, "sentiment": got.sentiment, "quality": got.quality,
                                  "aspects": got.aspects, "keywords": got.keywords,
                                  # 批257：`null` 必须是"没判定"，⛔ 不许在这里替它填 'normal'（编结论）
                                  "suspicion": got.suspicion,
                                  "model": state.settings.llm_model, "reason": got.reason,
                                  "commentId": body.comment_id, "traceId": trace_id}},
                        headers={"X-Trace-Id": trace_id})


class ReplySuggestionBody(BaseModel):
    """`POST /analysis/reply-suggestion` 的请求体（批259）。

    🔴 调用方是 mall-admin（经 portal 的内部口），⛔ 没有 C 端入口 —— 这一跳按次花钱，
    让浏览器直接驱动它等于把"点一下按钮"变成"花一次云端 token"。
    `extra="ignore"` ⇒ 多塞的键丢掉（与 `/analysis/summary` 同一结构性口径）。
    """
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    comment_id: int = Field(alias="commentId", ge=1)
    content: str = Field(min_length=1, max_length=500)
    product_name: str = Field(default="", alias="productName", max_length=120)


@app.post("/analysis/reply-suggestion", response_model=None)
async def suggest_reply(request: Request, body: ReplySuggestionBody) -> JSONResponse:
    """A5 第三片：给一条评价起草**商家回复建议**。🔴 **只回文本、一个字节都不写库**（写库要加列 = DDL，
    而这一格的需求是"有句话可改"，起草完当场复制就够 —— 与 A6.2 营销建议同形）。

    - 入站鉴权 = 内部凭据（D41 同一枚），⛔ 不给浏览器。
    - 不合规（造数字 / 替商家承诺 / 超长 / 非 JSON）⇒ **200 + `ok=false` + reason**，
      ⛔ 不许回一句通用客气话顶上（那把"没做成"包装成"做成了但平庸"）。
    """
    state = request.app.state
    trace_id = uuid4().hex
    if not _internal_token_matches(request.headers.get("X-Mall-Internal-Token"), state.settings.internal_token):
        return JSONResponse({"code": 401, "message": "缺少内部凭据", "data": None},
                            status_code=401, headers={"X-Trace-Id": trace_id})
    try:
        got = await state.suggester.draft(body.content, body.product_name)
    except SuggestionUnavailable as e:
        LOGGER.warning("trace_id=%s 回复建议不可用：%s（comment_id=%s）", trace_id, str(e)[:120], body.comment_id)
        return JSONResponse({"code": 200, "message": "success",
                             "data": {"ok": False, "reason": f"model-{e}", "commentId": body.comment_id,
                                      "traceId": trace_id}},
                            headers={"X-AI-Fallback": "true", "X-Trace-Id": trace_id})
    LOGGER.info("trace_id=%s 回复建议 comment_id=%s ok=%s chars=%d reason=%s usage=%s",
                trace_id, body.comment_id, got.ok, len(got.text), got.reason,
                getattr(state.llm_no_retry, "last_usage", None))
    return JSONResponse({"code": 200, "message": "success",
                         "data": {"ok": got.ok, "suggestedReply": got.text, "reason": got.reason,
                                  "model": state.settings.llm_model,
                                  "commentId": body.comment_id, "traceId": trace_id}},
                        headers={"X-Trace-Id": trace_id})


class Text2SqlBody(BaseModel):
    """`POST /text2sql/query` 的请求体（调用方是服务间，⛔ 无浏览器入口）。"""
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    question: str = Field(min_length=1, max_length=200)


class SummaryAspectRow(BaseModel):
    """`pms_comment_ai_aspect` 的一行（调用方读好再送来，⛔ mall-ai 不直连库）。"""

    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    aspect: str = Field(min_length=1, max_length=40)
    positive_count: int = Field(default=0, alias="positiveCount", ge=0, le=1_000_000)
    negative_count: int = Field(default=0, alias="negativeCount", ge=0, le=1_000_000)


class SummaryBody(BaseModel):
    """`POST /analysis/summary` 的请求体（批169 A5「摘要」，调用方是**服务间**）。

    🔴 这里**没有**任何装评价原文 / 昵称 / 手机号的字段，且 `extra="ignore"` ⇒ 调用方多塞的键一律丢掉
    ⇒ 「脱敏」是结构性的（判据⑤ 用一个塞了标记串的调用去咬它），不是靠纪律。
    """

    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    product_id: int = Field(alias="productId", gt=0)
    product_name: str = Field(default="", alias="productName", max_length=200)
    aspects: list[SummaryAspectRow] = Field(default_factory=list, max_length=50)
    analyzed_count: int = Field(alias="analyzedCount", ge=0, le=1_000_000)


class SummaryInvalidateBody(BaseModel):
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    product_id: int = Field(alias="productId", gt=0)


def _summary_gate(request: Request) -> JSONResponse | None:
    """内部凭据门（D41 同一枚），与 `/analysis/comment` 逐字同形：不回显凭据值、真 HTTP 401。"""
    state = request.app.state
    if not _internal_token_matches(request.headers.get("X-Mall-Internal-Token"), state.settings.internal_token):
        return JSONResponse({"code": 401, "message": "缺少内部凭据", "data": None}, status_code=401,
                            headers={"X-Trace-Id": uuid4().hex})
    return None


@app.post("/analysis/summary", response_model=None)
async def product_summary(request: Request, body: SummaryBody) -> JSONResponse:
    """A5 第二片：把某商品的**评价聚合结果**写成一句人读摘要（`plan/04b` 草案，批169）。

    - 🔴 **入站鉴权是内部凭据**（`X-Mall-Internal-Token`）：调用方是服务端（A4 导购 / 运营巡检），
      ⛔ 不给 C 端直挂 —— 摘要会花钱，且草案 §7① 本批拍的是「先只做内部」。
    - 🔴 **条数不够 ⇒ `data:null` + `reason=insufficient-evidence`，一次 LLM 都不发**（判据① 的阳性对照）。
    - 🔴 **模型不可用 ⇒ 200 + `X-AI-Fallback: true` + `data:null`**（不是 5xx，降级帧与洞察同形）。
    - 🔴 **缓存命中回 `cached:true` 且零 LLM 发**（判据③）；命中与否用 `QueryCache.hits` 的**增量**判，
      ⛔ 不靠"看起来第二次快一点"。
    """
    denied = _summary_gate(request)
    if denied is not None:
        return denied
    state = request.app.state
    trace_id = uuid4().hex
    rows = [r.model_dump(by_alias=True) for r in body.aspects]   # 🔴 by_alias：`_facts` 读的是对外键名 positiveCount/negativeCount
    cache: QueryCache = state.summary_cache
    key = f"summary:{body.product_id}"

    async def fill() -> object:
        return await state.summary.summarize(body.product_id, body.product_name, rows, body.analyzed_count)

    hits_before = cache.hits
    try:
        got = await cache.aget_or_fill(key, lambda: fill())
    except SummaryUnavailable as e:
        LOGGER.warning("trace_id=%s 摘要生成不可用：%s（product_id=%s）", trace_id, str(e)[:120], body.product_id)
        return JSONResponse({"code": 200, "message": "success",
                             "data": None, "reason": f"model-{e}", "traceId": trace_id},
                            headers={"X-AI-Fallback": "true", "X-Trace-Id": trace_id})
    cached = cache.hits > hits_before

    if got.data is None:
        # 两档「按设计不出话」：不带 X-AI-Fallback（那不是下游坏了）
        LOGGER.info("trace_id=%s 摘要跳过生成 reason=%s product_id=%d analyzed=%d cached=%s",
                    trace_id, got.reason, body.product_id, body.analyzed_count, cached)
        return JSONResponse({"code": 200, "message": "success", "data": None, "reason": got.reason,
                             "traceId": trace_id, "cached": cached}, headers={"X-Trace-Id": trace_id})

    payload = dict(got.data)
    payload["cached"] = cached
    payload["traceId"] = trace_id
    LOGGER.info("trace_id=%s 摘要 product_id=%d based_on=%d pros=%d cons=%s cached=%s usage=%s",
                trace_id, body.product_id, payload["basedOn"], len(payload["pros"]), len(payload["cons"]),
                cached, getattr(state.llm_no_retry, "last_usage", None))
    return JSONResponse({"code": 200, "message": "success", "data": payload}, headers={"X-Trace-Id": trace_id})


@app.post("/analysis/summary/invalidate", response_model=None)
async def product_summary_invalidate(request: Request, body: SummaryInvalidateBody) -> JSONResponse:
    """让某商品的摘要缓存立即作废（草案 §4「新评论落库后删该键」的那半，进程内版）。

    🔴 本批**只有这个口**，portal 侧「分析完成 → 调它」的接线没做 ⇒ 记 🟡（见 logs/批169）。
    ⛔ 这里不发 LLM、不碰库：删一个键不该有成本。
    """
    denied = _summary_gate(request)
    if denied is not None:
        return denied
    request.app.state.summary_cache.expire(f"summary:{body.product_id}")
    return JSONResponse({"code": 200, "message": "success",
                         "data": {"productId": body.product_id, "invalidated": True}},
                        headers={"X-Trace-Id": uuid4().hex})


@app.post("/text2sql/query", response_model=None)
async def text2sql_query(request: Request, body: Text2SqlBody) -> JSONResponse:
    """A6.1：自然语言 → 结构化查询对象 → 过 Java 侧四道闸门 → 回行集。

    🔴 **鉴权是内部凭据**（`X-Mall-Internal-Token`，D41 同一枚）：这条口会读到 `v_ai_*` 视图，
    ⛔ 不给 C 端入口（同 `/analysis/comment` 的理由）。

    🔴 **形状不合格的三种失败要分得开**（调用方据此决定要不要重试）：
    - `shape`：模型产的对象不合形状 ⇒ **根本没发往 Java**（`sentToJava=false`）⇒ 重试无用；
    - `gate`：Java 侧闸门拒（带 `rejectedGate`）⇒ 同样是"这个对象不行"，重试无用；
    - 通道/模型不可用：`X-AI-Fallback: true` ⇒ 这一发不是"对象不行"，换个时刻可能就好了。
    """
    state = request.app.state
    trace_id = uuid4().hex
    if not _internal_token_matches(request.headers.get("X-Mall-Internal-Token"), state.settings.internal_token):
        return JSONResponse({"code": 401, "message": "缺少内部凭据", "data": None},
                            status_code=401, headers={"X-Trace-Id": trace_id})

    try:
        query = await state.text2sql.plan(body.question)
    except QueryShapeInvalid as e:
        # 🔴 本地就拦下了 —— 判据⑥ 的那条「畸形对象 ⇒ Java 侧 ums_risk_event 零新增」看的就是这个分支
        LOGGER.warning("trace_id=%s text2sql 形状不合格：%s", trace_id, str(e)[:120])
        return JSONResponse({"code": 200, "message": "success",
                             "data": {"ok": False, "stage": "shape", "sentToJava": False,
                                      "reason": str(e)[:200], "traceId": trace_id}},
                            headers={"X-AI-Fallback": "true", "X-Trace-Id": trace_id})
    except PlannerUnavailable as e:
        LOGGER.warning("trace_id=%s text2sql 规划器不可用：%s", trace_id, str(e)[:120])
        return JSONResponse({"code": 200, "message": "success",
                             "data": {"ok": False, "stage": "planner", "sentToJava": False,
                                      "reason": f"planner-{e}", "traceId": trace_id}},
                            headers={"X-AI-Fallback": "true", "X-Trace-Id": trace_id})

    got = await state.java.ai_query(query.model_dump(by_alias=True))
    if not got.ok:
        LOGGER.warning("trace_id=%s text2sql 被拒/不可用 gate=%s detail=%s",
                       trace_id, got.rejected_gate, got.detail)
        return JSONResponse({"code": 200, "message": "success",
                             "data": {"ok": False, "stage": "gate" if got.rejected_gate is not None else "channel",
                                      "sentToJava": got.attempted, "rejectedGate": got.rejected_gate,
                                      "reason": got.reason or got.detail, "query": query.model_dump(by_alias=True),
                                      "traceId": trace_id}},
                            headers={"X-AI-Fallback": "true", "X-Trace-Id": trace_id})

    LOGGER.info("trace_id=%s text2sql view=%s rows=%d", trace_id, query.view, got.row_count)
    return JSONResponse({"code": 200, "message": "success",
                         "data": {"ok": True, "stage": "done", "sentToJava": True,
                                  "rows": got.rows, "rowCount": got.row_count,
                                  "query": query.model_dump(by_alias=True), "traceId": trace_id}},
                        headers={"X-Trace-Id": trace_id})


@app.post("/chat/stream", response_model=None)
async def chat_stream(request: Request, body: ChatBody) -> StreamingResponse | JSONResponse:
    state = request.app.state
    trace_id = uuid4().hex
    request_id = _request_id(request)
    started = time.monotonic()

    try:
        grant, ticket_via = await resolve_ticket(
            state.settings.ticket_secret, state.http, state.settings.portal_base_url,
            state.settings.internal_token, request.headers.get("X-AI-Ticket") or "")
    except TicketRejected as e:
        return _reject_ticket(e.reason, trace_id)
    except PortalUnreachable as e:
        # 批70-③：Java 通道断（票根问不到）不再是 503 —— 前端面对 503 只做「稍后重试」、
        # 不渲染降级标识，而这条通路的正确语义是「**通道不可用 ⇒ 降级**」，与模型断同一形状：
        # HTTP 200 + `X-AI-Fallback: true` + `delta(话术)` + `done(finishReason=fallback)`。
        # 原来那句「不能让前端把部署断了误读成票过期」仍然成立 —— 换的是降级，不是换 401。
        LOGGER.warning("trace_id=%s Java 通道不可用（%s）⇒ 对外降级", trace_id, type(e).__name__)
        PROBLEMS.record("channel-degraded", trace_id=trace_id, content=body.content,
                        error=type(e).__name__)
        # 🔴 批232：降级轮也要有观测面记录 —— 票根问不到发生在 start_turn（:692）之前，此前这一支
        # **整轮不进 Langfuse**（Langfuse 甲判据③现场照出：降级轮的 traceId 在 events 表查不到）。
        # 补一枚同形 root（aiFallback=true ⇒ end() 自动补 degraded 分）；threadId 取不到（票没验过）。
        _rec = start_turn(getattr(state, "langfuse", None), trace_id=trace_id, name="chat-turn",
                          input_text=body.content)
        _rec.end(metadata=_trace_meta(thread_id="(ticket-unverified)", frames=2, finish="fallback",
                                      fallback=True, disconnected=False, started=started,
                                      usage={}, error=f"{type(e).__name__}: {e}"))
        return _degraded_stream(request_id, trace_id)

    # 批70-1 判据②：权限只按票上的 scope 判（D43 裁决 4），不足 ⇒ 403 + 审计留痕。
    # 用 403 而不是 401 —— 401 在本通道已被 B-F2 锁死成「重换票」，而 scope 不足重换也没用。
    auditor = Auditor()
    try:
        require_scope(grant, SCOPE_CHAT, auditor)
    except ScopeDenied:
        return JSONResponse(
            status_code=403,
            content={"code": SCOPE_DENIED_CODE, "message": "当前票不含该能力", "data": None},
            headers={"X-Trace-Id": trace_id},
        )

    # 批255 会员级请求闸。🔴 位置是判据 R7 的全部内容：**在 scope 门之后、thread 与任何花费之前** ——
    # 坏票（401）与无权限（403）都不该消耗配额，而红的那一发必须一次模型都不调（同 L2 那五道闸
    # 「闸在发请求之前决断：红的是闸不是模型」，`retrieval/rerank_l2.py:114-121`）。
    # ⚠️ 代价写在这里：被拦的这一轮 `start_turn` 还没发生 ⇒ **不进 Langfuse**（批232 学过这条的痛）。
    #    选择是接受，因为限流轮不是一次模型往返，而它的读数面是下面那行 WARNING + `stats()`。
    rate_decision = state.member_limiter.try_acquire(grant.member_id)
    if not rate_decision.allowed:
        LOGGER.warning("trace_id=%s 会员被限流 member_id=%s count=%s reason=%s stats=%s",
                       trace_id, grant.member_id, rate_decision.count, rate_decision.reason,
                       state.member_limiter.stats())
        return _reject_rate_limited(rate_decision, trace_id)

    # 🔴 服务端权威：thread 只由票里的 sessionId 决定。前端 body 里那位只用来对账，
    # 不一致时以票为准并留一行读数（客户端永远没有「替别人/替另一个会话挑 thread」这条路）
    if body.session_id and body.session_id != grant.session_id:
        LOGGER.warning("trace_id=%s body.sessionId 与票不一致，按票为准 body=%s ticket=%s",
                       trace_id, body.session_id, grant.session_id)
    thread_id = f"{grant.member_id}:{grant.session_id}"

    # 批132（乙）→ 批206：这一轮的 trace 生命周期。🔴 关联键 = 上面那个 `trace_id` 原样
    # （D68 第 3 条：契约 `done.traceId` 不改字段，只让它与 Langfuse UI 里那条 trace 同指一个 id）。
    # root 开在轮次起点（ticket/scope 两门之后），子 span（图 / LLM 生成）挂在它下面；
    # ⛔ 不在这条路上加任何必答项：观测面没配就整格关闭、SDK 抛错也只记日志（见 app/langfuse_report.py）。
    recorder = start_turn(getattr(state, "langfuse", None), trace_id=trace_id, name="chat-turn",
                          input_text=body.content,
                          # 批324 甲 · session 归组：票里的 sid 是**服务端权威会话号**（同一会话的多轮
                          # 在 Langfuse「Sessions」视图归到一组）；⛔ 不用 body.sessionId（它只是被校验过）。
                          session_id=grant.session_id)
    # 批206：图子 span —— 一条 trace 里看得出「这一轮路由到哪、依据来源是什么」。
    graph_span = recorder.child("cs-graph", as_type="chain", input={"questionChars": len(body.content)})
    # 🔴 收口轮（2026-09-28）补两个观察位：W2/W3 的 H5 判据要拿「resume 走了没」「首轮文本里有没有商品上下文」，
    # 原来那行只有 thread/scope ⇒ 换成真服务后没有 mock 那份日志可对，这两格判不了。
    # content 用 %r：换行/制表符会被转义，用户输入不会把这一行打断；dev 侧车打全文（生产化时另立口径）。
    LOGGER.info("trace_id=%s request_id=%s thread=%s scope=%s ticket_via=%s resume=%s content=%r 开始流式",
                trace_id, request_id, thread_id, grant.scope, ticket_via, "Y" if body.resume else "N", body.content)

    # —— A3/A4：先跑对话图拿**路由 + 依据 + 帧**，再决定这一轮怎么渲染 ——
    # 🔴 member_id 只从票来（`grant.member_id`）；⛔ 绝不从 body 里取（那是越权的入口）。
    # 🔴 `sink` 走**运行期 configurable** 而不是 state：A4 的 ask/card 载荷含用户偏好值，
    #    而 state 会被 SQLite 落盘 —— §3.4 红线要求画像不进快照（判据⑦ 用哨兵串在库里查 0 命中）。
    sink: dict = {}
    # 批205：对话图这一段是本端点**唯一没有出口的内部环节**——上游票/权限、下游首 token、
    # 流中途异常各有兜底（分别落 401/降级/`done(error)`），唯独 node 里未捕的异常会从
    # `ainvoke` 裸穿成 HTTP 500，推翻 A1「不是 500」的验收。所以这一段整体兜成降级形状
    # （200 + `X-AI-Fallback` + `done(finishReason=fallback)`），运维面 ERROR 日志 + trace
    # metadata 里 `finishReason=graph-error` 留痕。⛔ 不接成 catch-all 全局：404/405/400 的
    # 语义仍归 FastAPI（与 Java 侧 `GlobalExceptionHandler` 同一条裁决）。
    try:
        # 批258 续答通道。🔴 **先探再投**：探针② 现证「线程上没有挂起的追问时把答复投进去，不报错、
        #   而是被当一轮新对话从头跑掉」—— 那会让用户以为"我答了她没收到"。所以这里读一次持久化状态，
        #   只有上一轮**确实停在导购追问**（`pending_topic == 'shopping'`）才把 `resume` 当槽位答案用，
        #   否则原样忽略并留一行 WARNING（可对着日志查"为什么我这句没生效"）。
        # ⛔ 不用 `Command(resume=...)`/`interrupt()`：探针③ 现证挂起时**节点不 return ⇒
        #   `pending_topic` 与 `ask_retry` 都不落盘**（`docs/api/ai.md` 探针④ 那句"interrupt 期间它的状态
        #   没落盘"是同一件事），于是下一句"500 以内"不再被接住、`MAX_ASK_RETRY` 也永远走不到；
        #   而 resume 语义要的"结构答案直接进槽位"这层价值，走 `configurable` 就拿到了，
        #   还顺带守住"值不进快照"。理由与两条探针读数记在 D88。
        resume_value = (body.resume or "").strip()
        slot_answer = ""
        if resume_value:
            if getattr(state, "checkpoint_saver", None) is None:
                # 没装 checkpointer ⇒ 线程上没有任何跨轮状态可探（探针实测 `aget_state` 直接抛
                # `ValueError: No checkpointer set`）。这一路只有夹具与"不落盘的 dev 装配"会走到，
                # 直接把 resume 当槽位答案用；⛔ 不许让它抛异常 —— 那会被下面整体兜成降级轮次，
                # 用户看到的是"AI 不可用"，实际只是我探错了东西。
                slot_answer = resume_value
            else:
                snap = await state.cs_graph.aget_state({"configurable": {"thread_id": thread_id}})
                if (snap.values or {}).get("pending_topic") == "shopping":
                    slot_answer = resume_value
                else:
                    LOGGER.warning("trace_id=%s 收到 resume 但该线程没停在导购追问（pending=%s）⇒ 按普通轮次跑",
                                   trace_id, (snap.values or {}).get("pending_topic"))
        # 🔴 载体 = `sink`（探针④：configurable 顶层的标量会被连 metadata 一起落盘，见下面 ainvoke 那段注释）
        if slot_answer:
            sink["slot_answer"] = slot_answer
        cs = await state.cs_graph.ainvoke(
            {"user_text": body.content, "thread_id": thread_id, "member_id": grant.member_id,
             "session_id": grant.session_id, "scope": tuple(grant.scope)},
            # 🔴 `scopes` 也走运行期 configurable（同 `sink` 的理由：不进快照/checkpoint）。
            #    A6.2 的权限门在 `marketing_node` 里读它 —— 顶层入口分不出意图，判不了这个。
            # 🔴 批258：续答值搭在 **`sink` 里面**而不是顶层键 —— 探针④ 现证这版 LangGraph 会把
            #    configurable 的**标量**值连 metadata 一起写进 checkpoint（复合值不会），
            #    所以"configurable 不落盘"这个前提只对 `sink`/`scopes` 这种形状成立。
            config={"configurable": {"thread_id": thread_id, "sink": sink, "scopes": tuple(grant.scope or ())}})
    except Exception as e:  # noqa: BLE001 图内 bug 也必须落成用户可见的降级，不是 500
        LOGGER.error("trace_id=%s 对话图未捕异常 ⇒ 降级（不是 500）：%s: %s",
                     trace_id, type(e).__name__, str(e)[:200])
        graph_span.end(level="ERROR", status_message=f"{type(e).__name__}: {e}"[:200])
        PROBLEMS.record("graph-error", trace_id=trace_id, content=body.content,
                        error=f"{type(e).__name__}: {e}")
        recorder.end(metadata=_trace_meta(thread_id=thread_id, frames=0, finish="graph-error",
                                          fallback=True, disconnected=False, started=started,
                                          usage={}, error=f"{type(e).__name__}: {e}"),
                     level="ERROR", status_message=f"{type(e).__name__}: {e}"[:200])
        return _degraded_stream(request_id, trace_id)
    # 计划消化段也在同一个 try 里：图产出畸形结构（replies 形状不对等）与图本身崩同属一类
    # ——都是「代码内部坏了」，对外都该是同一个降级形状，而不是 500。
    try:
        plan = cs.get("replies") or [["llm", {"text": ""}]]
        grounding = cs.get("grounding") or {}
        pre_frames, llm_grounding, wants_llm = [], "", False
        for kind, payload in plan:
            payload = payload or {}
            if kind == "llm":
                wants_llm, llm_grounding = True, payload.get("text", "")
            elif kind in ("verbatim", "fixed"):
                pre_frames.append(delta(payload.get("text", "")))
            elif kind == "sink":
                for item in sink.get("frames") or []:
                    which = item.get("frame")
                    if which == "ask":
                        pre_frames.append(ask(item.get("question", ""), item.get("collected"),
                                              item.get("options"), item.get("retryCount")))
                    elif which == "card":
                        pre_frames.append(card(item.get("kind", "product"), item.get("items") or [],
                                               item.get("note"), item.get("preferenceHint")))
                    elif which == "llm":
                        wants_llm, llm_grounding = True, item.get("text", "")
            else:
                LOGGER.warning("trace_id=%s 未知的回复计划类型 %r（忽略）", trace_id, kind)
        degraded = bool(cs.get("degraded")) or bool(sink.get("degraded"))
        finish_reason = cs.get("finish_reason") or "stop"
        graph_span.end(output={"intent": cs.get("intent"), "rule": cs.get("intent_rule"),
                               "agentPath": ">".join(cs.get("agent_path") or []),
                               "finishReason": finish_reason, "degraded": degraded})
    except Exception as e:  # noqa: BLE001 同上：畸形计划落降级，不是 500
        LOGGER.error("trace_id=%s 图计划消化异常 ⇒ 降级（不是 500）：%s: %s",
                     trace_id, type(e).__name__, str(e)[:200])
        graph_span.end(level="ERROR", status_message=f"{type(e).__name__}: {e}"[:200])
        PROBLEMS.record("graph-error", trace_id=trace_id, content=body.content,
                        error=f"{type(e).__name__}: {e}")
        recorder.end(metadata=_trace_meta(thread_id=thread_id, frames=0, finish="graph-error",
                                          fallback=True, disconnected=False, started=started,
                                          usage={}, error=f"{type(e).__name__}: {e}"),
                     level="ERROR", status_message=f"{type(e).__name__}: {e}"[:200])
        return _degraded_stream(request_id, trace_id)
    # 判据⑦：意图分类的读数就落这一行（intent + 命中的规则名 + 依据来源 + 有没有据 + 追问次数 + 降级位）
    LOGGER.info("trace_id=%s intent=%s rule=%s source=%s hit=%s plan=%s finish=%s retry=%s degraded=%s path=%s",
                trace_id, cs.get("intent"), cs.get("intent_rule"), grounding.get("source"), grounding.get("hit"),
                "+".join(kind for kind, _ in plan), finish_reason, cs.get("ask_retry"), degraded,
                ">".join(cs.get("agent_path") or []))

    if not wants_llm:
        # 全是现成帧（政策原文 / 固定话术 / 追问 / 卡片）⇒ **零生成**，直接发完收尾。
        async def plain_stream():
            # 批205：断连也要留痕。原来只在**正常走完**才报——客户端在零生成那一支中途走掉
            # （拿完追问条就关页）的话，这一轮在 trace 里整条消失。形状照抄 event_stream：
            # 探针⑥ 现证取消走 CancelledError 这条通道，单列一档再放行。
            frames = 0
            disconnected = False
            try:
                for frame in pre_frames:
                    frames += 1
                    yield frame
                yield done(finish_reason, degraded, trace_id)
                frames += 1          # done 也是一帧：数「实际发出的」，中断时不含没发出去的
            except asyncio.CancelledError:
                disconnected = True
                raise
            finally:
                # ⛔ 这一路**不报 usage**：`state.llm.last_usage` 是应用级可变量，零生成的轮次没打模型，
                # 读它会上一轮的 token 记到这一轮头上（宁可缺这一格，也不要一条假的成本读数）。
                if degraded:
                    # 批207：图自己标的降级也是"没按设计走"的问题轮 —— 进账本给 harvest 收
                    PROBLEMS.record("turn-degraded", trace_id=trace_id, content=body.content,
                                    intent=cs.get("intent"), rule=cs.get("intent_rule"),
                                    finishReason=finish_reason,
                                    # 欠账批③（⑤#2）：**为什么降级** —— 改前这一格没有，于是"精排坏了"与"精排没装"
                                    # 在账本里长得一模一样（都是 `degraded=True`）。🔴 走 **sink** 不走 state：
                                    # LangGraph 的 state 只认 schema 里声明过的键（实测 `out` 里多挂的键会被丢掉），
                                    # 而 sink 本来就是"运行期载荷、不进快照"那条通道。来源见 `agents/cs.py`。
                                    degradedReason=sink.get("degraded_reason"))
                recorder.end(metadata=_trace_meta(thread_id=thread_id, frames=frames,
                                                  finish=finish_reason, fallback=degraded,
                                                  disconnected=disconnected, started=started,
                                                  usage={}),
                             level="WARNING" if degraded else None)
        return StreamingResponse(plain_stream(), media_type="text/event-stream",
                                 headers=_stream_headers(request_id, trace_id, fallback=degraded))

    # 批288 · B6 案 A：**只有 A4 导购轮**（图里走过 shop 节点、且这一发本来就要调 LLM）才加改写协议
    # ⇒ 零新增调用（纸面 §7 D 定稿"不额外加调用"没被破），闲聊/政策/工单轮的 prompt 一字不变。
    rewrite_expected = "shop" in (cs.get("agent_path") or [])
    system_prompt = SYSTEM_PROMPT + _grounding_block({"text": llm_grounding})
    if rewrite_expected:
        system_prompt += query_rewrite.REWRITE_INSTRUCTION
    messages = [
        {"role": "system", "content": system_prompt},
        # 批70-1 判据④：不可信输入包进 <user_data>（尖括号已转义，用户塞 </user_data> 也出不去边界）
        {"role": "user", "content": wrap_user_data(body.content)},
    ]

    # 先把首 token 拿在手里再决定响应头：X-AI-Fallback（B-F6 与 done.aiFallback 同义）必须在头里，
    # 而头一旦随第一帧发出就改不了了。首 token 失败 ⇒ 这一条降级链在头里就交代清楚。
    # 批206：生成子 span —— usage 在最后一个流式块才到，end 落在 event_stream 的 finally
    # （与 record_usage 同一个位置）；首 token 就失败的那发在 finally 里按 ERROR 收。
    gen_span = recorder.child("llm-chat", as_type="generation",
                              input={"questionChars": len(body.content),
                                     "groundingChars": len(llm_grounding)})
    agen = state.llm.stream_text(messages)
    first_piece: str | None = None
    preflight_error: Exception | None = None
    try:
        first_piece = await anext(agen)
    except StopAsyncIteration:
        pass
    except Exception as e:  # 网络/配额/未配置都归到降级，不把它变成 500
        preflight_error = e
    first_token_ms = int((time.monotonic() - started) * 1000)

    fallback_at_headers = preflight_error is not None or degraded
    if preflight_error is not None:
        LOGGER.warning("trace_id=%s 首 token 失败 ⇒ 降级：%s: %s", trace_id,
                       type(preflight_error).__name__, preflight_error)
        PROBLEMS.record("first-token-fail", trace_id=trace_id, content=body.content,
                        intent=cs.get("intent"), rule=cs.get("intent_rule"),
                        error=type(preflight_error).__name__)

    async def event_stream():
        frames = 0
        ai_fallback = fallback_at_headers
        disconnected = False
        stream_finish = "stop"
        # 批288 · B6：回答正文开头那行 `<rewrite>…</rewrite>` 是**给系统的**，⛔ 不进用户可见流。
        # 非 A4 轮 `strip is None` ⇒ 这一路的字节行为与今天逐字相同（案 A 的影响面只有 A4）。
        strip = query_rewrite.HeadStripper() if rewrite_expected else None
        vis_chars = 0

        def visible(piece: str) -> str:
            nonlocal vis_chars
            out = strip.feed(piece) if strip is not None else piece
            vis_chars += len(out)
            return out

        try:
            # A4：先把图算出来的现成帧发出去（追问条 / 商品卡）。放在最前面是因为
            # 它们**不依赖模型** —— 模型挂了也不该把已算好的候选藏起来。
            for frame in pre_frames:
                frames += 1
                yield frame
            if preflight_error is not None:
                # 首 token 就失败：头里的 X-AI-Fallback 已经是 true，这里只补帧（B-F6 两边同义）
                yield delta(FALLBACK_TEXT)
                yield done("fallback", True, trace_id)
                frames += 1
                stream_finish = "fallback"
                return
            if first_piece is not None:
                head = visible(first_piece)
                if head:
                    frames += 1
                    yield delta(head)
            async for piece in agen:
                # 保留这一格轮询是为了「客户端优雅关闭（FIN）而任务没被取消」那种形状；
                # 承重的仍是上面那档 CancelledError（探针⑥ 的 RST 读数里轮询没触发）
                if await request.is_disconnected():
                    disconnected = True
                    break
                rest = visible(piece)
                if rest:
                    frames += 1
                    yield delta(rest)
            if not disconnected:
                # 批288 · B6：协议没等到闭标签时开头还压在缓冲里（模型不按协议那种形状）⇒ 原样放行，
                # ⛔ 不许把正文吞在缓冲里。放行之后才判"这一轮到底有没有正文"。
                tail = strip.flush() if strip is not None else ""
                if tail:
                    vis_chars += len(tail)
                    frames += 1
                    yield delta(tail)
                if strip is not None and strip.rewrite:
                    # "下一轮生效"：按**本轮 prefs 的话题指纹**存，下一轮同指纹才取得走（一轮有效）。
                    query_rewrite.cache.put(thread_id, str((sink or {}).get("topic_fp") or ""),
                                            strip.rewrite)
                # 批206：模型零内容（无异常、0 个 delta）—— llm.py:63 现证的「思考型模型
                # max_tokens 太小 ⇒ 静默回空」这格必须看得见（账本记 llm-empty-reply）。
                # 🔴 批224（用户 blanket 授权）：对外形状从「空 done(stop)」改成**降级话术帧** ——
                # 空白回答对用户就是"什么都没发生"；而这一支与 B-F6 的两支（首 token 失败 / 票根问不到）
                # 本质同类：模型这一轮交不出内容。⇒ 复用既有降级形状（delta(话术) + done(fallback, true)，
                # 对前端**零新增形状**），用户拿到「正常气泡 + 降级标识」+ 一句可理解的话。
                # ⛔ 账本分类不变（仍单记 llm-empty-reply，与 first-token-fail 分开）。
                # 🔴 批288 把同一形状扩到「只吐改写行、正文 0 字」那种读法（有 delta 但可见正文为空）。
                if first_piece is None or vis_chars == 0:
                    LOGGER.warning("trace_id=%s 模型零内容返回（delta 档=%s 可见正文=%d 字符）",
                                   trace_id, "无" if first_piece is None else "有", vis_chars)
                    PROBLEMS.record("llm-empty-reply", trace_id=trace_id, content=body.content,
                                    intent=cs.get("intent"), rule=cs.get("intent_rule"))
                    yield delta(FALLBACK_TEXT)
                    yield done("fallback", True, trace_id)
                    frames += 1
                    stream_finish = "fallback"
                    return
                yield done("stop", ai_fallback, trace_id)
                frames += 1
        except asyncio.CancelledError:
            # 🔴 探针⑥（p6_disconnect.py）现证：客户端 RST 之后，uvicorn 走的是**任务取消**这条通道，
            # `await request.is_disconnected()` 轮询在那次读数里从没触发（is_disconnected_at=-1）。
            # CancelledError 继承自 BaseException 而不是 Exception，所以它必须单列一档，
            # 否则下面那档接不住，日志里就看不见「是客户端走的、不是模型断的」。
            # 人不在了，done 帧发不出去也不补发 —— 靠 finally 的那行 disconnect=true 落账。
            disconnected = True
            raise
        except Exception as e:
            # 中途断：头已经随第一帧发出去了，补不了 X-AI-Fallback，只能在 done 帧里交代
            # （这是响应头时序的表达能力边界，不是缺陷；批70 的心跳帧会把它挪到头之后）
            LOGGER.error("trace_id=%s 流中途异常：%s: %s", trace_id, type(e).__name__, e)
            PROBLEMS.record("mid-stream-error", trace_id=trace_id, content=body.content,
                            error=f"{type(e).__name__}: {e}")
            if not disconnected:
                yield done("error", True, trace_id)
                frames += 1
                stream_finish = "error"
        finally:
            await agen.aclose()
            record_usage("chat", state.llm)   # M7 成本分账（⛔ 必须在这 —— usage 在最后一块才到）
            usage = state.llm.last_usage or {}
            LOGGER.info("trace_id=%s frames=%d first_token_ms=%d total_ms=%d disconnect=%s "
                        "prompt_tokens=%s completion_tokens=%s total_tokens=%s",
                        trace_id, frames, first_token_ms, int((time.monotonic() - started) * 1000), disconnected,
                        usage.get('prompt_tokens', '-'), usage.get('completion_tokens', '-'),
                        usage.get('total_tokens', '-'))
            # 批132（乙）→ 批206：这一行报完紧接着把同一批读数落成 trace —— ⛔ 关联键用的就是
            # 上面那行日志里的 trace_id（原样、不再生成一个），UI 与日志因此指同一条链。
            # 落点是 finally：客户端 RST 走的是任务取消那条通道，done 帧发不出去也要留这一笔。
            # 子 span 先收、root 后收；首 token 就失败的那发按 ERROR 收（usage 必然为空）。
            if preflight_error is not None:
                gen_span.end(level="ERROR",
                             status_message=f"{type(preflight_error).__name__}: {preflight_error}")
            else:
                gen_span.end(model=state.settings.llm_model,
                             usage_details={k: int(usage[k]) for k in
                                            ("prompt_tokens", "completion_tokens", "total_tokens")
                                            if isinstance(usage.get(k), (int, float))},
                             metadata={"firstTokenMs": first_token_ms})
            recorder.end(metadata=_trace_meta(thread_id=thread_id, frames=frames, finish=stream_finish,
                                              fallback=ai_fallback, disconnected=disconnected,
                                              started=started, usage=usage, first_ms=first_token_ms),
                         level="WARNING" if ai_fallback else None)
            # 批256：保留期的运行中补扫放在**这一轮彻底落账之后**（finally 的最后一步）。
            # 未到间隔时它只是一次浮点比较就返回（`skipped="not-due"`），所以一天里只有
            # 一个倒霉请求会真的扫 —— 而那一次用户的帧序已经发完了，⛔ 不影响首字延迟。
            await state.retention.maybe_run(state.checkpoint_saver)

    headers = _stream_headers(request_id, trace_id, fallback=fallback_at_headers)
    return StreamingResponse(event_stream(), media_type="text/event-stream", headers=headers)


__all__ = ["app", "ask", "card", "ChatBody"]
