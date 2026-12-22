# 03 · 工具网关与 MCP 实现设计（AG-P5）

> 归属：[`00-方案总览.md`](00-方案总览.md) §4、§8、§15；实施批次 **AG-P5**；依赖 AG-P2（能力注册表）。
> 目标：内部工具调用统一出入口与审计；MCP 只做对外只读适配/可选外部工具接入，不改造内部主链路。

## 1. 模块与文件

| 文件 | 职责 |
|---|---|
| `mall-ai/app/tools/gateway.py`（新） | `ToolGateway`：白名单/对象范围/参数 schema 校验、超时重试/缓存、调用 provider、事实投影、证据落库回调、审计落盘 |
| `mall-ai/app/tools/providers.py`（AG-P5 从 `ops_tools.py` 抽出） | Python provider 适配器：`http_read`（active_pay_query/order_timeline/trade_events）、`redis_read`（redis_stock_mismatch）、`es_search`（search_runbook）；从 `ops_tools.py` 抽取注入闭包构造，保持现有行为与错误信封 |
| `mall-ai/app/tools/ops_tools.py` | 保留 `build_domain_tools` 兼容门面；实际工具执行通过 `ToolGateway`；`QUERY_CATALOG` 保留为 deprecated 兼容导出（不删除，改为只读注册表/保留旧副本待测试） |
| `mall-ai/app/tools/mcp_server.py`（新） | 只读 MCP Server 实现；进程入口统一为 `jobs/ops_mcp_server.py`（不使用 `python -m app.tools.mcp_server` 作为第二入口） |
| `mall-ai/app/tools/mcp_client.py`（新，可选） | 可选外部 MCP 只读工具适配（默认关闭） |
| `mall-ai/jobs/ops_diagnose.py` | runtime 构造 `ToolGateway`，任务循环通过网关调用；注入 `evidence_sink`（带 `run_id/owner/fence` 闭包） |
| `document/sql/upgrade-ops-tables.sql`、`document/sql/upgrade-ops-user.sql`（追加） | `ops_tool_audit` 表与授权追加进这两份真源（新环境与 IT 夹具同形）；如另写 `document/sql/upgrade-ops-tool-audit.sql` 只作执行副本，内容必须与真源同形 |
| `docs/operations/mall-ai-service.md` / `docs/backend/observability.md` | 记录工具网关、MCP 启停/鉴权/暴露工具清单与审计查询 |

## 2. 工具网关接口（`ToolGateway`）

```python
@dataclass(frozen=True)
class ToolContext:
    caller: str                 # "diag:run:{id}:task:{tid}:step:{n}" / "mcp:{client_id}" / "assistant"
    run_id: int | None = None
    task_id: str | None = None
    step: int | None = None
    allowed_tools: frozenset[str] | None = None   # None=仅用于受控外部调用（按 mcp_exposed 再过滤）
    entity_scope: ObjectScope | None = None
    evidence_sink: Callable[[dict], Any] | None = None

@dataclass(frozen=True)
class ToolAuditRecord:
    caller: str
    tool: str
    params_digest: str
    ok: bool
    duration_ms: int
    attempts: int = 1
    run_id: int | None = None
    task_id: str | None = None
    step: int | None = None
    evidence_kind: str | None = None
    params_redacted: dict | None = None
    reason_code: str | None = None
    evidence_id: int | None = None
    dependency: str | None = None
    trace_id: str | None = None
    fence: int | None = None

class ToolGateway:
    def __init__(self, registry: Registry, *, db_query, pay_query, order_timeline,
                 trade_events, runbook_search, redis_query,
                 audit_sink: Callable[[ToolAuditRecord], Any],
                 timeout_seconds: float = 5.0,
                 cache: dict | None = None):
        ...
    def schemas(self, allowed_tools: Iterable[str]) -> list[dict]: ...
    async def call(self, tool: str, params: Mapping[str, Any], ctx: ToolContext) -> Envelope: ...
```

所有调用方（任务循环、MCP、助手）统一使用 `gateway.call(tool, params, ctx)` 三参形式；`ctx.evidence_sink` 由调用方注入（任务循环传带 `run_id/owner/fence` 的闭包，调用现有证据写入过程；MCP 不传，不写事件证据）。

调用流程（按顺序，任一步失败返回固定失败信封、不抛异常；停止异常 `BudgetExhausted/RunCancelled` 继续向上抛）：

