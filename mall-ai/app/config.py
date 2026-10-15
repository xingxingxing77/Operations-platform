"""mall-ai 侧车服务的配置装载（批66-4）。

只从 Nacos 取，**不读 .env、不写默认值**：卡上判据⑥「服务只从 Nacos 起得来」与
判据⑦「三键缺一 ⇒ fail-loud 起不来」钉的就是这一份代码。缺键时抛
:class:`ConfigError` 并把**缺哪些键名**列出来（值一律不打，凭据不进日志）。

引导期唯一需要的东西是 Nacos 地址：那是「去哪读配置」而不是配置本身，
口径与 Java 侧 `application-dev.yml` 里写死的 `server-addr: localhost:8848` 一致。
"""

from __future__ import annotations

import os
from dataclasses import dataclass, field

import httpx
import yaml

# 写 127.0.0.1 而不是 localhost：`ssh -fN mallcloud` 的 LocalForward 绑的就是 127.0.0.1，
# 少一层名字解析就少一类「本机 curl 通、Python 不通」的排查面。
# ⚠️ 本批那条 ConnectError [WinError 10061] 的**真因是隧道掉了**（四个转发端口同时 000），
# 不是 localhost 解析问题——那条归因在抽取轮曾被我写重，已按现证收回。
NACOS_ADDR = os.environ.get("MALL_NACOS_ADDR", "127.0.0.1:8848")
NACOS_GROUP = os.environ.get("MALL_NACOS_GROUP", "DEFAULT_GROUP")
DATA_ID = os.environ.get("MALL_AI_DATA_ID", "mall-ai-dev.yaml")

# 契约面必填键。少任何一条 = 起不来，不做「先起来再说」。
# 🔴 批236 · T-46：`mall.ai.llm.api-key` 与 `mall.ai.internal.token` 从这里移出 —— 值不再进 dataId，
#   改环境变量注入（见下面 ENV_KEY_SOURCE）；必填这一性质不变，缺了照样起不来。
REQUIRED_KEYS = (
    "mall.ai.llm.base-url",
    "mall.ai.llm.model",
    "mall.ai.portal.base-url",
)

# 🔴 批236 · T-46（变更单 §2 甲案 Python 半支）：这四键的值**只在环境变量里**，dataId 里出现即拒绝启动。
#   ⛔ 不引 `python-jasypt` 之类非标库（Python 侧不吃 Jasypt）；⛔ 不给默认值 —— 缺必填就起不来，与 Java 侧 ENC 同一纪律。
#   required=False 的两项是**观测面与降级面**，刻意不进必填：
#     · langfuse secret-key ⇒ 缺只是观测面关闭（批132 乙案：三键不齐服务照常起）；
#     · ticket.secret ⇒ 缺只是票回源问 Java（批70 立的降级路，`app/ticket.py` 的选路注释）；
#       🔴 续推轮把它也从 dataId 收了进来（同形状第四把）—— 它是自签票的 HMAC 密钥，属"配了才启用"的能力键，
#       所以必填性照批70 原口径保持 False：**换的是通道（Nacos → env），不是性质**。
ENV_KEY_SOURCE = {
    "mall.ai.llm.api-key": ("MALL_AI_LLM_API_KEY", True),
    "mall.ai.internal.token": ("MALL_AI_INTERNAL_TOKEN", True),
    "mall.ai.langfuse.secret-key": ("MALL_AI_LANGFUSE_SECRET_KEY", False),
    "mall.ai.ticket.secret": ("MALL_AI_TICKET_SECRET", False),
}

