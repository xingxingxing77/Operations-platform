"""mall-ai 服务入口：以 sidecar 进程形态提供 AI 能力，对话入口只有一个。

路由与意图判断的知识只存在于此服务，不复制到 Java 侧或浏览器侧。
对话链路包含 SSE 四类帧编码（delta/ask/card/done）、短期票校验、真流式输出与客户端断连处理。

启动时刻意 fail-loud：先读 Nacos 配置，读不到就抛异常、服务不起，
避免用默认值悄悄起来后对外表现成“能力异常”。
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
from app import log_shipping
from app.config import load_settings
from app.frames import ask, card, delta, done
from app.java_client import JavaClient
from app.agents import query_rewrite          # 查询改写：搭在对话那一发模型调用里做，不新增调用，结果供下一轮使用
from app.langfuse_report import build_client, start_turn
# 必须保留别名：本文件下方另有一个同名常量 FALLBACK_TEXT（对话降级话术），
# 不别名会被它覆盖，洞察降级就会错用成对话那句“按普通搜索用着”的话术。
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
from app.routes_ops import router as ops_router   # MallOps 网关的路由定义在 app/routes_ops.py，挂载见下方 include_router
from app import tracing

LOGGER = logging.getLogger("mall-ai")

# 显式配置 handler：Python 自带的 lastResort handler 只输出 WARNING 及以上，
# 而下面记录帧数、首字延迟、是否断连的那几行是 INFO，也需要连同自生成的 trace_id 一起写进日志；
# 不配 handler 时它们全部丢失。pytest 的 caplog 会自带 handler，所以单测发现不了这个问题。
logging.basicConfig(level=logging.INFO,
                    format="%(asctime)s %(levelname)s %(name)s %(message)s",
                    datefmt="%H:%M:%S")

SYSTEM_PROMPT = "你是 mall 商城的 AI 助手。只用中文简短回答；没有依据时直说不知道，不要编造商品与价格。"


def _grounding_block(grounding: dict) -> str:
    """把客服图给出的依据追加到 system prompt 末尾；没有依据时返回空串。

    只在确实取到依据时才拼接：没有依据却写一句“本轮没有依据”，等于暗示模型往那个方向编造。
    依据内容是库内原文（订单事实行、cms_help 表的文章行），所以紧跟一句限制，
    要求模型只按依据回答，依据之外的信息直说不知道。
    """
    text = (grounding or {}).get("text") or ""
    if not text:
        return ""
    return ("\n\n【本轮依据】\n" + text +
            "\n只依据以上依据回答；依据里没有的信息直说不知道，不要补充你没看到的政策、时间或金额。")

# 与前端 textarea 的 maxlength 取同一个值 500，服务端不放宽，
# 否则“前端拦得住”会变成唯一的入参守卫
MAX_CONTENT_CHARS = 500

# 真 HTTP 401 配这个业务码表示票不可用：前端据此只重新换票，不做登出
TICKET_EXPIRED_CODE = 40101
SCOPE_DENIED_CODE = 40301
# 用法错误（如未知语料面），与票、权限两类码分开；scope 不足走 403 而不是 401，重换票换不来权限
BAD_REQUEST_CODE = 40000
# 会员级请求闸（实现见 app/rate_limit.py）的业务码。限流保留真 HTTP 429，不包成 200 + code。
# 前端 apis/ai.ts 只按 status 判 429、不解析 body、不重试，
# 所以这一发的 body 是给 curl 和日志看的，前端不消费它。
RATE_LIMITED_CODE = 42901
# 降级话术只有一份：模型不可用（首 token 失败）与 Java 通道不可用（票验证不到）用同一条文案
FALLBACK_TEXT = "AI 现在不可用，先按普通搜索用着，稍后再试。"


class ChatBody(BaseModel):
    """`POST /chat/stream` 的请求体：sessionId 只用于与票对账，resume 是对上一轮追问的回答。"""
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    session_id: str | None = Field(default=None, alias="sessionId")
    content: str = Field(alias="content", min_length=1, max_length=MAX_CONTENT_CHARS)
    resume: str | None = None


class SearchBody(BaseModel):
    """`POST /retrieval/search` 的请求体；corpus 的合法取值见 retrieval.service.FACES，未知取值回 400 而不是降级。"""
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    query: str = Field(min_length=1, max_length=200)
    corpus: str = Field(default='product', max_length=16)


async def _load_categories(java: JavaClient) -> list[str]:
    """启动期从 portal 的 `/product/categoryTreeList` 取类目树，展平成类目名词表。

    取数失败或返回空时只记 WARNING 并返回空表，服务照常启动；后果是查询归一化时不拆复合词。
    """
    try:
        res = await java.product_categories()
    except Exception as e:  # noqa: BLE001 任何取数失败都只降级成“词表为空”这一档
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
    """启动时按顺序装配各能力对象并挂到 app.state，关闭时释放 checkpoint 与 HTTP 客户端。"""
    settings = load_settings()
    app.state.settings = settings
    # L1e：集中日志出口（缺省关；启用即把本进程日志按冻结白名单发 Vector 4560）
    app.state.log_ship = log_shipping.attach_from_settings(settings)
    app.state.http = httpx.AsyncClient(timeout=httpx.Timeout(10.0, connect=3.0), trust_env=False)
    # trust_env=False 是必需的：httpx 默认会读 Windows 系统代理（registry），
    # 把发给 127.0.0.1:9200、127.0.0.1:8848 这类本机地址的请求也交给代理，
    # 代理回 502 空 body，现象看起来像 ES 或 Nacos 挂了。
    # 实测同一请求 True 得 502 空体、False 得 200 正常响应。
    app.state.llm = LlmStream(settings, extra_body={"reasoning": {"enabled": True}})
    # 两个 LLM 客户端、两种重试策略，不要合并：
    #   llm = 用户盯屏的流式对话，保留 SDK 默认重试（一遇 429 就中断给用户看，比多试两次更糟）；
    #   llm_no_retry = 可缺省的旁路生成（洞察、评价分析、摘要、回复建议、精排、Text2SQL、营销建议），
    #     max_retries=0 快失败：一次 429 就立刻走各自的降级（200 + fallback）。
    # 别把 chat 这一路也改成 max_retries=0。
    # disable_thinking=True（2026-10-26）：诊断图（经 ops CLI/worker 复用本实例）的 JSON 输出被
    # 思考型模型的推理 token 吃光 1200 上限（真机三轮冒烟 3/4 发 finish=length）；关思考后正文完整。
    # C 端聊天（llm）质量优先，保持开思考。
    app.state.llm_no_retry = LlmStream(settings, max_retries=0,
                                       extra_body={"reasoning": {"enabled": True}})
    # Langfuse trace 上报客户端：三把配置键缺任一即整体关闭（值为 None），对话链路照常。
    # 观测面不是启动条件，不能因为它缺失而让服务起不来。
    # 关联键就是下面各接口自生成的 trace_id：对外字段不变，只让它与 Langfuse 里那条 trace 同指一个 id。
    app.state.langfuse = build_client(settings)
    LOGGER.info("Langfuse 观测面=%s host=%s（缺三键即关闭，不影响对话）",
                "开" if app.state.langfuse else "关",
                (settings.langfuse_host or "-"))
    # 洞察与评价分析的生成器：两个闸（单发 token 上限、单次等待上限）都从配置读，
    # 缺省分别是 800 token / 8 秒（洞察）和 800 token / 12 秒（评价分析）。
    # 800 这一档来自端到端实测：设成 200 时思考型模型的推理会占满额度，表现为静默返回空内容。
    # 两者共用上面的快失败客户端 llm_no_retry。
    app.state.analyzer = CommentAnalyzer(app.state.llm_no_retry, max_tokens=settings.analysis_max_tokens,
                                         timeout_seconds=settings.analysis_timeout_seconds)
    app.state.insight = InsightWriter(app.state.llm_no_retry, max_tokens=settings.insight_max_tokens,
                                      timeout_seconds=settings.insight_timeout_seconds)
    # 商品摘要生成器：同样用 llm_no_retry，缓存复用已有的进程内 QueryCache
    app.state.summary = ProductSummaryWriter(app.state.llm_no_retry, max_tokens=settings.summary_max_tokens,
                                           timeout_seconds=settings.summary_timeout_seconds,
                                           min_comments=settings.summary_min_comments)
    app.state.summary_cache = QueryCache(ttl_seconds=settings.summary_cache_ttl_seconds)
    # Java 侧只读通道：访问 portal / search / admin 的出口统一走它。
    # 客户端复用上面那个 httpx 实例，不在每次请求里临时创建和关闭。
    # 调用 `/internal/order/query` 这类内部接口要带内部令牌，因此把 token 一并交给它。
    app.state.java = JavaClient(app.state.http, settings.portal_base_url, settings.search_base_url,
                                admin_base_url=settings.admin_base_url,
                                internal_token=settings.internal_token)
    # Text-to-SQL 规划器：也用快失败那个客户端。它同样是可缺省的旁路生成，
    # 一次 429 就降级，不该让调用方一直等着重试。
    app.state.text2sql = Text2SqlPlanner(app.state.llm_no_retry)
    # 混合检索装配层。mall.ai.es.base-url 是可选配置键：没配就不建这一层，
    # /retrieval/search 直接返回“能力未配置”的降级形状（200 + fallback），服务仍要能正常启动。
    app.state.search = None
    if settings.es_base_url:
        # 类目词表在启动期从 portal 取一次树，不在每次请求里取：这是装配期依赖，不是运行期调用。
        # 取不到就以空表起步：此时复合词不拆分、部分措辞的 BM25 召回为 0，
        # 属于可观察到的能力降级，不能用一张硬编码小表来掩盖。
        categories = await _load_categories(app.state.java)
        # L1 精排：只有配了 rerank sidecar 基址才装配。不配即不启用，检索仍按 RRF 排序，不算启动失败。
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
    # 客服对话图。checkpointer 用 SQLite 而不是 Redis：Redis 上存的是 Sa-Token 的登录会话态，
    # 一次误 FLUSHDB 会把登录态和对话态一起清掉（细节见 app/checkpoint.py）。
    # 它按 thread_id 恢复多轮对话状态。
    app.state.checkpoint_cm = open_checkpoint()
    # 会员偏好记忆：读写会员跨会话的 AI 偏好，走 portal 的内部接口。
    # 数据库表是唯一事实来源；读超时或通道断开时这一轮按“无画像”处理并标记降级，不返回 500。
    app.state.memory = PreferenceStore(app.state.java)
    # 成本分账：把两条告警阈值装进账本（配 0 表示关闭）。实际记账发生在各调用点，这里只负责接阈值。
    LEDGER.configure(max_total_tokens=settings.ai_cost_alert_total_tokens,
                     max_calls_per_capability=settings.ai_cost_alert_calls_per_capability)
    # 会员级请求闸挂在 app.state 上而不是模块单例（与 LEDGER 不同）：
    # 单例需要测试里额外重置，放在 state 上则每个测试夹具自带一份，不会互相串状态。两个阈值都从配置读。
    app.state.member_limiter = MemberRateLimiter(
        max_requests=settings.member_requests_per_minute,
        window_seconds=settings.rate_limit_window_seconds)
    LOGGER.info('会员级请求闸=%s（%d 次/分钟，窗口 %ss）⚠️ 生效半径是每 worker',
                "开" if app.state.member_limiter.armed else "关（配 0 = 不拦）",
                settings.member_requests_per_minute, settings.rate_limit_window_seconds)
    # L2 云端 listwise 精排：只用于导购的最终推荐，与洞察、评价分析共用 llm_no_retry 这个快失败客户端。
    # 五道闸从配置读（不配即用代码默认值）：并发数、每日调用次数、每日 token、单发 token、单次等待时长。
    app.state.l2 = CloudListwiseReranker(
        app.state.llm_no_retry, max_concurrency=settings.l2_max_concurrency,
        max_calls_per_day=settings.l2_max_calls_per_day,
        max_tokens_per_day=settings.l2_max_tokens_per_day,
        max_tokens=settings.l2_max_tokens, timeout_seconds=settings.l2_timeout_seconds)
    # 营销方案建议链（单次流水线，无多轮）。同样用快失败客户端：它也是可缺省的旁路生成。
    app.state.marketing = MarketingPlanner(app.state.llm_no_retry)
    # 商家回复建议起草：只返回文本、不写任何库。两个上限沿用评价分析的配置键，
    # 因为两者同属一个 prompt 家族，不另外拍一组新值（细节见 app/chains/reply_suggestion.py）。
    app.state.suggester = ReplySuggester(app.state.llm_no_retry,
                                       max_tokens=settings.analysis_max_tokens,
                                       timeout_seconds=settings.analysis_timeout_seconds)
    app.state.cs_graph = build_graph(app.state.java, app.state.search, app.state.memory,
                                     l2=app.state.l2, marketing=app.state.marketing,
                                     checkpointer=await app.state.checkpoint_cm.__aenter__())
    # checkpoint 保留期清理：把 saver 从上下文管理器里取出来另挂一份到 state，清理逻辑要直接用它。
    # 启动时先扫一次，因此进程只要重启过就一定扫过；运行中按 interval_seconds 惰性补扫，
    # 执行时机在流结束后的 finally，不影响用户这一轮的帧序和首字延迟。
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


# 关闭 FastAPI 自带文档面：/docs、/redoc、/openapi.json 一律不挂载。
# 现有调用方（Java 侧、两个前端、knife4j、测试）都不读它，多挂一个默认开放的端点只会增加暴露面。
# 需要对外提供 AI 接口的交互文档，或者本服务首次以非开发形态部署时，再重新评估是否开放。
app = FastAPI(title="mall-ai", lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)
# L1c：只对 /ops/** 且带合法 traceparent 的请求起 span（见 app/tracing.py）。
tracing.install(app)

# MallOps 网关入口：路由定义在 app/routes_ops.py，这里只追加一行挂载。
app.include_router(ops_router)


def _request_id(request: Request) -> str:
    """沿用请求头 X-Request-Id，缺失时本地生成一个。"""
    return request.headers.get("X-Request-Id") or uuid4().hex


@app.get("/health")
def health(request: Request) -> JSONResponse:
    """存活检查接口：返回配置指纹与请求 id，不校验票。"""
    return JSONResponse({
        "code": 200,
        "message": "success",
        "data": {**request.app.state.settings.fingerprint(), "requestId": _request_id(request)},
    })


def _reject_ticket(reason: str, trace_id: str) -> JSONResponse:
    """票不可用时返回真 HTTP 401 + TICKET_EXPIRED_CODE。

    401 在这条通道上只有“票需要重新换”一个含义，因此各种票问题都收敛到同一个业务码。
    """
    LOGGER.warning("trace_id=%s 票被拒 reason=%s", trace_id, reason)
    return JSONResponse(
        status_code=401,
        content={"code": TICKET_EXPIRED_CODE, "message": "AI 票不可用，请重新换票", "data": None},
        headers={"X-Trace-Id": trace_id},
    )


def _internal_token_matches(got: str | None, expected: str) -> bool:
    """比对请求头里的内部令牌与配置值，用 hmac.compare_digest 做恒时比较。

    Java 侧 InternalAuthInterceptor 用的是 MessageDigest.isEqual，两侧比较方式保持一致，
    避免直接用 != 时耗时随长度和内容变化。
    fail-closed：令牌未配置（expected 为空）或请求头缺失都判为不匹配。
    """
    if not got or not expected:
        return False
    return hmac.compare_digest(got.encode("utf-8"), expected.encode("utf-8"))


def _reject_rate_limited(decision, trace_id: str) -> JSONResponse:
    """会员被限流时的响应：真 HTTP 429 + RATE_LIMITED_CODE + Retry-After（判定规则见 app/rate_limit.py）。"""
    # 限流不写进 PROBLEMS 问题账本：它是策略预期结果，与 scope 被拒、营销动作无权限同一类，
    # 那两种情况也刻意不记，记进去等于把设计行为当缺陷推给运维。
    # 可观测的数据只有调用处那行 WARNING 加 limiter.stats()。
    # 不包成 200 + code：429 必须是真状态码；Retry-After 只是建议位，
    # 前端契约是只按 status 判 429、不解析 body。
    return JSONResponse(
        status_code=429,
        content={"code": RATE_LIMITED_CODE, "message": "AI 现在太快了，稍后再试。", "data": None},
        headers={"X-Trace-Id": trace_id, "Retry-After": str(decision.retry_after_seconds)},
    )


def _stream_headers(request_id: str, trace_id: str, *, fallback: bool = False) -> dict[str, str]:
    """SSE 响应的公共响应头：链路标识与禁缓存；降级时额外加 X-AI-Fallback。"""
    headers = {
        "Cache-Control": "no-cache",
        "X-Accel-Buffering": "no",  # 本地没有反向代理时这一行不起作用，留着是给生产环境的 nginx 看的，禁止代理缓冲 SSE 流
        "X-Trace-Id": trace_id,
        "X-Request-Id": request_id,
    }
    if fallback:
        headers["X-AI-Fallback"] = "true"  # 与 done 帧里的 aiFallback 同义，前端不看 body 也能识别降级
    return headers


def _trace_meta(*, thread_id: str, frames: int, finish: str | None, fallback: bool,
                disconnected: bool, started: float, usage: dict | None = None,
                error: str | None = None, first_ms: int | None = None,
                endpoint: str = "/chat/stream") -> dict:
    """构造 trace 根节点的 metadata，各处调用共用同一份字段形状，避免分别内联写出后字段漂移。

    started 传 time.monotonic() 的起点用于算总耗时；usage 缺省是空账，表示这一轮确实没调用模型，
    不用假数据补齐。
    """
    meta: dict = {"endpoint": endpoint, "threadId": thread_id, "frames": frames,
                  "finishReason": finish, "aiFallback": fallback, "disconnected": disconnected,
                  "firstTokenMs": first_ms, "totalMs": int((time.monotonic() - started) * 1000),
                  "usage": usage or {}}
    if error:
        meta["error"] = error[:200]
    return meta


def _degraded_stream(request_id: str, trace_id: str) -> StreamingResponse:
    """下游不可用时的统一降级响应：HTTP 200 + `X-AI-Fallback: true` + delta(固定话术) + done(fallback)。

    模型首 token 失败和 Java 票验证通道不可用都走这一种形状，对前端始终不出现 5xx。
    早期设计的 503 + code:50300 已取消：前端接口契约里没有这一档，遇到 503 只弹通用的
    “AI 服务异常（503）”，而 200 + fallback 是既定形态，渲染成正常气泡加降级标识。
    故障细节只留在 ERROR 和 WARNING 日志里。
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
    """`POST /retrieval/insight` 的请求体。

    hits 是调用方已经渲染出来的那批结果，形如 [{name, price?}]，条数上限 MAX_HITS。
    这一跳不再检索一次：既省掉一次 embedding 和 ES 查询，也保证洞察描述的就是用户屏幕上那份清单。
    空 hits 不是参数错误，表示证据不足、服务端直接跳过生成（规则见 app/insight.py）。
    """
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    query: str = Field(min_length=1, max_length=200)
    corpus: str = Field(default='product', max_length=16)
    hits: list[dict] = Field(default_factory=list, max_length=MAX_HITS)


