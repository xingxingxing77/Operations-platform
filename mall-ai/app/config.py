"""mall-ai 侧车服务的配置装载。

配置只从 Nacos 读取，不读 .env，必填项也不提供默认值：少任何一个必填键，服务直接启动失败。
缺键时抛 :class:`ConfigError` 并列出缺失的键名；键值一律不打印，凭据不进日志。

Nacos 地址本身是唯一在引导期就要确定的东西——它回答"去哪读配置"，不属于配置内容，
因此从环境变量取，与 Java 侧 `application-dev.yml` 写死的 `server-addr` 作用相同。
"""

from __future__ import annotations

import os
from dataclasses import dataclass, field

import httpx
import yaml

# 写 127.0.0.1 而不是 localhost：少一层名字解析，避免"其它工具能通、Python 却连不上"这类难排查的歧义。
NACOS_ADDR = os.environ.get("MALL_NACOS_ADDR", "127.0.0.1:8848")
NACOS_GROUP = os.environ.get("MALL_NACOS_GROUP", "DEFAULT_GROUP")
DATA_ID = os.environ.get("MALL_AI_DATA_ID", "mall-ai-dev.yaml")

# 必填键：少任何一条服务就起不来，不做"先起来再说"。
# mall.ai.llm.api-key 与 mall.ai.internal.token 的值不再放进 Nacos 的 dataId，改由环境变量注入
#（见下面 ENV_KEY_SOURCE）；它们仍然是必填的，缺了照样起不来。
REQUIRED_KEYS = (
    "mall.ai.llm.base-url",
    "mall.ai.llm.model",
    "mall.ai.portal.base-url",
)

# 这些键的值只在环境变量里；dataId 内容中一旦出现，直接拒绝启动。
# 不提供默认值：required=True 的键缺失即启动失败，与 Java 侧加密存放凭据是同一纪律。
# required=False 的项是可选能力，缺失只降级、不影响启动：
#   · mall.ai.ticket.secret：自签短期票的 HMAC 密钥，缺失只是票改走 Java 侧回源校验
#     （见 `app/ticket.py` 的选路注释）。它是"配了才启用"的能力键，所以不设为必填。
ENV_KEY_SOURCE = {
    "mall.ai.llm.api-key": ("MALL_AI_LLM_API_KEY", True),
    "mall.ai.internal.token": ("MALL_AI_INTERNAL_TOKEN", True),
    "mall.ai.ticket.secret": ("MALL_AI_TICKET_SECRET", False),
}