1. 查能力注册表：`tool` 是否存在且 `enabled=true`、`read_only=true`；否则 `TOOL_NOT_FOUND/TOOL_DISABLED/TOOL_NOT_READONLY`。
2. 任务白名单：`ctx.allowed_tools is not None and tool not in allowed_tools` → `TOOL_NOT_ALLOWED`（不执行，记审计）。
3. 参数 schema 校验：类型、required、min/max、`additionalProperties=false`；失败 `PARAM_INVALID`。
4. 对象范围：`scope.reason_for(params)`（扩展 `ObjectScope` 支持 `apply_id/sku_id/seckill_goods_id` 及注册表 `entity_scope=none`）；越界 `OBJECT_OUT_OF_SCOPE`。
5. 缓存：键 `(run_id, tool, canonical_json(params))`（外部/MCP 用 `(caller, tool, canonical_json(params))`，TTL 由 `cache_ttl_seconds`）；命中返回同一信封（带 `cached=true`），不重复写证据。
6. 执行：按 `kind` 分派：
   - `db_query`：按 `queries.yaml` 绑定 SQL，注入 `db_query(sql, params)`，沿用现有 `_db_query_with_retry` 的实际参数（总耗时上限 4.0 秒、退避 0.05 秒、最多 2 次尝试；确定性错误不重试）；能力 `timeout_ms` 作为外部 HTTP 等单次超时，不改变 DB 重试常量。
   - `http_read` / `redis_read` / `es_search`：`providers.py` 绑定函数（来自 runtime 注入客户端），沿用现有超时/错误信封；`order_timeline` 未配置时返回固定失败信封 `not-configured` 并记审计，不伪装成功。
   - `mcp_remote`（仅外部接入时）：见 §5。
7. 结果处理：`ok=true` 且配置 `writes_evidence=true` 与 `output.evidence_kind` → 调 `ctx.evidence_sink` 写 `ops_incident_evidence`（payload 含 `summary`/事实与 `task_id` 元数据，`collected_by` 按 `08` §11.2 使用 ≤32 字符的 `diag{run_id}:{owner}`），得到 `evidence_id`；沿 `_stamp_trace_fields` 附 `dependency/attempts/source_group/source_wired`。
8. 审计：无论成功/失败（含被拒调用）写一条 `ToolAuditRecord`；由 runtime 的 `audit_sink` 双写：
   - run 内：SSE/事件 `tool.completed`（camelCase 键）+ `ops_diagnosis_run.step_trace`（沿用现有结构，追加 `task_id/step/evidence_kind/caller`）。
   - 统一账：`ops_tool_audit` 表（见 §3）。
9. 返回信封（与旧工具同形，向后兼容；下文为示意）：

```json
{"ok": true, "tool": "db_readonly:payment_facts", "data": [...],
 "reason": null, "evidence_id": 123, "truncated": false, "ms": 12,
 "attempts": 1, "dependency": "db", "object_ref": {"type":"order","id":88321},
 "cached": false}
```

失败信封示例：`{"ok": false, "tool": "db_readonly:payment_facts", "reason": "PARAM_INVALID", "ms": 0, "attempts": 1}`（不回显敏感参数）。

## 3. 统一审计表 `ops_tool_audit`（AG-P5 新 DDL，D92）

