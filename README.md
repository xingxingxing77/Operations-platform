# mall-dev · 电商交易链路平台

以**交易链路**为核心的电商平台：商品与库存 → 购物车 → 结算试算 → 下单 → 支付 → 订单状态流转 → 超时取消 / 售后退款，
外加一条独立的**秒杀支线**。全链路落在一套 Spring Cloud 微服务体系内，并配有一条 Python 技术栈的
**AI 能力线**（对话、营销、评价分析、运维诊断）。

> 工程文档（架构、接口契约、决策台账、运维手册）见 [`docs/README.md`](docs/README.md)；
> 现行计划与任务栏在 [`方案/`](方案/README.md)（唯一执行入口是 `方案/01-统一任务栏.md`）；`plan/` 只剩基线现值与少量参考资料；交付结论仍以 `docs/` 为准。

## 交易链路总览

```
 商品/SKU 库存(pms)      营销(sms：优惠券/限时购/首页推荐)
        │                          │
        ▼                          ▼
 购物车 ──► 结算试算 ──► 下单(幂等) ──► 支付回调 ──► 订单状态机 ──► 确认收货/完成
 OmsCart    calcAmount   generateOrder    Alipay       OmsOrder        │
              ▲             │   ▲          落账幂等                      ▼
         促销金额分摊     锁库存 │        (SQL CAS)                售后申请 ──► 退款
                      (lock_stock)                              (五道门·RF 单号)
                          │
                          │ 超时未付
                          ▼
              RabbitMQ TTL+DLX ──► 自动取消(回退 lock_stock)

 秒杀支线：场次窗口 ──► Redis 预热 ──► 通行证 ──► CAS 扣配额 ──► 落库 ──► 取消走独立 MQ 队列
```

### 商品与库存

- 商品域 `pms_*`：SPU/SKU、品牌、分类、属性；SKU 库存分 `stock`（可用）与 `lock_stock`（锁定）两列
- **下单不扣 `stock`，只累加 `lock_stock`**；取消经 `releaseSkuStockLock` 回退，同样不动 `stock`（见下文"库存与订单状态语义"）
- 管理端 SKU 显式删除带 `WHERE` 守卫；商品写成功后触发 **ES 单条刷新**（`afterCommit` 触发、4 发重试、
  失败落账 `pms_es_sync_fail_log` 可重放）

### 购物车与结算

- 购物车 `OmsCartItemController`：增删改查、选中结算
- 结算试算 `POST /order/generateConfirmOrder` / `POST /order/calcAmount`：促销金额**分摊口径**在结算层统一计算
- 营销域 `sms_*`：优惠券（满减 + 折扣券 `discount` 列）、限时购（场次 × 商品关系）、首页广告/品牌/新品/推荐

### 下单

- `POST /order/generateOrder`：**下单幂等**（同请求重发不会重复建单）
- 会员订单列表 `GET /order/list` 的 `status` 为**必填**参数
- 订单资源归属校验落在服务端（会员身份字段全服务端覆盖，前端传入不采信）

### 支付

- 回调 `AlipayController`：**六道校验、7 种裁决（Verdict）**；落账幂等用 SQL 条件 CAS（`AND status=0 AND delete_status=0`）；
  查单与回调复用同一闸门
- 支付宝通道未配真实凭据（`alipay.refund.enabled=false`）：查单走 `LocalStubPayQuery`、退款走 `LocalStubRefundChannel` 桩，
  相关读数一律标注「通道未验」

### 订单状态机与超时取消

- 取消态为 `status = 4`；自动取消只处理 `status = 0 且 delete_status = 0` 的订单
- 超时取消经 RabbitMQ 死信队列：投递到 `mall.order.cancel.ttl`，到期后转发至 `mall.order.cancel` 消费处理
  （投递在订单事务 `afterCommit` 之后）
- ⚠️ RabbitMQ 的 per-message TTL 仅在**队头**判定过期，长 TTL 消息会阻塞其后短 TTL 消息的投递（已实测）

### 售后与退款