@app.post("/retrieval/search", response_model=None)
async def retrieval_search(request: Request, body: SearchBody):
    """混合检索能力接口，不是对话接口，只由服务端调用。

    - 鉴权与 `/chat/stream` 相同（请求头 X-AI-Ticket），但要求票上带 search 作用域而不是 chat。
    - 任何下游不可用（票验证通道断、ES 不可用、embedding 不可用、未配 mall.ai.es.base-url）
      都返回 200 + `X-AI-Fallback: true` + 空 hits，不返回 5xx；
      也不能把“检索拿不到”报成 401 —— 401 在这条通道上只表示票需要重新换。
    - 未知 corpus 取值属于用法错误，返回 400。
    - 响应带 rrfK、numCandidates、topK、cacheKey、cacheHit，便于外部核对配置是否真的生效。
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
    except ValueError as e:                       # 用法错误（未知语料面），不是故障：不降级，直接 400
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
    """对已渲染的检索结果生成一段 AI 洞察，独立端点、独立超时与降级。

    - 独立端点：`/retrieval/search` 那条链路必须零模型生成，洞察是另一次调用，
      有自己的超时和降级；它坏了不影响结果列表。
    - 证据不足不编造：hits 为空时返回 200 + 固定话术 + generated=false、reason=no-evidence，
      一次模型都不调用。这一档不带 X-AI-Fallback 头 —— 它不是下游不可用，而是按设计不生成，
      前端据此把普通文案与降级标识两种显示分开。
    - 模型不可用（429、超时、5xx、空 content）返回 200 + `X-AI-Fallback: true` + 固定话术 +
      reason=model-<异常类型名>，这一位就是 429 的可见位置；不返回 5xx。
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
        # 与检索接口一致：票验证通道不可用时降级，既不返回 401 也不返回 5xx
        LOGGER.warning("trace_id=%s 洞察口：票通道不可用（%s）⇒ 对外降级", trace_id, type(e).__name__)
        return _insight_body(INSIGHT_FALLBACK_TEXT, False, "ticket-channel-unreachable", trace_id, body, fallback_headers)

    try:
        require_scope(grant, SCOPE_SEARCH, Auditor())
    except ScopeDenied:
        return JSONResponse({"code": SCOPE_DENIED_CODE, "message": "当前票不含该能力", "data": None},
                            status_code=403, headers={"X-Trace-Id": trace_id})

    # 洞察与对话共用同一个会员限流桶：两者花的是同一笔云端 token 预算，
    # 按端点分桶会被“换一个端点打”绕开。
    # `/retrieval/search` 不接限流：它零模型生成，最坏成本是本机 embedding，不消耗云端 token。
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
        # 证据不足是正常结果，不带 X-AI-Fallback，只把原因回给前端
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
    """洞察各条降级分支的统一返回体：固定话术加 X-AI-Fallback，字段逐项一致，前端只需一套判断。"""
    return JSONResponse({"code": 200, "message": "success",
                         "data": {"text": text, "generated": generated, "reason": reason,
                                  "traceId": trace_id, "corpus": body.corpus,
                                  "hitsUsed": min(len(body.hits), MAX_HITS)}},
                        headers=headers)