# 🔴 批70 起的两个**可选**键 —— 刻意不进 REQUIRED_KEYS，理由写死在这里：
# 批66 已现证「配齐五键 ⇒ 服务起得来」，把它们改成必填会让那格回归（服务直接起不来）。
# 取值缺失时是**能力降级**而不是启动失败：没 search-base-url ⇒ java_client 的两个 ES 接口走 FULL 降级；
# 没 ticket-secret ⇒ 票仍走批66 的回源校验那条路。等 Nacos 发布完再考虑收成必填。
OPTIONAL_KEYS = (
    "mall.ai.search.base-url",
    # 🔴 续推轮移出：`mall.ai.ticket.secret` 改环境变量注入（见 ENV_KEY_SOURCE）—— 仍是"可选=能力降级"，变的只是通道
    # 批71 第四段：mall-ai 侧混合检索直连 ES 的基址。同样**刻意不进 REQUIRED_KEYS** ——
    # 缺了只是 /retrieval/search 这一格降级（200 + fallback），不许把批66 那格「配齐五键起得来」弄回退。
    "mall.ai.es.base-url",
    "mall.ai.es.ollama-base-url",
    "mall.ai.retrieval.rrf-k",
    "mall.ai.retrieval.top-k",
    "mall.ai.retrieval.lexicon",
    # FA3：洞察这一跳的单发上限与等待上限。缺省走代码默认（200 / 8s）—— 它们是**闸**不是密钥，
    # 给默认值是刻意的：没配也得有一道天花板，否则一次 76 字输入能烧出离谱的账（本仓现证过）。
    "mall.ai.insight.max-tokens",
    "mall.ai.insight.timeout-seconds",
    # A2.1 faq 面：对齐作业读 FAQ 语料的内部只读口（admin 的 `/internal/help/faq`）。
    # 缺省 = faq 面跳过（商品面照常），⛔ 不许因此起不来。
    "mall.ai.admin.base-url",
    # A5 评价分析：单发 token 上限与单次等待上限（闸，缺省即默认值 800 / 12s）
    "mall.ai.analysis.max-tokens",
    "mall.ai.analysis.timeout-seconds",
    # A2.2 L2 云端 listwise 的五道闸（并发 / 日发数 / 日 token / 单发 / 单次等待）。
    # 🔴 与 insight/analysis 同口径：它们是**闸**不是密钥 ⇒ 缺省走代码默认值，⛔ 不许因此起不来。
    #    ⛔ 也刻意不设 "enabled" 开关：L2 的启用由"这五个键的实际取值"与接线决定，
    #    多一个开关就多一处能与现场不一致的状态（AGENTS §1 单一来源）。
    "mall.ai.rerank.l2.max-concurrency",
    "mall.ai.rerank.l2.max-calls-per-day",
    "mall.ai.rerank.l2.max-tokens-per-day",
    "mall.ai.rerank.l2.max-tokens",
    "mall.ai.rerank.l2.timeout-seconds",
    # 批132（乙）：Langfuse trace 上报的那三件。🔴 同样**刻意不进 REQUIRED_KEYS** ——
    # 缺了只是观测面关闭（`app/langfuse_report.py` 的 build_client 回 None），对话链路照常；
    # 把它们改成必填会让批66 现证的「配齐五键 ⇒ 服务起得来」那格回归。
    # 密钥类走 Nacos、⛔ 不进 .env 也不进日志（`fingerprint()` 只报 host 与「齐不齐」）。
    "mall.ai.langfuse.host",
    "mall.ai.langfuse.public-key",
    "mall.ai.langfuse.secret-key",
    # 批255 会员级请求闸（`app/rate_limit.py`）。🔴 **缺省不是 0 而是 20**，与上面那两条成本告警线
    # （`ai_cost_alert_*`，0=关闭）刻意不同口径：告警线只是账，而这是**花钱路径上的天花板** ——
    # 没配也得有一道，同 `insight.max-tokens` 那段「给默认值是刻意的：没配也得有一道天花板」。
    "mall.ai.rate-limit.member.requests-per-minute",
    "mall.ai.rate-limit.window-seconds",
    # 批256 checkpoint 保留期（`app/retention.py`）。🔴 缺省 **30 天**，而 **0 = 关闭**（与批255 那两枚
    # 反过来）：限流是"花钱路径的天花板"必须有默认值，删除用户数据这件事**宁可给一个明确的默认档**
    # （30 天远超任何一轮对话的续问间隔）也不许"没配就不删"—— 不删才是无声的无界 PII 堆积。
    "mall.ai.checkpoint.retention-days",
    "mall.ai.checkpoint.sweep-interval-seconds",
    # MO-M3（卡 M3）：检测器阈值/窗口/批次 + 本机库落点。🔴 全是**闸类**配置（缺省即默认值，⛔ 不许因此起不来）；
    # 口令类（ops_reader/ops_writer）⛔ 不进这里 —— 只走环境变量（同 ENV_KEY_SOURCE 纪律，见 app/db_ops.py）。
    "mall.ops.detect.grace-minutes",
    "mall.ops.detect.batch",
    "mall.ops.detect.timeout-minutes",
    "mall.ops.detect.return-overdue-days",
    "mall.ops.detect.refund-unknown-hours",
    "mall.ops.detect.low-stock-threshold",
    "mall.ops.db.host",
    "mall.ops.db.port",
    "mall.ops.db.name",
    # MO-M5d（卡 M5）：诊断作业的进程身份与预算参数。`mall.ops.worker-id` = worker 进程注册身份
    # （03 §5.1：所有权的来源，⛔ 请求体/模型输出）；其余是租约/心跳/保守上界 token 与价格表版本。
    "mall.ops.worker-id",
    "mall.ops.diagnosis.lease-seconds",
    "mall.ops.diagnosis.heartbeat-seconds",
    "mall.ops.diagnosis.max-input-tokens",
    "mall.ops.diagnosis.max-output-tokens",
    "mall.ops.diagnosis.price-per-1k-cny",
    "mall.ops.diagnosis.price-table-version",
    "mall.ops.diagnosis.fx-rate-version",
)