# 可选键：故意不放进 REQUIRED_KEYS。缺值时是能力降级而不是启动失败，例如：
# 没配 mall.ai.search.base-url ⇒ java_client 的两个 ES 检索接口退回全文检索；
# 没配票密钥 ⇒ 票仍走 Java 侧回源校验。全部键在 Nacos 配稳之前不收成必填。
OPTIONAL_KEYS = (
    "mall.ai.search.base-url",
    # LLM 采样温度：评测/复现需要固定温度时显式配置（0 最常用）；缺省 None = 不下发该参数。
    "mall.ai.llm.temperature",
    # LLM 接口协议：openai（缺省，chat/completions 形）| anthropic（Volcano Ark /api/coding 等
    # Anthropic 兼容端点，POST {base}/v1/messages）。缺省 openai 保证存量配置零改动；值非法 fail-loud。
    "mall.ai.llm.protocol",
    # mall.ai.ticket.secret 已改由环境变量注入（见 ENV_KEY_SOURCE）；仍是可选能力，只是注入通道变了。
    # 混合检索直连 ES 的基址，同样不放进 REQUIRED_KEYS：
    # 缺了只是 /retrieval/search 降级（返回 200 并回退到其它召回路），不影响服务启动。
    "mall.ai.es.base-url",
    "mall.ai.es.ollama-base-url",
    "mall.ai.retrieval.rrf-k",
    "mall.ai.retrieval.top-k",
    "mall.ai.retrieval.lexicon",
    # 洞察（insight）调用的单请求 token 上限与单次等待上限（秒）。它们是限额不是密钥，
    # 给默认值是刻意的：没配也必须有一道天花板，否则单个小请求也可能产生失控的 token 消耗。
    "mall.ai.insight.max-tokens",
    "mall.ai.insight.timeout-seconds",
    # FAQ 对齐作业读取 FAQ 语料的内部只读接口基址（admin 的 `/internal/help/faq`）。
    # 未配置时跳过 FAQ 面（商品面照常），不允许因此启动失败。
    "mall.ai.admin.base-url",
    # 评价分析的单请求 token 上限与单次等待上限（限额类配置，未配置时用代码默认值，见下方字段）
    "mall.ai.analysis.max-tokens",
    "mall.ai.analysis.timeout-seconds",
    # 会员级请求限流（`app/rate_limit.py`）。默认值是 20 而不是 0，与下面两条成本告警线
    # （`ai_cost_alert_*`，0=关闭）刻意不同：告警线只是记账，而这是花钱路径上的天花板——
    # 没配也必须有一道，同上面 insight 限额"给默认值是刻意的"那条理由。
    "mall.ai.rate-limit.member.requests-per-minute",
    "mall.ai.rate-limit.window-seconds",
    # 计数后端：memory（缺省，单进程档）/ mysql（多实例共享档，计数表 ops_ai_rate_bucket）；
    # fail-open=false（缺省）= 计数库不可用时失败拒绝，true = 事故期临时放行（人为决定）。
    "mall.ai.rate-limit.backend",
    "mall.ai.rate-limit.fail-open",
    # 运营异常检测器的阈值/窗口/批次 + 本机库落点。全部是限额类配置（未配置即用默认值，不因此启动失败）；
    # 数据库口令（ops_reader/ops_writer）不在这里——只走环境变量（同 ENV_KEY_SOURCE 纪律，见 app/db_ops.py）。
    "mall.ops.detect.grace-minutes",
    "mall.ops.detect.batch",
    "mall.ops.detect.timeout-minutes",
    "mall.ops.detect.return-overdue-days",
    # L1c trace：Zipkin 地址为空 = 不导出（仍可解析/传播 traceparent）；服务名/队列上限是限额。
    "mall.ops.trace.zipkin-endpoint",
    "mall.ops.trace.service-name",
    "mall.ops.trace.max-queue",
    "mall.ops.detect.refund-unknown-hours",
    "mall.ops.detect.low-stock-threshold",
    "mall.ops.db.host",
    "mall.ops.db.port",
    "mall.ops.db.name",
    # 诊断作业的进程身份与预算参数。`mall.ops.worker-id` 是 worker 进程的注册身份，用于判定任务归属，
    # 不取自请求体或模型输出；其余是租约/心跳时长、单请求 token 上限与价格表、汇率表的版本号。
    "mall.ops.worker-id",
    "mall.ops.diagnosis.lease-seconds",
    "mall.ops.diagnosis.heartbeat-seconds",
    "mall.ops.diagnosis.max-input-tokens",
    "mall.ops.diagnosis.max-output-tokens",
    # P3：场景已解析时按注册表必派域确定性派单（省一次协调器 LLM 调用）
    "mall.ops.diagnosis.deterministic-dispatch",
    "mall.ops.diagnosis.max-followup-rounds",
    "mall.ops.diagnosis.tool-timeout-seconds",
    "mall.ops.diagnosis.price-per-1k-cny",
    "mall.ops.diagnosis.price-table-version",
    "mall.ops.diagnosis.fx-rate-version",
    # 就绪检查（A-P1，GET /ready）：单次探查的总时长上限与"要不要查库"开关。
    # 两者都是限额类配置（缺省 1 秒 / 开），不配也必须有默认值，否则 /ready 会无限等。
    "mall.ai.readiness.timeout-seconds",
    "mall.ai.readiness.check-db",
)


class ConfigError(RuntimeError):
    """配置缺失/不可读。只在启动期抛出，运行期不 catch。"""