- C 端申请 `OmsPortalOrderReturnApplyController`，管理端审核 `OmsOrderReturnApplyController`
- 退款放行前有**五道门**校验；退款单号 `RF{applyId}-{retry}`，与渠道交易号 `refund_trade_no` 一次性绑定（防重复退款）

### 秒杀（独立支线，`mall-portal` 的 `portal/seckill` 包）

- 场次窗口 `SeckillWindow`：**相对当前时刻取窗**、支持跨零点，不依赖固定墙钟
- 活动预热 `SeckillPreheatTask`：场次数据提前进 Redis
- 抢购链路：通行证（`POST /seckill/pass`）→ 抢购（`POST /seckill/grab`），配额用 **Redis CAS**（`SeckillQuotaCas`）扣减，
  余量按差值校准
- 管理端提供预热 / 余量 / 校对内部接口（`InternalSeckillStockController`）；取消走独立 MQ 队列
  （`SeckillCancelSender` / `SeckillCancelReceiver`）

### 搜索、内容与会员

- `mall-search`：ES 8 全文检索（IK 分词）、高亮、热搜词（含防刷配额）、关联推荐
- 评价 `PortalCommentController` / `AdminCommentController`：C 端提交 + 管理端审核，`uk_order_item` 唯一键防重；
  提交后触发 AI 维度分析
- 会员域：双登录态、会员等级/地址、收藏与关注与浏览足迹（MongoDB 载体）、自助注销（含优惠券名额回退）

## AI 能力线（mall-ai，Python）

独立 **FastAPI 侧车服务**（`:8000`，不注册 Nacos，网关静态路由），代码在 `mall-ai/`，判据为 pytest：

- **对话通道**：SSE 四类帧（delta/ask/card/done）、短期票（`X-AI-Ticket`）换票校验、真流式输出与断连处理；
  路由与意图判断的知识只存在本服务，不复制到 Java 侧或浏览器侧
- **启动 fail-loud**：先读 Nacos 配置（`mall-ai-dev.yaml` 五键），缺任一键抛异常不起服务，不给默认值
- **能力模块**：查询改写、text2sql（只读库账号 `ai_readonly`）、评价 AI 分析、AI 营销（折扣券落库）、
  **MallOps 运维诊断**（事件/诊断/修复计划/工作流，配 `mall-ai/app/ops_*.py` 一族）
- Java 侧配套：`mall-admin` 的 `Ops*` 控制器族 + `mall-portal` 的 `InternalOps*` 内部接口族，
  共守契约 `docs/api/ops-api.yaml`（OpenAPI 3.0.3，29 条路径，结构由门禁 `OpsApiProjectionGateTest` 对齐），
  稳定拒绝码清单见 `docs/api/error-codes.md`

## 技术栈

| 类别 | 选型 |
|---|---|
| 基础框架 | Spring Boot 3.5.14、Spring Cloud 2025.0.2、Spring Cloud Alibaba 2025.0.0.0 |
| JDK | 17 |
| 注册 / 配置中心 | Nacos 3.x |
| 网关 | Spring Cloud Gateway（WebFlux） |
| 认证鉴权 | Sa-Token 1.42（JWT 简单模式 + Redis 会话） |
| 持久层 | MyBatis 3.5 + PageHelper + Druid |
| 缓存 | Redis 7（库存配额 CAS、会话、预热数据） |
| 消息队列 | RabbitMQ 3.9（订单超时延迟取消、秒杀取消） |
| 文档数据库 | MongoDB（会员收藏 / 关注 / 浏览足迹） |
| 搜索引擎 | Elasticsearch 8（商品全文检索，IK 分词） |
| 对象存储 | MinIO / 阿里云 OSS |
| AI 线 | Python 3.13 + FastAPI + LangGraph（SQLite checkpoint）+ OpenAI 兼容 LLM、Langfuse 观测 |
| 接口文档 | SpringDoc OpenAPI + Knife4j 网关聚合 |
| 服务监控 | Spring Boot Admin |

## 模块划分

