"""mall-ai 服务入口：以 sidecar 进程形态提供 AI 能力。

能力面：AI 搜索（/retrieval/search）、洞察（/retrieval/insight）、评价分析、商家回复建议、
商品摘要、Text-to-SQL，以及 MallOps 运维诊断（routes_ops 挂载）。C 端 AI 客服/导购对话链
（/chat/stream 及其对话图）已于 2026-11-08 整体剔除（记录见 docs/decisions.md），
短期票校验仍保留：搜索与运维线共用同一套票。

启动时刻意 fail-loud：先读 Nacos 配置，读不到就抛异常、服务不起，
避免用默认值悄悄起来后对外表现成“能力异常”。
"""

from __future__ import annotations

import asyncio
import hmac
import logging
from contextlib import asynccontextmanager
from pathlib import Path
from uuid import uuid4

import httpx
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, Field

from app.analysis.comment_analysis import CommentAnalyzer, AnalysisUnavailable
from app import db_ops
from app import log_shipping
from app.config import load_settings
from app.java_client import JavaClient
# 别名保留：洞察降级话术在本文件内一律用 INSIGHT_FALLBACK_TEXT 这个名字
# （历史上它需要与对话链的同名降级话术常量区分，对话链已剔除，名字不再改以免动到洞察调用点）。
from app.insight import FALLBACK_TEXT as INSIGHT_FALLBACK_TEXT
from app.insight import MAX_HITS, InsightUnavailable, InsightWriter
from app.retrieval.cache import QueryCache
from app.summary import ProductSummaryWriter, SummaryUnavailable
from app.chains.reply_suggestion import ReplySuggester, SuggestionUnavailable
from app.retrieval.service import HybridSearch, SearchUnavailable
from app.text2sql import PlannerUnavailable, QueryShapeInvalid, Text2SqlPlanner
from app.retrieval.rerank import CrossEncoderReranker
from app.llm import LlmStream
from app.cost import LEDGER
from app.rate_limit import build_member_limiter
from app.security.auth import SCOPE_SEARCH, Auditor, ScopeDenied, require_scope
from app.ticket import PortalUnreachable, TicketRejected, resolve_ticket
from app.routes_ops import router as ops_router   # MallOps 网关的路由定义在 app/routes_ops.py，挂载见下方 include_router
from app import ops_registry
# 可达性检查是静态 import 图：显式列出注册表子模块，避免包内 import 被判不可达
from app.ops_registry import derive as _ops_registry_derive  # noqa: F401
from app.ops_registry import loader as _ops_registry_loader  # noqa: F401
from app.ops_registry import models as _ops_registry_models  # noqa: F401
from app.ops_registry import resolve as _ops_registry_resolve  # noqa: F401
from app import tracing

LOGGER = logging.getLogger("mall-ai")

# 显式配置 handler：Python 自带的 lastResort handler 只输出 WARNING 及以上，
# 而下面记录装配结果的那几行 INFO 也需要写进日志；不配 handler 时它们全部丢失。
# pytest 的 caplog 会自带 handler，所以单测发现不了这个问题。
logging.basicConfig(level=logging.INFO,
                    format="%(asctime)s %(levelname)s %(name)s %(message)s",
                    datefmt="%H:%M:%S")