@dataclass(frozen=True)
class Settings:
    """装载完成后的只读配置快照。必填字段保证有值；可选字段为 None 时对应能力降级。"""

    llm_base_url: str
    llm_model: str
    llm_api_key: str
    internal_token: str
    portal_base_url: str
    data_id: str = DATA_ID
    # 采样温度（None = 不下发；评测复现时配 0）
    llm_temperature: float | None = None
    # 接口协议（openai | anthropic）：决定 `app/llm.py` 走哪条流式通路。缺省 openai。
    llm_protocol: str = "openai"
    # 可选配置（见 OPTIONAL_KEYS）：缺省 = 对应能力降级，不是启动失败
    search_base_url: str | None = None
    ticket_secret: str | None = None
    es_base_url: str | None = None
    ollama_base_url: str | None = None
    # RRF 常数 k 与召回条数从配置读取并在启动日志里打印实际生效值，不写死在代码里
    rrf_k: int = 60
    recall_top_k: int = 5
    # 检索别名表（alias→canonical）。两条硬规矩：canonical 必须是系统里真实存在的类目名，
    # 不发明类目；alias 要用真实中文写法（取自真商品名里出现过的词）。表的内容需业务方复核。
    retrieval_lexicon: dict[str, str] = field(default_factory=dict)
    # 洞察的单请求 token 上限与单次等待上限（秒）；未配置即用下面两个默认值（取值理由见 `app/insight.py`）。
    insight_max_tokens: int = 800
    insight_timeout_seconds: float = 8.0
    # 摘要生成的 token 上限给 800 不是随意定的：思考型模型的推理过程也消耗输出额度，
    # 上限太小会被推理吃光、静默返回空内容（insight 同款问题）。
    summary_max_tokens: int = 800
    summary_timeout_seconds: float = 8.0
    summary_min_comments: int = 3        # 生成摘要所需的最少评价条数，不足则跳过（待业务方确认）
    summary_cache_ttl_seconds: float = 3600.0   # 摘要缓存 1 小时；缓存在进程内（QueryCache），不依赖 Redis，见 app/summary.py
    # faq 内容源（admin 内部只读接口）的基址；缺省 None = 该面跳过，不影响启动
    admin_base_url: str | None = None
    # 评价分析的单请求 token 上限与单次等待上限（与 insight 同类：是限额不是密钥）
    analysis_max_tokens: int = 4000
    analysis_timeout_seconds: float = 45.0
    # L1 精排 sidecar 基址：缺省 None = 不启用，检索照常按 RRF 排序，不是启动失败；
    # 候选池 = 进 cross-encoder 的"融合去重后"条数上限；超时是单次等待上限（限额，不是花销）。
    #    候选池默认 20：曾有实测对比——池从 10 收到 20 后，长尾查询的排序质量（nDCG）显著回升，
    #    precision@10 基本不变（只换序、不换成员），延迟代价在可接受范围（本机 int8 短文本
    #    N=20 约 0.5 秒）；因此把一度收紧到 10 的默认值收回 20。
    #    再往上（池 ≥30）在评测并发下读超时高发，那是容量问题，不是质量档位。
    rerank_base_url: str | None = None
    rerank_candidates: int = 20
    rerank_timeout_seconds: float = 8.0
    # 成本分账的告警线（0 = 关闭）。不是密钥、缺省不影响启动；到线只打 WARNING 日志，不做硬拦截。
    ai_cost_alert_total_tokens: int = 0
    ai_cost_alert_calls_per_capability: int = 0
    # 会员级请求限流（`app/rate_limit.py`）。不提供"0 = 关闭"档位：这是花钱路径的天花板，
    # 缺省必须有值（20 次/分钟：正常调用方碰不到；最坏情况也从"无界"收敛为每小时 1200 次/会员）。
    # 注意这是单个 worker 进程的数，多进程部署时各自的桶独立，边界见 rate_limit.py 文件头。
    member_requests_per_minute: int = 20
    rate_limit_window_seconds: float = 60.0
    # 计数后端：memory（缺省）= 进程内；mysql = 数据库共享计数表。多进程/多副本必须切 mysql，
    # 否则上限会静默放大成配置值的 N 倍（边界说明见 app/rate_limit.py 文件头）。
    # fail_open=true 仅在计数库事故期临时使用；缺省失败拒绝（花钱保护闸不许悄悄失效）。
    rate_limit_backend: str = "memory"
    rate_limit_fail_open: bool = False
    # 运营异常检测器（`jobs/ops_detect.py`）：阈值/窗口/批次——都是限额不是凭据，缺省即生效值。
    # grace 30 分钟按运维方案定；timeout 120 分钟等于 oms_order_setting 表里 normal_order_overtime 的值
    #（检测器只读账号没有该表授权 ⇒ 用配置解耦，不硬编码进 SQL）。
    ops_detect_grace_minutes: int = 30
    ops_detect_batch: int = 200
    ops_detect_timeout_minutes: int = 120
    ops_detect_return_overdue_days: int = 3
    ops_detect_refund_unknown_hours: int = 24
    ops_detect_low_stock_threshold: int = 10
    ops_detect_dup_window_seconds: int = 120
    ops_detect_unshipped_sla_days: int = 3
    # 本机 MySQL 落点（非口令；host/port 与各服务配置里 localhost 端口约定一致）
    ops_db_host: str = "127.0.0.1"
    ops_db_port: int = 3307
    ops_db_name: str = "mall"
    # L1c trace：Zipkin 导出地址为空 = 只传播不导出（⛔ 编默认地址）；队列满时丢弃并计数。
    ops_trace_zipkin_endpoint: str | None = None
    ops_trace_service_name: str = "mall-ai"
    ops_trace_max_queue: int = 1000
    # 诊断作业（缺省即生效值；worker-id 缺省为空串 ⇒ 领取任务时直接报错，不给默认身份）
    ops_worker_id: str = ""
    ops_diag_lease_seconds: int = 600
    ops_diag_heartbeat_seconds: int = 60
    ops_diag_max_input_tokens: int = 8000
    # 2026-10-26 用户拍板 A：思考型模型在 1200 下推理耗尽输出预算 ⇒ 抬到 4000（总预算 5 元不变）
    ops_diag_max_output_tokens: int = 4000
    # R4c：finish_reason=length 时用该上限重试一次。⚠️ 4000 是**常规单发**硬闸，
    # 重试是例外路径（对齐 16-P2-3 人工补跑的 8000）；预算预留仍按常规上限计算，
    # 费用低估风险登记在 原终审整改 21 §13，后续接 per-call cap 再收口。
    ops_diag_length_retry_max_output: int = 8000
    ops_diag_price_per_1k_cny: str = "0.0012"
    ops_diag_price_table_version: str = "v1"
    ops_diag_fx_rate_version: str = "v1"
    # L2b 进程内共享模型调用并发闸（验收档：进程级最多 2 个模型请求；⛔ 这是进程内闸，不是全局闸）
    ops_diag_max_model_call_concurrency: int = 2
    # P3 降费：场景已解析 ⇒ 初始轮按注册表必派域派单（可配 false 回到模型协调器）
    ops_diag_deterministic_dispatch: bool = True
    # AG-P3：补查轮次上限默认 1（与代码常量 MAX_FOLLOWUP_ROUNDS 同默认，02 §0.4）
    ops_diag_max_followup_rounds: int = 1
    # AG-P3 动态任务限额（02 §8）
    ops_diag_max_tasks_per_run: int = 4
    ops_diag_max_task_steps: int = 4
    ops_diag_max_step_tool_calls: int = 4
    ops_diag_max_tool_calls_per_task: int = 12
    ops_diag_max_observation_chars: int = 4000
    ops_diag_max_playbook_chars: int = 2000
    ops_diag_triage_llm_enabled: bool = False
    ops_diag_tool_protocol: str = "json"
    # AG-P3：诊断路径采样温度默认固定 0（可配置覆盖；其它旁路生成不动）
    ops_diag_temperature: float = 0.0
    # R4d：自适应轮次（先 1 轮，仍有 unknown/缺口才升到 max_followup_rounds）
    ops_diag_adaptive_rounds: bool = False
    #: P2-2：单次工具调用墙钟上限（超时转失败信封，不中断其它域）
    ops_diag_tool_timeout_seconds: float = 5.0
    #: 跨进程共享闸（MySQL 命名锁）；显式 false 才退回进程内闸
    ops_diag_cross_process_gate: bool = True
    #: P2-1 诊断图 checkpoint（SQLite；7 天保留 + 终态删除；MySQL 快照仍是长期审计）
    ops_checkpoint_path: str = ""
    ops_checkpoint_retention_days: int = 7
    #: AG-P2 诊断规则注册表主目录（可选；缺省按 ../document/ops/registry 与 ./document/ops/registry 解析）
    ops_registry_dir: str = ""
    #: A-P1 就绪检查：配置 + checkpoint 目录可写 + 只读库 SELECT 1，每项共用这个时长上限。
    readiness_timeout_seconds: float = 1.0
    #: 查库开关：false 只查配置与目录（供本机没配 ops_reader 口令的开发档使用，不让整个服务被判死）
    readiness_check_db: bool = True

    # L1e 集中日志出口（app/log_shipping.py 的 VectorJsonHandler）：缺省全关 ⇒ 不挂 handler，
    # 零行为变化；启用需 host 在场（attach_from_settings 对「开而不配」fail-loud）。
    log_ship_enabled: bool = False
    log_ship_host: str | None = None
    log_ship_port: int = 4560
    log_ship_environment: str = "dev"

    # L1e 断流检查（ops_health 巡检）：es-url 不配 = 不检查（not_configured，如实记）；
    # stale-seconds 是"索引最新文档距今多久算断流"的阈值（缺省 15 分钟）
    ops_log_health_es_url: str | None = None
    ops_log_health_stale_seconds: int = 900
    ops_log_buffer_metrics_url: str | None = None
    ops_log_buffer_max_mb: int = 500

    def fingerprint(self) -> dict[str, str]:
        """给 /health 用的无秘密指纹：只报主机与长度，不报值。"""
        return {
        "llmBaseHost": _host(self.llm_base_url),
        "llmModel": self.llm_model,
        "llmProtocol": self.llm_protocol,
            "portalBaseHost": _host(self.portal_base_url),
            "searchBaseHost": _host(self.search_base_url) if self.search_base_url else "unset",
            "esBaseHost": _host(self.es_base_url) if self.es_base_url else "unset",
            "ollamaBaseHost": _host(self.ollama_base_url) if self.ollama_base_url else "unset",
            "rrfK": str(self.rrf_k),
            "recallTopK": str(self.recall_top_k),
            "lexiconSize": str(len(self.retrieval_lexicon)),
            "apiKeyLength": str(len(self.llm_api_key)),
            "internalTokenLength": str(len(self.internal_token)),
            "ticketSecretSet": "Y" if self.ticket_secret else "N",
            "rerankBaseHost": _host(self.rerank_base_url) if self.rerank_base_url else "unset",
            "rerankCandidates": str(self.rerank_candidates),
            "aiCostAlertTotalTokens": str(self.ai_cost_alert_total_tokens),
            "aiCostAlertCallsPerCapability": str(self.ai_cost_alert_calls_per_capability),
            # 限流只报配置值（不报运行期的桶数与被拦次数——这个接口反映的是配置形状，
            # 掺进运行计数会让它每个请求都在变，就不再是形状了）。
            "memberRpm": str(self.member_requests_per_minute),
            "rateLimitWindowSeconds": str(self.rate_limit_window_seconds),
            "dataId": self.data_id,
        }