| 模块 | 端口 | 职责 |
|---|---|---|
| `mall-gateway` | 8201 | 统一入口：路由转发、CORS、鉴权与权限校验、文档聚合 |
| `mall-auth` | 8401 | 认证中心，签发访问令牌 |
| `mall-portal` | 8085 | **交易前台（主链路所在）**：购物车、结算下单、支付回调、订单、售后退款、秒杀、会员、评价 |
| `mall-admin` | 8080 | **交易后台**：商品/SKU、订单与售后审核、营销、库存校对、评价审核、MallOps 运维面 |
| `mall-search` | 8081 | 基于 Elasticsearch 的商品搜索与关联推荐 |
| `mall-monitor` | 8101 | Spring Boot Admin 监控台 |
| `mall-demo` | 8082 | OpenFeign 跨服务调用示例 |
| `mall-ai` | 8000 | AI 能力线（Python/FastAPI 侧车，不注册 Nacos） |
| `mall-common` | — | 统一响应封装、全局异常、Redis 服务、请求日志切面 |
| `mall-mbg` | — | MyBatis Generator 生成的实体、Mapper 与 XML |

依赖方向：`mall-common` ← `mall-mbg` ← 各业务服务；对外流量统一经 `mall-gateway`。

## 网关路由约定

五条路由结构一致，均为 `Path=/<服务名>/**` + `StripPrefix=1`；`mall-ai` 例外，为静态 `uri: http://127.0.0.1:8000`：

```
/mall-admin/admin/login    →  mall-admin 服务的  /admin/login
/mall-portal/sso/login     →  mall-portal 服务的 /sso/login
```

免鉴权白名单配置在 `mall-gateway` 的 `secure.ignore.urls` 中，**匹配发生在 StripPrefix 之前**，
因此必须写带服务前缀的全路径。前端上传组件不携带令牌，故 `/mall-admin/minio/upload` 需保留在白名单内。

## 接口契约

- 请求头：`Authorization: <tokenHead><token>`，`tokenHead` 固定为 `Bearer `，由登录接口返回
- 响应体：`{ code, message, data }`；`code == 200` 为业务成功，`401` 未登录，`403` 无权限
- 登录返回：`{ code: 200, data: { tokenHead: "Bearer ", token: "<JWT>" } }`
- 管理端与会员端为两套独立登录态（`StpUtil` 与 `StpMemberUtil`，后者 loginType 为 `memberLogin`）
- 服务间内部接口带 `X-Mall-Internal-Token`（与 Nacos 配置同值，缺/错凭据真 401）
- AI 通道凭短期票 `X-AI-Ticket`（由换票接口签发，非会员令牌）

## 库存与订单状态语义

- 下单**不扣减** `pms_sku_stock.stock`，而是累加 `lock_stock`（库存锁定）
- 订单取消时通过 `releaseSkuStockLock` 回退 `lock_stock`，同样不改动 `stock`
- 订单取消态为 `status = 4`；取消逻辑只处理 `status = 0 且 delete_status = 0` 的订单
- 超时自动取消经 RabbitMQ 死信队列触发：消息投递到 `mall.order.cancel.ttl`，到期后转发至 `mall.order.cancel` 由消费者处理

## 本地运行

### 前置中间件

从 2026-11-24 起，本机主运行方式是 **Windows 原生中间件**；Docker 的 `bk-*` 容器只用于按通知触发的**冷备份**，
不是日常默认启动栈。现行端口和恢复步骤以 [`docs/operations/native-primary-docker-backup.md`](docs/operations/native-primary-docker-backup.md) 为准。

| 原生主运行服务 | 地址 / 端口 | 说明 |
|---|---|---|
| MySQL | `127.0.0.1:3307` | 库名 `mall` |
| Redis | `127.0.0.1:6379` | 逻辑库 `db10` |
| Nacos | `127.0.0.1:8848` / `9848` / `8855` | HTTP / gRPC / 控制台 |
| RabbitMQ | `127.0.0.1:5672` / `15672` | vhost `/mall` |
| MongoDB | `127.0.0.1:27017` | 库 `mall-port` |
| Elasticsearch | `127.0.0.1:9200` | 需 IK 分词插件 |
| MinIO | `127.0.0.1:9000` / `9001` | 桶 `mall` |