# 真 HTTP 401 配这个业务码表示票不可用：调用方据此只重新换票，不做登出
TICKET_EXPIRED_CODE = 40101
SCOPE_DENIED_CODE = 40301
# 用法错误（如未知语料面），与票、权限两类码分开；scope 不足走 403 而不是 401，重换票换不来权限
BAD_REQUEST_CODE = 40000
# 会员级请求闸（实现见 app/rate_limit.py）的业务码。限流保留真 HTTP 429，不包成 200 + code。
# 这一发的 body 是给 curl 和日志看的，前端不消费它。
RATE_LIMITED_CODE = 42901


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
    """启动时按顺序装配各能力对象并挂到 app.state，关闭时释放 HTTP 客户端。"""
    settings = load_settings()
    app.state.settings = settings
    # AG-P2：诊断规则注册表三级加载链（主目录 → 随包基线 → 无注册表降级态）；失败不退出进程
    app.state.ops_registry = ops_registry.load_registry(settings)
    ops_registry.set_current_registry(app.state.ops_registry)
    if app.state.ops_registry.degraded:
        LOGGER.warning("诊断注册表降级：source=%s reason=%s",
                       app.state.ops_registry.source,
                       app.state.ops_registry.degraded_reason)
    # L1e：集中日志出口（缺省关；启用即把本进程日志按冻结白名单发 Vector 4560）
    app.state.log_ship = log_shipping.attach_from_settings(settings)
    app.state.http = httpx.AsyncClient(timeout=httpx.Timeout(10.0, connect=3.0), trust_env=False)
    # trust_env=False 是必需的：httpx 默认会读 Windows 系统代理（registry），
    # 把发给 127.0.0.1:9200、127.0.0.1:8848 这类本机地址的请求也交给代理，
    # 代理回 502 空 body，现象看起来像 ES 或 Nacos 挂了。
    # 实测同一请求 True 得 502 空体、False 得 200 正常响应。
    # 旁路生成（洞察、评价分析、摘要、回复建议、Text2SQL）用 max_retries=0 快失败客户端：
    # 一次 429 就立刻走各自的降级（200 + fallback），不让调用方一直等着重试。
    # disable_thinking=True（2026-10-26）：诊断图（经 ops CLI/worker 复用本实例）的 JSON 输出被
    # 思考型模型的推理 token 吃光 1200 上限（真机三轮冒烟 3/4 发 finish=length）；关思考后正文完整。
    app.state.llm_no_retry = LlmStream(settings, max_retries=0,
                                       temperature=settings.llm_temperature)
    # AG-P3：诊断路径采样温度默认固定 0（可配置 ops_diag_temperature 覆盖）；其它旁路生成不动
    app.state.llm_ops = LlmStream(settings, max_retries=0,
                                  temperature=getattr(settings, "ops_diag_temperature", 0.0))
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
    # 成本分账：把两条告警阈值装进账本（配 0 表示关闭）。实际记账发生在各调用点，这里只负责接阈值。
    LEDGER.configure(max_total_tokens=settings.ai_cost_alert_total_tokens,
                     max_calls_per_capability=settings.ai_cost_alert_calls_per_capability)
    # 会员级请求闸挂在 app.state 上而不是模块单例（与 LEDGER 不同）：
    # 单例需要测试里额外重置，放在 state 上则每个测试夹具自带一份，不会互相串状态。两个阈值都从配置读。
    app.state.member_limiter = build_member_limiter(settings)
    LOGGER.info('会员级请求闸=%s（%d 次/分钟，窗口 %ss，后端=%s%s）',
                "开" if app.state.member_limiter.armed else "关（配 0 = 不拦）",
                settings.member_requests_per_minute, settings.rate_limit_window_seconds,
                settings.rate_limit_backend,
                "，生效半径=每 worker" if settings.rate_limit_backend == "memory"
                else "，生效半径=全实例共享")
    # 商家回复建议起草：只返回文本、不写任何库。两个上限沿用评价分析的配置键，
    # 因为两者同属一个 prompt 家族，不另外拍一组新值（细节见 app/chains/reply_suggestion.py）。
    app.state.suggester = ReplySuggester(app.state.llm_no_retry,
                                       max_tokens=settings.analysis_max_tokens,
                                       timeout_seconds=settings.analysis_timeout_seconds)
    LOGGER.info("mall-ai 就绪 %s", settings.fingerprint())
    try:
        yield
    finally:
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


# ---------------------------------------------------------------------------
# 就绪检查（A-P1）：/health 只证明进程活着，/ready 回答"现在能不能干活"。
# 三项检查（配置 / checkpoint 目录可写 / 只读库 SELECT 1）各自带超时；
# 失败原因用稳定字符串，不拼异常文本，调用方（网关、守护进程）按字符串分流。
# ---------------------------------------------------------------------------

def _config_loaded(settings) -> bool:
    """配置是否已装载：三项必填字段都在且非空。只判有无，不打印任何值。"""
    if settings is None:
        return False
    return all(bool(getattr(settings, name, ""))
               for name in ("llm_base_url", "llm_model", "portal_base_url"))


