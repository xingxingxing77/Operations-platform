# mall-dev

基于 Spring Cloud 微服务架构的电商系统，采用 Spring Boot 3.5 + Spring Cloud 2025 + Spring Cloud Alibaba 技术栈，
覆盖商品、订单、会员、营销、内容、搜索等业务域，并集成注册中心、配置中心、网关与监控等治理组件。

## 技术栈

| 类别 | 选型 |
|---|---|
| 基础框架 | Spring Boot 3.5.14、Spring Cloud 2025.0.2、Spring Cloud Alibaba 2025.0.0.0 |
| JDK | 17 |
| 注册 / 配置中心 | Nacos 3.x |
| 网关 | Spring Cloud Gateway（WebFlux） |
| 认证鉴权 | Sa-Token 1.42（JWT 简单模式 + Redis 会话） |
| 持久层 | MyBatis 3.5 + PageHelper + Druid |
| 缓存 | Redis 7 |
| 消息队列 | RabbitMQ 3.9（订单超时延迟取消） |
| 文档数据库 | MongoDB（会员收藏 / 关注 / 浏览足迹） |
| 搜索引擎 | Elasticsearch 8（商品全文检索，IK 分词） |
| 对象存储 | MinIO / 阿里云 OSS |
| 接口文档 | SpringDoc OpenAPI + Knife4j 网关聚合 |
| 服务监控 | Spring Boot Admin |

## 模块划分

| 模块 | 端口 | 职责 |
|---|---|---|
| `mall-gateway` | 8201 | 统一入口：路由转发、CORS、鉴权与权限校验、文档聚合 |
| `mall-auth` | 8401 | 认证中心，签发访问令牌 |
| `mall-admin` | 8080 | 后台管理：商品、订单、营销、会员权限、内容、文件上传 |
| `mall-portal` | 8085 | 前台商城：首页、商品浏览、购物车、下单、支付、会员中心 |
| `mall-search` | 8081 | 基于 Elasticsearch 的商品搜索与关联推荐 |
| `mall-monitor` | 8101 | Spring Boot Admin 监控台 |
| `mall-demo` | 8082 | OpenFeign 跨服务调用示例 |
| `mall-common` | — | 统一响应封装、全局异常、Redis 服务、请求日志切面 |
| `mall-mbg` | — | MyBatis Generator 生成的实体、Mapper 与 XML |

依赖方向：`mall-common` ← `mall-mbg` ← 各业务服务；对外流量统一经 `mall-gateway`。

## 网关路由约定

五条路由结构一致，均为 `Path=/<服务名>/**` + `StripPrefix=1`：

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
- 会员端 `/mall-portal/order/list` 的 `status` 为**必填**参数

## 库存与订单状态语义

- 下单**不扣减** `pms_sku_stock.stock`，而是累加 `lock_stock`（库存锁定）
- 订单取消时通过 `releaseSkuStockLock` 回退 `lock_stock`，同样不改动 `stock`
- 订单取消态为 `status = 4`；取消逻辑只处理 `status = 0 且 delete_status = 0` 的订单
- 超时自动取消经 RabbitMQ 死信队列触发：消息投递到 `mall.order.cancel.ttl`，到期后转发至 `mall.order.cancel` 由消费者处理
- 注意 RabbitMQ 的 per-message TTL 仅在**队头**判定过期，长 TTL 消息会阻塞其后短 TTL 消息的投递

## 本地运行

### 前置中间件

中间件以容器方式提供，宿主机映射端口如下（**部分非默认端口**）：

| 中间件 | 宿主机端口 | 说明 |
|---|---|---|
| MySQL 8.0 | **3307** | 库名 `mall` |
| Redis 7 | **6380** | db0 |
| Nacos 3.x | 8848 / 9848 / 8850 | HTTP / gRPC / 控制台 |
| RabbitMQ | **5673** / 15673 | vhost `/mall`，用户 `mall` |
| MongoDB | 27017 | 库 `mall-port` |
| Elasticsearch | 9200 | 需 IK 分词插件 |
| MinIO | 9000 / 9001 | 桶 `mall` |

数据库初始化脚本见 `document/sql/mall.sql`。

### 配置加载

各服务 `application-dev.yml` 通过 `spring.config.import: nacos:mall-<服务>-dev.yaml` 从 Nacos 拉取配置，
**Nacos 中的值优先于本地 `application.yml`**。仓库 `config/` 目录保存这些配置的带注释副本。

`spring.cloud.nacos.config.encode` 已在各模块显式声明为 `UTF-8`。若缺省，客户端会回落到 JVM 平台默认字符集，
在非 UTF-8 默认编码的环境下解析含中文的配置将抛 `MalformedInputException`，导致配置热刷新持续失败且不易察觉。

### 启动步骤

1. 启动中间件容器，确认 Nacos 健康
2. 首次启动前清空 Redis：缓存值内嵌全限定类名，跨包名复用会导致反序列化失败
3. 依次启动 `mall-admin`、`mall-portal`、`mall-gateway`（按需再启 auth / search）
4. 构建命令须带 `-Ddocker.skip=true`；**不要执行 `mvn package`**（docker 插件绑定在 package 阶段）

单次启动的服务建议不超过 3 个，JVM 与容器合计对内存较为敏感。

## 目录说明

```
mall-*/src/main/java/com/dev/mall/   各模块源码
mall-*/src/main/resources/           应用配置与 Mapper XML
config/                              Nacos 配置副本（带注释，便于评审）
document/sql/                        数据库初始化脚本
document/docker/                     Docker Compose 编排
document/k8s/                        Kubernetes 部署清单
document/sh/                         运维脚本
document/elk/                        日志采集配置
```

## 许可

本项目采用 Apache License 2.0，详见 `LICENSE`。