class CommentAnalysisBody(BaseModel):
    """`POST /analysis/comment` 的请求体，调用方是 mall-portal 的服务间调用。"""
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    comment_id: int = Field(alias="commentId", gt=0)
    product_id: int | None = Field(default=None, alias="productId")
    product_name: str = Field(default="", alias="productName", max_length=200)
    content: str = Field(min_length=1, max_length=500)
    star: int | None = Field(default=None, ge=1, le=5)


@app.post("/analysis/comment", response_model=None)
async def analyze_comment(request: Request, body: CommentAnalysisBody) -> JSONResponse:
    """把一条评价文本转成结构化结论：sentiment、quality、aspects、keywords。

    - 入站鉴权用内部令牌（请求头 X-Mall-Internal-Token）：调用方是 mall-portal 的 afterCommit
      触发器而不是浏览器，因此这里没有面向会员的入口 —— 评价分析按次消耗云端 token，
      不该由会员侧直接驱动。
    - 解析不出合规结构或模型不可用时返回 200 + analyzed=false + reason，由调用方决定不写回；
      不用中性值兜底，那等于把“没分析成”写成“分析结果是中性”。
    - 响应带 model 字段，方便调用方回写时记录 ai_model，并按模型对账 token 成本。
    """
    state = request.app.state
    trace_id = uuid4().hex
    if not _internal_token_matches(request.headers.get("X-Mall-Internal-Token"), state.settings.internal_token):
        # 与 mall-search 的内部鉴权守卫一致：不回显凭据值，也不提示传入值是否部分正确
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
                                  # null 表示“未判定”，不能在这里补成 'normal'，那是替模型编造结论
                                  "suspicion": got.suspicion,
                                  "model": state.settings.llm_model, "reason": got.reason,
                                  "commentId": body.comment_id, "traceId": trace_id}},
                        headers={"X-Trace-Id": trace_id})