def _host(url: str) -> str:
    without_scheme = url.split("://", 1)[-1]
    return without_scheme.split("/", 1)[0]


def _dig(tree: object, dotted: str) -> object:
    node = tree
    for part in dotted.split("."):
        if not isinstance(node, dict) or part not in node:
            return None
        node = node[part]
    return node


def fetch_raw_config(addr: str = NACOS_ADDR, group: str = NACOS_GROUP, data_id: str = DATA_ID) -> str:
    """从 Nacos v1 读接口拉取原始配置文本。新版 console/admin 接口会返回 404 或 403，只有 v1 可用。"""
    url = f"http://{addr}/nacos/v1/cs/configs"
    try:
        resp = httpx.get(url, params={"dataId": data_id, "group": group}, timeout=8.0, trust_env=False)
        # trust_env=False：httpx 默认读系统代理，会把发给 127.0.0.1:8848 本地 Nacos 的请求
        #    转投代理，换回 502 空响应体，被误读成「Nacos 里没这个 dataId」。
    except httpx.HTTPError as e:
        raise ConfigError(f"读不到 Nacos（{addr}）：{type(e).__name__}；第一动作是确认 `ssh -fN mallcloud` 在跑") from e
    if resp.status_code != 200:
        raise ConfigError(f"Nacos 返回 HTTP {resp.status_code}，dataId={data_id} 大概还不存在")
    return resp.text