def _checkpoint_dir(settings) -> Path:
    """checkpoint 目录：配置优先；缺省 `<mall-ai>/data`（与 jobs/ops_diagnose.checkpoint_path 同一落点）。

    配置键给的是 SQLite 文件路径，目录取它的父级；配成不带扩展名的目录时直接用。
    """
    configured = (getattr(settings, "ops_checkpoint_path", "") or "").strip()
    if not configured:
        return Path(__file__).resolve().parent.parent / "data"
    path = Path(configured)
    return path.parent if path.suffix else path


def _checkpoint_writable(settings) -> bool:
    """在 checkpoint 目录写一个探针文件再删；目录不存在先建。写不进一律判不可写。"""
    try:
        directory = _checkpoint_dir(settings)
        directory.mkdir(parents=True, exist_ok=True)
        probe = directory / f".ready-probe-{uuid4().hex}"
        probe.write_text("ok", encoding="utf-8")
        probe.unlink()
        return True
    except OSError:
        return False


def _db_ping(settings) -> bool:
    """只读库 `SELECT 1`（ops_reader，连接与读各 1 秒）。任何失败都判 not ready。

    不新建连接池：复用 db_ops 的只读连接（与 MallOps 同一条 TLS + 口令纪律），探测完立即关闭。
    口令缺失同样判失败——就绪检查不在"口令没配"时假装能干活。
    """
    try:
        cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                       database=settings.ops_db_name)
        conn = db_ops.open_reader(cfg, connect_timeout=1, read_timeout=1)
        try:
            with conn.cursor() as cur:
                cur.execute("SELECT 1")
                cur.fetchone()
        finally:
            conn.close()
        return True
    except Exception:  # noqa: BLE001 连接失败/口令缺失/超时都收敛成同一项 not ready
        # 不带 traceback：守护进程每 10 秒探一次，断库期间会把日志刷满；原因由 reason 字段表达。
        LOGGER.warning("readiness 数据库探测失败（按 not ready 处理）")
        return False


async def _bounded(check, timeout_seconds: float) -> bool:
    """把阻塞检查放进线程并加超时；超时或抛异常都判该项不通过（失败关闭）。"""
    try:
        return await asyncio.wait_for(asyncio.to_thread(check), timeout=timeout_seconds)
    except Exception:  # noqa: BLE001 超时与异常同档：这一项不可用
        return False


@app.get("/ready")
async def ready(request: Request) -> JSONResponse:
    """就绪检查：配置已加载 + checkpoint 目录可写 + 只读库 `SELECT 1`，三项各带超时。

    任一不过 → 真 HTTP 503 + 稳定原因（config_missing / checkpoint_unwritable / db_unreachable）。
    只查"能不能开始干活"的最小集，不查 Nacos/ES/Redis：中间件抖动不该把整个服务判死。
    """
    settings = getattr(request.app.state, "settings", None)
    timeout = float(getattr(settings, "readiness_timeout_seconds", 1.0) or 1.0)
    reasons: list[str] = []
    if not _config_loaded(settings):
        reasons.append("config_missing")
    if not await _bounded(lambda: _checkpoint_writable(settings), timeout):
        reasons.append("checkpoint_unwritable")
    if getattr(settings, "readiness_check_db", True) and not await _bounded(
            lambda: _db_ping(settings), timeout):
        reasons.append("db_unreachable")
    loaded_registry = getattr(request.app.state, "ops_registry", None)
    if loaded_registry is not None and loaded_registry.degraded:
        reasons.append("registry_degraded" if loaded_registry.source == "baseline"
                       else "registry_unavailable")
    if reasons:
        return JSONResponse(status_code=503, content={
            "code": 50301, "message": "not ready", "data": {"reasons": reasons}})
    return JSONResponse({"code": 200, "message": "success", "data": {"ready": True}})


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
        headers["X-AI-Fallback"] = "true"  # 降级标识放响应头：调用方不解析 body 也能识别降级
    return headers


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
    """混合检索能力接口，只由服务端调用（mall-search 的 GET /aiSearch 透传，mall-app-web 不直连）。

    - 鉴权用请求头 X-AI-Ticket，要求票上带 search 作用域。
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


__all__ = ["app"]
