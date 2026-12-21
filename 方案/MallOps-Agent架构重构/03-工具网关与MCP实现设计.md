# 03 · 工具网关与 MCP 实现设计（AG-P5）

> 归属：[`00-方案总览.md`](00-方案总览.md) §4、§8、§15；实施批次 **AG-P5**；依赖 AG-P2（能力注册表）。
> 目标：内部工具调用统一出入口与审计；MCP 只做对外只读适配/可选外部工具接入，不改造内部主链路。

## 1. 模块与文件

| 文件 | 职责 |
|---|---|
| `mall-ai/app/tools/gateway.py`（新） | `ToolGateway`：白名单/对象范围/参数 schema 校验、超时重试/缓存、调用 provider、事实投影、证据落库回调、审计落盘 |
| `mall-ai/app/tools/providers.py`（新） | Python provider 适配器：`http_read`（active_pay_query/order_timeline/trade_events）、`redis_read`（redis_stock_mismatch）、`es_search`（search_runbook）；从 `ops_tools.py` 抽取注入闭包构造 |
| `mall-ai/app/tools/ops_tools.py` | 保留 `build_domain_tools` 兼容门面；实际工具执行通过 `ToolGateway`；`QUERY_CATALOG` 删除（改读 `queries.yaml`） |
| `mall-ai/app/tools/mcp_server.py`（新） | 只读 MCP Server（独立进程入口 `jobs/ops_mcp_server.py` 或 `python -m app.tools.mcp_server`），暴露白名单只读能力 |
| `mall-ai/app/tools/mcp_client.py`（新，可选） | 可选外部 MCP 只读工具适配（默认关闭） |
| `mall-ai/jobs/ops_diagnose.py` | runtime 构造 `ToolGateway`，`tools_for(task)` 返回按任务白名单绑定的网关调用器 |
| `document/sql/upgrade-ops-tool-audit.sql`（新） | `ops_tool_audit` 表 + 授权（AG-P5 执行时走 D92） |
| `docs/operations/mall-ai-service.md` / `docs/backend/observability.md` | 记录工具网关、MCP 启停/鉴权/暴露工具清单 |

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
    evidence_sink: Callable[[dict], int] | None = None

class ToolGateway:
    def __init__(self, registry: Registry, *, db_query, pay_query, order_timeline,
                 trade_events, runbook_search, redis_query,
                 audit_sink: Callable[[ToolAuditRecord], None],
                 timeout_seconds: float = 5.0,
                 cache: dict | None = None):
        ...
    def schemas(self, allowed_tools: Iterable[str]) -> list[dict]: ...
    async def call(self, tool: str, params: Mapping[str, Any], ctx: ToolContext) -> Envelope: ...
```

调用流程（按顺序，任一步失败返回固定失败信封、不抛异常；停止异常 `BudgetExhausted/RunCancelled` 继续向上抛）：

1. 查能力注册表：`tool` 是否存在且 `enabled=true`、`read_only=true`；否则 `TOOL_NOT_FOUND/TOOL_DISABLED/TOOL_NOT_READONLY`。
2. 任务白名单：`ctx.allowed_tools is not None and tool not in allowed_tools` → `TOOL_NOT_ALLOWED`（不执行，记审计）。
3. 参数 schema 校验：类型、required、min/max、`additionalProperties=false`；失败 `PARAM_INVALID`。
4. 对象范围：`scope.reason_for(params)`（扩展 `ObjectScope` 支持 `apply_id/sku_id/seckill_goods_id` 及注册表 `entity_scope=none`）；越界 `OBJECT_OUT_OF_SCOPE`。
5. 缓存：键 `(run_id, tool, canonical_json(params))`（外部/MCP 用 `(caller, tool, canonical_json(params))`，TTL 由 `cache_ttl_seconds`）；命中返回同一信封（带 `cached=true`），不重复写证据。
6. 执行：按 `kind` 分派：
   - `db_query`：按 `queries.yaml` 绑定 SQL，注入 `db_query(sql, params)`，沿用现有 `_db_query_with_retry`（临时错误重试 1 次，240ms 上限，确定性错误不重试）。
   - `http_read` / `redis_read` / `es_search`：`providers.py` 绑定函数（来自 runtime 注入客户端），沿用现有超时/错误信封。
   - `mcp_remote`（仅外部接入时）：见 §5。
7. 结果处理：`ok=true` 且配置 `output.evidence_kind` → 调 `evidence_sink` 写 `ops_incident_evidence`（payload 含 `summary`/事实，`collected_by` 保持 `diag{run_id}:{task_id}` 或外部标记），得到 `evidence_id`；沿 `_stamp_trace_fields` 附 `dependency/attempts/source_group/source_wired`。
8. 审计：无论成功/失败（含被拒调用）写一条 `ToolAuditRecord`；由 runtime 的 `audit_sink` 双写：
   - run 内：SSE/事件 `tool.completed` + `ops_diagnosis_run.step_trace`（沿用现有结构，追加 `task_id/step/evidence_kind/caller`）。
   - 统一账：`ops_tool_audit` 表（见 §3）。
9. 返回信封（与旧工具同形，向后兼容）：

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

授权（按现有最小权限模式）：`ops_writer` INSERT 全部列；`ops_reader` SELECT；`ops_writer_admin` SELECT。脚本文件名 `document/sql/upgrade-ops-tool-audit.sql`，执行时登记 `docs/database/schema-changes.md`、D92 四步。若不想在第一轮做 DDL，可先以 `ops_diagnosis_event`+`step_trace` 作为审计（AG-P5 标可选）；但 MCP 调用必须有落盘审计，因此 MCP 开启前必须先执行该表。

## 4. 重试/超时/缓存/安全细则

- 超时：单次调用 `timeout_ms`（默认取能力 `timeout_ms`，上限 `mall.ops.diagnosis.tool-timeout-seconds` 默认 5s）→ `tool-timeout`。
- 重试：仅 `db_query`/`http_read` 对临时错误最多补一枪（总 attempts≤2），确定性错误不重试；`attempts` 如实记录。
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
- 工具调用：`tools/call` → `ToolGateway.call(ctx=ToolContext(caller="mcp:"+client_name, allowed_tools=exposed_set, entity_scope=from_params_external))`。外部调用的对象范围策略：必须显式传对象 id（如 `order_id`），网关校验 id 为正整数且不跨对象；无"全表扫描"能力；`limit` 上限 200；`params_redacted` 落审计；证据不入 `ops_incident_evidence`（无 incident），只返回结果摘要；结果中敏感字段按 `redaction` 掩码。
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