def _optional(tree: object, dotted: str) -> str | None:
    """可选键：缺失或为空白都返回 None（不当成缺键处理，也不给默认值）。"""
    value = _dig(tree, dotted)
    text = str(value).strip() if value else ""
    return text or None


def parse_config(text: str, env: dict[str, str] | None = None) -> Settings:
    """解析配置文本并组装 Settings。Nacos 的 dataId 只管非凭据配置；凭据类键一律从
    `env`（默认 `os.environ`）读取，见 `ENV_KEY_SOURCE`。
    """
    env = os.environ if env is None else env
    try:
        tree = yaml.safe_load(text)
    except yaml.YAMLError as e:  # 语法错误只报异常类型名，不把整份配置（可能含密钥）带进异常消息
        raise ConfigError(f"Nacos 内容不是合法 YAML：{type(e).__name__}") from e
    missing = [key for key in REQUIRED_KEYS if not _dig(tree, key)]
    if missing:
        raise ConfigError("mall-ai-dev.yaml 缺键（不给默认值，缺就起不来）：" + "、".join(missing))
    # 敏感键出现在 dataId 里 = 改造没做完 / 有人把明文发回了配置中心 ⇒ 当场拒绝，不静默兼容
    leftover = [key for key in ENV_KEY_SOURCE if _dig(tree, key)]
    if leftover:
        raise ConfigError("dataId 里仍带敏感键（T-46 批236 起这三键只从环境变量注入，请从 Nacos 删掉）："
                          + "、".join(leftover))
    secret_values: dict[str, str | None] = {}
    missing_env: list[str] = []
    for key, (env_name, required) in ENV_KEY_SOURCE.items():
        raw = (env.get(env_name) or "").strip()
        secret_values[key] = raw or None
        if not raw and required:
            missing_env.append(f"{env_name}（对应键 {key}）")
    if missing_env:
        raise ConfigError("缺环境变量（T-46 批236：凭据不进 dataId、也不给默认值，缺就起不来）："
                          + "、".join(missing_env))
    es_base = _optional(tree, "mall.ai.es.base-url")
    ollama_base = _optional(tree, "mall.ai.es.ollama-base-url")
    if es_base and not ollama_base:
        raise ConfigError("配了 mall.ai.es.base-url 但没配 mall.ai.es.ollama-base-url："
                          "混合检索需要 embedding 才能跑 kNN 那一路，不给默认端口是刻意的（连不上要看得见）")
    return Settings(
        llm_base_url=str(_dig(tree, "mall.ai.llm.base-url")).rstrip(),
        llm_model=str(_dig(tree, "mall.ai.llm.model")).strip(),
        llm_api_key=secret_values["mall.ai.llm.api-key"],
        llm_temperature=_float_or_none(tree, "mall.ai.llm.temperature"),
        llm_protocol=_protocol_or(tree),
        internal_token=secret_values["mall.ai.internal.token"],
        portal_base_url=str(_dig(tree, "mall.ai.portal.base-url")).rstrip(),
        search_base_url=_optional(tree, "mall.ai.search.base-url"),
        es_base_url=_optional(tree, "mall.ai.es.base-url"),
        ollama_base_url=_optional(tree, "mall.ai.es.ollama-base-url"),
        rrf_k=_int_or(tree, "mall.ai.retrieval.rrf-k", 60),
        retrieval_lexicon=_lexicon_or(tree, "mall.ai.retrieval.lexicon"),
        recall_top_k=_int_or(tree, "mall.ai.retrieval.top-k", 5),
        ticket_secret=secret_values["mall.ai.ticket.secret"],
        insight_max_tokens=_int_or(tree, "mall.ai.insight.max-tokens", 800),
        insight_timeout_seconds=_float_or(tree, "mall.ai.insight.timeout-seconds", 8.0),
        summary_max_tokens=_int_or(tree, "mall.ai.summary.max-tokens", 800),
        summary_timeout_seconds=_float_or(tree, "mall.ai.summary.timeout-seconds", 8.0),
        summary_min_comments=_int_or(tree, "mall.ai.summary.min-comments", 3),
        summary_cache_ttl_seconds=_float_or(tree, "mall.ai.summary.cache-ttl-seconds", 3600.0),
        admin_base_url=_optional(tree, "mall.ai.admin.base-url"),
        analysis_max_tokens=_int_or(tree, "mall.ai.analysis.max-tokens", 4000),
        analysis_timeout_seconds=_float_or(tree, "mall.ai.analysis.timeout-seconds", 45.0),
        rerank_base_url=_optional(tree, "mall.ai.rerank.base-url"),
        rerank_candidates=_int_or(tree, "mall.ai.rerank.candidates", 20),
        rerank_timeout_seconds=_float_or(tree, "mall.ai.rerank.timeout-seconds", 8.0),
        # 成本告警线两键的读取点：字段、指纹和 `LEDGER.configure()` 的接线早已就位，唯独这里漏了接 ⇒
        # 两键恒为 0、告警永远关闭。0 仍表示"关闭"，它们不是密钥。
        ai_cost_alert_total_tokens=_int_or(tree, "mall.ai.cost-alert-total-tokens", 0),
        ai_cost_alert_calls_per_capability=_int_or(tree, "mall.ai.cost-alert-calls-per-capability", 0),
        # 会员级请求限流两枚（缺省 20 / 60 = 未配也有一道天花板，见 Settings 那两行的注释）。
        # 与 `ai_cost_alert_*` 的区别要记住：告警线 0 = 只是不提醒，而这里 0 会把限流闸
        #   整个关掉，所以缺省刻意不是 0（显式配 0 = 放行一切，属于需要时人为决定）。
        member_requests_per_minute=_int_or(tree, "mall.ai.rate-limit.member.requests-per-minute", 20),
        rate_limit_window_seconds=_float_or(tree, "mall.ai.rate-limit.window-seconds", 60.0),
        # 后端值非法在工厂里 fail-loud（见 rate_limit.build_member_limiter），这里只取字符串。
        rate_limit_backend=(_optional(tree, "mall.ai.rate-limit.backend") or "memory").strip().lower(),
        rate_limit_fail_open=((_optional(tree, "mall.ai.rate-limit.fail-open") or "false")
                              .strip().lower() in ("1", "true", "yes", "on")),
        # 运营异常检测器限额键（见 Settings 那段注释；数据库口令不在这里，走环境变量）
        ops_detect_grace_minutes=_int_or(tree, "mall.ops.detect.grace-minutes", 30),
        ops_detect_batch=_int_or(tree, "mall.ops.detect.batch", 200),
        ops_detect_timeout_minutes=_int_or(tree, "mall.ops.detect.timeout-minutes", 120),
        ops_detect_return_overdue_days=_int_or(tree, "mall.ops.detect.return-overdue-days", 3),
        ops_detect_refund_unknown_hours=_int_or(tree, "mall.ops.detect.refund-unknown-hours", 24),
        ops_detect_low_stock_threshold=_int_or(tree, "mall.ops.detect.low-stock-threshold", 10),
        ops_detect_dup_window_seconds=_int_or(tree, "mall.ops.detect.dup-window-seconds", 120),
        ops_detect_unshipped_sla_days=_int_or(tree, "mall.ops.detect.unshipped-sla-days", 3),
        ops_db_host=(_optional(tree, "mall.ops.db.host") or "127.0.0.1"),
        ops_db_port=_int_or(tree, "mall.ops.db.port", 3307),
        ops_db_name=(_optional(tree, "mall.ops.db.name") or "mall"),
        ops_trace_zipkin_endpoint=_optional(tree, "mall.ops.trace.zipkin-endpoint"),
        ops_trace_service_name=(_optional(tree, "mall.ops.trace.service-name") or "mall-ai"),
        ops_trace_max_queue=_int_or(tree, "mall.ops.trace.max-queue", 1000),
        # 诊断作业参数（见 Settings 段；worker-id 缺省空串 = 领取任务时直接报错）
        ops_worker_id=(_optional(tree, "mall.ops.worker-id") or ""),
        ops_diag_lease_seconds=_int_or(tree, "mall.ops.diagnosis.lease-seconds", 600),
        ops_diag_heartbeat_seconds=_int_or(tree, "mall.ops.diagnosis.heartbeat-seconds", 60),
        ops_diag_max_input_tokens=_int_or(tree, "mall.ops.diagnosis.max-input-tokens", 8000),
        ops_diag_max_output_tokens=_int_or(tree, "mall.ops.diagnosis.max-output-tokens", 4000),
        ops_diag_length_retry_max_output=max(0, _int_or(
            tree, "mall.ops.diagnosis.length-retry-max-output", 8000)),
        ops_diag_deterministic_dispatch=(_optional(
            tree, "mall.ops.diagnosis.deterministic-dispatch") or "true").strip().lower()
            in ("1", "true", "yes", "on"),
        ops_diag_max_followup_rounds=max(1, _int_or(
            tree, "mall.ops.diagnosis.max-followup-rounds", 1)),
        ops_diag_max_tasks_per_run=max(1, _int_or(
            tree, "mall.ops.diagnosis.max-tasks-per-run", 4)),
        ops_diag_max_task_steps=max(1, _int_or(
            tree, "mall.ops.diagnosis.max-task-steps", 4)),
        ops_diag_max_step_tool_calls=max(1, _int_or(
            tree, "mall.ops.diagnosis.max-step-tool-calls", 4)),
        ops_diag_max_tool_calls_per_task=max(1, _int_or(
            tree, "mall.ops.diagnosis.max-tool-calls-per-task", 12)),
        ops_diag_max_observation_chars=max(100, _int_or(
            tree, "mall.ops.diagnosis.max-observation-chars", 4000)),
        ops_diag_max_playbook_chars=max(100, _int_or(
            tree, "mall.ops.diagnosis.max-playbook-chars", 2000)),
        ops_diag_triage_llm_enabled=(_optional(
            tree, "mall.ops.diagnosis.triage-llm-enabled") or "false").strip().lower()
            in ("1", "true", "yes", "on"),
        ops_diag_tool_protocol=(_optional(
            tree, "mall.ops.diagnosis.tool-protocol") or "json").strip().lower(),
        ops_diag_temperature=_float_or(tree, "mall.ops.diagnosis.temperature", 0.0),
        ops_diag_adaptive_rounds=(_optional(
            tree, "mall.ops.diagnosis.adaptive-rounds") or "false").strip().lower()
            in ("1", "true", "yes", "on"),
        ops_diag_tool_timeout_seconds=max(0.1, _float_or(
            tree, "mall.ops.diagnosis.tool-timeout-seconds", 5.0)),
        ops_diag_price_per_1k_cny=(_optional(tree, "mall.ops.diagnosis.price-per-1k-cny") or "0.0012"),
        ops_diag_price_table_version=(_optional(tree, "mall.ops.diagnosis.price-table-version") or "v1"),
        ops_diag_fx_rate_version=(_optional(tree, "mall.ops.diagnosis.fx-rate-version") or "v1"),
        ops_diag_max_model_call_concurrency=_int_or(
            tree, "mall.ops.diagnosis.max-model-call-concurrency", 2),
        ops_diag_cross_process_gate=(_optional(
            tree, "mall.ops.diagnosis.cross-process-gate") or "true").strip().lower()
            in ("1", "true", "yes", "on"),
        ops_checkpoint_path=(_optional(tree, "mall.ops.diagnosis.checkpoint-path") or ""),
        ops_checkpoint_retention_days=_int_or(
            tree, "mall.ops.diagnosis.checkpoint-retention-days", 7),
        ops_registry_dir=(_optional(tree, "mall.ops.registry.dir") or ""),
        readiness_timeout_seconds=max(0.1, _float_or(
            tree, "mall.ai.readiness.timeout-seconds", 1.0)),
        readiness_check_db=(_optional(
            tree, "mall.ai.readiness.check-db") or "true").strip().lower()
            in ("1", "true", "yes", "on"),
        # L1e 集中日志出口四键（缺省关）：enabled 走文本真值解析，与 YAML 布尔两种写法都兼容
        log_ship_enabled=(_optional(tree, "mall.ai.log-ship.enabled") or "").strip().lower()
            in ("1", "true", "yes", "on"),
        log_ship_host=_optional(tree, "mall.ai.log-ship.host"),
        log_ship_port=_int_or(tree, "mall.ai.log-ship.port", 4560),
        log_ship_environment=(_optional(tree, "mall.ai.log-ship.environment") or "dev"),
        ops_log_health_es_url=_optional(tree, "mall.ops.log-health.es-url"),
        ops_log_health_stale_seconds=_int_or(tree, "mall.ops.log-health.stale-seconds", 900),
        ops_log_buffer_metrics_url=_optional(tree, "mall.ops.log-health.vector-metrics-url"),
        ops_log_buffer_max_mb=_int_or(tree, "mall.ops.log-health.vector-buffer-max-mb", 500),
    )