class ConfigError(RuntimeError):
    """配置缺失/不可读。只在启动期抛出，运行期不 catch。"""


@dataclass(frozen=True)
class Settings:
    llm_base_url: str
    llm_model: str
    llm_api_key: str
    internal_token: str
    portal_base_url: str
    data_id: str = DATA_ID
    # 可选（见 OPTIONAL_KEYS）：缺省 = 对应能力降级，不是启动失败
    search_base_url: str | None = None
    ticket_secret: str | None = None
    es_base_url: str | None = None
    ollama_base_url: str | None = None
    # 判据⑤-2 要的是「RRF 常数 k 从配置读并打日志」⇒ 这两个数不许写死在代码里
    rrf_k: int = 60
    recall_top_k: int = 5
    # 别名表 alias→canonical。🔴 两条硬规矩：canonical 必须是真类目名（不发明类目），
    # alias 词面必须是真实中文写法（本轮取自真商品名里出现过的词）；表的**内容**是代定待业务复核。
    retrieval_lexicon: dict[str, str] = field(default_factory=dict)
    # FA3 洞察：单发 token 上限 + 单次等待上限（秒）。两者都是「闸」，缺省即用这两个值（800 / 8s —— 800 的理由见 `app/insight.py` 的注释）。
    insight_max_tokens: int = 800
    insight_timeout_seconds: float = 8.0
    # 批169 A5「摘要」：max_tokens 给 800 不是拍的（同 insight 那条「思考型模型会被推理吃光 ⇒ 静默回空」的现证）
    summary_max_tokens: int = 800
    summary_timeout_seconds: float = 8.0
    summary_min_comments: int = 3        # 草案 §7③「评价不足」门槛 N（本会话代定待追认）
    summary_cache_ttl_seconds: float = 3600.0   # 草案 §7② TTL 1h（进程内 QueryCache，⛔ 不是 Redis，见 app/summary.py 头注）
    # faq 面源（admin 内部口）的基址；缺省 None = 该面跳过
    admin_base_url: str | None = None
    # A5：评价分析的两个闸（与 insight 同口径：是上限不是花销）
    analysis_max_tokens: int = 4000
    analysis_timeout_seconds: float = 45.0
    # A2.2 L1 精排：sidecar 基址（🔴 缺省 None = 不启用 ⇒ 检索照常按 RRF 排序，不是启动失败）；
    # 候选池 = 进 cross-encoder 的"融合去重后"对数上限；超时是**单次等待上限**（闸，不是花销）。
    # 🔴 候选池缺省 **20**（沿革：卡面 100 → 20 → 10 → 20）：批72-补4 曾把 20 收到 10 换延迟（当时 int8 N=20 ≈ 1.4 s）；
    #    批271 在 999 条标注集上第一次量出那条取舍的代价 = pool 10→20 后 `longtail` nDCG +42.10% → **+65.78%**、
    #    `precision@10` +2.28%（10 档那一栏逐字不动 = 只换序、不换成员），护栏最差 -0.21% ⇒ 按读数收回 20。
    #    本机 int8 短文本实测 N=20 ≈ 0.50 s（N=10 ≈ 0.26 s）；生产长文本档延迟未见新读数（`docs/api/ai.md` §14.2）。
    #    ⚠️ 池 ≥30 在评测并发 4 下已 ReadTimeout 高发（批271）⇒ 再往上是容量档，不是质量档。
    rerank_base_url: str | None = None
    rerank_candidates: int = 20
    rerank_timeout_seconds: float = 8.0
    # A2.2 L2 云端 listwise（`step-3.5-flash`，复用 `mall.ai.llm.*` 那枚客户端与端点）。
    # 🔴 五个值都是**闸**：并发闸（在途 ≤ N，超了不发请求）/ 日发数上限 / 日 token 上限 /
    #    单发 `max_tokens` / 单次等待上限。默认值刻意保守 —— 它们是花钱路径上唯一的天花板。
    l2_max_concurrency: int = 5
    l2_max_calls_per_day: int = 200
    l2_max_tokens_per_day: int = 300_000
    l2_max_tokens: int = 2000
    l2_timeout_seconds: float = 12.0
    # M7 成本分账的告警线（**0 = 关闭**）。⛔ 不是密钥、缺省不影响启动；到线只打 WARNING，不做硬闸。
    ai_cost_alert_total_tokens: int = 0
    ai_cost_alert_calls_per_capability: int = 0
    # 批132（乙）Langfuse trace 上报三件（见 OPTIONAL_KEYS 那段注释）。
    # 🔴 三个都齐才构造客户端；缺任一 = 观测面关闭，⛔ 不是启动失败、也不是"上报失败"。
    # 关联键不是这里配的：`done.traceId` 与日志里的 `trace_id=` 就是 trace id 本身（D68 第 3 条）。
    langfuse_host: str | None = None
    langfuse_public_key: str | None = None
    langfuse_secret_key: str | None = None
    # 批255 会员级请求闸（`app/rate_limit.py`）。0 = 关闭那一档语义**不给**：这是花钱路径的天花板，
    # 缺省必须有值（20 次/分钟：一轮对话流式实测 3~40 s，正常会员碰不到；而最坏情况从"无界"变成
    # 1200 次生成/小时/会员）。⚠️ 它是**每 worker** 的数，见 rate_limit.py 抬头那条边界。
    member_requests_per_minute: int = 20
    rate_limit_window_seconds: float = 60.0
    # 批256 checkpoint 保留期两枚（见 OPTIONAL_KEYS 那段注释：0 = 关闭，缺省 30 天 / 一天一扫）。
    checkpoint_retention_days: int = 30
    checkpoint_sweep_interval_seconds: float = 86_400.0
    # MO-M3 检测器（`jobs/ops_detect.py`）：阈值/窗口/批次 —— 都是「闸」不是凭据，缺省即生效值。
    # grace 30min 照 02 §1.2；timeout 120min = `oms_order_setting.normal_order_overtime` 的现读值
    # （ops_reader 无该表授权 ⇒ 用配置解耦，⛔ 不硬编码进 SQL）。
    ops_detect_grace_minutes: int = 30
    ops_detect_batch: int = 200
    ops_detect_timeout_minutes: int = 120
    ops_detect_return_overdue_days: int = 3
    ops_detect_refund_unknown_hours: int = 24
    ops_detect_low_stock_threshold: int = 10
    # 本机库落点（非口令；host/port 与本仓 22 处 localhost:<port> 同号口径）
    ops_db_host: str = "127.0.0.1"
    ops_db_port: int = 3307
    ops_db_name: str = "mall"
    # MO-M5d 诊断作业（缺省即生效值；worker-id 缺省空串 ⇒ 领取时 fail-loud，⛔ 不给默认身份）
    ops_worker_id: str = ""
    ops_diag_lease_seconds: int = 600
    ops_diag_heartbeat_seconds: int = 60
    ops_diag_max_input_tokens: int = 8000
    ops_diag_max_output_tokens: int = 1200
    ops_diag_price_per_1k_cny: str = "0.0012"
    ops_diag_price_table_version: str = "v1"
    ops_diag_fx_rate_version: str = "v1"

    def fingerprint(self) -> dict[str, str]:
        """给 /health 用的无秘密指纹：只报主机与长度，不报值。"""
        return {
            "llmBaseHost": _host(self.llm_base_url),
            "llmModel": self.llm_model,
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
            "l2MaxConcurrency": str(self.l2_max_concurrency),
            "l2MaxCallsPerDay": str(self.l2_max_calls_per_day),
            "l2MaxTokensPerDay": str(self.l2_max_tokens_per_day),
            "l2MaxTokens": str(self.l2_max_tokens),
            "aiCostAlertTotalTokens": str(self.ai_cost_alert_total_tokens),
            "aiCostAlertCallsPerCapability": str(self.ai_cost_alert_calls_per_capability),
            # 批132：观测面开没开只报「三键齐不齐 + host」，⛔ key 的长度与值都不印
            #（与上面 apiKeyLength 那格不同口径 —— 那是一把内部 token 的历史写法，新增的面按这条来）。
            "langfuseBaseHost": _host(self.langfuse_host) if self.langfuse_host else "unset",
            "langfuseKeysSet": "Y" if (self.langfuse_host and self.langfuse_public_key
                                        and self.langfuse_secret_key) else "N",
            # 批255：限流只报**配置读数**（不报运行期的桶数与被拦次数 —— 那台是配置形状读数，
            # 塞进运行计数会让它每请求都在变，就不再是"形状"了）。
            "memberRpm": str(self.member_requests_per_minute),
            "rateLimitWindowSeconds": str(self.rate_limit_window_seconds),
            # 批256：同样只报配置读数（⛔ 不报"上次扫了什么/删了几个" —— 那是运行计数，
            # 进这里就不再是"配置形状"的读数了；那一格在 retention 自己那行 INFO 日志里）。
            "checkpointRetentionDays": str(self.checkpoint_retention_days),
            "checkpointSweepIntervalSeconds": str(self.checkpoint_sweep_interval_seconds),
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
    """Nacos v1 读接口。v3 的 console/admin 口要么 404 要么 403，只有 v1 可用（docs/architecture.md:75）。"""
    url = f"http://{addr}/nacos/v1/cs/configs"
    try:
        resp = httpx.get(url, params={"dataId": data_id, "group": group}, timeout=8.0, trust_env=False)
        # 🔴 trust_env=False：httpx 默认读 Windows 系统代理，会把发给 127.0.0.1:8848（SSH 隧道）的请求丢进代理
        #    ⇒ 回 502 空体，被误读成「Nacos 里没这个 dataId」。本轮现证两次（侧车起不来 + 探针拿 ES 502）。
    except httpx.HTTPError as e:
        raise ConfigError(f"读不到 Nacos（{addr}）：{type(e).__name__}；第一动作是确认 `ssh -fN mallcloud` 在跑") from e
    if resp.status_code != 200:
        raise ConfigError(f"Nacos 返回 HTTP {resp.status_code}，dataId={data_id} 大概还不存在")
    return resp.text


def _optional(tree: object, dotted: str) -> str | None:
    """可选键：缺/空都回 None（**不当**成缺键，也不给默认值）。"""
    value = _dig(tree, dotted)
    text = str(value).strip() if value else ""
    return text or None


def parse_config(text: str, env: dict[str, str] | None = None) -> Settings:
    """dataId 只管非凭据配置；三键凭据一律从 `env`（默认 `os.environ`）取，见 `ENV_KEY_SOURCE`。"""
    env = os.environ if env is None else env
    try:
        tree = yaml.safe_load(text)
    except yaml.YAMLError as e:  # 语法错也要说人话，别把整份配置（含密钥）带进异常消息
        raise ConfigError(f"Nacos 内容不是合法 YAML：{type(e).__name__}") from e
    missing = [key for key in REQUIRED_KEYS if not _dig(tree, key)]
    if missing:
        raise ConfigError("mall-ai-dev.yaml 缺键（不给默认值，缺就起不来）：" + "、".join(missing))
    # dataId 里还带着这三键 = 改造没做完 / 有人把明文发回去了 ⇒ 当场拒绝，不悄悄兼容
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
        l2_max_concurrency=_int_or(tree, "mall.ai.rerank.l2.max-concurrency", 5),
        l2_max_calls_per_day=_int_or(tree, "mall.ai.rerank.l2.max-calls-per-day", 200),
        l2_max_tokens_per_day=_int_or(tree, "mall.ai.rerank.l2.max-tokens-per-day", 300_000),
        l2_max_tokens=_int_or(tree, "mall.ai.rerank.l2.max-tokens", 2000),
        l2_timeout_seconds=_float_or(tree, "mall.ai.rerank.l2.timeout-seconds", 12.0),
        # 批249：M7 成本告警线两键的装载点（此前字段/指纹/`LEDGER.configure()` 三处接线都在，
        # 唯独 parse 没接 ⇒ 两键恒 0、告警线永远关着；0 仍是「关闭」语义，⛔ 不是密钥）。
        ai_cost_alert_total_tokens=_int_or(tree, "mall.ai.cost-alert-total-tokens", 0),
        ai_cost_alert_calls_per_capability=_int_or(tree, "mall.ai.cost-alert-calls-per-capability", 0),
        langfuse_host=_optional(tree, "mall.ai.langfuse.host"),
        langfuse_public_key=_optional(tree, "mall.ai.langfuse.public-key"),
        langfuse_secret_key=secret_values["mall.ai.langfuse.secret-key"],
        # 批255 会员级请求闸两枚（缺省 20 / 60 = 未配也有一道天花板，见 Settings 那两行的注释）。
        # ⚠️ 与 `ai_cost_alert_*` 那两枚的区别要留住：那两枚 0=关闭（只是告警），这两枚 0 只会
        #   把闸**关掉**，所以缺省刻意不是 0（判据 R6 钉"显式配 0 = 连打 30 发全 200"这一档）。
        member_requests_per_minute=_int_or(tree, "mall.ai.rate-limit.member.requests-per-minute", 20),
        rate_limit_window_seconds=_float_or(tree, "mall.ai.rate-limit.window-seconds", 60.0),
        # 批256 保留期两枚（缺省 30 / 86400 = 未配也照样有保留档，理由见 OPTIONAL_KEYS 那段）。
        checkpoint_retention_days=_int_or(tree, "mall.ai.checkpoint.retention-days", 30),
        checkpoint_sweep_interval_seconds=_float_or(tree, "mall.ai.checkpoint.sweep-interval-seconds", 86_400.0),
        # MO-M3 检测器（见 Settings 那段注释；⛔ 口令不在这里）
        ops_detect_grace_minutes=_int_or(tree, "mall.ops.detect.grace-minutes", 30),
        ops_detect_batch=_int_or(tree, "mall.ops.detect.batch", 200),
        ops_detect_timeout_minutes=_int_or(tree, "mall.ops.detect.timeout-minutes", 120),
        ops_detect_return_overdue_days=_int_or(tree, "mall.ops.detect.return-overdue-days", 3),
        ops_detect_refund_unknown_hours=_int_or(tree, "mall.ops.detect.refund-unknown-hours", 24),
        ops_detect_low_stock_threshold=_int_or(tree, "mall.ops.detect.low-stock-threshold", 10),
        ops_db_host=(_optional(tree, "mall.ops.db.host") or "127.0.0.1"),
        ops_db_port=_int_or(tree, "mall.ops.db.port", 3307),
        ops_db_name=(_optional(tree, "mall.ops.db.name") or "mall"),
        # MO-M5d 诊断作业（见 Settings 段；worker-id 缺省空串 = 领取时 fail-loud）
        ops_worker_id=(_optional(tree, "mall.ops.worker-id") or ""),
        ops_diag_lease_seconds=_int_or(tree, "mall.ops.diagnosis.lease-seconds", 600),
        ops_diag_heartbeat_seconds=_int_or(tree, "mall.ops.diagnosis.heartbeat-seconds", 60),
        ops_diag_max_input_tokens=_int_or(tree, "mall.ops.diagnosis.max-input-tokens", 8000),
        ops_diag_max_output_tokens=_int_or(tree, "mall.ops.diagnosis.max-output-tokens", 1200),
        ops_diag_price_per_1k_cny=(_optional(tree, "mall.ops.diagnosis.price-per-1k-cny") or "0.0012"),
        ops_diag_price_table_version=(_optional(tree, "mall.ops.diagnosis.price-table-version") or "v1"),
        ops_diag_fx_rate_version=(_optional(tree, "mall.ops.diagnosis.fx-rate-version") or "v1"),
    )


def _float_or(tree: object, dotted: str, default: float) -> float:
    """可选数值键：缺/空/不是数 ⇒ 默认值（与 `_int_or` 同口径；闸类配置宁可回默认也不 fail-loud）。"""
    value = _optional(tree, dotted)
    if value is None:
        return default
    try:
        return float(value)
    except (TypeError, ValueError):
        return default


def _int_or(tree: object, dotted: str, default: int) -> int:
    """可选的**数值**键：缺省用 default。与凭据不同，这里给默认值不会把"配错"伪装成"能用"——
    值本身要越界时会在装配处报错，且日志里 `rrfK`/`recallTopK` 永远打印实际生效值。"""
    raw = _optional(tree, dotted)
    if raw is None:
        return default
    try:
        return int(raw)
    except ValueError:
        raise ConfigError(f'{dotted} 不是整数：{raw!r}') from None


def _lexicon_or(tree: object, dotted: str) -> dict[str, str]:
    """别名表：缺省 = 空表（能力降级）；有值则必须是 str→str 映射，形状不对当场报错。

    🔴 键值是**语言词面**不是凭据 ⇒ 可以进 Nacos、长度可以进日志；⛔ 但不许在代码里硬编码一张表。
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
    return parse_config(fetch_raw_config())