class ReplySuggestionBody(BaseModel):
    """`POST /analysis/reply-suggestion` 的请求体。

    调用方是 mall-admin（经 mall-portal 的内部接口转发），没有面向浏览器的入口：
    这一跳按次消耗云端 token，让浏览器直接驱动它等于把“点一下按钮”变成“花一次钱”。
    extra="ignore" 会丢弃多传的字段，与 /analysis/summary 同样是结构性约束。
    """
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    comment_id: int = Field(alias="commentId", ge=1)
    content: str = Field(min_length=1, max_length=500)
    product_name: str = Field(default="", alias="productName", max_length=120)


@app.post("/analysis/reply-suggestion", response_model=None)
async def suggest_reply(request: Request, body: ReplySuggestionBody) -> JSONResponse:
    """为一条评价起草商家回复建议，只返回文本，不写任何库。

    持久化需要加列（DDL），而当前需求只是“有句话可以改”，起草完由商家当场复制即可，形状与营销建议接口一致。
    - 入站鉴权用内部令牌（X-Mall-Internal-Token），不开放给浏览器。
    - 内容不合规（编造数字、替商家承诺、超长、非 JSON）时返回 200 + ok=false + reason；
      不用通用客气话兜底，那会把“没做成”包装成“做成了但平庸”。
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
    """`POST /text2sql/query` 的请求体；调用方是服务间调用，无浏览器入口。"""
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    question: str = Field(min_length=1, max_length=200)


class SummaryAspectRow(BaseModel):
    """对应 pms_comment_ai_aspect 表的一行聚合结果，由调用方读好后送来；mall-ai 不直连数据库。"""

    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    aspect: str = Field(min_length=1, max_length=40)
    positive_count: int = Field(default=0, alias="positiveCount", ge=0, le=1_000_000)
    negative_count: int = Field(default=0, alias="negativeCount", ge=0, le=1_000_000)


class SummaryBody(BaseModel):
    """`POST /analysis/summary` 的请求体，调用方是服务间调用。

    字段里没有评价原文、会员昵称或手机号，且 extra="ignore" 会丢弃调用方多传的键。
    因此“不把个人信息送进模型”由请求体结构保证，不依赖调用方自觉。
    """

    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    product_id: int = Field(alias="productId", gt=0)
    product_name: str = Field(default="", alias="productName", max_length=200)
    aspects: list[SummaryAspectRow] = Field(default_factory=list, max_length=50)
    analyzed_count: int = Field(alias="analyzedCount", ge=0, le=1_000_000)


class SummaryInvalidateBody(BaseModel):
    """`POST /analysis/summary/invalidate` 的请求体，只需要 productId。"""
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    product_id: int = Field(alias="productId", gt=0)


def _summary_gate(request: Request) -> JSONResponse | None:
    """内部令牌校验：通过返回 None，否则返回真 HTTP 401，形状与 /analysis/comment 一致（不回显凭据值）。"""
    state = request.app.state
    if not _internal_token_matches(request.headers.get("X-Mall-Internal-Token"), state.settings.internal_token):
        return JSONResponse({"code": 401, "message": "缺少内部凭据", "data": None}, status_code=401,
                            headers={"X-Trace-Id": uuid4().hex})
    return None


@app.post("/analysis/summary", response_model=None)
async def product_summary(request: Request, body: SummaryBody) -> JSONResponse:
    """把某商品的评价聚合结果写成一句人可读的摘要。

    - 入站鉴权用内部令牌（X-Mall-Internal-Token）：调用方是服务端（导购、运营巡检），
      不向会员端开放 —— 摘要按次消耗云端 token，当前只做内部调用。
    - 已分析条数不足时返回 data=null + reason=insufficient-evidence，一次模型都不调用。
    - 模型不可用时返回 200 + `X-AI-Fallback: true` + data=null，不返回 5xx，降级形状与洞察一致。
    - 命中缓存时返回 cached=true 且不发起模型调用；是否命中按 QueryCache.hits 计数的增量判断，
      不靠“看起来第二次快一点”。
    """
    denied = _summary_gate(request)
    if denied is not None:
        return denied
    state = request.app.state
    trace_id = uuid4().hex
    rows = [r.model_dump(by_alias=True) for r in body.aspects]   # 必须 by_alias：下游 _facts 读的是对外字段名 positiveCount/negativeCount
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
        # 按设计不生成（如证据不足）：不带 X-AI-Fallback，因为下游并没有坏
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
    """让某个商品的摘要缓存立即作废（键 summary:<productId>，进程内实现）。

    目前只有这个端点；mall-portal 侧“新评论分析完成后调用它”的接线尚未完成。
    本接口不调用模型、不读写数据库：删除一个缓存键不应该有额外成本。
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
    """自然语言问题转成结构化查询对象，交给 Java 侧校验闸门执行，返回行集。

    入站鉴权用内部令牌（请求头 X-Mall-Internal-Token）：这条接口会读到 v_ai_* 视图，
    不向会员端开放，理由与 /analysis/comment 相同。

    三种失败要区分开，调用方据此判断能不能重试：
    - stage=shape：模型产出的对象不合形状，根本没发往 Java（sentToJava=false），重试无用；
    - stage=gate：Java 侧闸门拒绝（响应带 rejectedGate），同样是这个对象不行，重试无用；
    - 通道或模型不可用：响应带 `X-AI-Fallback: true`，这一发不是对象本身的问题，换个时刻可能就好了。
    """
    state = request.app.state
    trace_id = uuid4().hex
    if not _internal_token_matches(request.headers.get("X-Mall-Internal-Token"), state.settings.internal_token):
        return JSONResponse({"code": 401, "message": "缺少内部凭据", "data": None},
                            status_code=401, headers={"X-Trace-Id": trace_id})

    try:
        query = await state.text2sql.plan(body.question)
    except QueryShapeInvalid as e:
        # 在本地就被拦下、没有发往 Java：Java 侧 ums_risk_event 表因此不会新增风控记录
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
    """对话主入口：校验票与作用域、跑客服图，用 SSE 流式返回帧；鉴权或限流失败时返回 JSONResponse。

    成功时是 text/event-stream；票无效 401、作用域不足 403、被限流 429、下游不可用则走降级流。
    """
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
        # Java 通道不可用（票验证不到）不返回 503：前端遇到 503 只提示“稍后重试”、不渲染降级标识。
        # 这条通路的语义是“通道不可用即降级”，响应形状与模型不可用一致：
        # HTTP 200 + `X-AI-Fallback: true` + delta(固定话术) + done(finishReason=fallback)。
        # 同时它也不能报成 401 —— 那会让前端把服务不可用误读成票过期，只会白白重换一次票。
        LOGGER.warning("trace_id=%s Java 通道不可用（%s）⇒ 对外降级", trace_id, type(e).__name__)
        PROBLEMS.record("channel-degraded", trace_id=trace_id, content=body.content,
                        error=type(e).__name__)
        # 降级轮同样要有观测记录：这个分支发生在下面 start_turn 之前，早期整轮不进 Langfuse
        # （降级轮的 traceId 在 Langfuse 的事件表里查不到）。这里补一条形状相同的根节点，
        # aiFallback=true 时 end() 会自动记 degraded 评分；threadId 取不到，因为票还没验证成功。
        _rec = start_turn(getattr(state, "langfuse", None), trace_id=trace_id, name="chat-turn",
                          input_text=body.content)
        _rec.end(metadata=_trace_meta(thread_id="(ticket-unverified)", frames=2, finish="fallback",
                                      fallback=True, disconnected=False, started=started,
                                      usage={}, error=f"{type(e).__name__}: {e}"))
        return _degraded_stream(request_id, trace_id)

    # 权限只看票上的作用域，不足则 403 并留审计记录。
    # 用 403 而不是 401：401 在这条通道上的含义已固定为“重新换票”，而作用域不足重换票也解决不了。
    auditor = Auditor()
    try:
        require_scope(grant, SCOPE_CHAT, auditor)
    except ScopeDenied:
        return JSONResponse(
            status_code=403,
            content={"code": SCOPE_DENIED_CODE, "message": "当前票不含该能力", "data": None},
            headers={"X-Trace-Id": trace_id},
        )

    # 会员级限流的位置是接口契约的一部分：必须在作用域校验之后、thread 拼装和任何模型花费之前 ——
    # 坏票（401）与无权限（403）都不该消耗配额，而被拦下的这一发必须一次模型都不调用
    # （与 L2 精排的五道闸同理：闸在发出请求之前决断，拦下来的是闸不是模型）。
    # 代价：被拦时下面的 start_turn 还没执行，这一轮不进 Langfuse。这一点是接受的，
    # 因为限流轮不是一次模型往返，它的可观测数据是下面那行 WARNING 加 limiter.stats()。
    rate_decision = state.member_limiter.try_acquire(grant.member_id)
    if not rate_decision.allowed:
        LOGGER.warning("trace_id=%s 会员被限流 member_id=%s count=%s reason=%s stats=%s",
                       trace_id, grant.member_id, rate_decision.count, rate_decision.reason,
                       state.member_limiter.stats())
        return _reject_rate_limited(rate_decision, trace_id)

    # thread 只由票里的 sessionId 决定，以服务端为准；请求体里的 sessionId 只用于对账。
    # 两者不一致时按票处理并留一行日志，客户端因此没有“替别人或替另一个会话挑 thread”的可能。
    if body.session_id and body.session_id != grant.session_id:
        LOGGER.warning("trace_id=%s body.sessionId 与票不一致，按票为准 body=%s ticket=%s",
                       trace_id, body.session_id, grant.session_id)
    thread_id = f"{grant.member_id}:{grant.session_id}"

    # 这一轮的 trace 生命周期。关联键就是上面那个 trace_id 的原值：
    # 对外契约的 done.traceId 字段不变，只让它与 Langfuse 界面里那条 trace 指向同一个 id。
    # 根节点开在轮次起点（票校验与作用域校验之后），图调用和 LLM 生成作为子 span 挂在它下面。
    # 观测面不允许变成对话的必答依赖：没配置就整体关闭，SDK 抛错也只记日志（见 app/langfuse_report.py）。
    recorder = start_turn(getattr(state, "langfuse", None), trace_id=trace_id, name="chat-turn",
                          input_text=body.content,
                          # 会话归组用票里的 sessionId：它是服务端权威会话号，同一会话的多轮
                          # 才能在 Langfuse 的 Sessions 视图里归到一组；不用请求体的 sessionId（它只是被比对过）。
                          session_id=grant.session_id)
    # 图调用的子 span：让一条 trace 能看出这一轮路由到哪个节点、依据来自哪里。
    graph_span = recorder.child("cs-graph", as_type="chain", input={"questionChars": len(body.content)})
    # 这一行额外记录 resume 与用户输入原文：排查时要能判断续答有没有走到、首轮文本里带没带商品上下文。
    # content 用 %r 输出：换行和制表符被转义，用户输入不会把日志行打断；
    # 开发形态下打印全文，转生产前要按隐私要求另行限制。
    LOGGER.info("trace_id=%s request_id=%s thread=%s scope=%s ticket_via=%s resume=%s content=%r 开始流式",
                trace_id, request_id, thread_id, grant.scope, ticket_via, "Y" if body.resume else "N", body.content)

    # 先跑对话图，拿到路由、依据和现成帧，再决定这一轮怎么渲染。
    # member_id 只从票里取（grant.member_id）：请求体里的会员标识一律不信，那是越权入口。
    # sink 通过运行期 configurable 传递而不是写进图 state：ask/card 的载荷含会员偏好值，
    # 而 state 会被 SQLite checkpoint 持久化，画像不能进快照。
    sink: dict = {}
    # 对话图这一段是端点内唯一没有兜底的内部环节：上游票与权限、下游首 token、流中途异常都各有出口
    # （分别对应 401、降级、done(error)），只有图节点里的未捕获异常会直接从 ainvoke 穿成 HTTP 500。
    # 因此整段兜成降级形状（200 + X-AI-Fallback + done(finishReason=fallback)），
    # 运维侧靠 ERROR 日志和 trace metadata 里的 finishReason=graph-error 留痕。
    # 不改成全局 catch-all：404/405/400 的语义仍归 FastAPI 框架，与 Java 侧 GlobalExceptionHandler 一致。
    try:
        # 续答（resume）先探测再投递：实测线程上没有挂起追问时把答复投进去并不报错，
        # 而是被当成一轮新对话从头跑掉，用户会以为“回答了却没被收到”。
        # 因此先读一次持久化状态，只有上一轮确实停在导购追问（pending_topic == 'shopping'）
        # 才把 resume 当槽位答案使用，否则原样忽略并留一行 WARNING，便于排查“这句为什么没生效”。
        # 不用 LangGraph 的 Command(resume=...) 和 interrupt()：挂起时节点不 return，
        # pending_topic 与 ask_retry 都不会写进 checkpoint，于是下一句“500 以内”接不住、MAX_ASK_RETRY 也永远走不到。
        # 而 resume 需要的“结构化答案直接写进槽位”这层效果，走 configurable 同样能拿到，
        # 还顺带保证这些值不进快照。
        resume_value = (body.resume or "").strip()
        slot_answer = ""
        if resume_value:
            if getattr(state, "checkpoint_saver", None) is None:
                # 没有 checkpointer 时线程上不存在跨轮状态，aget_state 会直接抛
                # ValueError: No checkpointer set。这条分支只在测试夹具和不持久化 checkpoint 的开发装配下走到，
                # 此时直接把 resume 当槽位答案用；不能让异常冒出去 —— 那会被下面兜成降级轮次，
                # 用户看到“AI 不可用”，实际只是探测方式不适用于当前装配。
                slot_answer = resume_value
            else:
                snap = await state.cs_graph.aget_state({"configurable": {"thread_id": thread_id}})
                if (snap.values or {}).get("pending_topic") == "shopping":
                    slot_answer = resume_value
                else:
                    LOGGER.warning("trace_id=%s 收到 resume 但该线程没停在导购追问（pending=%s）⇒ 按普通轮次跑",
                                   trace_id, (snap.values or {}).get("pending_topic"))
        # 载体用 sink 而不是 configurable 顶层键：顶层的标量值会连同 metadata 一起写进 checkpoint（见下面 ainvoke 的注释）
        if slot_answer:
            sink["slot_answer"] = slot_answer
        cs = await state.cs_graph.ainvoke(
            {"user_text": body.content, "thread_id": thread_id, "member_id": grant.member_id,
             "session_id": grant.session_id, "scope": tuple(grant.scope)},
            # scopes 同样走运行期 configurable，理由与 sink 一致：不进快照和 checkpoint。
            # 营销动作的权限门在 marketing_node 里读它 —— 顶层入口分不出意图，判不了这个权限。
            # 续答值也放在 sink 里面而不是 configurable 顶层键：当前版本的 LangGraph 会把
            # configurable 里的标量值连同 metadata 一起写进 checkpoint（dict、list 等复合值不会），
            # 所以“configurable 不会被持久化”这个前提只对 sink 和 scopes 这种复合形状成立。
            config={"configurable": {"thread_id": thread_id, "sink": sink, "scopes": tuple(grant.scope or ())}})
    except Exception as e:  # noqa: BLE001 图内部的 bug 也要落成用户可见的降级，不能是 500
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
    # 解析图输出这段与跑图共用同一套兜底：图产出畸形结构（如 replies 形状不对）和图本身崩溃
    # 同属“内部代码坏了”，对外都应该是同一个降级形状而不是 500。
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
    except Exception as e:  # noqa: BLE001 同上：畸形输出落降级，不是 500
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
    # 意图分类的排查信息集中在这一行：意图、命中的规则名、依据来源、是否取到依据、追问次数、降级标记
    LOGGER.info("trace_id=%s intent=%s rule=%s source=%s hit=%s plan=%s finish=%s retry=%s degraded=%s path=%s",
                trace_id, cs.get("intent"), cs.get("intent_rule"), grounding.get("source"), grounding.get("hit"),
                "+".join(kind for kind, _ in plan), finish_reason, cs.get("ask_retry"), degraded,
                ">".join(cs.get("agent_path") or []))

    if not wants_llm:
        # 本轮全是现成帧（政策原文、固定话术、追问、卡片）：零模型生成，发完直接收尾。
        async def plain_stream():
            # 客户端断连也要留痕：早期只在正常走完时上报，客户端在这个分支中途离开（拿完追问条就关页）
            # 会让整轮在 trace 里消失。结构与下面的 event_stream 保持一致 ——
            # 取消是通过 CancelledError 传进来的，必须单列一档处理后再放行。
            frames = 0
            disconnected = False
            try:
                for frame in pre_frames:
                    frames += 1
                    yield frame
                yield done(finish_reason, degraded, trace_id)
                frames += 1          # done 也算一帧：这里数的是实际发出的帧，中断时不计没发出去的
            except asyncio.CancelledError:
                disconnected = True
                raise
            finally:
                # 这一路不报 usage：state.llm.last_usage 是应用级可变状态，零生成的轮次没调过模型，
                # 读它会把你上一轮的 token 记到这一轮头上；宁可缺这一项，也不要一条假的成本数据。
                if degraded:
                    # 图自己标记的降级也算“没按设计走”的问题轮次，记进问题账本供后续聚合
                    PROBLEMS.record("turn-degraded", trace_id=trace_id, content=body.content,
                                    intent=cs.get("intent"), rule=cs.get("intent_rule"),
                                    finishReason=finish_reason,
                                    # 必须记录降级原因：缺这个字段时“精排调用失败”和“精排没装配”
                                    # 在账本里长得一模一样（都只有 degraded=True）。
                                    # 原因走 sink 而不是图 state：LangGraph 的 state 只认 schema 里声明过的键，
                                    # 多挂的键会被丢掉；而 sink 本来就是“运行期载荷、不进快照”那条通道。
                                    # 赋值位置见 app/agents/cs.py。
                                    degradedReason=sink.get("degraded_reason"))
                recorder.end(metadata=_trace_meta(thread_id=thread_id, frames=frames,
                                                  finish=finish_reason, fallback=degraded,
                                                  disconnected=disconnected, started=started,
                                                  usage={}),
                             level="WARNING" if degraded else None)
        return StreamingResponse(plain_stream(), media_type="text/event-stream",
                                 headers=_stream_headers(request_id, trace_id, fallback=degraded))

    # 查询改写只加在导购轮上（图里走过 shop 节点，且这一发本来就要调用模型）：
    # 不新增任何模型调用，闲聊、政策、工单轮的 prompt 一字不变。
    rewrite_expected = "shop" in (cs.get("agent_path") or [])
    system_prompt = SYSTEM_PROMPT + _grounding_block({"text": llm_grounding})
    if rewrite_expected:
        system_prompt += query_rewrite.REWRITE_INSTRUCTION
    messages = [
        {"role": "system", "content": system_prompt},
        # 用户输入是不可信内容，包进 <user_data> 边界再送模型：尖括号已转义，用户伪造 </user_data> 也越不出边界
        {"role": "user", "content": wrap_user_data(body.content)},
    ]

    # 先取到首 token 再决定响应头：X-AI-Fallback 与 done 帧里的 aiFallback 同义，必须在头里给出，
    # 而响应头一旦随第一帧发出就改不了。首 token 就失败时，降级信息在头里已经交代清楚。
    # 生成的子 span 在这里开、在 event_stream 的 finally 里结束：usage 只在最后一个流式块才到，
    # 结束位置要与 record_usage 一致；首 token 就失败的那一发按 ERROR 结束。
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
        """产出这一轮的 SSE 帧，并在结束时记录帧数、耗时、token 用量与是否断连。"""
        frames = 0
        ai_fallback = fallback_at_headers
        disconnected = False
        stream_finish = "stop"
        # 正文开头那行 <rewrite>…</rewrite> 是给下游系统用的指令，不发给用户可见的流。
        # 非导购轮 strip 为 None，这一路的输出与不做改写时完全一致，影响面只在导购轮。
        strip = query_rewrite.HeadStripper() if rewrite_expected else None
        vis_chars = 0

        def visible(piece: str) -> str:
            """剥掉给系统的改写指令行，并累计用户实际可见的字符数。"""
            nonlocal vis_chars
            out = strip.feed(piece) if strip is not None else piece
            vis_chars += len(out)
            return out

        try:
            # 先把图算好的现成帧（追问条、商品卡）发出去：它们不依赖模型，
            # 即使模型不可用也不该把已经算出来的候选藏起来。
            for frame in pre_frames:
                frames += 1
                yield frame
            if preflight_error is not None:
                # 首 token 就失败：头里的 X-AI-Fallback 已经是 true，这里只补齐帧序列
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
                # 保留这层轮询是为了覆盖“客户端优雅关闭（FIN）但任务没被取消”这种情况；
                # 主要依赖的仍是 except asyncio.CancelledError 那一档 —— 实测客户端发 RST 时轮询并没有触发。
                if await request.is_disconnected():
                    disconnected = True
                    break
                rest = visible(piece)
                if rest:
                    frames += 1
                    yield delta(rest)
            if not disconnected:
                # 模型没按协议输出闭标签时，开头那段还压在缓冲里：此时原样放行，
                # 不能把正文留在缓冲里吞掉。放行之后再判断这一轮到底有没有正文。
                tail = strip.flush() if strip is not None else ""
                if tail:
                    vis_chars += len(tail)
                    frames += 1
                    yield delta(tail)
                if strip is not None and strip.rewrite:
                    # 改写结果下一轮生效：按本轮的话题指纹存，下一轮指纹相同才取走，只有效一轮。
                    query_rewrite.cache.put(thread_id, str((sink or {}).get("topic_fp") or ""),
                                            strip.rewrite)
                # 模型零内容（没抛异常、0 个 delta）：实测过的“思考型模型 max_tokens 设太小会静默返回空”，
                # 这种情况必须看得见，问题账本记为 llm-empty-reply。
                # 对外形状用降级话术帧，而不是空 done(stop)：空白回答对用户就是什么都没发生，
                # 而这个分支与首 token 失败、票验证通道不可用本质同类 —— 模型这一轮交不出内容。
                # 复用已有的降级形状（delta(固定话术) + done(fallback, true)），前端不需要新增分支，
                # 用户拿到的是正常气泡加降级标识和一句可理解的话。
                # 账本分类保持不变：仍单记 llm-empty-reply，不与 first-token-fail 合并。
                # 同一形状也覆盖“只输出改写行、可见正文 0 字”的情况（有 delta 但可见正文为空）。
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
            # 实测客户端发 RST 之后，uvicorn 走的是任务取消这条通道，
            # request.is_disconnected() 轮询在那次实测里一次都没有触发。
            # CancelledError 继承自 BaseException 而不是 Exception，必须单列一档，
            # 否则下面那档接不住，日志里就分不清“是客户端走的”还是“模型断了”。
            # 客户端已离开时 done 帧发不出去也不补发，只靠 finally 里那行 disconnect=true 记录。
            disconnected = True
            raise
        except Exception as e:
            # 流中途出错：响应头已随第一帧发出，补不了 X-AI-Fallback，只能在 done 帧里交代降级。
            # 这是响应头时序的表达能力边界，不是缺陷。
            LOGGER.error("trace_id=%s 流中途异常：%s: %s", trace_id, type(e).__name__, e)
            PROBLEMS.record("mid-stream-error", trace_id=trace_id, content=body.content,
                            error=f"{type(e).__name__}: {e}")
            if not disconnected:
                yield done("error", True, trace_id)
                frames += 1
                stream_finish = "error"
        finally:
            await agen.aclose()
            record_usage("chat", state.llm)   # 成本分账必须落在这里：usage 只在最后一个流式块才到
            usage = state.llm.last_usage or {}
            LOGGER.info("trace_id=%s frames=%d first_token_ms=%d total_ms=%d disconnect=%s "
                        "prompt_tokens=%s completion_tokens=%s total_tokens=%s",
                        trace_id, frames, first_token_ms, int((time.monotonic() - started) * 1000), disconnected,
                        usage.get('prompt_tokens', '-'), usage.get('completion_tokens', '-'),
                        usage.get('total_tokens', '-'))
            # 上面那行日志之后紧接着把同一组数据写成一条 trace：关联键用的就是日志里的 trace_id 原值，
            # 不再生成新的 id，界面与日志因此指向同一条链路。
            # 必须写在 finally 里：客户端发 RST 时走的是任务取消通道，done 帧发不出去也要留下这一笔。
            # 子 span 先结束、根节点后结束；首 token 就失败的那一发按 ERROR 结束，此时 usage 必然为空。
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
            # checkpoint 保留期的运行中补扫放在这一轮彻底记录之后（finally 的最后一步）。
            # 未到间隔时它只做一次时间比较就返回（skipped 为 not-due），
            # 因此每次真正执行清理的只是间隔到期后的那一个请求，而它的帧序已经发完，不影响首字延迟。
            await state.retention.maybe_run(state.checkpoint_saver)

    headers = _stream_headers(request_id, trace_id, fallback=fallback_at_headers)
    return StreamingResponse(event_stream(), media_type="text/event-stream", headers=headers)


__all__ = ["app", "ask", "card", "ChatBody"]