_LLM_PROTOCOLS = ("openai", "anthropic")


def _protocol_or(tree: object) -> str:
    """协议键：缺省 openai（存量配置零改动）；配了但不认识就 fail-loud——协议写错静默回退
    会把请求发到错误形状的端点，那种错在运行期只会表现为不可诊断的 4xx。"""
    raw = _optional(tree, "mall.ai.llm.protocol")
    if raw is None:
        return "openai"
    value = raw.strip().lower()
    if value not in _LLM_PROTOCOLS:
        raise ConfigError(f"mall.ai.llm.protocol 只认 {'/'.join(_LLM_PROTOCOLS)}，实得 {raw!r}")
    return value


def _float_or_none(tree: object, dotted: str) -> float | None:
    """可选浮点数键：缺失/空白返回 None；配了非数字则 fail-loud（温度写错不该静默变成默认）。"""
    raw = _optional(tree, dotted)
    if raw is None:
        return None
    try:
        return float(raw)
    except (TypeError, ValueError):
        raise ConfigError(f"{dotted} 不是数字：{raw!r}") from None


def _float_or(tree: object, dotted: str, default: float) -> float:
    """可选浮点数键：缺失、为空或不是数都返回默认值。与 `_int_or` 不同，限额类配置读不出数时
    退回默认值而不是报错——宁可保守默认，也不让一个可选键挡住启动。"""
    value = _optional(tree, dotted)
    if value is None:
        return default
    try:
        return float(value)
    except (TypeError, ValueError):
        return default