```sql
CREATE TABLE IF NOT EXISTS `ops_tool_audit` (
  `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `caller` VARCHAR(80) NOT NULL COMMENT 'diag:run:123:task:t1:step:2 / mcp:client / assistant / api',
  `run_id` BIGINT UNSIGNED NULL,
  `task_id` VARCHAR(64) NULL,
  `step` INT NULL,
  `fence` BIGINT UNSIGNED NULL COMMENT '运行租约栅栏（对齐 ops_run_append_evidence 的 fence，外部调用为空）',
  `tool` VARCHAR(128) NOT NULL,
  `evidence_kind` VARCHAR(64) NULL,
  `params_digest` CHAR(64) NOT NULL COMMENT 'params 规范化 JSON 的 sha256（不存原文）',
  `params_redacted` JSON NULL COMMENT '脱敏后的参数（对象 id/limit 等，敏感字段剔除）',
  `ok` TINYINT NOT NULL,
  `reason_code` VARCHAR(64) NULL COMMENT 'TOOL_NOT_ALLOWED/PARAM_INVALID/OBJECT_OUT_OF_SCOPE/tool-timeout/...',
  `evidence_id` BIGINT UNSIGNED NULL,
  `duration_ms` INT NOT NULL DEFAULT 0,
  `attempts` TINYINT NOT NULL DEFAULT 1,
  `dependency` VARCHAR(32) NULL,
  `trace_id` VARCHAR(64) NULL,
  KEY `idx_ops_tool_audit_run` (`run_id`, `id`),
  KEY `idx_ops_tool_audit_tool_time` (`tool`, `create_time`),
  KEY `idx_ops_tool_audit_caller_time` (`caller`, `create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='MallOps 工具调用统一审计（只增不改；不存原始敏感参数/结果）';
```

**落库与授权（AG-P5 必做，不是可选）**：

- 建表段追加进 `document/sql/upgrade-ops-tables.sql`（§3.24 起），授权追加进 `document/sql/upgrade-ops-user.sql` 账本；同时同步 `AdminItMiddleware.EXPECTED_TABLES`（123→124）与 `MallMysqlContainer.EXPECTED_TABLES`（111→112），并在 `OpsAccountGuardIT`/`OpsWriterAdminColumnGrantIT` 授权矩阵中登记。若另出 `document/sql/upgrade-ops-tool-audit.sql` 执行副本，必须与两份真源逐字同形；登记 `docs/database/schema-changes.md` 后按 D92 四步执行。
- 授权：`ops_writer` 对 `ops_tool_audit` 只 `INSERT` + `SELECT`；`ops_reader`/`ops_writer_admin` 只 `SELECT`；任何账号无 `UPDATE`/`DELETE`（审计只增不改）。因为 MCP 调用必须落盘审计，MCP 开启前必须已执行该表；不再把本表标为“可选先不上”。

## 4. 重试/超时/缓存/安全细则

- 超时：单次调用按能力 `timeout_ms`（默认 5000ms，可配 `mall.ops.diagnosis.tool-timeout-seconds` 上限 5s）→ `tool-timeout`。
- 重试：仅 `db_query`/`http_read` 对临时错误最多补一枪（总 attempts≤2）；数据库沿用现有 `_db_query_with_retry` 的实际上限（总耗时 4.0 秒、退避 0.05 秒、最多 2 次尝试），确定性错误不重试；`attempts` 如实记录。
- 缓存：`cache_ttl_seconds`（默认 0）内同 run 同工具同参数命中复用；证据 id 复用不重复入库。
- 参数脱敏：`params_redacted` 仅保留白名单字段（id/limit/query 截断）；`params_digest` 不存原文；日志不打印凭据。
- 只读硬闸：注册表加载已拒绝 `read_only=false`；网关再次校验。不存在任何写库/调执行接口的 provider。
- 输出大小：`MAX_ROWS=200` 沿用；回喂模型前由 `project_observation` 截断（见 02 文档）。

## 5. MCP 适配（对外只读 + 可选外部接入）

### 5.1 只读 MCP Server

- 触发/形态：独立进程 `python -m app.tools.mcp_server`（或 `jobs/ops_mcp_server.py`），仅监听 `mall.ops.mcp.host`（默认 `127.0.0.1`）与 `mall.ops.mcp.port`（默认 `8010`）；不注册到网关/不对公网暴露；`mall.ops.mcp.enabled=false` 默认关闭。
- 协议实现：优先使用官方 Python `mcp` SDK（新增 `requirements.txt` 依赖行，固定已验证版本；如果离线环境未安装则进程启动报明确缺依赖，不静默降级）。若暂不引入依赖，二期再启，MVP 不影响内部链路。
- 认证：每个请求要求 `Authorization: Bearer <MALL_OPS_MCP_TOKEN>` 或 `X-Mall-Internal-Token`（环境变量注入，绝不入库/日志）；不一致回 401；可配只读限流。
- 工具列表：只暴露 `capabilities.yaml` 中 `read_only=true AND enabled=true AND mcp_exposed=true` 的能力；工具名 `ops_<capability_id 冒号/下划线归一>`；`inputSchema` 由能力 `input_schema` 生成；描述中标注"只读"。
- 工具调用：`tools/call` → `ToolGateway.call(tool, params, ToolContext(caller="mcp:"+client_name, allowed_tools=exposed_set, entity_scope=from_external_params(capability, params), evidence_sink=None))`。外部调用的对象范围策略：必须显式传对象 id（如 `order_id`），网关校验 id 为正整数且不跨对象；先用 `ObjectScope.from_external_params(capability, params)` 构造只含现有四种范围（`order_id/order_sn/apply_id/sku_id`）的 scope；不支持外部 scope 的能力（如 `seckill_goods_id`）不得标记 `mcp_exposed=true`；无“全表扫描”能力；`limit` 上限 200；`params_redacted` 落审计；证据不入 `ops_incident_evidence`（无 incident），只返回结果摘要；结果中敏感字段按 `redaction` 掩码。MCP 进程复用 `app/config.py` 中只读 DB/Redis/ES/HTTP 客户端配置（从环境变量/Nacos 注入，不写进仓库），缺少必需配置/依赖时启动 fail-loud 并退出，不静默降级。
- 初始 `mcp_exposed=true` 建议清单：`db_readonly:order_snapshot`、`db_readonly:order_history`、`db_readonly:payment_facts`、`db_readonly:stock_snapshot`、`db_readonly:order_stock_items`、`db_readonly:return_apply_state`；`active_pay_query`、`search_runbook` 等按需再放开（默认 false）。
- 审计：每次 MCP `tools/call` 写 `ops_tool_audit(caller="mcp:<client>", ...)`；`tools/list` 只记 debug 日志（不落业务表）。
- 文档：`docs/operations/mall-ai-service.md` 增「MCP 只读适配」小节：启停命令、令牌注入环境变量名、暴露工具清单、审计表查询 SQL、故障处理；`GET /health`/`/ready` 不因为 MCP 关闭而不就绪。

### 5.2 可选外部 MCP 工具接入（默认关闭）

- 配置 `mall.ops.tool-gateway.mcp-servers` 列表：`{name, url, token_env, allowed_tools: [...], timeout_ms, redaction}`；启动时用 MCP client 拉取 `tools/list`，仅登记 `allowed_tools` 显式列出的工具，映射为 `kind: mcp_remote` 的能力（写入内存注册表，不落 `capabilities.yaml`；重启需重新拉取）；默认空列表=不启用。
- 每个外部工具必须管理员配置 `evidence_kind` / 输出事实字段白名单 / 脱敏策略；服务端不信任远端返回字段，统一走 `project_observation` 与证据落库；不可用/超时返回固定失败信封，不阻断本地任务。
- 不自动把 MCP 工具的 `description`/`annotations` 当指令或权限；只信本地配置白名单。

## 6. 配置项

| 键 | 默认 | 说明 |
|---|---|---|
| `mall.ops.tool-gateway.enabled` | `true` | 诊断运行时必须走网关；关=旧路径（仅回滚用） |
| `mall.ops.mcp.enabled` | `false` | 是否启动只读 MCP Server 进程 |
| `mall.ops.mcp.host` / `port` | `127.0.0.1` / `8010` | 监听地址 |
| `mall.ops.mcp.token-env` | `MALL_OPS_MCP_TOKEN` | 令牌环境变量名（值不入库） |
| `mall.ops.tool-gateway.mcp-servers` | `[]` | 外部 MCP 只读工具列表（默认关） |
| `mall.ops.tool-gateway.max-observation-chars` | `4000` | 回喂摘要上限（与 02 共用） |

## 7. 测试与验收（AG-P5）

新增 `tests/test_ops_tool_gateway.py`、`tests/test_ops_mcp_server.py`、`tests/test_ops_tool_audit.py`：

1. 白名单：任务外工具即使注册表存在也返回 `TOOL_NOT_ALLOWED` 且不执行 provider（记录调用计数=0）；写能力（`read_only=false`）注册表加载即失败；网关二次拒绝。
2. 参数/范围：缺必填、多键、类型错、limit 超限、跨对象 id → 固定 reason；合法通过。
3. 超时/重试/缓存：假 provider 抛临时错误重试一次成功 attempts=2；确定性错误不重试；超时回 `tool-timeout`；同 run 同参数第二次命中 `cached=true` 且 evidence_sink 只写一次。
4. 审计：成功/失败/被拒调用均产生 `ToolAuditRecord` 字段完整（caller/tool/params_digest/ok/reason_code/evidence_id/duration_ms/attempts/trace_id）；`params_redacted` 不含敏感键；`ops_tool_audit` 表可用（D92 后 IT 或单测内存 sink）。
5. MCP：`tools/list` 只含 `mcp_exposed=true` 的只读能力；`tools/call` 白名单/参数/对象校验同网关；无令牌/错令牌 401；不存在写工具；审计 caller=`mcp:...`；未启用配置时进程不监听端口。
6. 兼容：旧 `ops_tools.build_domain_tools` 兼容测试通过；旧 `test_ops_db_tool_retry.py`、`test_ops_no_adhoc_http_client.py` 等全绿。
7. 验收：`mvn -o test` 不回退；`mall-ai` 全量 pytest 通过；`ops_diagnose_eval --mode offline` 不回退；MCP 启停与鉴权手工读数写入证据；DDL（如执行）D92 三栏通过。