Docker 冷备份使用单独端口：MySQL `3308`、Redis `6381`、MongoDB `27018`、MinIO `9002/9003`、
RabbitMQ `5674/15674`、Nacos `8849/9850/8856`、Elasticsearch `9201`。恢复时只启动对应的 `bk-*` 容器，
不要启动整套备份栈。手动同步命令：

```bash
python document/sh/native-to-docker-backup.py
```

数据库初始化脚本见 `document/sql/mall.sql`。前端（C 端 H5 与管理后台）在独立仓库，契约见 `docs/frontend/`。

### 配置加载

各服务 `application-dev.yml` 通过 `spring.config.import: nacos:mall-<服务>-dev.yaml` 从 Nacos 拉取配置，
**Nacos 中的值优先于本地 `application.yml`**。仓库 `config/` 目录保存这些配置的脱敏注释副本
（真实口令只存 Nacos / 环境变量，仓库内出现的 `CHANGE_ME` / `${SA_TOKEN_JWT_SECRET}` 等是刻意的无默认值占位，fail-loud）。

`spring.cloud.nacos.config.encode` 已在各模块显式声明为 `UTF-8`。若缺省，客户端会回落到 JVM 平台默认字符集，
在非 UTF-8 默认编码的环境下解析含中文的配置将抛 `MalformedInputException`，导致配置热刷新持续失败且不易察觉。

### 启动步骤

1. 启动并确认 Windows 原生 MySQL、Nacos 和其他本服务需要的中间件健康
2. 首次启动前如需清理 Redis：**只清本项目前缀的键**（如 `mall-dev:cache:*`、`mall-dev:ums:*`、`mall-dev:oms:*` 这类本项目键），⛔ 不要 `FLUSH`——这台 Redis 与别的项目共用；身份缓存已改为不写 Java 类名的新格式（旧带类名键靠 TTL 自然过期，清理时按前缀删）
3. 依次启动 `mall-admin`、`mall-portal`、`mall-gateway`（按需再启 auth / search / mall-ai）
4. 构建命令须带 `-Ddocker.skip=true`；**不要执行 `mvn package`**（docker 插件绑定在 package 阶段）
5. `mall-ai` 用 `mall-ai/.venv` 里的解释器以 uvicorn 起 `:8000`，前置条件是 Nacos 五键配齐（缺一 fail-loud）

单次启动的 JVM 服务建议不超过 3 个，内存敏感；改过 `mall-common` / `mall-mbg` 后先
`mvn -o install -pl mall-common,mall-mbg` 再跑下游，否则解析到旧 jar 会报 `NoSuchMethodError`。

## 测试

- 单元门禁：`mvn -o test`（不含 IT）
- 集成测试：`-Dtest=*IT` 三模块（portal / search / admin）合跑，依赖本机 MinIO 在 9000 端口在位；
  argLine 模板与内存档位见 `docs/testing.md`
- AI 线：`mall-ai/.venv/Scripts/python.exe -m pytest -q`

## 目录说明

```
mall-*/src/main/java/com/dev/mall/   各 Java 模块源码
mall-ai/                             AI 能力线（Python：app/ 服务本体、tests/ 判据、jobs/ 任务）
config/                              Nacos 配置脱敏副本（按服务分目录，带注释）
document/sql/                        数据库初始化与升级脚本
document/docker/                     Docker 冷备份编排与迁移前回滚点
document/k8s/                        Kubernetes 部署清单
document/sh/                         备份与运维脚本（local-backup.sh 等）
document/elk/                        日志采集配置
docs/                                工程文档：架构、接口契约、数据模型、决策台账（ADR）、运维手册
方案/                                 现行方案：任务栏（唯一执行入口）、路线图、各线子方案、已完成项证据归档
Plan1/                               MallOps 的规格依据与历史记录（按需查，不在必读链上）
plan/                                基线现值台账 + 少量参考资料（不在必读链上）
```

## 许可

本项目采用 Apache License 2.0，详见 `LICENSE`。