def _int_or(tree: object, dotted: str, default: int) -> int:
    """可选整数键：缺失时用 default。与凭据不同，这里给默认值不会把"配错"伪装成"能用"——
    值本身越界时会在装配处报错，且启动指纹里 `rrfK`/`recallTopK` 永远打印实际生效的值。"""
    raw = _optional(tree, dotted)
    if raw is None:
        return default
    try:
        return int(raw)
    except ValueError:
        raise ConfigError(f'{dotted} 不是整数：{raw!r}') from None


def _lexicon_or(tree: object, dotted: str) -> dict[str, str]:
    """别名表：缺省 = 空表（别名扩展能力降级）；有值则必须是 str→str 的非空映射，形状不对当场报错。

    键值是普通的中文词面而不是凭据，可以放进 Nacos、条目数可以进日志；但不许在代码里硬编码一张表。
    """
    node = _dig(tree, dotted)
    if node is None:
        return {}
    if not isinstance(node, dict):
        raise ConfigError(f'{dotted} 必须是 alias: canonical 的映射，实际是 {type(node).__name__}')
    out: dict[str, str] = {}
    for alias, canonical in node.items():
        if not isinstance(alias, str) or not isinstance(canonical, str):
            raise ConfigError(f'{dotted} 里有非字符串项：{alias!r}')
        if not alias.strip() or not canonical.strip():
            raise ConfigError(f'{dotted} 里有空键或空值：{alias!r}')
        out[alias.strip()] = canonical.strip()
    return out


def load_settings() -> Settings:
    """从 Nacos 拉取配置并解析为 Settings；缺必填键或配置非法时抛 ConfigError，服务拒绝启动。"""
    return parse_config(fetch_raw_config())
